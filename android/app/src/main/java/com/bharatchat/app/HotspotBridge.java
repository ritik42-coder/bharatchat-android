package com.bharatchat.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;

/**
 * 📞 BharatChat — OFFLINE CALLING (the Wi-Fi part)
 *
 * Turns one phone into a little private Wi-Fi network and puts the other
 * phone on it, so the two can talk directly with no internet at all.
 *
 *   caller : startHotspot()            → {ssid, pass}
 *   callee : joinHotspot(ssid, pass)
 *
 * Once both are on the same network, WebRTC (already used by the app for
 * online calls) carries the voice and video. The connection details are
 * swapped over the existing Bluetooth (Nearby) link — just tiny text.
 *
 * Exposed to the page as `window.BharatHotspot`, events arrive on
 * `window.BCHotspot._e(json)`.
 */
public class HotspotBridge {

    private static final String TAG = "BCHotspot";

    private final MainActivity act;

    private volatile WifiManager.LocalOnlyHotspotReservation reservation;
    private volatile ConnectivityManager.NetworkCallback joinCallback;
    private volatile String myIp = "";

    public HotspotBridge(MainActivity activity) {
        this.act = activity;
    }

    // ───────────────────────── JS-callable API ─────────────────────────

    @JavascriptInterface
    public boolean isSupported() {
        try {
            WifiManager wm = wifi();
            return wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O;
        } catch (Exception e) { return false; }
    }

    @JavascriptInterface
    public boolean canAutoJoin() {
        // Android 10+ can join a network from inside the app with one tap
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
    }

    /** Become the little hotspot. Emits {type:'hs', state:'started', ssid, pass}. */
    @JavascriptInterface
    public void startHotspot() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            emitError("start", "This phone is too old to share a network");
            return;
        }
        final WifiManager wm = wifi();
        if (wm == null) { emitError("start", "Wi-Fi is not available"); return; }

        act.runOnUiThread(() -> {
            try {
                wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                    @Override
                    public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
                        reservation = r;
                        String ssid = null, pass = null;
                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                SoftApConfiguration c = r.getSoftApConfiguration();
                                if (c != null) { ssid = c.getSsid(); pass = c.getPassphrase(); }
                            } else {
                                @SuppressWarnings("deprecation")
                                WifiConfiguration c = r.getWifiConfiguration();
                                if (c != null) { ssid = c.SSID; pass = c.preSharedKey; }
                            }
                        } catch (Exception ignored) {}
                        if (ssid != null && ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length() > 1) {
                            ssid = ssid.substring(1, ssid.length() - 1);
                        }
                        if (pass == null) pass = "";
                        JSONObject o = new JSONObject();
                        try {
                            o.put("type", "hs");
                            o.put("state", "started");
                            o.put("ssid", ssid);
                            o.put("pass", pass);
                        } catch (Exception ignored) {}
                        emit(o);
                    }

                    @Override
                    public void onStopped() { emitState("stopped", null); }

                    @Override
                    public void onFailed(int reason) {
                        emitError("start", "Could not share a network (code " + reason + ")");
                    }
                }, new Handler(Looper.getMainLooper()));
            } catch (Exception e) {
                emitError("start", "Could not start: " + msg(e));
            }
        });
    }

    @JavascriptInterface
    public void stopHotspot() {
        try {
            WifiManager.LocalOnlyHotspotReservation r = reservation;
            reservation = null;
            if (r != null) r.close();
        } catch (Exception ignored) {}
    }

    /** Join the friend's little network (Android 10+ does this in-app). */
    @JavascriptInterface
    public void joinHotspot(String ssid, String pass) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            emitError("join", "MANUAL");
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) act.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) { emitError("join", "No network service"); return; }

            leaveHotspot();

            WifiNetworkSpecifier.Builder b = new WifiNetworkSpecifier.Builder().setSsid(ssid);
            if (pass != null && !pass.isEmpty()) b.setWpa2Passphrase(pass);

            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(b.build())
                    .build();

            joinCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    try {
                        LinkProperties lp = cm.getLinkProperties(network);
                        myIp = firstIPv4(lp);
                    } catch (Exception ignored) {}
                    JSONObject o = new JSONObject();
                    try { o.put("type", "hs"); o.put("state", "joined"); o.put("ip", myIp); } catch (Exception ignored) {}
                    emit(o);
                }

                @Override
                public void onUnavailable() { emitError("join", "Could not join — please try again"); }

                @Override
                public void onLost(Network network) { emitState("left", null); }
            };

            cm.requestNetwork(req, joinCallback);
        } catch (Exception e) {
            emitError("join", "Could not join: " + msg(e));
        }
    }

    @JavascriptInterface
    public void leaveHotspot() {
        try {
            ConnectivityManager cm = (ConnectivityManager) act.getSystemService(Context.CONNECTIVITY_SERVICE);
            ConnectivityManager.NetworkCallback cb = joinCallback;
            joinCallback = null;
            if (cm != null && cb != null) cm.unregisterNetworkCallback(cb);
        } catch (Exception ignored) {}
        myIp = "";
    }

    /** Our own address on the little network (handy for diagnostics). */
    @JavascriptInterface
    public String myIp() { return myIp == null ? "" : myIp; }

    // ───────────────────────── helpers ─────────────────────────

    private WifiManager wifi() {
        try {
            return (WifiManager) act.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        } catch (Exception e) { return null; }
    }

    private static String firstIPv4(LinkProperties lp) {
        try {
            if (lp == null) return "";
            for (LinkAddress la : lp.getLinkAddresses()) {
                InetAddress a = la.getAddress();
                if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
            }
        } catch (Exception ignored) {}
        return "";
    }

    // ───────────────────────── events → web page ─────────────────────────

    private void emit(JSONObject o) {
        try {
            final String js = "window.BCHotspot&&window.BCHotspot._e(" + JSONObject.quote(o.toString()) + ")";
            act.runOnUiThread(() -> {
                try {
                    WebView wv = act.getBridge() != null ? act.getBridge().getWebView() : null;
                    if (wv != null) wv.evaluateJavascript(js, null);
                } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    private void emitState(String state, String extra) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "hs");
            o.put("state", state);
            if (extra != null) o.put("msg", extra);
            emit(o);
        } catch (Exception ignored) {}
    }

    private void emitError(String where, String text) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "hs");
            o.put("state", "error");
            o.put("where", where);
            o.put("msg", text);
            emit(o);
        } catch (Exception ignored) {}
    }

    private static String msg(Exception e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m;
    }
}
