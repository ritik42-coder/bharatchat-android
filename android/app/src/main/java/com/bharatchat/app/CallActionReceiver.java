package com.bharatchat.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** "Decline" button of the ringing notification. */
public class CallActionReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent i) {
        if (i == null || !Config.ACTION_DECLINE.equals(i.getAction())) return;
        final String kind = i.getStringExtra(Config.X_KIND);
        final String callId = i.getStringExtra(Config.X_CALL_ID);
        final String callerId = i.getStringExtra(Config.X_CALLER_ID);
        final String calleeId = i.getStringExtra(Config.X_CALLEE_ID);

        NotificationHelper.cancelCall(ctx);
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                CallActions.decline(kind, callId, callerId, calleeId);
            } finally {
                pr.finish();
            }
        }).start();
    }
}
