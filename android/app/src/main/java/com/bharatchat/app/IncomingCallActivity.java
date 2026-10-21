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
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

/** Full-screen "incoming call" screen. Shows over the lock screen and wakes the phone. */
public class IncomingCallActivity extends Activity {

    private String kind = "voice", name = "", callerId = "", calleeId = "", callId = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BroadcastReceiver endedReceiver;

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

        setContentView(R.layout.activity_incoming_call);

        Intent i = getIntent();
        if (i != null) {
            if (i.getStringExtra(Config.X_KIND) != null) kind = i.getStringExtra(Config.X_KIND);
            if (i.getStringExtra(Config.X_CALLER_NAME) != null) name = i.getStringExtra(Config.X_CALLER_NAME);
            if (i.getStringExtra(Config.X_CALLER_ID) != null) callerId = i.getStringExtra(Config.X_CALLER_ID);
            if (i.getStringExtra(Config.X_CALLEE_ID) != null) calleeId = i.getStringExtra(Config.X_CALLEE_ID);
            if (i.getStringExtra(Config.X_CALL_ID) != null) callId = i.getStringExtra(Config.X_CALL_ID);
        }

        String shownName = name.isEmpty() ? "Unknown" : name;
        ((TextView) findViewById(R.id.callAvatar)).setText(shownName.substring(0, 1).toUpperCase());
        ((TextView) findViewById(R.id.callName)).setText(shownName);
        ((TextView) findViewById(R.id.callLabel)).setText("video".equals(kind) ? "BharatChat video call" : "BharatChat voice call");

        findViewById(R.id.btnAnswer).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { answer(); }
        });
        findViewById(R.id.btnDecline).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { decline(); }
        });

        // close this screen when the caller hangs up / the call is answered elsewhere
        endedReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent in) { finish(); }
        };
        IntentFilter f = new IntentFilter(Config.ACTION_CALL_ENDED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(endedReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(endedReceiver, f);

        handler.postDelayed(new Runnable() {
            @Override public void run() { finish(); }
        }, Config.CALL_TIMEOUT_MS);
    }

    private void answer() {
        // opens the app and accepts the call
        Intent open = NotificationHelper.answerIntent(this, kind, name, callerId, calleeId, callId);
        startActivity(open);
        NotificationHelper.cancelCall(this);
        finish();
    }

    private void decline() {
        final String k = kind, ci = callId, cr = callerId, ce = calleeId;
        new Thread(new Runnable() {
            @Override public void run() { CallActions.decline(k, ci, cr, ce); }
        }).start();
        NotificationHelper.cancelCall(this);
        finish();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (endedReceiver != null) {
            try { unregisterReceiver(endedReceiver); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() { /* ignore: answer or decline */ }
}
