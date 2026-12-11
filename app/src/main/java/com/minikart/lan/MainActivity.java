package com.minikart.lan;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

public class MainActivity extends Activity {
    private static final int PORT = 8080;
    private static final String ASSET_URL = "file:///android_asset/index.html";

    private WebView wv;
    private GameServer server;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28)
            getWindow().getAttributes().layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        wv = new WebView(this);
        setContentView(wv);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        wv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        wv.setWebViewClient(new WebViewClient());
        wv.setWebChromeClient(new WebChromeClient());   // abilita alert() e confirm()
        wv.addJavascriptInterface(new Bridge(), "Android");
        wv.loadUrl(ASSET_URL);
    }

    @Override
    public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onBackPressed() {
        String u = wv.getUrl();
        if (u != null && u.startsWith("http")) goHome(); else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        stopServer();
        super.onDestroy();
    }

    private void stopServer() {
        if (server != null) { server.stop(); server = null; }
    }

    private void goHome() {
        stopServer();
        runOnUiThread(() -> wv.loadUrl(ASSET_URL));
    }

    private byte[] readAsset() throws java.io.IOException {
        try (InputStream in = getAssets().open("index.html")) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            return o.toByteArray();
        }
    }

    private static String localIp() {
        try {
            String fallback = null;
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        if (a.isSiteLocalAddress()) return a.getHostAddress();
                        fallback = a.getHostAddress();
                    }
                }
            }
            return fallback == null ? "?" : fallback;
        } catch (Exception e) { return "?"; }
    }

    /** Ponte JavaScript <-> Android (esposto come window.Android). */
    private class Bridge {
        @JavascriptInterface
        public boolean host(String encName) {
            try {
                stopServer();
                server = new GameServer(PORT, MainActivity.this::readAsset);
                server.start();
            } catch (Exception e) { server = null; return false; }
            runOnUiThread(() -> wv.loadUrl("http://127.0.0.1:" + PORT + "/?auto=1&name=" + encName));
            return true;
        }

        @JavascriptInterface
        public void join(String ip, String encName) {
            String host = ip.trim();
            if (!host.contains(":")) host += ":" + PORT;
            final String url = "http://" + host + "/?auto=1&name=" + encName;
            runOnUiThread(() -> wv.loadUrl(url));
        }

        @JavascriptInterface public void home() { goHome(); }
        @JavascriptInterface public String ip() { return localIp() + ":" + PORT; }
    }
}
