# bmwdash bridge for Windows - lets the browser dashboard talk to a Wi-Fi ELM327 adapter.
# Browsers can't open raw TCP connections, which Wi-Fi OBD adapters use; this script sits in between:
#     browser  <-- WebSocket -->  bridge  <-- TCP -->  adapter
# Needs nothing installed (built-in Windows PowerShell). Start it with bmwdash-bridge.bat.
# Options:  -Port 8765   -Adapter 192.168.0.10:35000   (default: find the adapter automatically)
param([int]$Port = 8765, [string]$Adapter = "")

$ErrorActionPreference = 'Stop'
$Latin1 = [Text.Encoding]::GetEncoding(28591)
$Utf8   = New-Object Text.UTF8Encoding($false)
$Known  = @(@('192.168.0.10',35000),@('192.168.0.10',23),@('192.168.1.10',35000),@('192.168.0.123',35000),
            @('192.168.4.1',35000),@('10.0.0.10',35000),@('192.168.0.74',23))
$ScanPorts = @(35000,23)
$Allowed = @('null','file://','https://jmfreitas.github.io',"http://localhost:$Port","http://127.0.0.1:$Port")
$Here = Split-Path -Parent $MyInvocation.MyCommand.Path

function Log($m) { Write-Host ("[{0}] {1}" -f (Get-Date -Format 'HH:mm:ss'), $m) }

function Get-LocalIPv4 {
  $ips = @()
  foreach ($nic in [Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
    if ($nic.OperationalStatus -ne 'Up' -or $nic.NetworkInterfaceType -eq 'Loopback') { continue }
    foreach ($a in $nic.GetIPProperties().UnicastAddresses) {
      $s = $a.Address.ToString()
      if ($a.Address.AddressFamily -eq 'InterNetwork' -and $s -notlike '169.254.*') { $ips += $s }
    }
  }
  return $ips
}
function Get-Gateways {
  $g = @()
  foreach ($nic in [Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
    if ($nic.OperationalStatus -ne 'Up') { continue }
    foreach ($a in $nic.GetIPProperties().GatewayAddresses) {
      if ($a.Address.AddressFamily -eq 'InterNetwork' -and $a.Address.ToString() -ne '0.0.0.0') { $g += $a.Address.ToString() }
    }
  }
  return $g
}

# Connect, send ATI, return the reply (or $null)
function Probe([string]$h, [int]$p) {
  $c = New-Object Net.Sockets.TcpClient
  try {
    $t = $c.ConnectAsync($h, $p)
    if (-not $t.Wait(700) -or -not $c.Connected) { return $null }
    $s = $c.GetStream()
    $b = [Text.Encoding]::ASCII.GetBytes("`rATI`r"); $s.Write($b, 0, $b.Length)
    $acc = ''; $buf = New-Object byte[] 256; $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($sw.ElapsedMilliseconds -lt 2000 -and -not ($acc -match '>' -and $acc -match 'ELM')) {
      if ($s.DataAvailable) { $n = $s.Read($buf, 0, 256); if ($n -le 0) { break }; $acc += $Latin1.GetString($buf, 0, $n) }
      else { Start-Sleep -Milliseconds 30 }
    }
    return $acc
  } catch { return $null } finally { $c.Close() }
}
function Is-Elm($r) { return ($r -ne $null) -and ($r -match 'ELM' -or $r -match '>') }

# Open many TCP connections at once; return the host:port pairs that accepted
function Find-OpenPorts($targets, [int]$waitMs) {
  $pending = @()
  foreach ($t in $targets) {
    $c = New-Object Net.Sockets.TcpClient
    try { $pending += ,@($c, $c.ConnectAsync($t[0], [int]$t[1]), $t) } catch { $c.Close() }
  }
  $sw = [Diagnostics.Stopwatch]::StartNew()
  while ($sw.ElapsedMilliseconds -lt $waitMs -and ($pending | Where-Object { -not $_[1].IsCompleted })) { Start-Sleep -Milliseconds 50 }
  $open = @()
  foreach ($x in $pending) { if ($x[1].IsCompleted -and -not $x[1].IsFaulted -and $x[0].Connected) { $open += ,$x[2] }; $x[0].Close() }
  return ,$open   # the comma stops PowerShell flattening a one-item list
}

function Discover($status) {
  & $status 'Trying the usual adapter addresses...'
  $first = @(); foreach ($g in Get-Gateways) { foreach ($p in $ScanPorts) { $first += ,@($g, $p) } }
  $first += $Known
  foreach ($t in (Find-OpenPorts $first 900)) { $r = Probe $t[0] $t[1]; if (Is-Elm $r) { return @($t[0], $t[1], $r) } }
  foreach ($ip in Get-LocalIPv4) {
    $pre = ($ip -split '\.')[0..2] -join '.'
    & $status "Scanning $pre.0/24 for an OBD adapter..."
    $targets = @(); foreach ($i in 1..254) { foreach ($p in $ScanPorts) { $targets += ,@("$pre.$i", $p) } }
    foreach ($t in (Find-OpenPorts $targets 1500)) { $r = Probe $t[0] $t[1]; if (Is-Elm $r) { return @($t[0], $t[1], $r) } }
  }
  return $null
}

function Send-Text($ws, [string]$text) {
  $bytes = $Utf8.GetBytes($text)
  $ws.SendAsync((New-Object ArraySegment[byte] (,$bytes)), 'Text', $true, [Threading.CancellationToken]::None).Wait()
}
function Send-Control($ws, $obj) { Send-Text $ws ([char]1 + ($obj | ConvertTo-Json -Compress)) }

function Serve-Page($ctx) {
  $file = Join-Path $Here 'index.html'
  if ($ctx.Request.Url.AbsolutePath -in @('/','/index.html') -and (Test-Path $file)) {
    $body = [IO.File]::ReadAllBytes($file); $ctx.Response.ContentType = 'text/html; charset=utf-8'
  } else {
    $body = $Utf8.GetBytes('bmwdash bridge is running. Put index.html next to the bridge, or open index.html directly.')
    $ctx.Response.ContentType = 'text/plain'
  }
  $ctx.Response.Headers.Add('Cache-Control', 'no-store')
  $ctx.Response.OutputStream.Write($body, 0, $body.Length); $ctx.Response.Close()
}

function Handle-WebSocket($ctx) {
  $origin = $ctx.Request.Headers['Origin']; if (-not $origin) { $origin = 'null' }
  if ($Allowed -notcontains $origin) { Log "Refused connection from origin $origin"; $ctx.Response.StatusCode = 403; $ctx.Response.Close(); return }
  $ws = $ctx.AcceptWebSocketAsync([NullString]::Value).GetAwaiter().GetResult().WebSocket
  $tcp = $null
  $status = { param($m) Log "  $m"; Send-Control $ws @{ event = 'status'; msg = $m } }
  try {
    $want = $ctx.Request.QueryString['target']; if (-not $want) { $want = $Adapter }; if (-not $want) { $want = 'auto' }
    Log "Dashboard connected (adapter: $want)"
    if ($want -eq 'auto') {
      $found = Discover $status
      if (-not $found) {
        $ips = (Get-LocalIPv4) -join ', '; if (-not $ips) { $ips = 'none' }
        Send-Control $ws @{ event = 'error'; msg = "No OBD adapter found on the Wi-Fi network (this computer's address: $ips). Is it connected to the adapter's Wi-Fi?" }
        return
      }
      $h = $found[0]; $p = [int]$found[1]; $banner = $found[2]
    } else {
      $parts = $want -split ':'; $h = $parts[0]; $p = if ($parts.Count -gt 1) { [int]$parts[1] } else { 35000 }; $banner = ''
    }
    & $status "Connecting to ${h}:$p..."
    $tcp = New-Object Net.Sockets.TcpClient; $tcp.NoDelay = $true
    try { if (-not $tcp.ConnectAsync($h, $p).Wait(5000)) { throw 'timeout' } }
    catch { Send-Control $ws @{ event = 'error'; msg = "Could not connect to the adapter at ${h}:$p." }; return }
    $stream = $tcp.GetStream()
    $clean = (($banner -replace '>', ' ') -split '\s+' | Where-Object { $_ }) -join ' '
    Log "Connected to adapter ${h}:$p $clean"
    Send-Control $ws @{ event = 'connected'; target = "${h}:$p"; banner = $clean }

    $wbuf = New-Object byte[] 8192; $tbuf = New-Object byte[] 4096; $msg = New-Object IO.MemoryStream
    $none = [Threading.CancellationToken]::None
    $wsTask  = $ws.ReceiveAsync((New-Object ArraySegment[byte] (,$wbuf)), $none)
    $tcpTask = $stream.ReadAsync($tbuf, 0, $tbuf.Length)
    while ($ws.State -eq 'Open') {
      $i = [Threading.Tasks.Task]::WaitAny([Threading.Tasks.Task[]]@($wsTask, $tcpTask), 250)
      if ($i -eq 0) {
        if ($wsTask.IsFaulted) { break }
        $r = $wsTask.Result
        if ($r.MessageType -eq 'Close') { break }
        $msg.Write($wbuf, 0, $r.Count)
        if ($r.EndOfMessage) { $bytes = $msg.ToArray(); $msg.SetLength(0); $stream.Write($bytes, 0, $bytes.Length) }
        $wsTask = $ws.ReceiveAsync((New-Object ArraySegment[byte] (,$wbuf)), $none)
      } elseif ($i -eq 1) {
        if ($tcpTask.IsFaulted -or $tcpTask.Result -le 0) { Send-Control $ws @{ event = 'closed'; msg = 'The adapter closed the connection.' }; break }
        Send-Text $ws ($Latin1.GetString($tbuf, 0, $tcpTask.Result))
        $tcpTask = $stream.ReadAsync($tbuf, 0, $tbuf.Length)
      }
    }
  } catch {
    Log "Error: $($_.Exception.Message)"
  } finally {
    if ($tcp) { $tcp.Close() }
    try { if ($ws.State -eq 'Open') { $ws.CloseAsync('NormalClosure', '', [Threading.CancellationToken]::None).Wait(1000) | Out-Null } } catch {}
    Log 'Dashboard disconnected'
  }
}

$listener = New-Object Net.HttpListener
$listener.Prefixes.Add("http://localhost:$Port/")
try { $listener.Start() } catch { Write-Host "Can't use port ${Port}: $($_.Exception.Message). Is the bridge already running?"; exit 1 }
$adapterText = if ($Adapter) { $Adapter } else { 'found automatically on the Wi-Fi network' }
$myIps = (Get-LocalIPv4) -join ', '; if (-not $myIps) { $myIps = 'none yet' }
Write-Host "bmwdash bridge running.`n  Dashboard: open index.html, or http://localhost:$Port/`n  Adapter:   $adapterText`n  This computer's addresses: $myIps`n  Close this window to stop."
while ($listener.IsListening) {
  $ctx = $listener.GetContext()
  try { if ($ctx.Request.IsWebSocketRequest) { Handle-WebSocket $ctx } else { Serve-Page $ctx } }
  catch { Log "Error: $($_.Exception.Message)"; try { $ctx.Response.Close() } catch {} }
}
