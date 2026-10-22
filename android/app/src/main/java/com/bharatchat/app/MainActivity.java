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

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;

import com.getcapacitor.BridgeActivity;
import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONObject;

import java.util.concurrent.Executor;

/**
 * BharatChat = website inside Capacitor WebView + native code.
 * - App Lock with real fingerprint (BiometricPrompt)
 * - Incoming call full-screen bypasses lock
 * - Hardware BACK button closes the whole application
 */
public class MainActivity extends BridgeActivity {

    public static volatile boolean isForeground = false;

    private static String pendingIntentJson = null;
    private ActivityResultLauncher<String> notifPermLauncher;

    private BiometricPrompt biometricPrompt;
    private BiometricPrompt.PromptInfo promptInfo;
    private volatile boolean bioInProgress = false;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        notifPermLauncher = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted ->
                callJs("window.bcNativePerm && window.bcNativePerm(" + (granted ? "true" : "false") + ")"));

        super.onCreate(savedInstanceState);

        NotificationHelper.createChannels(this);
        WebView wv = getBridge().getWebView();
        wv.addJavascriptInterface(new NativeBridge(), "BharatNative");
        handleIntent(getIntent());

        setupBiometric();
        setupBackClosesApp();
    }

    /** Hardware / gesture BACK always exits the whole app. */
    private void setupBackClosesApp() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                callJs("window.bcNativeBack && window.bcNativeBack()");
                finishAndRemoveTask();
            }
        });
    }

    private void setupBiometric() {
        Executor executor = ContextCompat.getMainExecutor(this);
        biometricPrompt = new BiometricPrompt((FragmentActivity) this, executor,
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                        bioInProgress = false;
                        callJs("window.bcNativeBioResult && window.bcNativeBioResult(true)");
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                        bioInProgress = false;
                        callJs("window.bcNativeBioResult && window.bcNativeBioResult(false)");
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        // keep prompt open
                    }
                });

        promptInfo = new BiometricPrompt.PromptInfo.Builder()
                .setTitle("BharatChat")
                .setSubtitle("Unlock with fingerprint")
                .setDescription("Confirm your identity to open the app")
                .setNegativeButtonText("Use password")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                .build();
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
        NotificationHelper.cancelCall(this);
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
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        i.removeExtra(Config.X_ACTION);
        callJs("window.bcNativeIntent && window.bcNativeIntent()");
        if ("answer".equals(action)) {
            callJs("window.BC_APP_LOCK && window.BC_APP_LOCK.setCallBypass(true)");
        }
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

    private class NativeBridge {

        @JavascriptInterface
        public boolean isNative() { return true; }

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
                o.put("biometric", isBiometricAvailable());
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public boolean isBiometricAvailable() {
            try {
                BiometricManager bm = BiometricManager.from(MainActivity.this);
                int can = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK);
                return can == BiometricManager.BIOMETRIC_SUCCESS;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void verifyBiometric() {
            runOnUiThread(() -> {
                if (bioInProgress) return;
                if (!isBiometricAvailable()) {
                    callJs("window.bcNativeBioResult && window.bcNativeBioResult(false)");
                    return;
                }
                bioInProgress = true;
                try {
                    biometricPrompt.authenticate(promptInfo);
                } catch (Exception e) {
                    bioInProgress = false;
                    callJs("window.bcNativeBioResult && window.bcNativeBioResult(false)");
                }
            });
        }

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

        @JavascriptInterface
        public void exitApp() {
            runOnUiThread(() -> finishAndRemoveTask());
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
