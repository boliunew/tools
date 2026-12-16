package io.github.boliunew.qingchuang;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Environment;
import android.os.StatFs;
import android.webkit.JavascriptInterface;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 页面用的本机能力（window.QcNative）：
 * 找 Ubuntu 晴窗（扫局域网常用端口，网页标题里有「晴窗」才算）、手机状态、打开印时 / 外部链接。
 * 结果通过 window.qcScanProgress / qcScanResult / qcCheckResult 回给页面。
 */
public class QcBridge {
    /** 晴窗可能用的端口：先试用户填过的，再试这些常见的 */
    private static final int[] PORTS = {8080, 8000, 8888, 5000, 8765, 7860, 9000, 8090, 8081, 8001, 5050, 3000,
            8501, 8866, 8899, 6060, 7000, 8088, 9090, 8008, 8686, 8787, 8800, 9999};
    private final MainActivity act;
    private final AtomicBoolean scanning = new AtomicBoolean(false);

    QcBridge(MainActivity act) { this.act = act; }

    private void js(String code) { act.runOnUiThread(() -> act.web.evaluateJavascript(code, null)); }

    private static String q(String s) { return JSONObject.quote(s == null ? "" : s); }

    /** 私有局域网地址（10.x / 172.16-31.x / 192.168.x / .local）才留在 App 里打开 */
    static boolean isLan(String h) {
        if (h == null) return false;
        if (h.endsWith(".local")) return true;
        if (h.startsWith("10.") || h.startsWith("192.168.")) return true;
        if (h.startsWith("172.")) {
            try { int b = Integer.parseInt(h.split("\\.")[1]); return b >= 16 && b <= 31; } catch (Exception e) { return false; }
        }
        return false;
    }

    private static String localIp() {
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            // 先找 Wi‑Fi（wlan），再找其他私有地址
            for (int pass = 0; pass < 2; pass++) {
                for (NetworkInterface ni : ifs) {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    if (pass == 0 && !ni.getName().startsWith("wlan")) continue;
                    for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                        if (a instanceof Inet4Address && isLan(a.getHostAddress())) return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) { }
        return "";
    }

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
    public String lanIp() { return localIp(); }

    /** 这个地址上是不是晴窗：打开首页，标题或内容里有「晴窗」 */
    private static boolean isHub(String host, int port, int timeout) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/").openConnection();
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout * 3);
            c.setInstanceFollowRedirects(true);
            if (c.getResponseCode() >= 400) return false;
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[96 * 1024];
                int n = 0, r;
                while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
                String s = new String(buf, 0, n, StandardCharsets.UTF_8);
                return s.contains("晴窗") || s.contains("ubuntu_hub");
            }
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static boolean open(String host, int port, int timeout) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeout);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 扫描：① 上次找到的地址 ② 同网段 1–254 × 常见端口（先 TCP 探一下，开着的再看是不是晴窗）。
     * prefPort：用户手动填过的端口，优先试。
     */
    @JavascriptInterface
    public void scan(String prefPort, String last) {
        if (!scanning.compareAndSet(false, true)) return;
        new Thread(() -> {
            String found = null;
            try {
                if (last != null && last.contains(":")) {
                    String[] hp = last.split(":");
                    try { if (isHub(hp[0], Integer.parseInt(hp[1]), 1200)) found = last; } catch (Exception ignored) { }
                }
                if (found == null) found = sweep(prefPort);
            } finally {
                scanning.set(false);
                js("window.qcScanResult&&window.qcScanResult(" + q(found) + ")");
            }
        }, "qc-scan").start();
    }

    private String sweep(String prefPort) {
        String me = localIp();
        if (me.isEmpty()) return null;
        String pre = me.substring(0, me.lastIndexOf('.') + 1);
        Set<Integer> ports = new LinkedHashSet<>();
        try { if (prefPort != null && !prefPort.isEmpty()) ports.add(Integer.parseInt(prefPort)); } catch (Exception ignored) { }
        for (int p : PORTS) ports.add(p);
        List<Integer> pl = new ArrayList<>(ports);

        ExecutorService ex = Executors.newFixedThreadPool(96);
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicInteger finished = new AtomicInteger(0);
        final String[] hit = {null};
        int total = 254;
        for (int i = 1; i <= 254; i++) {
            final String host = pre + i;
            ex.execute(() -> {
                try {
                    if (done.get() || host.equals(me)) return;
                    for (int p : pl) {
                        if (done.get()) return;
                        if (open(host, p, 280) && isHub(host, p, 1500)) {
                            synchronized (hit) { if (hit[0] == null) hit[0] = host + ":" + p; }
                            done.set(true);
                            return;
                        }
                    }
                } finally {
                    int f = finished.incrementAndGet();
                    if (f % 16 == 0) js("window.qcScanProgress&&window.qcScanProgress(" + (f / (double) total) + ")");
                }
            });
        }
        ex.shutdown();
        try { ex.awaitTermination(90, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        ex.shutdownNow();
        return hit[0];
    }

    /** 手动填的地址：看看是不是晴窗 */
    @JavascriptInterface
    public void check(String addr) {
        new Thread(() -> {
            boolean ok = false;
            try {
                String[] hp = addr.split(":");
                int port = hp.length > 1 ? Integer.parseInt(hp[1]) : 8080;
                ok = open(hp[0], port, 1500) && isHub(hp[0], port, 2500);
                if (!ok) ok = open(hp[0], port, 1500);   // 端口开着但认不出：也让用户打开试试
            } catch (Exception ignored) { }
            js("window.qcCheckResult&&window.qcCheckResult(" + q(addr) + "," + ok + ")");
        }, "qc-check").start();
    }

    @JavascriptInterface
    public void openHub(String url) {
        Uri u = Uri.parse(url);
        if (!"http".equals(u.getScheme()) || !isLan(u.getHost())) return;
        act.runOnUiThread(() -> act.openHub(url));
    }

    /** 外部链接（新闻原文、工具箱网站）用浏览器打开 */
    @JavascriptInterface
    public void openUrl(String url) {
        Uri u = Uri.parse(url);
        if (!"https".equals(u.getScheme())) return;
        act.runOnUiThread(() -> {
            try { act.startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
        });
    }

    /** 打开别的 App（印时） */
    @JavascriptInterface
    public boolean launch(String pkg) {
        Intent i = act.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return false;
        act.runOnUiThread(() -> act.startActivity(i));
        return true;
    }

    /** 电量、存储、内存、网络 */
    @JavascriptInterface
    public String info() {
        JSONObject o = new JSONObject();
        try {
            Intent b = act.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int lv = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int st = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                if (lv >= 0) o.put("battery", Math.round(lv * 100f / sc));
                o.put("charging", st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL);
            }
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            o.put("storFree", fs.getAvailableBytes());
            o.put("storTotal", fs.getTotalBytes());
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            ((ActivityManager) act.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(mi);
            o.put("memFree", mi.availMem);
            o.put("memTotal", mi.totalMem);
            ConnectivityManager cm = (ConnectivityManager) act.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
            String net = nc == null ? "没有网络"
                    : nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi‑Fi"
                    : nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "移动数据"
                    : nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "有线" : "其他";
            o.put("net", net);
            o.put("ip", localIp());
        } catch (Exception ignored) { }
        return o.toString();
    }
}
