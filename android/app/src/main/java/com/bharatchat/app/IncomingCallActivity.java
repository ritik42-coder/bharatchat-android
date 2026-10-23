package com.bharatchat.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class IncomingCallActivity extends Activity {

    private String kind = "voice", name = "", callerId = "", calleeId = "", callId = "";
    private WebView webView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            );
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        Intent i = getIntent();
        if (i != null) {
            if (i.getStringExtra(Config.X_KIND) != null) kind = i.getStringExtra(Config.X_KIND);
            if (i.getStringExtra(Config.X_CALLER_NAME) != null) name = i.getStringExtra(Config.X_CALLER_NAME);
            if (i.getStringExtra(Config.X_CALLER_ID) != null) callerId = i.getStringExtra(Config.X_CALLER_ID);
            if (i.getStringExtra(Config.X_CALLEE_ID) != null) calleeId = i.getStringExtra(Config.X_CALLEE_ID);
            if (i.getStringExtra(Config.X_CALL_ID) != null) callId = i.getStringExtra(Config.X_CALL_ID);
        }

        webView = new WebView(this);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                String shown = (name == null || name.isEmpty()) ? "Unknown" : name;
                String safe = shown.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ");
                view.evaluateJavascript(
                        "(function(){ try {"
                                + "var h=document.querySelector('h1'); if(h) h.innerText='" + safe + "';"
                                + "} catch(e){} })();",
                        null
                );
            }
        });

        webView.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void onCallAction(String action) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if ("answer".equals(action)) {
                            doAnswer();
                        } else {
                            doDecline();
                        }
                    }
                });
            }
        }, "BharatNative");

        webView.loadUrl("file:///android_asset/incoming_call.html");

        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                if (!isFinishing()) finish();
            }
        }, 60000);
    }

    private void doAnswer() {
        try {
            Intent main = new Intent(this, MainActivity.class);
            main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            main.putExtra(Config.X_KIND, kind);
            main.putExtra(Config.X_CALLER_NAME, name);
            main.putExtra(Config.X_CALLER_ID, callerId);
            main.putExtra(Config.X_CALLEE_ID, calleeId);
            main.putExtra(Config.X_CALL_ID, callId);
            main.putExtra("bc_call_action", "answer");
            startActivity(main);
        } catch (Exception e) {
            e.printStackTrace();
        }
        finish();
    }

    private void doDecline() {
        try {
            Intent broadcast = new Intent(this, CallActionReceiver.class);
            broadcast.putExtra(Config.X_CALL_ID, callId);
            broadcast.putExtra(Config.X_CALLER_ID, callerId);
            broadcast.putExtra(Config.X_CALLEE_ID, calleeId);
            broadcast.putExtra(Config.X_KIND, kind);
            sendBroadcast(broadcast);
        } catch (Exception e) {
            e.printStackTrace();
        }
        finish();
    }

    @Override
    public void onBackPressed() {
        doDecline();
    }
}
