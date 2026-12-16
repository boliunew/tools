package io.github.boliunew.yinshi;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.VideoEncoderSettings;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.Transformer;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 页面拍好的照片 / 视频分块交给这里，存进相册 DCIM/印时。
 * 视频：网页录的是 WebM（安卓网页的 MP4 编码会卡帧），这里用 Media3 Transformer 转成 H.264 + AAC 的 MP4，
 * 微信等 App 都能直接发。转完通过 window.yinshiDone(id, ok, msg, uri, name) 告诉页面。
 * 分享：share(uri, mime) 打开系统分享（微信、Telegram…）。
 */
public class SaveBridge {
    private static final String FOLDER = "印时";
    private final Activity act;
    private final WebView web;
    private final Map<String, Part> parts = new HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    /** 转 MP4 用的视频码率（页面按清晰度设置：1080p 12 Mbps，720p 8 Mbps） */
    private volatile int bitrate = 12_000_000;

    /** 换皮肤时状态栏、导航栏跟着变色（darkIcons：浅色背景用深色图标） */
    @JavascriptInterface
    public void setBars(String color, boolean darkIcons) {
        act.runOnUiThread(() -> {
            try {
                int c = android.graphics.Color.parseColor(color);
                android.view.Window w = act.getWindow();
                w.setStatusBarColor(c);
                w.setNavigationBarColor(c);
                android.view.View d = w.getDecorView();
                int f = d.getSystemUiVisibility();
                f = darkIcons ? (f | android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) : (f & ~android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
                if (android.os.Build.VERSION.SDK_INT >= 26)
                    f = darkIcons ? (f | android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR) : (f & ~android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
                d.setSystemUiVisibility(f);
            } catch (Exception ignored) { }
        });
    }

    @JavascriptInterface
    public void setBitrate(int bps) {
        if (bps >= 1_000_000 && bps <= 40_000_000) bitrate = bps;
    }

    private static class Part { File file; FileOutputStream out; String name; String mime; }

    SaveBridge(Activity act, WebView web) { this.act = act; this.web = web; }

    @JavascriptInterface
    public String saveStart(String name, String mime) {
        try {
            Part p = new Part();
            p.name = cleanName(name);
            p.mime = (mime == null || mime.isEmpty()) ? guess(p.name) : mime.split(";")[0].trim();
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

    /**
     * 照片：立刻存好，返回「✅ 位置\nuri\n文件名」。
     * WebM 视频：返回「⏳」，后台转成 MP4，完成后调用页面的 window.yinshiDone。
     */
    @JavascriptInterface
    public String saveEnd(String id) {
        Part p;
        synchronized (parts) { p = parts.remove(id); }
        if (p == null) return "保存失败：数据没传完整";
        try {
            p.out.close();
        } catch (Exception e) {
            p.file.delete();
            return "保存失败：" + e.getMessage();
        }
        if (p.mime.equals("video/webm")) {
            toMp4(id, p);
            return "⏳";
        }
        try {
            String[] r = store(p.file, p.name, p.mime);
            return "✅ " + r[0] + "\n" + r[1] + "\n" + p.name;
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

    /** 原生录像（CameraX，防抖、直接存 MP4）。cfg：水印内容 JSON；res：2160 / 1080 / 720 */
    @JavascriptInterface
    public boolean recNative(String cfg, String res) {
        if (!(act instanceof MainActivity)) return false;
        act.runOnUiThread(() -> ((MainActivity) act).startRec(cfg, res));
        return true;
    }

    /** 用系统播放器 / 相册打开（原生录的视频在页面里没有数据，直接交给系统） */
    @JavascriptInterface
    public boolean openUri(String uri, String mime) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse(uri), mime == null || mime.isEmpty() ? "video/mp4" : mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            act.runOnUiThread(() -> act.startActivity(i));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 打开系统分享面板（微信、Telegram、短信…） */
    @JavascriptInterface
    public boolean share(String uri, String mime) {
        if (uri == null || uri.isEmpty()) return false;
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType(mime == null || mime.isEmpty() ? "*/*" : mime);
        i.putExtra(Intent.EXTRA_STREAM, Uri.parse(uri));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            act.runOnUiThread(() -> act.startActivity(Intent.createChooser(i, "分享到")));
            return true;
        } catch (ActivityNotFoundException e) {
            return false;
        }
    }

    // ---------- WebM → MP4 ----------
    private void toMp4(String id, Part p) {
        File mp4 = new File(p.file.getParentFile(), "out_" + id + ".mp4");
        String name = p.name.replaceAll("(?i)\\.webm$", "") + ".mp4";
        main.post(() -> {
            try {
                Transformer t = new Transformer.Builder(act)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        // 指定高码率（默认只有约 3 Mbps，转完会糊）；手机编码器不支持时自动退回能用的设置
                        .setEncoderFactory(new DefaultEncoderFactory.Builder(act)
                                .setRequestedVideoEncoderSettings(new VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                                .setEnableFallback(true)
                                .build())
                        .addListener(new Transformer.Listener() {
                            @Override
                            public void onCompleted(Composition c, ExportResult r) {
                                io.execute(() -> finish(id, mp4, name, "video/mp4", p.file, null));
                            }

                            @Override
                            public void onError(Composition c, ExportResult r, ExportException e) {
                                io.execute(() -> finish(id, p.file, p.name, "video/webm", mp4, "转 MP4 失败，已存为 WebM"));
                            }
                        })
                        .build();
                t.start(MediaItem.fromUri(Uri.fromFile(p.file)), mp4.getAbsolutePath());
            } catch (Exception e) {
                io.execute(() -> finish(id, p.file, p.name, "video/webm", mp4, "转 MP4 失败，已存为 WebM"));
            }
        });
    }

    private void finish(String id, File f, String name, String mime, File cleanup, String warn) {
        String js;
        try {
            String[] r = store(f, name, mime);
            js = call(id, true, (warn == null ? "" : "⚠️ " + warn + " · ") + r[0], r[1], name);
        } catch (Exception e) {
            js = call(id, false, "保存失败：" + e.getMessage(), "", "");
        } finally {
            f.delete();
            if (cleanup != null) cleanup.delete();
        }
        final String code = js;
        act.runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    private static String call(String id, boolean ok, String msg, String uri, String name) {
        return "window.yinshiDone&&window.yinshiDone(" + JSONObject.quote(id) + "," + ok + ","
                + JSONObject.quote(msg) + "," + JSONObject.quote(uri) + "," + JSONObject.quote(name) + ")";
    }

    /** 存进相册 DCIM/印时，返回 {显示位置, content:// 地址} */
    private String[] store(File src, String name, String mime) throws Exception {
        boolean video = mime.startsWith("video/");
        if (Build.VERSION.SDK_INT >= 29) {
            Uri col = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            ContentResolver cr = act.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + FOLDER);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri u = cr.insert(col, v);
            if (u == null) throw new Exception("系统不让存");
            try (InputStream in = new FileInputStream(src); OutputStream out = cr.openOutputStream(u)) {
                copy(in, out);
            } catch (Exception e) {
                cr.delete(u, null, null);
                throw e;
            }
            v.clear();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(u, v, null, null);
            return new String[]{"DCIM/" + FOLDER + "/" + name, u.toString()};
        }
        // 安卓 9 及以下
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), FOLDER);
        dir.mkdirs();
        File dst = new File(dir, name);
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            copy(in, out);
        }
        MediaScannerConnection.scanFile(act, new String[]{dst.getAbsolutePath()}, new String[]{mime}, null);
        return new String[]{"DCIM/" + FOLDER + "/" + name, ""};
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
