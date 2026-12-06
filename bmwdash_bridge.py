#!/usr/bin/env python3
"""
bmwdash bridge - lets the browser dashboard talk to a Wi-Fi ELM327 adapter.

Browsers can't open raw TCP connections, which is what Wi-Fi OBD adapters use.
This script sits in between:   browser  <-- WebSocket -->  bridge  <-- TCP -->  adapter

  * finds the adapter on the Wi-Fi network by itself (or use a fixed address)
  * serves the dashboard at http://localhost:8765/ (if index.html is next to this file)
  * only accepts connections from this computer; needs no internet and no extra packages

Run:   python3 bmwdash_bridge.py            (Windows: py bmwdash_bridge.py)
Options:  --port 8765   --adapter 192.168.0.10:35000
"""
import argparse, asyncio, base64, hashlib, ipaddress, json, os, socket, struct, sys, urllib.parse

HERE = os.path.dirname(os.path.abspath(__file__))
GUID = b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
# Addresses most Wi-Fi ELM327 adapters use out of the box
KNOWN = [("192.168.0.10", 35000), ("192.168.0.10", 23), ("192.168.1.10", 35000),
         ("192.168.0.123", 35000), ("192.168.4.1", 35000), ("10.0.0.10", 35000), ("192.168.0.74", 23)]
SCAN_PORTS = [35000, 23]
ALLOWED_ORIGINS = {"null", "file://", "https://jmfreitas.github.io"}  # plus http://localhost:<port>, added at start


def log(*a):
    print(*a, flush=True)


# ---------------------------------------------------------------- discovery
def local_ipv4():
    ips = set()
    for probe in ("192.168.0.1", "10.255.255.255", "8.8.8.8"):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect((probe, 1))
            ips.add(s.getsockname()[0])
            s.close()
        except OSError:
            pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    return sorted(i for i in ips if not i.startswith(("127.", "169.254.", "0.")))


async def probe(host, port, connect_timeout=0.6):
    """Open a TCP connection, send ATI, return the reply text (or None)."""
    try:
        r, w = await asyncio.wait_for(asyncio.open_connection(host, port), connect_timeout)
    except Exception:
        return None
    data = b""
    try:
        w.write(b"\rATI\r")
        await w.drain()
        loop = asyncio.get_running_loop()
        end = loop.time() + 2.0
        while b">" not in data or b"ELM" not in data.upper():
            left = end - loop.time()
            if left <= 0:
                break
            try:
                chunk = await asyncio.wait_for(r.read(256), left)
            except asyncio.TimeoutError:
                break
            if not chunk:
                break
            data += chunk
    except Exception:
        pass
    finally:
        w.close()
    return data.decode("latin1", "replace")


def looks_like_elm(reply):
    return reply is not None and ("ELM" in reply.upper() or ">" in reply)


async def discover(status):
    """Return (host, port, banner) of the first ELM327 found, or None."""
    await status("Trying the usual adapter addresses…")
    results = await asyncio.gather(*(probe(h, p) for h, p in KNOWN))
    for (h, p), rep in zip(KNOWN, results):
        if looks_like_elm(rep):
            return h, p, rep
    nets = []
    for ip in local_ipv4():
        net = ipaddress.ip_network(ip + "/24", strict=False)
        if net not in nets:
            nets.append(net)
    if not nets:
        return None
    sem = asyncio.Semaphore(200)

    async def check(host, port):
        async with sem:
            try:
                _, w = await asyncio.wait_for(asyncio.open_connection(host, port), 0.5)
                w.close()
                return host, port
            except Exception:
                return None

    for net in nets:
        await status(f"Scanning {net} for an OBD adapter…")
        open_ports = [x for x in await asyncio.gather(*(check(str(h), p) for h in net.hosts() for p in SCAN_PORTS)) if x]
        for h, p in open_ports:
            rep = await probe(h, p)
            if looks_like_elm(rep):
                return h, p, rep
    return None


# ---------------------------------------------------------------- websocket helpers
async def ws_read(reader):
    """Read one WebSocket message. Returns (opcode, payload bytes)."""
    msg, opcode = b"", None
    while True:
        b1, b2 = await reader.readexactly(2)
        op = b1 & 0x0F
        n = b2 & 0x7F
        if n == 126:
            n = struct.unpack(">H", await reader.readexactly(2))[0]
        elif n == 127:
            n = struct.unpack(">Q", await reader.readexactly(8))[0]
        mask = await reader.readexactly(4) if b2 & 0x80 else b""
        data = await reader.readexactly(n)
        if mask:
            data = bytes(c ^ mask[i % 4] for i, c in enumerate(data))
        if op >= 8:                      # control frames can arrive between fragments
            return op, data
        if op:
            opcode = op
        msg += data
        if b1 & 0x80:
            return opcode, msg


def ws_frame(payload, opcode=0x1):
    n = len(payload)
    head = bytes([0x80 | opcode])
    if n < 126:
        head += bytes([n])
    elif n < 65536:
        head += bytes([126]) + struct.pack(">H", n)
    else:
        head += bytes([127]) + struct.pack(">Q", n)
    return head + payload


# ---------------------------------------------------------------- connection handler
class Bridge:
    def __init__(self, port, fixed):
        self.port, self.fixed = port, fixed
        ALLOWED_ORIGINS.update({f"http://localhost:{port}", f"http://127.0.0.1:{port}", f"http://[::1]:{port}"})
        self.busy = False

    async def handle(self, reader, writer):
        try:
            head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 10)
        except Exception:
            writer.close()
            return
        lines = head.decode("latin1").split("\r\n")
        try:
            method, target, _ = lines[0].split(" ", 2)
        except ValueError:
            writer.close()
            return
        hdr = {}
        for l in lines[1:]:
            if ":" in l:
                k, v = l.split(":", 1)
                hdr[k.strip().lower()] = v.strip()
        url = urllib.parse.urlsplit(target)
        if hdr.get("upgrade", "").lower() == "websocket":
            await self.websocket(reader, writer, hdr, urllib.parse.parse_qs(url.query))
        else:
            await self.http(writer, url.path)

    async def http(self, writer, path):
        if path in ("/", "/index.html") and os.path.exists(os.path.join(HERE, "index.html")):
            with open(os.path.join(HERE, "index.html"), "rb") as f:
                body, ctype, code = f.read(), "text/html; charset=utf-8", "200 OK"
        else:
            body, ctype, code = b"bmwdash bridge is running. Put index.html next to the bridge, or open index.html directly.", "text/plain", "200 OK"
        writer.write(f"HTTP/1.1 {code}\r\nContent-Type: {ctype}\r\nContent-Length: {len(body)}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".encode() + body)
        await writer.drain()
        writer.close()

    async def websocket(self, reader, writer, hdr, query):
        origin = hdr.get("origin", "null")
        if origin not in ALLOWED_ORIGINS:
            log(f"Refused connection from origin {origin}")
            writer.write(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            await writer.drain()
            writer.close()
            return
        key = hdr.get("sec-websocket-key", "").encode()
        accept = base64.b64encode(hashlib.sha1(key + GUID).digest()).decode()
        writer.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                      f"Sec-WebSocket-Accept: {accept}\r\n\r\n").encode())
        await writer.drain()

        async def control(**msg):
            writer.write(ws_frame(("\x01" + json.dumps(msg)).encode()))
            await writer.drain()

        async def status(text):
            log("  " + text)
            await control(event="status", msg=text)

        if self.busy:
            await control(event="error", msg="The bridge is already connected to the adapter from another tab.")
            writer.close()
            return
        self.busy = True
        tcp_w = None
        try:
            want = (query.get("target", [""])[0] or self.fixed or "auto").strip()
            log(f"Dashboard connected (adapter: {want})")
            if want.lower() == "auto":
                found = await discover(status)
                if not found:
                    ips = ", ".join(local_ipv4()) or "none"
                    await control(event="error", msg=f"No OBD adapter found on the Wi-Fi network (this device's address: {ips}). Is it connected to the adapter's Wi-Fi?")
                    return
                host, port, banner = found
            else:
                host, _, p = want.rpartition(":") if ":" in want else (want, "", "35000")
                port = int(p or 35000)
                banner = ""
            await status(f"Connecting to {host}:{port}…")
            try:
                tcp_r, tcp_w = await asyncio.wait_for(asyncio.open_connection(host, port), 5)
            except Exception as e:
                await control(event="error", msg=f"Could not connect to the adapter at {host}:{port} ({e.__class__.__name__}).")
                return
            sock = tcp_w.get_extra_info("socket")
            if sock:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            clean = " ".join(banner.replace(">", " ").split())
            log(f"Connected to adapter {host}:{port} {clean}")
            await control(event="connected", target=f"{host}:{port}", banner=clean)

            async def ws_to_tcp():
                while True:
                    op, data = await ws_read(reader)
                    if op == 8:
                        return
                    if op == 9:
                        writer.write(ws_frame(data, 0xA))
                        await writer.drain()
                        continue
                    if op in (1, 2):
                        tcp_w.write(data)
                        await tcp_w.drain()

            async def tcp_to_ws():
                while True:
                    data = await tcp_r.read(4096)
                    if not data:
                        await control(event="closed", msg="The adapter closed the connection.")
                        return
                    writer.write(ws_frame(data.decode("latin1").encode("utf-8")))
                    await writer.drain()

            tasks = [asyncio.ensure_future(ws_to_tcp()), asyncio.ensure_future(tcp_to_ws())]
            done, pending = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            for t in pending:
                t.cancel()
        except (asyncio.IncompleteReadError, ConnectionError):
            pass
        except Exception as e:
            log(f"Error: {e!r}")
            try:
                await control(event="error", msg=str(e))
            except Exception:
                pass
        finally:
            self.busy = False
            if tcp_w:
                tcp_w.close()
            try:
                writer.write(ws_frame(b"", 0x8))
                writer.close()
            except Exception:
                pass
            log("Dashboard disconnected")


async def main():
    ap = argparse.ArgumentParser(description="bmwdash Wi-Fi bridge")
    ap.add_argument("--port", type=int, default=8765, help="local port for the dashboard (default 8765)")
    ap.add_argument("--adapter", default="", help="fixed adapter address, e.g. 192.168.0.10:35000 (default: find it)")
    args = ap.parse_args()
    bridge = Bridge(args.port, args.adapter)
    servers = []
    for host in ("127.0.0.1", "::1"):
        try:
            servers.append(await asyncio.start_server(bridge.handle, host, args.port))
        except OSError as e:
            if host == "127.0.0.1":
                sys.exit(f"Can't use port {args.port}: {e}. Is the bridge already running?")
    log(f"bmwdash bridge running.\n  Dashboard: open index.html, or http://localhost:{args.port}/\n"
        f"  Adapter:   {args.adapter or 'found automatically on the Wi-Fi network'}\n"
        f"  This device's addresses: {', '.join(local_ipv4()) or 'none yet'}\n  Press Ctrl+C to stop.")
    await asyncio.gather(*(s.serve_forever() for s in servers))


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
