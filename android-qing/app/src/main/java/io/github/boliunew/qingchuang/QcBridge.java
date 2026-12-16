package io.github.boliunew.qingchuang;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.BatteryManager;
import android.os.Environment;
import android.os.StatFs;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 页面用的本机能力（window.QcNative）。
 *
 * 找 Ubuntu 晴窗分几步：
 *  ① 上次的地址；
 *  ② 局域网服务发现（mDNS：_http._tcp / _workstation._tcp / _ssh._tcp），直接问「谁在提供网页」；
 *  ③ 全网段 × 60 多个常用端口并发扫：开着的端口读网页标题，记下所有网页服务；
 *     连接被拒绝（而不是超时）也说明那台机器在线，记下来；
 *  ④ 深度扫描（没找到或用户点了「深度」）：挑最像 Ubuntu 的在线机器（开 SSH、名字带 ubuntu、mDNS 里出现过），
 *     把 1–65535 全部端口扫一遍；其他在线机器扫 1024–20000。
 * 认出晴窗：网页里有「晴窗」「Ubuntu 工具台」「ubuntu_hub」「qingchuang」。认不出就把找到的网页服务列给用户挑。
 * 回调：qcScanProgress(进度, 文字) / qcScanServices(列表) / qcScanResult(地址或空)。
 */
public class QcBridge {
    // 8793 = 晴窗「📱 手机遥控」端口（v1.12 起），最先试；8790/8791/8792 是晴窗自己的其他端口
    private static final int[] PORTS = {8793, 8790, 8791, 8792, 8080, 8000, 8888, 5000, 8765, 7860, 9000, 8090, 8081, 8001, 5050, 3000,
            8501, 8866, 8899, 6060, 7000, 8088, 9090, 8008, 8686, 8787, 8800, 9999, 80, 8082, 8083, 8084, 8085,
            8086, 8087, 8089, 8100, 8123, 8181, 8200, 8282, 8383, 8443, 8484, 8585, 8880, 8881, 8889, 8890, 9001,
            9080, 9100, 9200, 5001, 5005, 5500, 5555, 6000, 6080, 6789, 7070, 7777, 8010, 8020, 8050, 8060, 8070,
            3001, 4000, 4200, 4567, 1880, 2000, 10000, 18080, 28080, 18000};
    private static final Pattern TITLE = Pattern.compile("<title[^>]*>([^<]{0,120})</title>", Pattern.CASE_INSENSITIVE);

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

    /** 本机局域网地址和网段长度（先找 Wi‑Fi） */
    private static Object[] localAddr() {
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (int pass = 0; pass < 2; pass++) {
                for (NetworkInterface ni : ifs) {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    if (pass == 0 && !ni.getName().startsWith("wlan")) continue;
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        InetAddress a = ia.getAddress();
                        if (a instanceof Inet4Address && isLan(a.getHostAddress()))
                            return new Object[]{a.getHostAddress(), (int) ia.getNetworkPrefixLength()};
                    }
                }
            }
        } catch (Exception ignored) { }
        return new Object[]{"", 24};
    }

    private static String localIp() { return (String) localAddr()[0]; }

    @JavascriptInterface
    public String lanIp() { return localIp(); }

    /** 同网段所有地址（/24 以上按实际网段，最多 1024 个） */
    private static List<String> hosts() {
        Object[] la = localAddr();
        String me = (String) la[0];
        List<String> out = new ArrayList<>();
        if (me.isEmpty()) return out;
        int prefix = Math.max(22, Math.min(30, (Integer) la[1]));
        String[] p = me.split("\\.");
        long ip = (Long.parseLong(p[0]) << 24) | (Long.parseLong(p[1]) << 16) | (Long.parseLong(p[2]) << 8) | Long.parseLong(p[3]);
        long mask = (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL, net = ip & mask, n = 1L << (32 - prefix);
        // 离自己近的先扫
        List<Long> all = new ArrayList<>();
        for (long i = 1; i < n - 1; i++) if (net + i != ip) all.add(net + i);
        all.sort((x, y) -> Long.compare(Math.abs(x - ip), Math.abs(y - ip)));
        for (long v : all) out.add(((v >> 24) & 255) + "." + ((v >> 16) & 255) + "." + ((v >> 8) & 255) + "." + (v & 255));
        return out;
    }

    /** 0：没人；1：在线但端口关着（连接被拒绝）；2：端口开着 */
    private static int probe(String host, int port, int timeout) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeout);
            return 2;
        } catch (ConnectException e) {
            // 只有真被拒绝（ECONNREFUSED）才说明机器在线；「主机不可达」之类的不算
            String m = String.valueOf(e.getMessage());
            return m.contains("ECONNREFUSED") || m.toLowerCase(Locale.ROOT).contains("refused") ? 1 : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 打开网页，返回 {是不是晴窗, 标题}；不是网页返回 null */
    private static Object[] page(String host, int port, int timeout) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/").openConnection();
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout * 3);
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String s = "";
            if (in != null) {
                try (InputStream i2 = in) {
                    byte[] buf = new byte[96 * 1024];
                    int n = 0, r;
                    while (n < buf.length && (r = i2.read(buf, n, buf.length - n)) > 0) n += r;
                    s = new String(buf, 0, n, StandardCharsets.UTF_8);
                }
            }
            String low = s.toLowerCase(Locale.ROOT);
            boolean hub = code < 400 && (s.contains("晴窗") || s.contains("Ubuntu 工具台") || s.contains("Ubuntu工具台")
                    || low.contains("ubuntu_hub") || low.contains("qingchuang"));
            Matcher m = TITLE.matcher(s);
            String title = m.find() ? m.group(1).trim() : (c.getHeaderField("Server") != null ? c.getHeaderField("Server") : "网页服务");
            return new Object[]{hub, title.isEmpty() ? "网页服务" : title};
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---------- 扫描 ----------
    private final Map<String, String> services = new ConcurrentHashMap<>();
    private final Set<String> alive = ConcurrentHashMap.newKeySet();
    private final Set<String> likely = ConcurrentHashMap.newKeySet();   // 像 Ubuntu 的机器
    private final AtomicReference<String> hit = new AtomicReference<>(null);

    private void progress(double p, String text) {
        js("window.qcScanProgress&&window.qcScanProgress(" + p + "," + q(text) + ")");
    }

    private void sendServices() {
        JSONArray a = new JSONArray();
        for (Map.Entry<String, String> e : new LinkedHashMap<>(services).entrySet()) {
            JSONObject o = new JSONObject();
            try { o.put("addr", e.getKey()); o.put("title", e.getValue()); } catch (Exception ignored) { }
            a.put(o);
        }
        js("window.qcScanServices&&window.qcScanServices(" + a + ")");
    }

    /** 晴窗手机遥控的 /api/ping：{"app":"ubuntu_hub","remote":true,...} */
    private static JSONObject ping(String host, int port, int timeout) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/api/ping").openConnection();
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout * 2);
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[4096];
                int n = 0, r;
                while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
                JSONObject o = new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
                return "ubuntu_hub".equals(o.optString("app")) ? o : null;
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 试一个地址：是晴窗手机遥控就记下并返回 true；是别的网页服务（包括晴窗的互传页）也记下来 */
    private boolean tryAddr(String host, int port, int timeout) {
        JSONObject pg0 = ping(host, port, timeout);
        if (pg0 != null && pg0.optBoolean("remote")) { hit.compareAndSet(null, host + ":" + port); return true; }
        Object[] pg = page(host, port, timeout);
        if (pg == null) return false;
        // 认出是晴窗、但不是手机遥控端口（比如互传 8791）：记成服务，提示去开手机遥控
        services.put(host + ":" + port, ((Boolean) pg[0] ? "🪟 晴窗（不是遥控端口）· " : "") + pg[1]);
        return false;
    }

    /**
     * prefPort：用户填过的端口；last：上次的地址；deep：直接做深度扫描。
     */
    @JavascriptInterface
    public void scan(String prefPort, String last, boolean deep) {
        if (!scanning.compareAndSet(false, true)) return;
        new Thread(() -> {
            String found = null;
            try {
                services.clear(); alive.clear(); likely.clear(); hit.set(null);
                if (last != null && last.contains(":")) {
                    progress(0.02, "正在连接上次的 " + last + "…");
                    String[] hp = last.split(":");
                    try { if (tryAddr(hp[0], Integer.parseInt(hp[1]), 1500)) found = hit.get(); } catch (Exception ignored) { }
                }
                if (found == null) { nsd(); found = hit.get(); }
                if (found == null) { sweep(prefPort); found = hit.get(); }
                // 自动只深扫「像 Ubuntu」的机器；用户点了深度扫描才把所有在线机器都扫一遍
                if (found == null && (deep || !likely.isEmpty())) { deepScan(deep); found = hit.get(); }
            } catch (Exception ignored) {
            } finally {
                scanning.set(false);
                if (found == null) sendServices();
                js("window.qcScanResult&&window.qcScanResult(" + q(found) + ")");
            }
        }, "qc-scan").start();
    }

    /** ② mDNS 服务发现：4 秒内收集 _http._tcp、_workstation._tcp、_ssh._tcp */
    private void nsd() {
        progress(0.05, "第 1 步：问局域网里谁在提供网页（mDNS）…");
        NsdManager nm = (NsdManager) act.getSystemService(Context.NSD_SERVICE);
        if (nm == null) return;
        List<NsdServiceInfo> seen = Collections.synchronizedList(new ArrayList<>());
        List<NsdManager.DiscoveryListener> ls = new ArrayList<>();
        for (String type : new String[]{"_http._tcp.", "_workstation._tcp.", "_ssh._tcp."}) {
            NsdManager.DiscoveryListener l = new NsdManager.DiscoveryListener() {
                public void onStartDiscoveryFailed(String t, int e) { }
                public void onStopDiscoveryFailed(String t, int e) { }
                public void onDiscoveryStarted(String t) { }
                public void onDiscoveryStopped(String t) { }
                public void onServiceFound(NsdServiceInfo s) { seen.add(s); }
                public void onServiceLost(NsdServiceInfo s) { }
            };
            try { nm.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l); ls.add(l); } catch (Exception ignored) { }
        }
        try { Thread.sleep(4000); } catch (InterruptedException ignored) { }
        for (NsdManager.DiscoveryListener l : ls) try { nm.stopServiceDiscovery(l); } catch (Exception ignored) { }

        // 逐个解析出 IP 和端口（老接口一次只能解析一个）
        List<NsdServiceInfo> list;
        synchronized (seen) { list = new ArrayList<>(seen); }
        for (NsdServiceInfo s : list) {
            if (hit.get() != null) return;
            final Object lock = new Object();
            final NsdServiceInfo[] res = {null};
            try {
                nm.resolveService(s, new NsdManager.ResolveListener() {
                    public void onResolveFailed(NsdServiceInfo i, int e) { synchronized (lock) { lock.notifyAll(); } }
                    public void onServiceResolved(NsdServiceInfo i) { res[0] = i; synchronized (lock) { lock.notifyAll(); } }
                });
                synchronized (lock) { lock.wait(2500); }
            } catch (Exception ignored) { }
            NsdServiceInfo r = res[0];
            if (r == null || r.getHost() == null) continue;
            String h = r.getHost().getHostAddress();
            if (h == null || !isLan(h)) continue;
            alive.add(h);
            String nm2 = (s.getServiceName() + " " + s.getServiceType()).toLowerCase(Locale.ROOT);
            if (nm2.contains("ubuntu") || nm2.contains("linux") || nm2.contains("_ssh") || nm2.contains("_workstation")) likely.add(h);
            if (s.getServiceType().contains("_http")) tryAddr(h, r.getPort(), 1500);
        }
    }

    /** ③ 全网段 × 常用端口，所有组合一起并发 */
    private void sweep(String prefPort) {
        List<String> hs = hosts();
        if (hs.isEmpty()) return;
        Set<Integer> ports = new LinkedHashSet<>();
        try { if (prefPort != null && !prefPort.isEmpty()) ports.add(Integer.parseInt(prefPort)); } catch (Exception ignored) { }
        for (int p : PORTS) ports.add(p);
        ports.add(22);   // SSH：用来判断「像 Ubuntu」
        List<Integer> pl = new ArrayList<>(ports);

        int total = hs.size() * pl.size();
        AtomicInteger done = new AtomicInteger(0);
        ExecutorService ex = Executors.newFixedThreadPool(256);
        for (int p : pl) {
            for (String h : hs) {
                ex.execute(() -> {
                    try {
                        if (hit.get() != null) return;
                        int st = probe(h, p, 300);
                        if (st >= 1) alive.add(h);
                        if (st == 2) {
                            if (p == 22) likely.add(h);
                            else tryAddr(h, p, 1500);
                        }
                    } finally {
                        int d = done.incrementAndGet();
                        if (d % 400 == 0)
                            progress(0.1 + 0.55 * d / total, "第 2 步：扫 " + hs.size() + " 个地址 × " + pl.size() + " 个常用端口 · 在线 " + alive.size() + " 台");
                    }
                });
            }
        }
        ex.shutdown();
        try {
            while (!ex.awaitTermination(500, TimeUnit.MILLISECONDS)) if (hit.get() != null) { ex.shutdownNow(); break; }
        } catch (InterruptedException ignored) { }
    }

    /** ④ 深度扫描：最像 Ubuntu 的 2 台扫全部端口，其他在线机器（最多 6 台）扫 1024–20000 */
    private void deepScan(boolean userAsked) {
        if (alive.isEmpty()) {
            // 什么都没扫到（可能防火墙全挡了）：至少把网关以外最近的几台当候选
            return;
        }
        // 机器名带 ubuntu / linux 的也算像
        ExecutorService nameEx = Executors.newFixedThreadPool(16);
        for (String h : alive) nameEx.execute(() -> {
            try {
                String n = InetAddress.getByName(h).getCanonicalHostName().toLowerCase(Locale.ROOT);
                if (n.contains("ubuntu") || n.contains("linux") || n.contains("mini") || n.contains("pc")) likely.add(h);
            } catch (Exception ignored) { }
        });
        nameEx.shutdown();
        try { nameEx.awaitTermination(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }

        List<String> order = new ArrayList<>();
        for (String h : likely) if (!h.endsWith(".1")) order.add(h);
        if (userAsked) for (String h : alive) if (!order.contains(h) && !h.endsWith(".1")) order.add(h);   // .1 一般是路由器
        if (order.isEmpty()) return;
        int full = Math.min(2, order.size()), max = Math.min(userAsked ? 8 : 6, order.size());

        List<String[]> jobs = new ArrayList<>();
        for (int i = 0; i < max; i++) {
            String h = order.get(i);
            int from = i < full ? 1 : 1024, to = i < full ? 65535 : 20000;
            jobs.add(new String[]{h, String.valueOf(from), String.valueOf(to)});
        }
        long total = 0;
        for (String[] j : jobs) total += Integer.parseInt(j[2]) - Integer.parseInt(j[1]) + 1;
        final long T = total;
        AtomicInteger done = new AtomicInteger(0);
        ExecutorService ex = Executors.newFixedThreadPool(300);
        for (String[] j : jobs) {
            String h = j[0];
            int from = Integer.parseInt(j[1]), to = Integer.parseInt(j[2]);
            for (int p = from; p <= to; p++) {
                final int port = p;
                ex.execute(() -> {
                    try {
                        if (hit.get() != null) return;
                        if (probe(h, port, 220) == 2 && port != 22) tryAddr(h, port, 1500);
                    } finally {
                        int d = done.incrementAndGet();
                        if (d % 3000 == 0)
                            progress(0.65 + 0.34 * d / T, "第 3 步：深度扫描 " + jobs.size() + " 台在线机器的全部端口…");
                    }
                });
            }
        }
        ex.shutdown();
        try {
            while (!ex.awaitTermination(500, TimeUnit.MILLISECONDS)) if (hit.get() != null) { ex.shutdownNow(); break; }
        } catch (InterruptedException ignored) { }
    }

    /** 手动填的地址：看看是不是晴窗 */
    @JavascriptInterface
    public void check(String addr) {
        new Thread(() -> {
            boolean ok = false;
            try {
                String[] hp = addr.split(":");
                int port = hp.length > 1 ? Integer.parseInt(hp[1]) : 8080;
                ok = probe(hp[0], port, 1500) == 2;   // 端口开着就让用户打开（认不出也能用）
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

    // ---------- 晴窗里脚本生成的文件 → 手机「下载/晴窗」 ----------
    private final Map<String, Object[]> parts = new ConcurrentHashMap<>();

    @JavascriptInterface
    public String saveStart(String name, String mime) {
        try {
            String n = (name == null ? "" : name).replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
            if (n.isEmpty()) n = "晴窗文件_" + System.currentTimeMillis();
            java.io.File dir = new java.io.File(act.getCacheDir(), "dl");
            dir.mkdirs();
            java.io.File f = java.io.File.createTempFile("part_", ".bin", dir);
            String id = Long.toString(System.nanoTime(), 36);
            parts.put(id, new Object[]{f, new java.io.FileOutputStream(f), n, mime == null || mime.isEmpty() ? "application/octet-stream" : mime.split(";")[0]});
            return id;
        } catch (Exception e) { return ""; }
    }

    @JavascriptInterface
    public boolean saveChunk(String id, String b64) {
        Object[] p = parts.get(id);
        if (p == null) return false;
        try { ((java.io.FileOutputStream) p[1]).write(android.util.Base64.decode(b64, android.util.Base64.DEFAULT)); return true; }
        catch (Exception e) { parts.remove(id); return false; }
    }

    @JavascriptInterface
    public void saveEnd(String id) {
        Object[] p = parts.remove(id);
        if (p == null) return;
        java.io.File f = (java.io.File) p[0];
        String name = (String) p[2], mime = (String) p[3], msg;
        try {
            ((java.io.FileOutputStream) p[1]).close();
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues v = new android.content.ContentValues();
                v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/晴窗");
                Uri u = act.getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                try (java.io.InputStream in = new java.io.FileInputStream(f); java.io.OutputStream out = act.getContentResolver().openOutputStream(u)) {
                    byte[] buf = new byte[1 << 16]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            } else {
                java.io.File dir = new java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "晴窗");
                dir.mkdirs();
                try (java.io.InputStream in = new java.io.FileInputStream(f); java.io.OutputStream out = new java.io.FileOutputStream(new java.io.File(dir, name))) {
                    byte[] buf = new byte[1 << 16]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
            msg = "⬇️ 已存到「下载/晴窗」：" + name;
        } catch (Exception e) {
            msg = "保存失败：" + e.getMessage();
        } finally {
            f.delete();
        }
        final String m = msg;
        act.runOnUiThread(() -> android.widget.Toast.makeText(act, m, android.widget.Toast.LENGTH_SHORT).show());
    }

    /**
     * 调晴窗手机遥控的接口（带遥控钥匙），结果回 window.qcHub(id, 状态码, 文本)。
     * 配对：hub(id, addr, "", "GET", "/pair?code=123456", "")
     */
    @JavascriptInterface
    public void hub(String id, String addr, String key, String method, String path, String body) {
        new Thread(() -> {
            int code = 0;
            String txt = "";
            HttpURLConnection c = null;
            try {
                String host = addr.split(":")[0];
                if (!isLan(host) || path == null || !path.startsWith("/")) throw new Exception("地址不对");
                c = (HttpURLConnection) new URL("http://" + addr + path).openConnection();
                c.setConnectTimeout(3000);
                c.setReadTimeout(20000);
                c.setRequestMethod("POST".equals(method) ? "POST" : "GET");
                if (key != null && !key.isEmpty()) c.setRequestProperty("X-Remote-Key", key);
                if ("POST".equals(method)) {
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json");
                    byte[] b = (body == null || body.isEmpty() ? "{}" : body).getBytes(StandardCharsets.UTF_8);
                    c.setFixedLengthStreamingMode(b.length);   // 晴窗按 Content-Length 读请求体
                    try (java.io.OutputStream o = c.getOutputStream()) { o.write(b); }
                }
                code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                if (in != null) {
                    try (InputStream i2 = in; java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream()) {
                        byte[] buf = new byte[16384];
                        int r;
                        while ((r = i2.read(buf)) > 0 && bo.size() < 4 * 1024 * 1024) bo.write(buf, 0, r);
                        txt = bo.toString("UTF-8");
                    }
                }
            } catch (Exception e) {
                txt = String.valueOf(e.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
            js("window.qcHub&&window.qcHub(" + q(id) + "," + code + "," + q(txt) + ")");
        }, "qc-hub").start();
    }

    /** 定位权限：granted / denied */
    @JavascriptInterface
    public String locState() {
        boolean ok = act.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
                || act.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        return ok ? "granted" : "denied";
    }

    /** 再要一次定位权限；之前点过「不再询问」就打开 App 设置页 */
    @JavascriptInterface
    public void askLocation() { act.runOnUiThread(act::askLocation); }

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
