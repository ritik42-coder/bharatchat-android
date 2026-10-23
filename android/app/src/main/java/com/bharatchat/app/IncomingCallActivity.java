package com.bharatchat.app;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * Luxury full-screen incoming call (WebView UI)
 * Answer/Decline still use the original working logic.
 */
public class IncomingCallActivity extends Activity {

    private String kind = "voice", name = "", callerId = "", calleeId = "", callId = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BroadcastReceiver endedReceiver;
    private WebView webView;
    private boolean finished = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                String shown = (name == null || name.isEmpty()) ? "Unknown" : name;
                String safe = shown.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ");
                String initial = shown.substring(0, 1).toUpperCase().replace("'", "");
                String label = "video".equals(kind) ? "VIDEO CALL" : "VOICE CALL";
                view.evaluateJavascript(
                        "(function(){ try {"
                                + "var h=document.querySelector('h1'); if(h) h.innerText='" + safe + "';"
                                + "var av=document.querySelector('.bg-clip-text'); if(av) av.innerText='" + initial + "';"
                                + "var tag=document.querySelector('.lux-glass-card span:last-child');"
                                + "if(tag) tag.innerText='" + label + "';"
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
                        if ("answer".equals(action)) answer();
                        else decline();
                    }
                });
            }
        }, "BharatNative");

        // Load luxury UI from assets
        webView.loadUrl("file:///android_asset/incoming_call.html");

        // Close if caller hangs up
        endedReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent in) {
                if (!finished) finish();
            }
        };
        IntentFilter f = new IntentFilter(Config.ACTION_CALL_ENDED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(endedReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(endedReceiver, f);
        }

        // Auto timeout (same as original)
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (!finished) finish();
            }
        }, Config.CALL_TIMEOUT_MS);
    }

    /** SAME working logic as original app */
    private void answer() {
        if (finished) return;
        finished = true;
        try {
            Intent open = NotificationHelper.answerIntent(this, kind, name, callerId, calleeId, callId);
            startActivity(open);
            NotificationHelper.cancelCall(this);
        } catch (Exception e) {
            e.printStackTrace();
        }
        finish();
    }

    /** SAME working logic as original app */
    private void decline() {
        if (finished) return;
        finished = true;
        final String k = kind, ci = callId, cr = callerId, ce = calleeId;
