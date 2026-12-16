package io.github.boliunew.yinshi;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import java.io.File;

import java.util.ArrayList;
import java.util.List;

/**
 * 📸 印时 · 水印相机 App。
 * 页面（assets/www/index.html，打包时从网站的 cam.html 复制）在 App 里本地打开：
 * 地址是 https://appassets.androidplatform.net/…，浏览器认它是安全地址，所以不联网也能用相机、麦克风、定位。
 * 拍好的照片、视频经 SaveBridge 直接存进相册 DCIM/印时；音量键当快门；录像时屏幕常亮。
 */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String HOME = "https://" + HOST + "/assets/www/index.html";
    private static final int REQ_PERMS = 1, REQ_FILE = 2, REQ_CAM = 3, REQ_REC = 4;

    private WebView web;
    private WebViewAssetLoader loader;
    private ValueCallback<Uri[]> fileCallback;
    private boolean loaded = false;
    private Uri captureUri;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        setContentView(web);

        loader = new WebViewAssetLoader.Builder()
                .setDomain(HOST)
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);

        web.addJavascriptInterface(new SaveBridge(this, web), "YinshiNative");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (HOST.equals(u.getHost())) return false;
                // 页面以外的链接交给浏览器
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (ActivityNotFoundException ignored) { }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest req) {
                // 只给自己打包的页面；系统权限在启动时已经问过
                runOnUiThread(() -> {
                    if (!HOST.equals(req.getOrigin().getHost())) { req.deny(); return; }
                    List<String> ok = new ArrayList<>();
                    for (String r : req.getResources()) {
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r) && has(Manifest.permission.CAMERA)) ok.add(r);
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r) && has(Manifest.permission.RECORD_AUDIO)) ok.add(r);
                    }
                    if (ok.isEmpty()) req.deny(); else req.grant(ok.toArray(new String[0]));
                });
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                cb.invoke(origin, has(Manifest.permission.ACCESS_FINE_LOCATION) || has(Manifest.permission.ACCESS_COARSE_LOCATION), false);
            }

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                // 「用手机相机拍」：打开三星 / 系统相机拍一张全画质照片，拍完交回页面加水印
                if (p.isCaptureEnabled()) {
                    try {
                        File dir = new File(getCacheDir(), "shots");
                        dir.mkdirs();
                        File[] old = dir.listFiles();
                        if (old != null) for (File o : old) o.delete();
                        File f = new File(dir, "cap_" + System.currentTimeMillis() + ".jpg");
                        captureUri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f);
                        Intent c = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                        c.putExtra(MediaStore.EXTRA_OUTPUT, captureUri);
                        c.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivityForResult(c, REQ_CAM);
                        return true;
                    } catch (Exception e) {
                        captureUri = null;   // 没有相机 App：退回选图
                    }
                }
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("image/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                try {
                    startActivityForResult(Intent.createChooser(i, "选择照片"), REQ_FILE);
                } catch (ActivityNotFoundException e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        // 先一次问齐相机、麦克风、定位，再打开页面（避免几个系统弹窗互相挤掉）
        List<String> need = new ArrayList<>();
        String[] want = Build.VERSION.SDK_INT <= 28
                ? new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.WRITE_EXTERNAL_STORAGE}
                : new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION};
        for (String p : want) if (!has(p)) need.add(p);
        if (need.isEmpty()) load();
        else requestPermissions(need.toArray(new String[0]), REQ_PERMS);
    }

    /** 页面请求原生录像：打开 RecordActivity（页面已先释放自己的相机） */
    void startRec(String cfg, String res) {
        Intent i = new Intent(this, RecordActivity.class);
        i.putExtra(RecordActivity.EXTRA_CFG, cfg);
        i.putExtra(RecordActivity.EXTRA_RES, res);
        startActivityForResult(i, REQ_REC);
    }

    private static String q(String s) { return org.json.JSONObject.quote(s == null ? "" : s); }

    private void load() {
        if (loaded) return;
        loaded = true;
        web.loadUrl(HOME);
    }

    private boolean has(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == REQ_PERMS) load();   // 拒绝了也照样打开：页面会提示，导入照片仍然能用
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code == REQ_REC) {
            boolean ok = result == RESULT_OK && data != null;
            String js = "window.yinshiNativeVideo&&window.yinshiNativeVideo(" + ok + ","
                    + q(ok ? data.getStringExtra("uri") : "") + "," + q(ok ? data.getStringExtra("name") : "") + ","
                    + q(ok ? data.getStringExtra("thumb") : "") + "," + q(data == null ? "" : data.getStringExtra("error")) + ")";
            web.evaluateJavascript(js, null);
            return;
        }
        if (code == REQ_CAM && fileCallback != null) {
            fileCallback.onReceiveValue(result == RESULT_OK && captureUri != null ? new Uri[]{captureUri} : null);
            fileCallback = null;
            return;
        }
        if (code != REQ_FILE || fileCallback == null) { super.onActivityResult(code, result, data); return; }
        Uri[] out = null;
        if (result == RESULT_OK && data != null) {
            ClipData clip = data.getClipData();
            if (clip != null) {
                out = new Uri[clip.getItemCount()];
                for (int i = 0; i < out.length; i++) out[i] = clip.getItemAt(i).getUri();
            } else if (data.getData() != null) {
                out = new Uri[]{data.getData()};
            }
        }
        fileCallback.onReceiveValue(out);
        fileCallback = null;
    }

    /** 音量加 / 减 = 快门（拍照，或开始 / 停止录像） */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (loaded && (k == KeyEvent.KEYCODE_VOLUME_DOWN || k == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0)
                web.evaluateJavascript("window.yinshiShutter&&window.yinshiShutter()", null);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /** 返回键：先关掉打开的面板，没有面板再退出 */
    @Override
    public void onBackPressed() {
        if (!loaded) { super.onBackPressed(); return; }
        web.evaluateJavascript(
                "(function(){var d=document.querySelector('dialog[open]');if(d){d.close();return 1}return 0})()",
                v -> { if (!"1".equals(v)) finish(); });
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
    }

    @Override
    protected void onPause() {
        web.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        web.destroy();
        super.onDestroy();
    }
}
