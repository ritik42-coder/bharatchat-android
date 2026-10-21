package com.bharatchat.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import java.util.Map;

/** Builds every notification of the app: messages, the ringing call (full screen), missed calls. */
public final class NotificationHelper {
    private NotificationHelper() {}

    private static final long[] RING_VIBRATION = {0, 900, 600, 900, 600, 900, 600};
    private static final int NOTIF_MISSED = 7002;

    // ───────────────────────── channels ─────────────────────────
    public static void createChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;

        Uri ring = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
        AudioAttributes ringAttrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();

        NotificationChannel calls = new NotificationChannel(Config.CH_CALLS, "Incoming calls", NotificationManager.IMPORTANCE_HIGH);
        calls.setDescription("Rings when someone calls you");
        calls.setSound(ring, ringAttrs);
        calls.enableVibration(true);
        calls.setVibrationPattern(RING_VIBRATION);
        calls.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(calls);

        NotificationChannel msgs = new NotificationChannel(Config.CH_MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH);
        msgs.setDescription("New chat messages");
        msgs.enableVibration(true);
        nm.createNotificationChannel(msgs);

        NotificationChannel missed = new NotificationChannel(Config.CH_MISSED, "Missed calls", NotificationManager.IMPORTANCE_DEFAULT);
        missed.setDescription("Calls you did not answer");
        nm.createNotificationChannel(missed);
    }

    private static void notifySafe(Context ctx, int id, Notification n) {
        try {
            NotificationManagerCompat.from(ctx).notify(id, n);
        } catch (SecurityException ignored) {
            // notification permission not granted yet
        }
    }

    private static String get(Map<String, String> d, String k) {
        String v = d.get(k);
        return v == null ? "" : v;
    }

    // ───────────────────────── chat message ─────────────────────────
    public static void showMessage(Context ctx, Map<String, String> d) {
        createChannels(ctx);
        String title = get(d, "title");
        String body = get(d, "body");
        String friendId = get(d, "friendId");
        String cid = get(d, "cid");
        int id = (cid.isEmpty() ? title : cid).hashCode();

        Intent open = new Intent(ctx, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(Config.X_ACTION, "open_chat")
                .putExtra(Config.X_FRIEND_ID, friendId);
        PendingIntent pi = PendingIntent.getActivity(ctx, id, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, Config.CH_MESSAGES)
                .setSmallIcon(R.drawable.ic_stat_bc)
                .setColor(0xFF5B8EFF)
                .setContentTitle(title.isEmpty() ? "BharatChat" : title)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setDefaults(NotificationCompat.DEFAULT_ALL);
        notifySafe(ctx, id, b.build());
    }

    // ───────────────────────── incoming call (full screen) ─────────────────────────
    public static void showIncomingCall(Context ctx, Map<String, String> d) {
        createChannels(ctx);
        String kind = get(d, "kind").isEmpty() ? "voice" : get(d, "kind");
        String name = get(d, "senderName");
        String callerId = get(d, "senderId");
        String calleeId = get(d, "calleeId");
        String callId = get(d, "callId");

        // 1) the full-screen call screen
        Intent full = new Intent(ctx, IncomingCallActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NO_USER_ACTION)
                .putExtra(Config.X_KIND, kind)
                .putExtra(Config.X_CALLER_NAME, name)
                .putExtra(Config.X_CALLER_ID, callerId)
                .putExtra(Config.X_CALLEE_ID, calleeId)
                .putExtra(Config.X_CALL_ID, callId);
        PendingIntent fullPI = PendingIntent.getActivity(ctx, 11, full, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        // 2) "Answer" → opens the app and accepts the call
        Intent answer = answerIntent(ctx, kind, name, callerId, calleeId, callId);
        PendingIntent answerPI = PendingIntent.getActivity(ctx, 12, answer, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        // 3) "Decline" → tells the caller, app stays closed
        Intent decline = new Intent(ctx, CallActionReceiver.class)
                .setAction(Config.ACTION_DECLINE)
                .putExtra(Config.X_KIND, kind)
                .putExtra(Config.X_CALLER_ID, callerId)
                .putExtra(Config.X_CALLEE_ID, calleeId)
                .putExtra(Config.X_CALL_ID, callId);
        PendingIntent declinePI = PendingIntent.getBroadcast(ctx, 13, decline, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String title = "video".equals(kind) ? "Incoming video call" : "Incoming voice call";
        Uri ring = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);

        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, Config.CH_CALLS)
                .setSmallIcon(R.drawable.ic_stat_bc)
                .setColor(0xFF2ECC71)
                .setContentTitle(name.isEmpty() ? title : name)
                .setContentText(title)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setTimeoutAfter(Config.CALL_TIMEOUT_MS)
                .setFullScreenIntent(fullPI, true)
                .setContentIntent(fullPI)
                .addAction(0, "Decline", declinePI)
                .addAction(0, "Answer", answerPI);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {   // older phones: sound/vibration come from the notification itself
            b.setSound(ring).setVibrate(RING_VIBRATION);
        }
        Notification n = b.build();
        n.flags |= Notification.FLAG_INSISTENT;                 // keep ringing until answered / declined / timed out
        notifySafe(ctx, Config.NOTIF_CALL, n);
    }

    public static Intent answerIntent(Context ctx, String kind, String name, String callerId, String calleeId, String callId) {
        return new Intent(ctx, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(Config.X_ACTION, "answer")
                .putExtra(Config.X_KIND, kind)
                .putExtra(Config.X_CALLER_NAME, name)
                .putExtra(Config.X_CALLER_ID, callerId)
                .putExtra(Config.X_CALLEE_ID, calleeId)
                .putExtra(Config.X_CALL_ID, callId);
    }

    /** Stops the ringing + closes the call screen. */
    public static void cancelCall(Context ctx) {
        try { NotificationManagerCompat.from(ctx).cancel(Config.NOTIF_CALL); } catch (Exception ignored) {}
        ctx.sendBroadcast(new Intent(Config.ACTION_CALL_ENDED).setPackage(ctx.getPackageName()));
    }

    // ───────────────────────── missed call ─────────────────────────
    public static void showMissed(Context ctx, Map<String, String> d) {
        createChannels(ctx);
        String title = get(d, "title").isEmpty() ? "Missed call" : get(d, "title");
        String body = get(d, "body");
        Intent open = new Intent(ctx, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(Config.X_ACTION, "open_chat")
                .putExtra(Config.X_FRIEND_ID, get(d, "friendId"));
        PendingIntent pi = PendingIntent.getActivity(ctx, NOTIF_MISSED, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, Config.CH_MISSED)
                .setSmallIcon(R.drawable.ic_stat_bc)
                .setColor(0xFFE74C3C)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setCategory("missed_call");
        notifySafe(ctx, NOTIF_MISSED, b.build());
    }
}
