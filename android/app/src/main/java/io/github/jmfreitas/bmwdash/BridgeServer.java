package io.github.jmfreitas.bmwdash;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * The bmwdash Wi-Fi bridge, built into the app. Same protocol as bmwdash_bridge.py:
 *
 *   dashboard (WebView)  <-- WebSocket ws://127.0.0.1:8765/?target=auto -->  this  <-- TCP -->  ELM327 adapter
 *
 * It also serves the dashboard page itself at http://127.0.0.1:8765/.
 * Plain Java with no Android classes, so it can be tested on a desktop JVM; the app supplies
 * the Wi-Fi specifics (sockets bound to the Wi-Fi network, addresses) through {@link Net}.
 */
public class BridgeServer {

    /** Network access, supplied by the app (sockets must go out over Wi-Fi, not mobile data). */
    public interface Net {
        Socket newSocket() throws IOException;   // unconnected socket on the adapter's Wi-Fi network
        List<String> localIPv4();                 // this device's IPv4 addresses on that network
        List<String> gateways();                  // gateway addresses (the adapter usually is one)
    }
    public interface Page { byte[] index() throws IOException; }
    public interface Log { void log(String msg); }

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final String[][] KNOWN = {
        {"192.168.0.10", "35000"}, {"192.168.0.10", "23"}, {"192.168.1.10", "35000"}, {"192.168.0.123", "35000"},
        {"192.168.4.1", "35000"}, {"10.0.0.10", "35000"}, {"192.168.0.74", "23"}};
    private static final int[] SCAN_PORTS = {35000, 23};

    private final int port;
    private final Net net;
    private final Page page;
    private final Log log;
    private final List<String> allowedOrigins = new ArrayList<>();
    private ServerSocket server;
    private volatile boolean running;
    private volatile boolean busy;

    public BridgeServer(int port, Net net, Page page, Log log) {
        this.port = port; this.net = net; this.page = page; this.log = log;
        allowedOrigins.add("http://127.0.0.1:" + port);
        allowedOrigins.add("http://localhost:" + port);
        allowedOrigins.add("https://jmfreitas.github.io");
        allowedOrigins.add("null");
    }

    public void start() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
        running = true;
        Thread t = new Thread(this::acceptLoop, "bridge-accept");
        t.setDaemon(true);
        t.start();
        log.log("Bridge listening on 127.0.0.1:" + port);
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = server.accept();
                Thread t = new Thread(() -> handle(s), "bridge-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) log.log("accept: " + e);
            }
        }
    }

    // ------------------------------------------------------------------ HTTP
    private void handle(Socket s) {
        try {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String head = readHead(in);
            if (head == null) { s.close(); return; }
            String[] lines = head.split("\r\n");
            String[] req = lines[0].split(" ");
            if (req.length < 2) { s.close(); return; }
            Map<String, String> hdr = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) hdr.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT), lines[i].substring(c + 1).trim());
            }
            String target = req[1], path = target, query = "";
            int q = target.indexOf('?');
            if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }
            if ("websocket".equalsIgnoreCase(hdr.getOrDefault("upgrade", ""))) {
                s.setSoTimeout(0);
                websocket(s, in, out, hdr, parseQuery(query));
            } else {
                http(out, path);
                s.close();
            }
        } catch (Exception e) {
            log.log("connection: " + e);
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c, m = 0;                       // how much of "\r\n\r\n" has been seen
        while ((c = in.read()) != -1) {
            b.write(c);
            if (b.size() > 16384) return null;
            if (c == '\r') m = (m == 2) ? 3 : 1;
            else if (c == '\n') m = (m == 1) ? 2 : (m == 3) ? 4 : 0;
            else m = 0;
            if (m == 4) return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
        }
        return null;
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<>();
        for (String part : q.split("&")) {
            int e = part.indexOf('=');
            if (e <= 0) continue;
            try { m.put(URLDecoder.decode(part.substring(0, e), "UTF-8"), URLDecoder.decode(part.substring(e + 1), "UTF-8")); }
            catch (Exception ignored) { }
        }
        return m;
    }

    private void http(OutputStream out, String path) throws IOException {
        byte[] body; String type; String status = "200 OK";
        if (path.equals("/") || path.equals("/index.html")) {
            body = page.index(); type = "text/html; charset=utf-8";
        } else {
            body = "Not found".getBytes(StandardCharsets.UTF_8); type = "text/plain"; status = "404 Not Found";
        }
        String h = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    // ------------------------------------------------------------------ WebSocket
    private static final class WsOut {
        private final OutputStream out;
        WsOut(OutputStream out) { this.out = out; }
        synchronized void frame(int opcode, byte[] payload) throws IOException {
            int n = payload.length;
            ByteArrayOutputStream b = new ByteArrayOutputStream(n + 10);
            b.write(0x80 | opcode);
            if (n < 126) b.write(n);
            else if (n < 65536) { b.write(126); b.write(n >> 8); b.write(n & 255); }
            else { b.write(127); for (int i = 7; i >= 0; i--) b.write((int) (((long) n >> (8 * i)) & 255)); }
            b.write(payload, 0, n);
            out.write(b.toByteArray());
            out.flush();
        }
        void text(String s) throws IOException { frame(0x1, s.getBytes(StandardCharsets.UTF_8)); }
    }

    /** Reads one message; returns {opcode, payload}. Control frames are returned as they come. */
    private static Object[] readMessage(DataInputStream in) throws IOException {
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        int opcode = 0;
        while (true) {
            int b1 = in.readUnsignedByte(), b2 = in.readUnsignedByte();
            int op = b1 & 0x0F;
            long n = b2 & 0x7F;
            if (n == 126) n = in.readUnsignedShort();
            else if (n == 127) n = in.readLong();
            if (n > 1 << 20) throw new IOException("frame too large");
            byte[] mask = null;
            if ((b2 & 0x80) != 0) { mask = new byte[4]; in.readFully(mask); }
            byte[] data = new byte[(int) n];
            in.readFully(data);
            if (mask != null) for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
            if (op >= 8) return new Object[]{op, data};
            if (op != 0) opcode = op;
            msg.write(data, 0, data.length);
            if ((b1 & 0x80) != 0) return new Object[]{opcode, msg.toByteArray()};
        }
    }

    private void websocket(Socket s, InputStream rawIn, OutputStream rawOut, Map<String, String> hdr, Map<String, String> query) throws Exception {
        String origin = hdr.getOrDefault("origin", "null");
        if (!allowedOrigins.contains(origin)) {
            log.log("Ignored a connection from " + origin + " (not the dashboard)");
            rawOut.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            s.close();
            return;
        }
        String key = hdr.getOrDefault("sec-websocket-key", "");
        String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + GUID).getBytes(StandardCharsets.ISO_8859_1)));
        rawOut.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        rawOut.flush();
        final WsOut ws = new WsOut(rawOut);
        final DataInputStream wsIn = new DataInputStream(rawIn);

        if (busy) {
            control(ws, "error", "msg", "The bridge is already connected to the adapter from another page.");
            s.close();
            return;
        }
        busy = true;
        Socket tcp = null;
        try {
            String want = query.getOrDefault("target", "auto").trim();
            if (want.isEmpty()) want = "auto";
            log.log("Dashboard connected (adapter: " + want + ")");
            String host; int port; String banner = "";
            if (want.equalsIgnoreCase("auto")) {
                String[] found = discover(ws);
                if (found == null) {
                    List<String> ips = net.localIPv4();
                    control(ws, "error", "msg", "No OBD adapter found on the Wi-Fi network (this phone's address: "
                            + (ips.isEmpty() ? "none" : String.join(", ", ips)) + "). Is it connected to the adapter's Wi-Fi?");
                    return;
                }
                host = found[0]; port = Integer.parseInt(found[1]); banner = found[2];
            } else {
                int c = want.lastIndexOf(':');
                host = c > 0 ? want.substring(0, c) : want;
                port = c > 0 ? Integer.parseInt(want.substring(c + 1)) : 35000;
            }
            status(ws, "Connecting to " + host + ":" + port + "…");
            try {
                tcp = net.newSocket();
                tcp.connect(new InetSocketAddress(host, port), 5000);
                tcp.setTcpNoDelay(true);
            } catch (IOException e) {
                control(ws, "error", "msg", "Could not connect to the adapter at " + host + ":" + port + " (" + e.getClass().getSimpleName() + ").");
                return;
            }
            String clean = banner.replace(">", " ").trim().replaceAll("\\s+", " ").replaceFirst("^ATI\\s*", "");
            log.log("Connected to adapter " + host + ":" + port + " " + clean);
            control(ws, "connected", "target", host + ":" + port, "banner", clean);

            final Socket adapter = tcp;
            Thread up = new Thread(() -> {            // dashboard -> adapter
                try {
                    OutputStream aOut = adapter.getOutputStream();
                    while (true) {
                        Object[] m = readMessage(wsIn);
                        int op = (Integer) m[0];
                        byte[] data = (byte[]) m[1];
                        if (op == 0x8) break;
                        if (op == 0x9) { ws.frame(0xA, data); continue; }
                        if (op == 0x1 || op == 0x2) { aOut.write(data); aOut.flush(); }
                    }
                } catch (IOException ignored) {
                } finally {
                    try { adapter.close(); } catch (IOException ignored) { }
                }
            }, "bridge-up");
            up.setDaemon(true);
            up.start();

            InputStream aIn = adapter.getInputStream();     // adapter -> dashboard
            byte[] buf = new byte[4096];
            while (true) {
                int n;
                try { n = aIn.read(buf); } catch (IOException e) { n = -1; }
                if (n < 0) {
                    if (up.isAlive()) control(ws, "closed", "msg", "The adapter closed the connection.");
                    break;
                }
                ws.text(new String(buf, 0, n, StandardCharsets.ISO_8859_1));
            }
        } catch (IOException ignored) {
        } finally {
            busy = false;
            if (tcp != null) try { tcp.close(); } catch (IOException ignored) { }
            try { ws.frame(0x8, new byte[0]); } catch (IOException ignored) { }
            try { s.close(); } catch (IOException ignored) { }
            log.log("Dashboard disconnected");
        }
    }

    private void status(WsOut ws, String text) throws IOException {
        log.log("  " + text);
        control(ws, "status", "msg", text);
    }

    private static void control(WsOut ws, String event, String... kv) throws IOException {
        StringBuilder j = new StringBuilder("\u0001{\"event\":").append(json(event));
        for (int i = 0; i + 1 < kv.length; i += 2) j.append(',').append(json(kv[i])).append(':').append(json(kv[i + 1]));
        ws.text(j.append('}').toString());
    }

    private static String json(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    // ------------------------------------------------------------------ discovery
    /** Connect, send ATI, return the reply (or null). */
    String probe(String host, int port) {
        try (Socket s = net.newSocket()) {
            s.connect(new InetSocketAddress(host, port), 700);
            s.setSoTimeout(300);
            s.getOutputStream().write("\rATI\r".getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            StringBuilder acc = new StringBuilder();
            byte[] buf = new byte[256];
            long end = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < end && !(acc.indexOf(">") >= 0 && acc.toString().toUpperCase(Locale.ROOT).contains("ELM"))) {
                try {
                    int n = s.getInputStream().read(buf);
                    if (n < 0) break;
                    acc.append(new String(buf, 0, n, StandardCharsets.ISO_8859_1));
                } catch (java.net.SocketTimeoutException ignored) { }
            }
            return acc.toString();
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean looksLikeElm(String r) {
        return r != null && (r.toUpperCase(Locale.ROOT).contains("ELM") || r.contains(">"));
    }

    /** Try many host:port pairs at once; return those that accept a connection, in the given order. */
    private List<String[]> openPorts(List<String[]> targets, int timeoutMs) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(64, Math.max(1, targets.size())));
        List<Future<Boolean>> fs = new ArrayList<>();
        for (final String[] t : targets) {
            fs.add(pool.submit(() -> {
                try (Socket s = net.newSocket()) {
                    s.connect(new InetSocketAddress(t[0], Integer.parseInt(t[1])), timeoutMs);
                    return true;
                } catch (Exception e) { return false; }
            }));
        }
        List<String[]> open = new ArrayList<>();
        for (int i = 0; i < fs.size(); i++) {
            try { if (fs.get(i).get(timeoutMs + 3000L, TimeUnit.MILLISECONDS)) open.add(targets.get(i)); }
            catch (Exception ignored) { }
        }
        pool.shutdownNow();
        return open;
    }

    /** Returns {host, port, banner} of the first ELM327 found, or null. */
    private String[] discover(WsOut ws) throws IOException {
        status(ws, "Trying the usual adapter addresses…");
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        List<String[]> first = new ArrayList<>();
        for (String g : net.gateways()) for (int p : SCAN_PORTS) if (seen.add(g + ":" + p)) first.add(new String[]{g, String.valueOf(p)});
        for (String[] k : KNOWN) if (seen.add(k[0] + ":" + k[1])) first.add(k);
        for (String[] t : openPorts(first, 700)) {
            String r = probe(t[0], Integer.parseInt(t[1]));
            if (looksLikeElm(r)) return new String[]{t[0], t[1], r};
        }
        LinkedHashSet<String> nets = new LinkedHashSet<>();
        for (String ip : net.localIPv4()) {
            int d = ip.lastIndexOf('.');
            if (d > 0) nets.add(ip.substring(0, d));
        }
        for (String pre : nets) {
            status(ws, "Scanning " + pre + ".0/24 for an OBD adapter…");
            List<String[]> targets = new ArrayList<>();
            for (int i = 1; i <= 254; i++) for (int p : SCAN_PORTS) targets.add(new String[]{pre + "." + i, String.valueOf(p)});
            for (String[] t : openPorts(targets, 600)) {
                if (seen.contains(t[0] + ":" + t[1])) continue;
                String r = probe(t[0], Integer.parseInt(t[1]));
                if (looksLikeElm(r)) return new String[]{t[0], t[1], r};
            }
        }
        return null;
    }
}
