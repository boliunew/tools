package io.github.boliunew.yinshi;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 页面拍好的照片 / 视频分块交给这里，存进相册 DCIM/印时（和系统相机的照片在一起，相册里是单独的「印时」相簿）。
 * 页面端用法见 index.html 里的 nativeSave()（window.YinshiNative）。
 */
public class SaveBridge {
    private static final String FOLDER = "印时";
    private final Activity act;
    private final Map<String, Part> parts = new HashMap<>();

    private static class Part { File file; FileOutputStream out; String name; String mime; }

    SaveBridge(Activity act) { this.act = act; }

    @JavascriptInterface
    public String saveStart(String name, String mime) {
        try {
            Part p = new Part();
            p.name = cleanName(name);
            p.mime = (mime == null || mime.isEmpty()) ? guess(p.name) : mime.split(";")[0];
            File dir = new File(act.getCacheDir(), "saving");
            dir.mkdirs();
            p.file = File.createTempFile("part_", ".bin", dir);
            p.out = new FileOutputStream(p.file);
            String id = Long.toString(System.nanoTime(), 36);
            synchronized (parts) { parts.put(id, p); }
            return id;
        } catch (Exception e) {
            return "";
        }
    }

    @JavascriptInterface
    public boolean saveChunk(String id, String b64) {
        Part p;
        synchronized (parts) { p = parts.get(id); }
        if (p == null) return false;
        try {
            p.out.write(Base64.decode(b64, Base64.DEFAULT));
            return true;
        } catch (Exception e) {
            saveCancel(id);
            return false;
        }
    }

    /** 以「✅」开头表示存好了，否则是出错原因。 */
    @JavascriptInterface
    public String saveEnd(String id) {
        Part p;
        synchronized (parts) { p = parts.remove(id); }
        if (p == null) return "保存失败：数据没传完整";
        try {
            p.out.close();
            return "✅ " + store(p);
        } catch (Exception e) {
            return "保存失败：" + e.getMessage();
        } finally {
            p.file.delete();
        }
    }

    @JavascriptInterface
    public void saveCancel(String id) {
        Part p;
        synchronized (parts) { p = parts.remove(id); }
        if (p == null) return;
        try { p.out.close(); } catch (Exception ignored) { }
        p.file.delete();
    }

    private String store(Part p) throws Exception {
        boolean video = p.mime.startsWith("video/");
        if (Build.VERSION.SDK_INT >= 29) {
            Uri col = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            ContentResolver cr = act.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, p.name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, p.mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + FOLDER);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri u = cr.insert(col, v);
            if (u == null) throw new Exception("系统不让存");
            try (InputStream in = new FileInputStream(p.file); OutputStream out = cr.openOutputStream(u)) {
                copy(in, out);
            } catch (Exception e) {
                cr.delete(u, null, null);
                throw e;
            }
            v.clear();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(u, v, null, null);
            return "DCIM/" + FOLDER + "/" + p.name;
        }
        // 安卓 9 及以下
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), FOLDER);
        dir.mkdirs();
        File dst = new File(dir, p.name);
        try (InputStream in = new FileInputStream(p.file); OutputStream out = new FileOutputStream(dst)) {
            copy(in, out);
        }
        MediaScannerConnection.scanFile(act, new String[]{dst.getAbsolutePath()}, new String[]{p.mime}, null);
        return "DCIM/" + FOLDER + "/" + p.name;
    }

    private static String guess(String n) {
        String s = n.toLowerCase();
        if (s.endsWith(".mp4")) return "video/mp4";
        if (s.endsWith(".webm")) return "video/webm";
        return "image/jpeg";
    }

    private static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static String cleanName(String n) {
        String s = n == null ? "" : n.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        if (s.isEmpty() || s.startsWith(".")) s = "IMG_" + System.currentTimeMillis() + ".jpg";
        return s.length() > 120 ? s.substring(s.length() - 120) : s;
    }
}
