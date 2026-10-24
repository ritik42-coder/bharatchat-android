package com.bharatchat.app;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Size;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 🖼️ BharatChat — GALLERY, CAMERA FILE STORAGE
 *
 *  - listRecentMedia()  : the phone's latest photos + videos, with small
 *                         thumbnails, so the app can show a WhatsApp-style
 *                         picker grid instantly (the web page cannot read
 *                         the gallery by itself).
 *  - readMediaBase64()  : open a picked photo/video for real.
 *  - saveToBharatChat() : keep everything the app receives in its own
 *                         folder tree, exactly like WhatsApp does:
 *
 *      Android/media/com.bharatchat.app/BharatChat/
 *        BharatChat Images/   BharatChat Video/
 *        BharatChat Voice Notes/  BharatChat Documents/
 *        BharatChat Animated/  BharatChat Profile/
 *
 *                         (Android/media/<app> needs no storage permission.)
 *
 * Exposed to the page as `window.BharatMedia`.
 */
public class MediaBridge {

    private static final String ROOT = "BharatChat";

    private final MainActivity act;

    public MediaBridge(MainActivity activity) { this.act = activity; }

    // ───────────────────────── JS-callable API ─────────────────────────

    @JavascriptInterface
    public boolean isSupported() { return true; }

    /** The folder everything is kept in, so the app can show it to the user. */
    @JavascriptInterface
    public String folderPath() {
        try {
            File r = root();
            return r == null ? "" : r.getAbsolutePath();
        } catch (Exception e) { return ""; }
    }

    /**
     * Latest photos and videos, newest first.
     * Returns a JSON array: [{id, uri, name, mime, size, date, kind, thumb}]
     * `thumb` is a small base64 JPEG ("" when the phone cannot make one).
     */
    @JavascriptInterface
    public String listRecentMedia(int limit) {
        JSONArray out = new JSONArray();
        if (limit <= 0 || limit > 300) limit = 60;
        Cursor c = null;
        try {
            ContentResolver cr = act.getContentResolver();
            Uri coll = MediaStore.Files.getContentUri("external");
            String[] proj = {
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATE_ADDED
            };
            String sel = "(" + MediaStore.MediaColumns.MIME_TYPE + " LIKE 'image/%'"
                       + " OR " + MediaStore.MediaColumns.MIME_TYPE + " LIKE 'video/%')";
            String order = MediaStore.MediaColumns.DATE_ADDED + " DESC";

            c = cr.query(coll, proj, sel, null, order);
            if (c == null) return out.toString();

            int idI = c.getColumnIndex(MediaStore.MediaColumns._ID);
            int nmI = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
            int miI = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE);
            int szI = c.getColumnIndex(MediaStore.MediaColumns.SIZE);
            int dtI = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED);

            int n = 0;
            while (c.moveToNext() && n < limit) {
                try {
                    long id = c.getLong(idI);
                    String mime = miI >= 0 ? c.getString(miI) : "";
                    if (mime == null) mime = "";
                    String name = nmI >= 0 ? c.getString(nmI) : null;
                    if (name == null || name.isEmpty()) name = "media_" + id;

                    Uri uri = ContentUris.withAppendedId(coll, id);
                    JSONObject o = new JSONObject();
                    o.put("id", id);
                    o.put("uri", uri.toString());
                    o.put("name", name);
                    o.put("mime", mime);
                    o.put("size", szI >= 0 ? c.getLong(szI) : 0);
                    o.put("date", dtI >= 0 ? c.getLong(dtI) : 0);
                    o.put("kind", mime.startsWith("video/") ? "video" : "image");
                    o.put("thumb", thumb(cr, uri, mime));
                    out.put(o);
                    n++;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
        } finally {
            try { if (c != null) c.close(); } catch (Exception ignored) {}
        }
        return out.toString();
    }

    /** Open a gallery item for real (used when the user taps it). */
    @JavascriptInterface
    public String readMediaBase64(String uriStr, int maxBytes) {
        try {
            if (uriStr == null || uriStr.isEmpty()) return "";
            InputStream in = act.getContentResolver().openInputStream(Uri.parse(uriStr));
            if (in == null) return "";
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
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
        } catch (Exception e) { return ""; }
    }

    /**
     * Keep a file in the BharatChat folder tree (like WhatsApp).
     * folder: images | video | voice | documents | animated | profile
     * Returns the saved path, or "" on failure.
     */
    @JavascriptInterface
    public String saveToBharatChat(String base64, String name, String mime, String folder) {
        try {
            if (base64 == null || base64.isEmpty()) return "";
            int comma = base64.indexOf(',');
            String pure = (base64.startsWith("data:") && comma > 0) ? base64.substring(comma + 1) : base64;
            byte[] data = Base64.decode(pure, Base64.DEFAULT);

            File dir = new File(root(), subName(folder));
            if (!dir.exists() && !dir.mkdirs()) return "";
            if (name == null || name.trim().isEmpty()) {
                name = "BC_" + System.currentTimeMillis() + guessExt(mime);
            }
            File out = new File(dir, safeName(name));
            try (FileOutputStream fos = new FileOutputStream(out)) { fos.write(data); }

            // make it show up in the phone's gallery
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    android.media.MediaScannerConnection.scanFile(
                            act, new String[]{ out.getAbsolutePath() }, new String[]{ mime }, null);
                } else {
                    act.sendBroadcast(new android.content.Intent(
                            android.content.Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(out)));
                }
            } catch (Exception ignored) {}
            return out.getAbsolutePath();
        } catch (Exception e) { return ""; }
    }

    /** Move a gallery item into the BharatChat tree (so it is kept for good). */
    @JavascriptInterface
    public String copyIntoBharatChat(String uriStr, String name, String mime, String folder) {
        try {
            if (uriStr == null || uriStr.isEmpty()) return "";
            File dir = new File(root(), subName(folder));
            if (!dir.exists() && !dir.mkdirs()) return "";
            if (name == null || name.trim().isEmpty()) name = "BC_" + System.currentTimeMillis() + guessExt(mime);
            File out = new File(dir, safeName(name));
            InputStream in = act.getContentResolver().openInputStream(Uri.parse(uriStr));
            if (in == null) return "";
            try (OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            } finally { try { in.close(); } catch (Exception ignored) {} }
            return out.getAbsolutePath();
        } catch (Exception e) { return ""; }
    }

    /** Save raw bytes (used for files received from a friend) into the tree. */
    public File saveBytes(byte[] data, String fileName, String mime) {
        try {
            if (data == null || data.length == 0) return null;
            String folder = "documents";
            if (mime != null) {
                if (mime.startsWith("video/"))      folder = "video";
                else if (mime.startsWith("audio/")) folder = "voice";
                else if (mime.startsWith("image/")) folder = "images";
            }
            File dir = new File(root(), subName(folder));
            if (!dir.exists() && !dir.mkdirs()) return null;
            if (fileName == null || fileName.trim().isEmpty()) {
                fileName = "BC_" + System.currentTimeMillis() + guessExt(mime);
            }
            File out = new File(dir, safeName(fileName));
            try (FileOutputStream fos = new FileOutputStream(out)) { fos.write(data); }
            try {
                android.media.MediaScannerConnection.scanFile(
                        act, new String[]{ out.getAbsolutePath() }, new String[]{ mime }, null);
            } catch (Exception ignored) {}
            return out;
        } catch (Exception e) { return null; }
    }

    // ───────────────────────── helpers ─────────────────────────

    /** Android/media/<package>/BharatChat — no storage permission needed. */
    private File root() {
        try {
            File[] dirs = act.getExternalMediaDirs();
            if (dirs != null && dirs.length > 0 && dirs[0] != null) {
                File r = new File(dirs[0], ROOT);
                if (!r.exists()) r.mkdirs();
                return r;
            }
        } catch (Exception ignored) {}
        try {
            File r = new File(act.getFilesDir(), ROOT);
            if (!r.exists()) r.mkdirs();
            return r;
        } catch (Exception e) { return null; }
    }

    private static String subName(String folder) {
        String f = folder == null ? "" : folder.toLowerCase();
        if (f.startsWith("video"))    return "BharatChat Video";
        if (f.startsWith("voice"))    return "BharatChat Voice Notes";
        if (f.startsWith("doc"))      return "BharatChat Documents";
        if (f.startsWith("anim") || f.startsWith("gif")) return "BharatChat Animated";
        if (f.startsWith("prof"))     return "BharatChat Profile";
        return "BharatChat Images";
    }

    private static String safeName(String name) {
        String n = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (n.length() > 120) {
            String ext = "";
            int d = n.lastIndexOf('.');
            if (d > 0) ext = n.substring(d);
            n = n.substring(0, 100) + ext;
        }
        return n.isEmpty() ? "BC_" + System.currentTimeMillis() : n;
    }

    private static String guessExt(String mime) {
        if (mime == null) return ".bin";
        if (mime.startsWith("image/")) return mime.contains("png") ? ".png" : mime.contains("gif") ? ".gif" : ".jpg";
        if (mime.startsWith("video/")) return ".mp4";
        if (mime.startsWith("audio/")) return ".m4a";
        if (mime.contains("pdf")) return ".pdf";
        return ".bin";
    }

    /** small JPEG for the picker grid */
    private String thumb(ContentResolver cr, Uri uri, String mime) {
        try {
            if (!mime.startsWith("image/") && !mime.startsWith("video/")) return "";
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "";
            Bitmap bm = cr.loadThumbnail(uri, new Size(160, 160), null);
            if (bm == null) return "";
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.JPEG, 62, bos);
            try { bm.recycle(); } catch (Exception ignored) {}
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) { return ""; }
    }
}
