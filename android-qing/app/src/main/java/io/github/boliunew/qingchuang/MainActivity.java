package io.github.boliunew.qingchuang;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;

/**
 * 🪟 晴窗 App。
 * 首页（assets/www/index.html）打包在 App 里：天气、今日大事、手机状态、快捷入口，离线也能打开；
 * 同时在家里局域网自动找 Ubuntu 上的晴窗（QcBridge.scan），找到后在同一个窗口打开完整晴窗，
 * 支持上传文件（手机 → Ubuntu）和下载（Ubuntu → 手机「下载」文件夹）。右下角「🏠 首页」随时回来。
 */
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final String HOME = "https://" + HOST + "/assets/www/index.html";
    private static final int REQ_PERMS = 1, REQ_FILE = 2, REQ_LOC = 3;

    WebView web;
    private WebViewAssetLoader loader;
    private ValueCallback<Uri[]> fileCallback;
    private TextView homeBtn;
    private boolean loaded = false;

    private int dp(float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics())); }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        FrameLayout root = new FrameLayout(this);
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));

        // 在完整晴窗里时显示的「🏠 首页」按钮
        homeBtn = new TextView(this);
        homeBtn.setText("🏠 首页");
        homeBtn.setTextColor(Color.WHITE);
        homeBtn.setTextSize(14);
        homeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        homeBtn.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xE62F4A3A);
        g.setCornerRadius(dp(22));
        homeBtn.setBackground(g);
        homeBtn.setElevation(dp(6));
        homeBtn.setVisibility(View.GONE);
        homeBtn.setOnClickListener(v -> web.loadUrl(HOME));
        FrameLayout.LayoutParams hl = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        hl.rightMargin = dp(16); hl.bottomMargin = dp(24);
        root.addView(homeBtn, hl);
        setContentView(root);

        loader = new WebViewAssetLoader.Builder()
                .setDomain(HOST)
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        // 和浏览器一样：能开新窗口（window.open / target=_blank）、双指缩放
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        CookieManager.getInstance().setAcceptCookie(true);

        web.addJavascriptInterface(new QcBridge(this), "QcNative");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String h = u.getHost() == null ? "" : u.getHost();
                // 首页、局域网里的晴窗留在 App 里；其他网站交给浏览器
                if (HOST.equals(h) || QcBridge.isLan(h)) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (ActivityNotFoundException ignored) { }
                return true;
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                Uri u = Uri.parse(url);
                boolean home = HOST.equals(u.getHost());
                homeBtn.setVisibility(home ? View.GONE : View.VISIBLE);
                // 晴窗里用脚本生成的文件（blob:/data: 下载）浏览器能存，WebView 默认存不了：接管下来存进「下载/晴窗」
                if (!home) v.evaluateJavascript(DL_HOOK, null);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            /** window.open / target=_blank：局域网和首页在 App 里打开，别的网站交给浏览器 */
            @Override
            public boolean onCreateWindow(WebView v, boolean dialog, boolean user, android.os.Message msg) {
                WebView tmp = new WebView(MainActivity.this);
                tmp.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView t, WebResourceRequest r) {
                        Uri u = r.getUrl();
                        String h = u.getHost() == null ? "" : u.getHost();
                        if (HOST.equals(h) || QcBridge.isLan(h)) web.loadUrl(u.toString());
                        else try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (ActivityNotFoundException ignored) { }
                        t.destroy();
                        return true;
                    }
                });
                WebView.WebViewTransport tr = (WebView.WebViewTransport) msg.obj;
                tr.setWebView(tmp);
                msg.sendToTarget();
                return true;
            }

            /** 视频全屏 */
            @Override
            public void onShowCustomView(View view, CustomViewCallback cb) {
                if (fullView != null) { cb.onCustomViewHidden(); return; }
                fullView = view; fullCb = cb;
                ((FrameLayout) getWindow().getDecorView()).addView(view, new FrameLayout.LayoutParams(-1, -1));
                web.setVisibility(View.GONE);
            }

            @Override
            public void onHideCustomView() { exitFull(); }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                boolean ok = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                cb.invoke(origin, ok, false);
            }

            /** 晴窗里「手机 → 电脑」上传：选手机里的文件（可多选） */
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                String[] types = p.getAcceptTypes();
                i.setType(types != null && types.length == 1 && types[0] != null && !types[0].isEmpty() ? types[0] : "*/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                try {
                    startActivityForResult(Intent.createChooser(i, "选择文件"), REQ_FILE);
                } catch (ActivityNotFoundException e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        // 晴窗里「电脑 → 手机」下载：存进手机「下载」文件夹
        web.setDownloadListener((url, ua, cd, mime, len) -> {
            try {
                String name = URLUtil.guessFileName(url, cd, mime);
                DownloadManager.Request rq = new DownloadManager.Request(Uri.parse(url));
                rq.setMimeType(mime);
                rq.addRequestHeader("User-Agent", ua);
                String ck = CookieManager.getInstance().getCookie(url);
                if (ck != null) rq.addRequestHeader("Cookie", ck);
                rq.setTitle(name);
                rq.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                rq.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "晴窗/" + name);
                ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(rq);
                Toast.makeText(this, "⬇️ 正在下载到「下载/晴窗」：" + name, Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "下载失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });

        // 天气要定位：先问一次，问完再开首页
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) load();
        else requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION}, REQ_PERMS);
    }

    private View fullView;
    private WebChromeClient.CustomViewCallback fullCb;

    private void exitFull() {
        if (fullView == null) return;
        ((FrameLayout) getWindow().getDecorView()).removeView(fullView);
        fullView = null;
        web.setVisibility(View.VISIBLE);
        if (fullCb != null) fullCb.onCustomViewHidden();
        fullCb = null;
    }

    /** 拦下 blob:/data: 下载链接，分块交给 QcNative.save* 存到「下载/晴窗」 */
    private static final String DL_HOOK = "(function(){if(window.__qcDl)return;window.__qcDl=1;"
            + "function save(href,name){fetch(href).then(function(r){return r.blob()}).then(function(b){"
            + "var N=window.QcNative,id=N.saveStart(name||'晴窗文件',b.type||'');if(!id)return;var CH=786432,i=0;"
            + "(function next(){if(i>=b.size){N.saveEnd(id);return}var fr=new FileReader();fr.onload=function(){var t=String(fr.result);"
            + "if(!N.saveChunk(id,t.slice(t.indexOf(',')+1)))return;i+=CH;setTimeout(next,0)};fr.readAsDataURL(b.slice(i,i+CH))})()})}"
            + "document.addEventListener('click',function(e){var a=e.target&&e.target.closest?e.target.closest('a[href]'):null;if(!a)return;"
            + "var h=a.getAttribute('href')||'';if(/^(blob:|data:)/i.test(h)){e.preventDefault();e.stopPropagation();save(a.href,a.getAttribute('download')||'')}},true);"
            + "var oc=HTMLAnchorElement.prototype.click;HTMLAnchorElement.prototype.click=function(){var h=this.getAttribute('href')||'';"
            + "if(/^(blob:|data:)/i.test(h)){save(this.href,this.getAttribute('download')||'');return}return oc.apply(this,arguments)};})()";

    private void load() {
        if (loaded) return;
        loaded = true;
        web.loadUrl(HOME);
    }

    /** 首页里点「打开完整晴窗」 */
    void openHub(String url) { web.loadUrl(url); }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == REQ_PERMS) load();
        if (code == REQ_LOC) {
            boolean ok = false;
            for (int r : res) ok |= r == PackageManager.PERMISSION_GRANTED;
            if (!ok && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                // 被「不再询问」挡住了：直接打开本 App 的设置页，让用户手动打开
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                    Toast.makeText(this, "在「权限 → 位置信息」里选「仅在使用时允许」", Toast.LENGTH_LONG).show();
                } catch (Exception ignored) { }
            }
            web.evaluateJavascript("window.qcLocPerm&&window.qcLocPerm(" + ok + ")", null);
        }
    }

    void askLocation() {
        requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOC);
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        // 从设置页回来：权限可能已经打开了
        web.evaluateJavascript("window.qcResume&&window.qcResume()", null);
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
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

    /** 返回键：晴窗里先网页后退，退到头回首页；首页再按退出 */
    @Override
    public void onBackPressed() {
        if (fullView != null) { exitFull(); return; }
        String url = web.getUrl();
        boolean onHome = url == null || url.startsWith(HOME);
        if (onHome) { super.onBackPressed(); return; }
        if (web.canGoBack()) {
            String prev = web.copyBackForwardList().getItemAtIndex(web.copyBackForwardList().getCurrentIndex() - 1).getUrl();
            if (prev != null && prev.startsWith(HOME)) web.loadUrl(HOME); else web.goBack();
        } else web.loadUrl(HOME);
    }


    @Override
    protected void onPause() { web.onPause(); super.onPause(); }

    @Override
    protected void onDestroy() { web.destroy(); super.onDestroy(); }
}
