package be.wimwuyts.platenkast;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;

/** De webapp in een venster, plus een brug naar de Sonos-speakers op de wifi. */
public class MainActivity extends Activity {
    private static final String HOME = "https://wimwuyts.github.io/platenkast/";
    private static final String PRIVATE_IP =
        "(10\\.\\d{1,3}|192\\.168|172\\.(1[6-9]|2\\d|3[01]))\\.\\d{1,3}\\.\\d{1,3}";
    private WebView web;
    private volatile boolean trusted;
    private volatile boolean volumeToSonos;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "SonosNative");
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView v, String url, Bitmap icon) {
                trusted = url.startsWith(HOME);
                volumeToSonos = false;
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                String host = u.getHost() == null ? "" : u.getHost();
                boolean inside = "https".equals(u.getScheme())
                    && (u.toString().startsWith(HOME) || host.equals("spotify.com") || host.endsWith(".spotify.com"));
                // Aanmelden bij Spotify gebeurt in de gewone browser: in dit venster loopt het vast.
                if (inside && !u.toString().startsWith("https://accounts.spotify.com/authorize")) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });
        web.loadUrl(HOME);
    }

    /** De browser stuurt na het aanmelden de code terug via platenkast://callback. */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        Uri u = intent.getData();
        if (u != null && "platenkast".equals(u.getScheme()) && u.getQueryParameter("code") != null)
            web.loadUrl(HOME + "?code=" + Uri.encode(u.getQueryParameter("code")));
    }

    /** Speelt de plaat op een Sonos-kamer, dan regelen de volumeknoppen die kamer. */
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (volumeToSonos && (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (e.getAction() == KeyEvent.ACTION_DOWN)
                web.evaluateJavascript("window.hwVolume&&hwVolume(" + (k == KeyEvent.KEYCODE_VOLUME_UP ? 1 : -1) + ")", null);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    private void reply(final int id, final boolean ok, final String text) {
        runOnUiThread(() -> web.evaluateJavascript(
            "window.__sonos&&__sonos(" + id + "," + ok + "," + JSONObject.quote(text) + ")", null));
    }

    private class Bridge {
        @JavascriptInterface public void volumeKeys(boolean on) {
            if (trusted) volumeToSonos = on;
        }

        /** Zoekt een Sonos-speaker op de wifi en geeft zijn IP-adres terug. */
        @JavascriptInterface public void discover(final int id) {
            if (!trusted) return;
            new Thread(() -> {
                WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                WifiManager.MulticastLock lock = wifi.createMulticastLock("platenkast");
                lock.acquire();
                try (DatagramSocket socket = new DatagramSocket()) {
                    byte[] ask = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n"
                        + "MX: 1\r\nST: urn:schemas-upnp-org:device:ZonePlayer:1\r\n\r\n").getBytes("US-ASCII");
                    DatagramPacket packet = new DatagramPacket(ask, ask.length, InetAddress.getByName("239.255.255.250"), 1900);
                    socket.send(packet);
                    socket.send(packet);
                    socket.setSoTimeout(4000);
                    byte[] buf = new byte[2048];
                    while (true) {
                        DatagramPacket answer = new DatagramPacket(buf, buf.length);
                        socket.receive(answer);
                        if (new String(buf, 0, answer.getLength(), "US-ASCII").contains("ZonePlayer")) {
                            reply(id, true, answer.getAddress().getHostAddress());
                            return;
                        }
                    }
                } catch (Exception e) {
                    reply(id, false, "Geen Sonos gevonden. Zit je gsm op dezelfde wifi?");
                } finally {
                    lock.release();
                }
            }).start();
        }

        /** Eén opdracht aan een speaker: alleen poort 1400 op een adres in het thuisnetwerk. */
        @JavascriptInterface public void soap(final int id, final String ip, final String path,
                                              final String action, final String body) {
            if (!trusted || !ip.matches(PRIVATE_IP) || !path.startsWith("/")) return;
            new Thread(() -> {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL("http://" + ip + ":1400" + path).openConnection();
                    c.setConnectTimeout(4000);
                    c.setReadTimeout(8000);
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
                    c.setRequestProperty("SOAPACTION", "\"" + action + "\"");
                    try (OutputStream out = c.getOutputStream()) { out.write(body.getBytes("UTF-8")); }
                    boolean ok = c.getResponseCode() == 200;
                    ByteArrayOutputStream text = new ByteArrayOutputStream();
                    try (InputStream in = ok ? c.getInputStream() : c.getErrorStream()) {
                        byte[] buf = new byte[4096];
                        for (int n; in != null && (n = in.read(buf)) > 0; ) text.write(buf, 0, n);
                    }
                    reply(id, ok, text.toString("UTF-8"));
                } catch (Exception e) {
                    reply(id, false, "Sonos niet bereikbaar. Zit je gsm op dezelfde wifi?");
                }
            }).start();
        }
    }
}
