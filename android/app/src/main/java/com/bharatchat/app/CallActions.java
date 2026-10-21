package com.bharatchat.app;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Tells the caller "declined" by writing to the Realtime Database over plain HTTPS,
 * exactly like the website does. Works even when the app is closed.
 */
public final class CallActions {
    private CallActions() {}

    /** Must be called from a background thread. */
    public static void decline(String kind, String callId, String callerId, String calleeId) {
        try {
            if ("video".equals(kind)) {
                if (callId != null && !callId.isEmpty())
                    request("PUT", "videoCalls/" + callId + "/status", "\"rejected\"");
                if (calleeId != null && !calleeId.isEmpty())
                    request("DELETE", "incomingVideoCall/" + calleeId, null);
            } else {
                if (callerId != null && !callerId.isEmpty() && calleeId != null && !calleeId.isEmpty())
                    request("PUT", "calls/" + callerId, "{\"type\":\"rejected\",\"from\":\"" + esc(calleeId) + "\"}");
                if (calleeId != null && !calleeId.isEmpty())
                    request("DELETE", "calls/" + calleeId, null);
            }
        } catch (Exception ignored) {}
    }

    /** Saves this phone's push token on the user's profile. Background thread only. */
    public static void saveToken(String userId, String token) {
        try {
            if (userId == null || userId.isEmpty() || token == null || token.isEmpty()) return;
            request("PATCH", "users/" + userId,
                    "{\"fcmToken\":\"" + esc(token) + "\",\"fcmPlatform\":\"android\"}");
        } catch (Exception ignored) {}
    }

    private static String esc(String s) { return s.replace("\\", "\\\\").replace("\"", "\\\""); }

    private static void request(String method, String path, String body) throws Exception {
        URL url = new URL(Config.DB_URL + "/" + path + ".json");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        // PATCH is not supported by HttpURLConnection directly → use the override header
        if ("PATCH".equals(method)) {
            c.setRequestMethod("POST");
            c.setRequestProperty("X-HTTP-Method-Override", "PATCH");
        } else {
            c.setRequestMethod(method);
        }
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = c.getOutputStream()) { os.write(body.getBytes("UTF-8")); }
        }
        c.getResponseCode();
        c.disconnect();
    }
}
