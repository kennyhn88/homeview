package com.homeview.frame;
import android.app.Activity; import android.app.AlertDialog; import android.content.SharedPreferences;
import android.graphics.Color; import android.os.Bundle; import android.view.View; import android.view.WindowManager;
import android.webkit.WebSettings; import android.webkit.WebView; import android.webkit.WebViewClient; import android.widget.EditText;
public class MainActivity extends Activity {
    private WebView webView; private SharedPreferences prefs;
    protected void onCreate(Bundle b){ super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs=getSharedPreferences("homeview",MODE_PRIVATE);
        webView=new WebView(this); webView.setBackgroundColor(Color.BLACK);
        WebSettings s=webView.getSettings(); s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true);
        s.setUseWideViewPort(true); s.setLoadWithOverviewMode(true); s.setSupportZoom(false);
        webView.setWebViewClient(new WebViewClient());
        webView.setOnLongClickListener(v->{ askUrl(); return true; });
        setContentView(webView); hide();
        String url=prefs.getString("url",""); if(url.isEmpty()) askUrl(); else webView.loadUrl(url);
    }
    private void askUrl(){ final EditText e=new EditText(this);
        e.setText(prefs.getString("url","http://192.168.1.100:8806/frame/hv/")); e.setSelection(e.getText().length());
        new AlertDialog.Builder(this).setTitle("HomeView 服务器地址").setMessage("填运行 server.py 的电脑地址，长按屏幕可改").setView(e)
        .setPositiveButton("打开",(d,w)->{String u=e.getText().toString().trim(); prefs.edit().putString("url",u).apply(); webView.loadUrl(u);})
        .setCancelable(false).show(); }
    public void onWindowFocusChanged(boolean f){ super.onWindowFocusChanged(f); if(f) hide(); }
    public void onBackPressed(){ if(webView.canGoBack()) webView.goBack(); }
    private void hide(){ getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY|View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_FULLSCREEN); }
}
