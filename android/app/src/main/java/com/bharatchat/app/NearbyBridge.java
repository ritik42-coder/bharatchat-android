package com.bharatchat.app;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * BharatChat — OFFLINE nearby chat + file sharing.
 *
 * Transport: Google Nearby Connections (Strategy.P2P_CLUSTER).
 *   • Works with NO internet, NO router, NO mobile data.
 *   • Automatically uses Bluetooth for small data and Wi-Fi (Wi-Fi Direct /
 *     hotspot) for big data, so files transfer fast.
 *   • Devices find each other directly; the QR code just makes pairing
 *     instant and private (the QR carries a random "service id").
 *
 * The web page talks to this class through window.BharatNearby.* (see the JS
 * side) and receives events through window.BCNearby._e(jsonString).
 *
 * Files: the web page feeds the file to us in base64 chunks (that hop is
 * local and fast); we assemble it into a temp file and send it to the other
 * phone as ONE Nearby file payload, which is the fast path.
 */
public class NearbyBridge {

    private static final String TAG = "BCNearby";
    private static final int REQ_CODE = 9901;

    private final MainActivity act;
    private final ConnectionsClient client;

    private volatile String myName = "BharatChat";
    private volatile String pendingAction = null;
    private volatile String pendingArg = null;

    /** endpointId -> friendly name */
    private final Map<String, String> names = new ConcurrentHashMap<>();
    /** endpoints we are actually connected to */
    private final Map<String, String> connected = new ConcurrentHashMap<>();
    /** payloadId -> JSON {to,name,tid} for files we are sending */
    private final Map<Long, JSONObject> outMeta = new ConcurrentHashMap<>();
    /** endpointId -> JSON {name,mime,size} announced just before an incoming file */
    private final Map<String, String> inFileMeta = new ConcurrentHashMap<>();
    /** payloadId -> endpointId for incoming files */
    private final Map<Long, String> inFileOwner = new ConcurrentHashMap<>();
    /** payloadId -> the temp file Nearby is writing the incoming file into */
    private final Map<Long, File> inFiles = new ConcurrentHashMap<>();

    public NearbyBridge(MainActivity activity) {
        this.act = activity;
        this.client = Nearby.getConnectionsClient(activity);
    }

    // ───────────────────────── JS-callable API ─────────────────────────

    @JavascriptInterface
    public boolean isSupported() { return true; }

    @JavascriptInterface
    public void setName(String n) {
        if (n != null && !n.trim().isEmpty()) myName = n.trim();
    }

    /** Ask for the Bluetooth / location permissions (needed before scanning). */
    @JavascriptInterface
    public void requestPermissions() { ensurePerms(null, null); }

    /** Advertise ourselves under a (usually QR-derived) service id. */
    @JavascriptInterface
    public void startAdvertising(String serviceId) { ensurePerms("adv", serviceId); }

    /** Look for devices advertising the same service id. */
    @JavascriptInterface
    public void startDiscovery(String serviceId) { ensurePerms("disc", serviceId); }

    @JavascriptInterface
    public void stopAll() {
        try { client.stopAdvertising(); } catch (Exception ignored) {}
        try { client.stopDiscovery(); } catch (Exception ignored) {}
        try { client.stopAllEndpoints(); } catch (Exception ignored) {}
        connected.clear();
        emitSimple("state", "idle");
    }

    @JavascriptInterface
    public void connect(String endpointId) {
        if (endpointId == null) return;
        try {
            client.requestConnection(myName, endpointId, lifecycle)
                    .addOnFailureListener(e -> emitError("connect: " + msg(e)));
        } catch (Exception e) { emitError("connect: " + msg(e)); }
    }

    @JavascriptInterface
    public void disconnect(String endpointId) {
        try { client.disconnectFromEndpoint(endpointId); } catch (Exception ignored) {}
        connected.remove(endpointId);
    }

    /** json = {"to":"<endpointId>","text":"hello"} */
    @JavascriptInterface
    public void sendText(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String to = o.getString("to");
            JSONObject env = new JSONObject();
            env.put("k", "msg");
            env.put("text", o.optString("text", ""));
            sendBytes(to, env.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) { emitError("sendText: " + msg(e)); }
    }

    /**
     * One chunk of an outgoing file.
     * json = {"to":..,"tid":..,"name":..,"mime":..,"seq":0,"total":5,"data":"<base64>"}
     * When the last chunk arrives we send the assembled file to the peer.
     */
    @JavascriptInterface
    public void sendFileChunk(String json) {
        try {
            JSONObject o = new JSONObject(json);
            final String to = o.getString("to");
            final String tid = o.optString("tid", String.valueOf(System.currentTimeMillis()));
            final String name = o.optString("name", "file");
            final String mime = o.optString("mime", "");
            int seq = o.optInt("seq", 0);
            int total = Math.max(1, o.optInt("total", 1));
            String b64 = o.optString("data", "");
            byte[] data = b64.isEmpty() ? new byte[0] : Base64.decode(b64, Base64.DEFAULT);

            File dir = new File(act.getCacheDir(), "bc_out");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "out_" + tid);
            FileOutputStream fos = new FileOutputStream(f, seq > 0);
            fos.write(data);
            fos.close();

            if (seq >= total - 1) {
                // announce the file (name/mime/size) then send it
                JSONObject meta = new JSONObject();
                meta.put("k", "file");
                meta.put("name", name);
                meta.put("mime", mime);
                meta.put("size", f.length());
                sendBytes(to, meta.toString().getBytes(StandardCharsets.UTF_8));

                Payload p = Payload.fromFile(f);
                JSONObject m = new JSONObject();
                m.put("to", to); m.put("name", name); m.put("tid", tid);
                outMeta.put(p.getId(), m);
                client.sendPayload(to, p)
                        .addOnFailureListener(e -> emitError("sendFile: " + msg(e)));
            }
        } catch (Exception e) { emitError("sendFileChunk: " + msg(e)); }
    }

    @JavascriptInterface
    public void cancelFile(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String tid = o.optString("tid", "");
            File dir = new File(act.getCacheDir(), "bc_out");
            File f = new File(dir, "out_" + tid);
            if (f.exists()) f.delete();
        } catch (Exception ignored) {}
    }

    // ───────────────────────── permissions ─────────────────────────

    private String[] neededPerms() {
        List<String> p = new ArrayList<>();
        // Nearby Connections needs LOCATION permission for discovery on EVERY
        // Android version. Without ACCESS_COARSE_LOCATION the SDK fails with
        // "8034: MISSING_PERMISSION_ACCESS_COARSE_LOCATION".
        // (From Android 12 you must ask for FINE and COARSE together, or the
        //  system ignores the request entirely.)
        p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        p.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {   // Android 12+
            p.add(Manifest.permission.BLUETOOTH_SCAN);
            p.add(Manifest.permission.BLUETOOTH_CONNECT);
            p.add(Manifest.permission.BLUETOOTH_ADVERTISE);
        }
        return p.toArray(new String[0]);
    }

    private boolean hasPerms() {
        for (String s : neededPerms()) {
            if (ContextCompat.checkSelfPermission(act, s) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void ensurePerms(String action, String arg) {
        if (hasPerms()) { runAction(action, arg); return; }
        pendingAction = action;
        pendingArg = arg;
        try {
            ActivityCompat.requestPermissions(act, neededPerms(), REQ_CODE);
        } catch (Exception e) { emitError("permissions: " + msg(e)); }
    }

    /** called from MainActivity.onRequestPermissionsResult */
    void onPermissionsResult(int requestCode, int[] grantResults) {
        if (requestCode != REQ_CODE) return;
        boolean ok = grantResults.length > 0;
        for (int g : grantResults) if (g != PackageManager.PERMISSION_GRANTED) ok = false;
        if (!ok) {
            pendingAction = null; pendingArg = null;
            emitError("Nearby permission denied. Allow “Nearby devices” to chat offline.");
            return;
        }
        String a = pendingAction, g = pendingArg;
        pendingAction = null; pendingArg = null;
        runAction(a, g);
    }

    private void runAction(String action, String arg) {
        if (action == null) return;
        if ("adv".equals(action)) doStartAdvertising(arg);
        else if ("disc".equals(action)) doStartDiscovery(arg);
    }

    // ───────────────────────── advertising / discovery ─────────────────────────

    private void doStartAdvertising(String serviceId) {
        try {
            client.stopAdvertising();
            AdvertisingOptions opts = new AdvertisingOptions.Builder()
                    .setStrategy(Strategy.P2P_CLUSTER).build();
            client.startAdvertising(myName, serviceId, lifecycle, opts)
                    .addOnSuccessListener(v -> emitSimple("state", "advertising"))
                    .addOnFailureListener(e -> emitError("advertise: " + msg(e)));
        } catch (Exception e) { emitError("advertise: " + msg(e)); }
    }

    private void doStartDiscovery(String serviceId) {
        try {
            client.stopDiscovery();
            DiscoveryOptions opts = new DiscoveryOptions.Builder()
                    .setStrategy(Strategy.P2P_CLUSTER).build();
            client.startDiscovery(serviceId, discovery, opts)
                    .addOnSuccessListener(v -> emitSimple("state", "discovering"))
                    .addOnFailureListener(e -> emitError("discover: " + msg(e)));
        } catch (Exception e) { emitError("discover: " + msg(e)); }
    }

    private final EndpointDiscoveryCallback discovery = new EndpointDiscoveryCallback() {
        @Override public void onEndpointFound(String endpointId, DiscoveredEndpointInfo info) {
            names.put(endpointId, info.getEndpointName());
            emitPeer(endpointId, info.getEndpointName());
        }
        @Override public void onEndpointLost(String endpointId) {
            names.remove(endpointId);
            emitSimple("peerLost", endpointId);
        }
    };

    private final ConnectionLifecycleCallback lifecycle = new ConnectionLifecycleCallback() {
        @Override public void onConnectionInitiated(String endpointId, ConnectionInfo info) {
            names.put(endpointId, info.getEndpointName());
            // The QR / tap already expressed intent, so accept straight away.
            client.acceptConnection(endpointId, payloads)
                    .addOnFailureListener(e -> emitError("accept: " + msg(e)));
            emitConn("connecting", endpointId, info.getEndpointName());
        }
        @Override public void onConnectionResult(String endpointId, ConnectionResolution res) {
            if (res.getStatus().isSuccess()) {
                String nm = names.getOrDefault(endpointId, "Device");
                connected.put(endpointId, nm);
                emitConn("connected", endpointId, nm);
            } else {
                emitConn("failed", endpointId, names.get(endpointId));
            }
        }
        @Override public void onDisconnected(String endpointId) {
            String nm = names.get(endpointId);
            connected.remove(endpointId);
            emitConn("disconnected", endpointId, nm);
        }
    };

    // ───────────────────────── payloads ─────────────────────────

    private void sendBytes(String to, byte[] bytes) {
        try {
            client.sendPayload(to, Payload.fromBytes(bytes))
                    .addOnFailureListener(e -> emitError("send: " + msg(e)));
        } catch (Exception e) { emitError("send: " + msg(e)); }
    }

    private final PayloadCallback payloads = new PayloadCallback() {
        @Override public void onPayloadReceived(String endpointId, Payload payload) {
            try {
                if (payload.getType() == Payload.Type.BYTES) {
                    String text = new String(payload.asBytes(), StandardCharsets.UTF_8);
                    JSONObject o = new JSONObject(text);
                    String k = o.optString("k", "msg");
                    if ("file".equals(k)) {
                        JSONObject meta = new JSONObject();
                        meta.put("name", o.optString("name", "file"));
                        meta.put("mime", o.optString("mime", ""));
                        meta.put("size", o.optLong("size", 0));
                        inFileMeta.put(endpointId, meta.toString());
                        emitIncomingFileStart(endpointId, meta);
                    } else {
                        emitMsg(endpointId, o.optString("text", ""));
                    }
                } else if (payload.getType() == Payload.Type.FILE) {
                    inFileOwner.put(payload.getId(), endpointId);
                    try {
                        File f = payload.asFile().asJavaFile();
                        if (f != null) inFiles.put(payload.getId(), f);
                    } catch (Exception ignored) {}
                }
            } catch (Exception e) { Log.w(TAG, "payload: " + msg(e)); }
        }

        @Override public void onPayloadTransferUpdate(String endpointId, PayloadTransferUpdate u) {
            long pid = u.getPayloadId();
            long sent = u.getBytesTransferred();
            long total = u.getTotalBytes();
            int status = u.getStatus();

            JSONObject meta = outMeta.get(pid);
            if (meta != null) {                       // ── outgoing file ──
                emitProgress(meta.optString("tid"), sent, total, true);
                if (status == PayloadTransferUpdate.Status.SUCCESS) {
                    outMeta.remove(pid);
                    emitFileDone(meta.optString("to"), meta.optString("name"), "", true, total, meta.optString("tid"));
                } else if (status == PayloadTransferUpdate.Status.FAILURE
                        || status == PayloadTransferUpdate.Status.CANCELED) {
                    outMeta.remove(pid);
                    emitError("File send failed");
                }
                return;
            }

            String owner = inFileOwner.get(pid);
            if (owner != null) {                      // ── incoming file ──
                emitProgress("in_" + owner, sent, total, false);
                if (status == PayloadTransferUpdate.Status.SUCCESS) {
                    inFileOwner.remove(pid);
                    File src = inFiles.remove(pid);
                    String metaStr = inFileMeta.remove(owner);
                    saveIncomingFile(owner, src, metaStr);
                }
            }
        }
    };

    /**
     * Nearby has already downloaded the file into our cache. Copy it into
     * Download/BharatChat so the user can find it, then tell the web page.
     */
    private void saveIncomingFile(String endpointId, File src, String metaStr) {
        String name = "file";
        String mime = "";
        try {
            if (metaStr != null) {
                JSONObject m = new JSONObject(metaStr);
                name = m.optString("name", "file");
                mime = m.optString("mime", "");
            }
        } catch (Exception ignored) {}

        String saved = "";
        try {
            if (src != null && src.exists()) saved = saveStreamToDownloads(src, name, mime);
        } catch (Exception e) { Log.w(TAG, "save: " + msg(e)); }

        emitFileDone(endpointId, name, saved, false, 0, "in_" + endpointId);

        // NOTE: the lambda below needs an effectively-final copy, otherwise javac
        // rejects the whole file ("local variables referenced from a lambda
        // expression must be final or effectively final").
        final String toastName = name;
        act.runOnUiThread(() -> {
            try {
                android.widget.Toast.makeText(act, "Saved to Downloads/BharatChat/" + toastName,
                        android.widget.Toast.LENGTH_SHORT).show();
            } catch (Exception ignored) {}
        });
    }

    /** stream a file into Downloads/BharatChat (MediaStore on 10+, direct path below). */
    private String saveStreamToDownloads(File src, String fileName, String mime) {
        try {
            if (fileName == null || fileName.trim().isEmpty()) fileName = "bc_" + System.currentTimeMillis();
            if (mime == null || mime.isEmpty()) mime = "application/octet-stream";

            if (Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues v = new android.content.ContentValues();
                v.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName);
                v.put(android.provider.MediaStore.Downloads.MIME_TYPE, mime);
                v.put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                        android.os.Environment.DIRECTORY_DOWNLOADS + "/BharatChat");
                v.put(android.provider.MediaStore.Downloads.IS_PENDING, 1);
                android.net.Uri uri = act.getContentResolver()
                        .insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) return "";
                try (InputStream in = new FileInputStream(src);
                     OutputStream out = act.getContentResolver().openOutputStream(uri)) {
                    if (out == null) return "";
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                v.clear();
                v.put(android.provider.MediaStore.Downloads.IS_PENDING, 0);
                act.getContentResolver().update(uri, v, null, null);
                return uri.toString();
            } else {
                File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS), "BharatChat");
                if (!dir.exists()) dir.mkdirs();
                File dst = new File(dir, fileName);
                try (InputStream in = new FileInputStream(src);
                     OutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                return dst.getAbsolutePath();
            }
        } catch (Exception e) { Log.w(TAG, "saveStream: " + msg(e)); return ""; }
    }

    // ───────────────────────── events → web page ─────────────────────────

    private void emit(JSONObject o) {
        try {
            final String js = "window.BCNearby&&window.BCNearby._e(" + JSONObject.quote(o.toString()) + ")";
            act.runOnUiThread(() -> {
                try {
                    WebView wv = act.getBridge() != null ? act.getBridge().getWebView() : null;
                    if (wv != null) wv.evaluateJavascript(js, null);
                } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    private void emitSimple(String type, String value) {
        try { JSONObject o = new JSONObject(); o.put("type", type); o.put("value", value); emit(o); } catch (Exception ignored) {}
    }
    private void emitError(String text) {
        Log.w(TAG, text);
        try { JSONObject o = new JSONObject(); o.put("type", "error"); o.put("text", text); emit(o); } catch (Exception ignored) {}
    }
    private void emitPeer(String id, String name) {
        try { JSONObject o = new JSONObject(); o.put("type", "peer"); o.put("id", id); o.put("name", name); emit(o); } catch (Exception ignored) {}
    }
    private void emitConn(String state, String id, String name) {
        try { JSONObject o = new JSONObject(); o.put("type", "conn"); o.put("state", state); o.put("id", id); o.put("name", name == null ? "Device" : name); emit(o); } catch (Exception ignored) {}
    }
    private void emitMsg(String id, String text) {
        try { JSONObject o = new JSONObject(); o.put("type", "msg"); o.put("id", id); o.put("text", text); emit(o); } catch (Exception ignored) {}
    }
    private void emitProgress(String tid, long sent, long total, boolean out) {
        try { JSONObject o = new JSONObject(); o.put("type", "progress"); o.put("tid", tid); o.put("sent", sent); o.put("total", total); o.put("out", out); emit(o); } catch (Exception ignored) {}
    }
    private void emitIncomingFileStart(String id, JSONObject meta) {
        try { JSONObject o = new JSONObject(meta.toString()); o.put("type", "fileStart"); o.put("id", id); emit(o); } catch (Exception ignored) {}
    }
    private void emitFileDone(String id, String name, String path, boolean out, long size, String tid) {
        try { JSONObject o = new JSONObject(); o.put("type", "fileDone"); o.put("id", id); o.put("name", name); o.put("path", path == null ? "" : path); o.put("out", out); o.put("size", size); o.put("tid", tid == null ? "" : tid); emit(o); } catch (Exception ignored) {}
    }

    private static String msg(Exception e) { return e == null ? "unknown" : (e.getMessage() == null ? e.toString() : e.getMessage()); }
}
