package com.bharatchat.app;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import com.getcapacitor.BridgeActivity;
import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONObject;

/**
 * The BharatChat app = your website inside Capacitor's WebView + this native part.
 * The website talks to the native part through the "BharatNative" object.
 */
public class MainActivity extends BridgeActivity {

    /** true while the app is on screen (the website then shows its own banners). */
    public static volatile boolean isForeground = false;

    private static String pendingIntentJson = null;
    private ActivityResultLauncher<String> notifPermLauncher;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        notifPermLauncher = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted ->
                callJs("window.bcNativePerm && window.bcNativePerm(" + (granted ? "true" : "false") + ")"));

        super.onCreate(savedInstanceState);

        NotificationHelper.createChannels(this);
        WebView wv = getBridge().getWebView();
        wv.addJavascriptInterface(new NativeBridge(), "BharatNative");
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    public void onStart() {
        super.onStart();
        isForeground = true;
        NotificationHelper.cancelCall(this);   // the website shows its own ringing screen now
    }

    @Override
    public void onStop() {
        isForeground = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(false);
            setTurnScreenOn(false);
        }
        super.onStop();
    }

    /** Called when the app is opened from a notification (answer a call / open a chat). */
    private void handleIntent(Intent i) {
        if (i == null) return;
        String action = i.getStringExtra(Config.X_ACTION);
        if (action == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("action", action);
            o.put("kind", nz(i.getStringExtra(Config.X_KIND)));
            o.put("callId", nz(i.getStringExtra(Config.X_CALL_ID)));
            o.put("senderId", nz(i.getStringExtra(Config.X_CALLER_ID)));
            o.put("calleeId", nz(i.getStringExtra(Config.X_CALLEE_ID)));
            o.put("senderName", nz(i.getStringExtra(Config.X_CALLER_NAME)));
            o.put("friendId", nz(i.getStringExtra(Config.X_FRIEND_ID)));
            o.put("ts", System.currentTimeMillis());
            pendingIntentJson = o.toString();
        } catch (Exception ignored) {}

        if ("answer".equals(action) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);   // let the call screen show over the lock screen
            setTurnScreenOn(true);
        }
        i.removeExtra(Config.X_ACTION);
        callJs("window.bcNativeIntent && window.bcNativeIntent()");
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private void callJs(final String js) {
        runOnUiThread(() -> {
            try {
                if (getBridge() != null && getBridge().getWebView() != null)
                    getBridge().getWebView().evaluateJavascript(js, null);
            } catch (Exception ignored) {}
        });
    }

    // ═════════════════════════ what the website can call ═════════════════════════
    private class NativeBridge {

        @JavascriptInterface
        public boolean isNative() { return true; }

        /** website → native: who is logged in (needed to save the token when it refreshes) */
        @JavascriptInterface
        public void setUser(String id, String name) {
            getSharedPreferences(Config.PREFS, MODE_PRIVATE).edit()
                    .putString(Config.P_USER_ID, nz(id))
                    .putString(Config.P_USER_NAME, nz(name))
                    .apply();
        }

        @JavascriptInterface
        public String getPendingIntent() {
            String s = pendingIntentJson;
            pendingIntentJson = null;
            return s == null ? "" : s;
        }

        /** asks Firebase for this phone's token; the answer comes back via window.bcNativeToken(token) */
        @JavascriptInterface
        public void requestToken() {
            try {
                FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
                    String t = (task.isSuccessful() && task.getResult() != null) ? task.getResult() : "";
                    if (!t.isEmpty()) {
                        getSharedPreferences(Config.PREFS, MODE_PRIVATE).edit().putString(Config.P_TOKEN, t).apply();
                    }
                    callJs("window.bcNativeToken && window.bcNativeToken(" + JSONObject.quote(t) + ")");
                });
            } catch (Exception e) {
                callJs("window.bcNativeToken && window.bcNativeToken('')");
            }
        }

        @JavascriptInterface
        public String getStatus() {
            try {
                JSONObject o = new JSONObject();
                o.put("notif", NotificationManagerCompat.from(MainActivity.this).areNotificationsEnabled());
                boolean fs = true;
                if (Build.VERSION.SDK_INT >= 34) {
                    NotificationManager nm = getSystemService(NotificationManager.class);
                    fs = nm != null && nm.canUseFullScreenIntent();
                }
                o.put("fullScreen", fs);
                boolean battery = true;
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) battery = pm.isIgnoringBatteryOptimizations(getPackageName());
                o.put("battery", battery);
                o.put("sdk", Build.VERSION.SDK_INT);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        /** Android 13+ shows the real "Allow notifications?" pop-up. Result → window.bcNativePerm(true/false) */
        @JavascriptInterface
        public void askNotificationPermission() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 33
                        && ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
                } else {
                    callJs("window.bcNativePerm && window.bcNativePerm(" +
                            (NotificationManagerCompat.from(MainActivity.this).areNotificationsEnabled() ? "true" : "false") + ")");
                }
            });
        }

        @JavascriptInterface
        public void openFullScreenSettings() {
            runOnUiThread(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= 34) {
                        startActivity(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                Uri.parse("package:" + getPackageName())));
                    } else {
                        openNotificationSettingsInternal();
                    }
                } catch (Exception e) { openNotificationSettingsInternal(); }
            });
        }

        @JavascriptInterface
        public void openBatterySettings() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void openNotificationSettings() {
            runOnUiThread(MainActivity.this::openNotificationSettingsInternal);
        }

        @JavascriptInterface
        public void clearCallNotification() {
            NotificationHelper.cancelCall(MainActivity.this);
        }
    }

    private void openNotificationSettingsInternal() {
        try {
            Intent in = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(in);
        } catch (Exception ignored) {}
    }
}
