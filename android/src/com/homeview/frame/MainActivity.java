package com.homeview.frame;

/* HomeView frame app: full program, no computer needed.
 * Starts the built-in LocalServer (frame pages from APK assets + /api/*) and opens it
 * in the WebView, so first launch needs no address. Long-press the screen to switch to
 * an external server.py instead (optional, remembered), or back to the built-in one. */

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;

public class MainActivity extends Activity {
    private WebView webView;
    private SharedPreferences prefs;
    private LocalServer server;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("homeview", MODE_PRIVATE);

        server = new LocalServer(this);
        String localUrl = null;
        try {
            server.start();
            localUrl = server.homeUrl();
        } catch (Exception e) {
            localUrl = null; // fall through to the address dialog / error page below
        }
        final String builtIn = localUrl;

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        webView.setWebViewClient(new WebViewClient());
        webView.setOnLongClickListener(v -> { askUrl(builtIn); return true; });
        setContentView(webView);
        hide();

        String external = prefs.getString("url", "");
        if (external != null && !external.isEmpty()) {
            webView.loadUrl(external);
        } else if (builtIn != null) {
            webView.loadUrl(builtIn);
        } else {
            webView.loadDataWithBaseURL(null,
                    "<body style='background:#000;color:#fff;font-family:sans-serif;padding:40px'>"
                            + "<h2>HomeView 内置服务启动失败</h2><p>长按屏幕，填外部服务器地址。</p></body>",
                    "text/html", "utf-8", null);
        }
    }

    private void askUrl(final String builtIn) {
        final EditText e = new EditText(this);
        String saved = prefs.getString("url", "");
        e.setText(saved != null && !saved.isEmpty() ? saved : "http://192.168.1.100:8806/frame/hv/");
        e.setSelection(e.getText().length());
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("HomeView 服务器")
                .setMessage("默认用内置服务，不用填地址。也可以改用电脑上运行的 server.py（长按屏幕可再改）。")
                .setView(e)
                .setPositiveButton("打开外部服务器", (d, w) -> {
                    String u = e.getText().toString().trim();
                    if (!u.isEmpty()) {
                        prefs.edit().putString("url", u).apply();
                        webView.loadUrl(u);
                    }
                })
                .setNeutralButton("取消", null);
        if (builtIn != null) {
            b.setNegativeButton("使用内置服务", (d, w) -> {
                prefs.edit().remove("url").apply();
                webView.loadUrl(builtIn);
            });
        }
        b.show();
    }

    @Override
    public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) hide();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.stop();
        if (webView != null) webView.destroy();
        super.onDestroy();
    }

    private void hide() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN);
    }
}
