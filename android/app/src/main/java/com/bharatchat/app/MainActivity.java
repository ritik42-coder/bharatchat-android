package com.bharatchat.app;

import android.Manifest;
import android.app.NotificationManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.WebView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.fragment.app.FragmentActivity;

import com.getcapacitor.BridgeActivity;
import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * BharatChat = website inside Capacitor WebView + native code.
 * - App Lock (BiometricPrompt)
 * - Incoming call full-screen
 * - Storage: save media to Download/BharatChat/
 * - Open PDF / files with system apps
 * - Share target: appear in Android share sheet
 */
public class MainActivity extends BridgeActivity {

    public static volatile boolean isForeground = false;

    private static String pendingIntentJson = null;
    private static String pendingShareJson = null;

    private NearbyBridge nearbyBridge;
    private HotspotBridge hotspotBridge;
    private MediaBridge mediaBridge;

    private ActivityResultLauncher<String> notifPermLauncher;
    private ActivityResultLauncher<String[]> storagePermLauncher;

    private BiometricPrompt biometricPrompt;
    private BiometricPrompt.PromptInfo promptInfo;
    private volatile boolean bioInProgress = false;
    /** set by the web app: is there something for the back button to go back to? */
    private volatile boolean webCanGoBack = false;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        notifPermLauncher = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted ->
                callJs("window.bcNativePerm && window.bcNativePerm(" + (granted ? "true" : "false") + ")"));

        storagePermLauncher = registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
            boolean ok = true;
            for (Boolean v : result.values()) {
                if (v == null || !v) { ok = false; break; }
            }
            callJs("window.bcNativeStoragePerm && window.bcNativeStoragePerm(" + (ok ? "true" : "false") + ")");
        });

        super.onCreate(savedInstanceState);

        NotificationHelper.createChannels(this);
        WebView wv = getBridge().getWebView();
        wv.addJavascriptInterface(new NativeBridge(), "BharatNative");
        // offline nearby chat + file sharing (Bluetooth / Wi-Fi Direct, no internet)
        nearbyBridge = new NearbyBridge(this);
        wv.addJavascriptInterface(nearbyBridge, "BharatNearby");

        // 📞 offline calling: the little Wi-Fi network the two phones share
        hotspotBridge = new HotspotBridge(this);
        wv.addJavascriptInterface(hotspotBridge, "BharatHotspot");

        // 🖼️ gallery picker grid, in-app camera output + the BharatChat folder
        mediaBridge = new MediaBridge(this);
        wv.addJavascriptInterface(mediaBridge, "BharatMedia");
        handleIntent(getIntent());
        handleShareIntent(getIntent());

        setupBiometric();
        setupBackNavigation();
    }

    /**
     * Back button behaves like a real app:
     *  - if a popup / screen is open, the web app closes it and we stay
     *  - only when there is nothing left to go back to do we leave the app
     *    (and even then we just minimise, so the app stays in Recents)
     */
    private void setupBackNavigation() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webCanGoBack) {
                    // hand it to the web app: window.BC_BACK() closes the
                    // top-most layer and returns true if it handled it
                    callJs("window.BC_BACK && window.BC_BACK()");
                } else {
                    // nothing to go back to -> go to the phone home screen,
                    // keeping the app alive in Recents (like every real app)
                    moveTaskToBack(true);
                }
            }
        });
    }

    private void setupBiometric() {
        Executor executor = ContextCompat.getMainExecutor(this);
        biometricPrompt = new BiometricPrompt((FragmentActivity) this, executor,
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        bioInProgress = false;
                        callJs("window.bcNativeBioResult && window.bcNativeBioResult(true)");
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, CharSequence errString) {
                        bioInProgress = false;
                        callJs("window.bcNativeBioResult && window.bcNativeBioResult(false)");
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        // keep waiting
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
        handleShareIntent(intent);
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

    /** Handle Android share sheet → BharatChat (text, image, video, file, PDF). */
    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        String type = intent.getType();
        if (action == null) return;

        try {
            JSONObject o = new JSONObject();
            o.put("ts", System.currentTimeMillis());

            if (Intent.ACTION_SEND.equals(action) && type != null) {
                if ("text/plain".equals(type)) {
                    String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
                    if (shared == null) shared = intent.getStringExtra(Intent.EXTRA_SUBJECT);
                    if (shared == null || shared.isEmpty()) return;
                    o.put("kind", "text");
                    o.put("text", shared);
                } else {
                    Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                    if (uri == null) return;
                    o.put("kind", "file");
                    o.put("mime", type);
                    o.put("uri", uri.toString());
                    o.put("name", queryDisplayName(uri));
                    // copy into cache so WebView can read via base64 later
                    String b64 = readUriAsBase64(uri);
                    if (b64 != null) o.put("base64", b64);
                }
                pendingShareJson = o.toString();
                callJs("window.bcNativeShare && window.bcNativeShare()");
            } else if (Intent.ACTION_SEND_MULTIPLE.equals(action) && type != null) {
                ArrayList<Uri> uris = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (uris == null || uris.isEmpty()) return;
                JSONArray arr = new JSONArray();
                for (Uri uri : uris) {
                    JSONObject f = new JSONObject();
                    f.put("uri", uri.toString());
                    f.put("name", queryDisplayName(uri));
                    f.put("mime", getContentResolver().getType(uri));
                    String b64 = readUriAsBase64(uri);
                    if (b64 != null) f.put("base64", b64);
                    arr.put(f);
                }
                o.put("kind", "files");
                o.put("files", arr);
                pendingShareJson = o.toString();
                callJs("window.bcNativeShare && window.bcNativeShare()");
            }
        } catch (Exception e) {
            // ignore
        }
    }

    private String queryDisplayName(Uri uri) {
        String name = "shared_file";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Exception ignored) {}
        if (name == null || name.isEmpty()) name = "shared_file";
        return name;
    }

    private String readUriAsBase64(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) return null;
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            // limit ~25MB to avoid OOM
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > 25L * 1024 * 1024) return null;
                out.write(buf, 0, n);
            }
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            return null;
        }
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private void callJs(final String js) {
        runOnUiThread(() -> {
            try {
                WebView wv = getBridge() != null ? getBridge().getWebView() : null;
                if (wv != null) wv.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
        });
    }

    // ── File helpers used by NativeBridge ──

    private boolean hasLegacyStoragePermission() {
        if (Build.VERSION.SDK_INT >= 29) return true; // scoped storage / MediaStore
        return ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private Uri saveBytesToDownloads(byte[] data, String fileName, String mime) {
        // Keep received files in the app's own folder tree (like WhatsApp):
        //   Android/media/<package>/BharatChat/BharatChat Images | Video | Voice Notes | Documents
        try {
            if (mediaBridge != null) {
                File f = mediaBridge.saveBytes(data, fileName, mime);
                if (f != null) return Uri.fromFile(f);
            }
        } catch (Exception ignored) {}
        if (fileName == null || fileName.isEmpty()) fileName = "file_" + System.currentTimeMillis();
        if (mime == null || mime.isEmpty()) mime = guessMime(fileName);

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                values.put(MediaStore.Downloads.MIME_TYPE, mime);
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BharatChat");
                values.put(MediaStore.Downloads.IS_PENDING, 1);
                ContentResolver cr = getContentResolver();
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return null;
                try (OutputStream os = cr.openOutputStream(uri)) {
                    if (os == null) return null;
                    os.write(data);
                }
                values.clear();
                values.put(MediaStore.Downloads.IS_PENDING, 0);
                cr.update(uri, values, null, null);
                return uri;
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "BharatChat");
                if (!dir.exists()) dir.mkdirs();
                File out = new File(dir, fileName);
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(data);
                }
                // notify media scanner
                Intent scan = new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE);
                scan.setData(Uri.fromFile(out));
                sendBroadcast(scan);
                return FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", out);
            }
        } catch (Exception e) {
            return null;
        }
    }

    private File cacheFileFromBase64(String base64, String fileName) throws Exception {
        byte[] data = Base64.decode(base64, Base64.DEFAULT);
        File dir = new File(getCacheDir(), "open");
        if (!dir.exists()) dir.mkdirs();
        // sanitize name
        String safe = fileName == null ? "file" : fileName.replaceAll("[^a-zA-Z0-9._\\-]", "_");
        if (safe.isEmpty()) safe = "file";
        File f = new File(dir, safe);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
        return f;
    }

    private static String guessMime(String name) {
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot >= 0) ext = name.substring(dot + 1).toLowerCase();
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (mime != null) return mime;
        switch (ext) {
            case "pdf": return "application/pdf";
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "mp4": return "video/mp4";
            case "webm": return "video/webm";
            case "mp3": return "audio/mpeg";
            case "wav": return "audio/wav";
            case "txt": return "text/plain";
            case "doc": return "application/msword";
            case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xls": return "application/vnd.ms-excel";
            case "xlsx": return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "zip": return "application/zip";
            default: return "application/octet-stream";
        }
    }

    public class NativeBridge {

        @JavascriptInterface
        public void getToken() {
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
                o.put("storage", hasLegacyStoragePermission());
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

        /** Request storage permission (needed on Android 9 and below for public Downloads). */
        @JavascriptInterface
        public void askStoragePermission() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 29) {
                    // MediaStore path does not need WRITE_EXTERNAL_STORAGE
                    callJs("window.bcNativeStoragePerm && window.bcNativeStoragePerm(true)");
                    return;
                }
                List<String> need = new ArrayList<>();
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
                    need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
                }
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.READ_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
                    need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
                }
                if (need.isEmpty()) {
                    callJs("window.bcNativeStoragePerm && window.bcNativeStoragePerm(true)");
                } else {
                    storagePermLauncher.launch(need.toArray(new String[0]));
                }
            });
        }

        /**
         * Save a file (base64) into phone Downloads/BharatChat/ folder.
         * Returns path or empty string on failure. Called from JS after fetching blob.
         */
        @JavascriptInterface
        public String saveToDownloads(String base64, String fileName, String mime) {
            try {
                if (base64 == null || base64.isEmpty()) return "";
                // strip data URL prefix if present
                int comma = base64.indexOf(',');
                if (base64.startsWith("data:") && comma > 0) base64 = base64.substring(comma + 1);
                byte[] data = Base64.decode(base64, Base64.DEFAULT);
                Uri uri = saveBytesToDownloads(data, fileName, mime);
                if (uri == null) return "";
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "Saved to Downloads/BharatChat/" + (fileName != null ? fileName : "file"),
                        Toast.LENGTH_SHORT).show());
                return uri.toString();
            } catch (Exception e) {
                return "";
            }
        }

        /**
         * Read a file we saved earlier (content:// URI or a plain path) and
         * hand it to JS as base64, so the app can SHOW it in its own viewer.
         * Returns "" when the file is missing or larger than maxBytes, so a
         * huge file can never flood the JS bridge.
         */
        @JavascriptInterface
        public String readFileBase64(String uriOrPath, int maxBytes) {
            try {
                if (uriOrPath == null || uriOrPath.isEmpty()) return "";
                java.io.InputStream in;
                if (uriOrPath.startsWith("content://")) {
                    in = getContentResolver().openInputStream(Uri.parse(uriOrPath));
                } else {
                    String pth = uriOrPath.startsWith("file://") ? Uri.parse(uriOrPath).getPath() : uriOrPath;
                    in = new java.io.FileInputStream(new java.io.File(pth));
                }
                if (in == null) return "";
                try {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[64 * 1024];
                    int n, total = 0;
                    int cap = maxBytes > 0 ? maxBytes : 12 * 1024 * 1024;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > cap) return "";
                        bos.write(buf, 0, n);
                    }
                    return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                } finally {
                    try { in.close(); } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                return "";
            }
        }

        /** Open a file we already saved, using the phone's own app. */
        @JavascriptInterface
        public void openSavedFile(String uriOrPath, String mime) {
            runOnUiThread(() -> {
                try {
                    if (uriOrPath == null || uriOrPath.isEmpty()) return;
                    Uri uri;
                    if (uriOrPath.startsWith("content://")) {
                        uri = Uri.parse(uriOrPath);
                    } else {
                        String pth = uriOrPath.startsWith("file://") ? Uri.parse(uriOrPath).getPath() : uriOrPath;
                        uri = FileProvider.getUriForFile(MainActivity.this,
                                getPackageName() + ".fileprovider", new File(pth));
                    }
                    String m = (mime != null && !mime.isEmpty()) ? mime : guessMime(uriOrPath);
                    Intent view = new Intent(Intent.ACTION_VIEW);
                    view.setDataAndType(uri, m);
                    view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        startActivity(Intent.createChooser(view, "Open with"));
                    } catch (Exception e) {
                        view.setDataAndType(uri, "*/*");
                        startActivity(Intent.createChooser(view, "Open with"));
                    }
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Cannot open file", Toast.LENGTH_SHORT).show();
                }
            });
        }

        /**
         * Open a file (PDF, image, video, etc.) with the best system app.
         * base64 → cache file → FileProvider → ACTION_VIEW.
         */
        @JavascriptInterface
        public void openFile(String base64, String fileName, String mime) {
            runOnUiThread(() -> {
                try {
                    if (base64 == null || base64.isEmpty()) {
                        Toast.makeText(MainActivity.this, "File not available", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    int comma = base64.indexOf(',');
                    String pure = (base64.startsWith("data:") && comma > 0) ? base64.substring(comma + 1) : base64;
                    File f = cacheFileFromBase64(pure, fileName != null ? fileName : "file");
                    String m = (mime != null && !mime.isEmpty()) ? mime : guessMime(f.getName());
                    Uri uri = FileProvider.getUriForFile(MainActivity.this,
                            getPackageName() + ".fileprovider", f);
                    Intent view = new Intent(Intent.ACTION_VIEW);
                    view.setDataAndType(uri, m);
                    view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        startActivity(Intent.createChooser(view, "Open with"));
                    } catch (Exception e) {
                        // fallback: open as generic
                        view.setDataAndType(uri, "*/*");
                        startActivity(Intent.createChooser(view, "Open with"));
                    }
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Cannot open file", Toast.LENGTH_SHORT).show();
                }
            });
        }

        /** Open a remote https URL with the system browser / viewer (fallback). */
        @JavascriptInterface
        public void openUrl(String url) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public String consumePendingIntent() {
            String j = pendingIntentJson;
            pendingIntentJson = null;
            return j == null ? "" : j;
        }

        @JavascriptInterface
        public String consumePendingShare() {
            String j = pendingShareJson;
            pendingShareJson = null;
            return j == null ? "" : j;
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


        /** Web checks this to know it is running inside the real Android app. */
        @JavascriptInterface
        public boolean isNative() { return true; }

        /** Web calls setUser(id, name) after login. */
        @JavascriptInterface
        public void setUser(String userId, String userName) {
            SharedPreferences.Editor ed = getSharedPreferences(Config.PREFS, MODE_PRIVATE).edit();
            if (userId != null) ed.putString(Config.P_USER_ID, userId);
            if (userName != null) ed.putString(Config.P_USER_NAME, userName);
            ed.apply();
            if (userId != null && !userId.isEmpty()) {
                try {
                    FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
                        if (task.isSuccessful() && task.getResult() != null) {
                            String t = task.getResult();
                            getSharedPreferences(Config.PREFS, MODE_PRIVATE).edit().putString(Config.P_TOKEN, t).apply();
                            new Thread(() -> CallActions.saveToken(userId, t)).start();
                        }
                    });
                } catch (Exception ignored) {}
            }
        }

        /** Web alias used by older code. */
        @JavascriptInterface
        public void saveUserId(String userId) {
            setUser(userId, null);
        }

        /** Web asks for FCM token; result delivered via window.bcNativeToken. */
        @JavascriptInterface
        public void requestToken() {
            getToken();
        }

        /** Web polls pending notification/call intents. */
        @JavascriptInterface
        public String getPendingIntent() {
            return consumePendingIntent();
        }

        /** Web polls shared content from Android share sheet. */
        @JavascriptInterface
        public String getPendingShare() {
            return consumePendingShare();
        }

        /** the web app tells us whether back should close something */
        @JavascriptInterface
        public void setBackAvailable(boolean available) {
            webCanGoBack = available;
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

    // ── Offline nearby chat: forward permission results + clean up ──
    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (nearbyBridge != null) nearbyBridge.onPermissionsResult(requestCode, grantResults);
    }

    @Override
    public void onDestroy() {          // must be public: BridgeActivity.onDestroy() is public
        try { if (nearbyBridge != null) nearbyBridge.stopAll(); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
