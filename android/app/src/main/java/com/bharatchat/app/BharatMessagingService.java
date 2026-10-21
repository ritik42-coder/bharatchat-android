package com.bharatchat.app;

import android.content.SharedPreferences;

import androidx.annotation.NonNull;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.util.Map;

/**
 * Receives every push from the BharatChat server – even when the app is closed –
 * and turns it into a notification, or into the full-screen call screen.
 * The server sends "data" messages for the Android app, so this code always runs.
 */
public class BharatMessagingService extends FirebaseMessagingService {

    @Override
    public void onNewToken(@NonNull String token) {
        SharedPreferences sp = getSharedPreferences(Config.PREFS, MODE_PRIVATE);
        sp.edit().putString(Config.P_TOKEN, token).apply();
        final String uid = sp.getString(Config.P_USER_ID, "");
        if (!uid.isEmpty()) {
            new Thread(() -> CallActions.saveToken(uid, token)).start();
        }
    }

    @Override
    public void onMessageReceived(@NonNull RemoteMessage message) {
        Map<String, String> d = message.getData();
        if (d == null || d.isEmpty()) return;

        String type = d.get("type");
        if (type == null) type = "chat";
        boolean appOnScreen = MainActivity.isForeground;   // the website already shows its own banners / call screen then

        switch (type) {
            case "call":
                if (!appOnScreen) NotificationHelper.showIncomingCall(this, d);
                break;
            case "call_missed":
                NotificationHelper.cancelCall(this);
                NotificationHelper.showMissed(this, d);
                break;
            default:
                // the "Notifications are ON" welcome is shown even while the app is open
                if (!appOnScreen || "welcome".equals(d.get("cid"))) NotificationHelper.showMessage(this, d);
                break;
        }
    }
}
