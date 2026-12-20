package com.roohu.clouddrive;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class TeraLoginActivity extends Activity {
    static final String UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private boolean done = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        WebView w = new WebView(this);
        setContentView(w);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUserAgentString(UA);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true);
        w.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                String u = r.getUrl().toString();
                if (!done && u.contains("/api/") && u.contains("jsToken=") && u.contains("app_id=")) {
                    String c = CookieManager.getInstance().getCookie(u);
                    if (c != null && c.contains("ndus=")) {
                        done = true;
                        SharedPreferences.Editor e = getSharedPreferences("tera", Context.MODE_PRIVATE).edit();
                        e.putString("url", u).putString("cookie", c).putString("ua", UA).apply();
                        runOnUiThread(new Runnable() {
                            public void run() {
                                setResult(Activity.RESULT_OK);
                                finish();
                            }
                        });
                    }
                }
                return null;
            }
        });
        w.loadUrl("https://www.terabox.com/main");
    }
}
