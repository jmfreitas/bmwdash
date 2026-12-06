package io.github.jmfreitas.bmwdash;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * bmwdash for Android: the dashboard in a WebView plus the Wi-Fi bridge built in.
 * The page is served by the bridge at http://127.0.0.1:8765/ and its "Connect Wi-Fi" button
 * talks to the bridge exactly as it does with bmwdash_bridge.py on a computer.
 */
public class MainActivity extends Activity {
    private static final String TAG = "bmwdash";
    private static final int PORT = 8765;
    private static final String LOCAL_URL = "http://127.0.0.1:" + PORT + "/";
    /** Newer dashboard versions are fetched from here when the phone has internet. */
    private static final String PAGES_URL = "https://jmfreitas.github.io/bmwdash/index.html";

    private WebView web;
    private BridgeServer bridge;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback wifiCallback;
    private volatile Network wifi;            // the adapter's Wi-Fi network, even though it has no internet

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Keep hold of the Wi-Fi network and send adapter traffic through it, so Android doesn't
        // route it over mobile data because the adapter's Wi-Fi has no internet.
        cm = getSystemService(ConnectivityManager.class);
        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        wifiCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) { wifi = network; Log.i(TAG, "Wi-Fi available: " + network); }
            @Override public void onLost(Network network) { if (network.equals(wifi)) wifi = null; }
        };
        try { cm.requestNetwork(req, wifiCallback); } catch (RuntimeException e) { Log.w(TAG, "requestNetwork", e); }

        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) WebView.setWebContentsDebuggingEnabled(true);
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        web.setWebChromeClient(new WebChromeClient());          // shows the page's alert()/confirm() dialogs
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith(LOCAL_URL)) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { }
                return true;                                     // other links open in the normal browser
            }
        });
        web.addJavascriptInterface(new AppInterface(), "BmwdashApp");
        setContentView(web);
        showMessage("#7d8894", "Starting…");

        dropStaleDownload();
        bridge = new BridgeServer(PORT, new WifiNet(), this::readDashboard, msg -> Log.i(TAG, msg));
        new Thread(() -> {
            try {
                bridge.start();
                runOnUiThread(() -> web.loadUrl(LOCAL_URL));
            } catch (IOException e) {
                Log.e(TAG, "bridge start", e);
                runOnUiThread(() -> showMessage("#ff4d4f", "Could not start the bridge on port " + PORT + ": " + e.getMessage()));
            }
        }, "bridge-start").start();
        new Thread(this::checkForUpdate, "dashboard-update").start();
    }

    private void showMessage(String color, String text) {
        String safe = text.replace("&", "&amp;").replace("<", "&lt;");
        web.loadDataWithBaseURL(null, "<body style='background:#0b0d10;color:" + color + ";font:16px sans-serif;padding:24px'>"
                + safe + "</body>", "text/html", "utf-8", null);
    }

    @Override
    protected void onDestroy() {
        if (bridge != null) bridge.stop();
        try { cm.unregisterNetworkCallback(wifiCallback); } catch (RuntimeException ignored) { }
        if (web != null) web.destroy();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ network access for the bridge
    private final class WifiNet implements BridgeServer.Net {
        @Override public Socket newSocket() throws IOException {
            Network n = wifi;
            return n != null ? n.getSocketFactory().createSocket() : new Socket();
        }

        @Override public List<String> localIPv4() {
            List<String> r = new ArrayList<>();
            LinkProperties lp = wifiLink();
            if (lp != null) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress a = la.getAddress();
                    if (a instanceof Inet4Address) r.add(a.getHostAddress());
                }
            }
            if (r.isEmpty()) {
                try {
                    for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                        if (!ni.isUp() || ni.isLoopback()) continue;
                        for (InetAddress a : Collections.list(ni.getInetAddresses()))
                            if (a instanceof Inet4Address && !a.isLinkLocalAddress()) r.add(a.getHostAddress());
                    }
                } catch (Exception ignored) { }
            }
            return r;
        }

        @Override public List<String> gateways() {
            List<String> r = new ArrayList<>();
            LinkProperties lp = wifiLink();
            if (lp != null) {
                for (RouteInfo ri : lp.getRoutes()) {
                    InetAddress g = ri.getGateway();
                    if (g instanceof Inet4Address && !g.isAnyLocalAddress() && !r.contains(g.getHostAddress())) r.add(g.getHostAddress());
                }
            }
            return r;
        }

        private LinkProperties wifiLink() {
            Network n = wifi;
            return n == null ? null : cm.getLinkProperties(n);
        }
    }

    // ------------------------------------------------------------------ dashboard page: built in, or a newer copy from GitHub Pages
    private File downloaded() { return new File(getFilesDir(), "index.html"); }

    private byte[] readDashboard() throws IOException {
        File f = downloaded();
        if (f.isFile() && f.length() > 0) {
            try (InputStream in = new java.io.FileInputStream(f)) { return readAll(in); }
        }
        try (InputStream in = getAssets().open("index.html")) { return readAll(in); }
    }

    /** A copy downloaded before this APK was installed or updated is older than the one built in: drop it. */
    private void dropStaleDownload() {
        try {
            long installed = getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
            File f = downloaded();
            if (f.exists() && f.lastModified() < installed) f.delete();
        } catch (Exception ignored) { }
    }

    private void checkForUpdate() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(PAGES_URL).openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(10000);
            c.setUseCaches(false);
            if (c.getResponseCode() != 200) return;
            byte[] body;
            try (InputStream in = c.getInputStream()) { body = readAll(in); }
            String html = new String(body, StandardCharsets.UTF_8);
            // only accept a complete dashboard that supports the Wi-Fi bridge
            if (!html.contains("wifiTransport") || !html.contains("</html>")) return;
            if (Arrays.equals(body, readDashboard())) return;
            File tmp = new File(getFilesDir(), "index.html.tmp");
            try (OutputStream out = new FileOutputStream(tmp)) { out.write(body); }
            if (!tmp.renameTo(downloaded())) return;
            runOnUiThread(() -> Toast.makeText(this, "Dashboard updated – the new version is used next time you open the app", Toast.LENGTH_LONG).show());
        } catch (Exception e) {
            Log.i(TAG, "No dashboard update: " + e);            // normal without internet
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }

    // ------------------------------------------------------------------ called from the page (window.BmwdashApp)
    public final class AppInterface {
        @JavascriptInterface
        public boolean copyText(String text) {
            runOnUiThread(() -> {
                ClipboardManager cb = getSystemService(ClipboardManager.class);
                if (cb != null) cb.setPrimaryClip(ClipData.newPlainText("bmwdash", text));
            });
            return true;
        }

        @JavascriptInterface
        public void saveFile(String name, String content) {
            String where;
            try {
                byte[] data = content.getBytes(StandardCharsets.UTF_8);
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, "text/csv");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) throw new IOException("could not create the file");
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                        if (out == null) throw new IOException("could not open the file");
                        out.write(data);
                    }
                    where = "Downloads/" + name;
                } else {
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) throw new IOException("no storage available");
                    File f = new File(dir, name);
                    try (OutputStream out = new FileOutputStream(f)) { out.write(data); }
                    where = f.getAbsolutePath();
                }
                final String msg = "Saved to " + where;
                runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                final String msg = "Could not save: " + e.getMessage();
                runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
            }
        }
    }
}
