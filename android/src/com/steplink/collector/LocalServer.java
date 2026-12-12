package com.steplink.collector;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.CallLog;
import android.provider.MediaStore;
import android.provider.Telephony;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 手机侧的小型 HTTP 服务：同一个 Wi-Fi 下，电脑直接来取相册、文件、短信、通话记录。
 * 不引第三方库，只用 ServerSocket 处理最简单的 GET 请求。
 */
public final class LocalServer {
    private static final String TAG = "StepLinkLocal";
    public static final int PORT = 8687;

    private static volatile boolean running = false;
    private static ServerSocket server;
    private static volatile String lastError = "";
    private static volatile int served = 0;

    private LocalServer() {}

    public static String lastError() { return lastError; }
    public static int servedCount() { return served; }
    public static boolean isRunning() { return running; }

    // 8688 转发服务是否活着（后台每 10 秒探一次，界面只读缓存，不卡 UI）
    // 已经被 WebSocket 接管的连接：不能按普通请求关掉
    private static final java.util.Set<Socket> hijacked =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Socket, Boolean>());

    private static volatile boolean proxyOk = false;
    public static boolean proxyOk() { return proxyOk; }

    private static void startProxyWatch() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                                new java.net.URL("http://127.0.0.1:8688/health").openConnection();
                        c.setConnectTimeout(1500);
                        c.setReadTimeout(1500);
                        int code = c.getResponseCode();
                        proxyOk = (code == 200);
                        try { c.getInputStream().close(); } catch (Exception ignored) {}
                    } catch (Throwable e) {
                        proxyOk = false;
                    }
                    try { Thread.sleep(10000); } catch (InterruptedException e) { return; }
                }
            }
        }, "amoo-proxy-watch");
        t.setDaemon(true);
        t.start();
    }

    public static void start(final Context ctx) {
        if (running) return;
        running = true;
        Thread t = new Thread(new Runnable() {
            public void run() { loop(ctx); }
        }, "steplink-local-http");
        t.setDaemon(true);
        t.start();
        // 广播发现已关闭：不再往 10.0.0.1:8688 发自己的地址。
        // 电脑端拿地址改走「中转端下发」「上次连通的地址」「手动填写」三条路。
        startProxyWatch();
        dumpToken(ctx);
    }

    /**
     * 把本机访问令牌落到 /sdcard/StepLink/token.txt。
     * 原因：agent 在端侧有文件读写能力，但没有读应用私有 Prefs 的能力；
     * 令牌放这里，它才能调 /tool/* 这套界面操作接口。不设就是空文件，表示未开启校验。
     */
    private static void dumpToken(Context ctx) {
        try {
            String t = Prefs.get(ctx, "localToken", "");
            File dir = new File("/storage/emulated/0/StepLink");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "token.txt");
            FileOutputStream fo = new FileOutputStream(f);
            fo.write(t.getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {
        }
    }

    private static void loop(Context ctx) {
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(PORT));
            lastError = "";
            Log.i(TAG, "本地服务已启动，端口 " + PORT);
        } catch (Exception e) {
            running = false;
            lastError = "端口 " + PORT + " 起不来：" + e.getMessage();
            Log.w(TAG, "bind failed", e);
            return;
        }
        while (running) {
            final Socket sock;
            try {
                sock = server.accept();
            } catch (Exception e) {
                if (running) Log.w(TAG, "accept", e);
                continue;
            }
            // 在途请求太多：直接告诉它稍后再来，别把线程和内存堆到被系统杀掉
            if (active.get() >= MAX_ACTIVE) {
                try {
                    java.io.OutputStream o = sock.getOutputStream();
                    byte[] body = "{\"ok\":false,\"error\":\"手机忙，稍后重试\",\"busy\":true}".getBytes("UTF-8");
                    String h = "HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                            + body.length + "\r\nConnection: close\r\n\r\n";
                    o.write(h.getBytes("UTF-8"));
                    o.write(body);
                    o.flush();
                } catch (Exception ignored) {
                }
                try { sock.close(); } catch (IOException ignored) {}
                continue;
            }
            active.incrementAndGet();
            try {
                pool.execute(new Runnable() {
                    public void run() {
                        try {
                            handle(ctx, sock);
                        } catch (Exception e) {
                            Log.w(TAG, "handle", e);
                        } finally {
                            active.decrementAndGet();
                            if (!hijacked.remove(sock)) {
                                try { sock.close(); } catch (IOException ignored) {}
                            }
                        }
                    }
                });
            } catch (Throwable e) {
                active.decrementAndGet();
                try { sock.close(); } catch (IOException ignored) {}
            }
        }
    }


    /* ---------------- 查询短缓存 ---------------- */
    // 压测显示 /sms /calls /contacts 这类数据库查询偶发 1 秒以上的抖动，
    // 加个几秒缓存：界面反复刷新时不再每次都查库。
    private interface Gen { JSONObject make(); }

    private static final java.util.HashMap<String, Object[]> qcache = new java.util.HashMap<String, Object[]>();

    private static JSONObject cached(String key, long ttlMs, Gen g) {
        long now = System.currentTimeMillis();
        synchronized (qcache) {
            Object[] v = qcache.get(key);
            if (v != null && now - ((Long) v[1]) < ttlMs) {
                return (JSONObject) v[0];
            }
        }
        JSONObject out = g.make();
        synchronized (qcache) {
            if (qcache.size() > 40) qcache.clear();
            qcache.put(key, new Object[]{out, now});
        }
        return out;
    }

    private static volatile long lastReqAt = 0;

    // 并发上限：压测证明「一连接一线程 + 无上限」会在高并发下被系统回收进程。
    // 现在固定线程池 + 在途请求上限，超了直接 503 快速失败，保住进程。
    private static final int MAX_ACTIVE = 24;
    private static final java.util.concurrent.atomic.AtomicInteger active =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.ExecutorService pool =
            java.util.concurrent.Executors.newFixedThreadPool(16, new java.util.concurrent.ThreadFactory() {
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "steplink-req");
                    t.setDaemon(true);
                    return t;
                }
            });

    private static void handle(Context ctx, Socket sock) throws Exception {
        lastReqAt = System.currentTimeMillis();
        sock.setSoTimeout(8000);
        InputStream in = new BufferedInputStream(sock.getInputStream());
        String head = readHead(in);
        if (head == null || head.length() == 0) return;

        String first = head.split("\r\n")[0];
        String[] parts = first.split(" ");
        if (parts.length < 2) return;
        String method = parts[0];
        String target = parts[1];

        // 电脑端的实时通道：升级成 WebSocket，后面的收发交给 WsServer
        int qmark = target.indexOf('?');
        String wsPath = qmark >= 0 ? target.substring(0, qmark) : target;
        if ("/ws".equals(wsPath)) {
            // 长连接单独开线程，别占着请求线程池
            try { sock.setSoTimeout(0); } catch (Exception ignored) {}
            hijacked.add(sock);
            final java.io.InputStream fIn = in;
            final String fHead = head;
            final Socket fSock = sock;
            Thread wt = new Thread(new Runnable() {
                public void run() {
                    try {
                        WsServer.accept(ctx, fSock, fIn, fHead);
                    } catch (Throwable ignored) {
                    }
                }
            }, "steplink-ws");
            wt.setDaemon(true);
            wt.start();
            return;
        }

        String token = "";
        int q = target.indexOf('?');
        String path = q >= 0 ? target.substring(0, q) : target;
        Map<String, String> qs = q >= 0 ? parseQuery(target.substring(q + 1)) : new HashMap<String, String>();

        // 头里也可能是 Authorization，简单起见支持 ?token=
        if (qs.containsKey("token")) token = qs.get("token");
        String need = Prefs.get(ctx, "localToken", "");
        if (need != null && need.length() > 0 && !need.equals(token)) {
            writeJson(sock, 401, "{\"ok\":false,\"error\":\"密钥不对\"}");
            return;
        }
        boolean isTaskWrite = "POST".equals(method) && "/tasks".equals(path);
        boolean isRun = "POST".equals(method) && "/run".equals(path);
        boolean isUpload = "POST".equals(method) && "/upload".equals(path);
        boolean isCalAdd = "POST".equals(method) && "/calendar-add".equals(path);
        boolean isCity = "POST".equals(method) && "/weather/city".equals(path);
        boolean isAmooSend = "POST".equals(method) && ("/amoo-send".equals(path) || "/gw-send".equals(path));
        boolean isReply = "POST".equals(method) && ("/notif-reply".equals(path) || "/sms-send".equals(path));
        boolean isTool = "POST".equals(method) && ("/tool".equals(path) || path.startsWith("/tool/"));
        if (!"GET".equals(method) && !isTaskWrite && !isRun && !isUpload && !isCalAdd && !isCity
                && !isAmooSend && !isReply && !isTool) {
            writeJson(sock, 405, "{\"ok\":false,\"error\":\"只支持 GET\"}");
            return;
        }

        served++;
        if ("/tool".equals(path) || path.startsWith("/tool/")) {
            // 手机自带的界面操作能力（原来走 StepCtrl，现在归 StepLink）
            JSONObject tbody = new JSONObject();
            if ("POST".equals(method)) {
                try {
                    tbody = new JSONObject(readBody(in, head));
                } catch (Exception ignored) {
                }
            }
            String tname = "/tool".equals(path) ? tbody.optString("tool", "") : path.substring("/tool/".length());
            JSONObject targs = tbody.optJSONObject("args");
            if (targs == null) {
                targs = new JSONObject();
                for (Map.Entry<String, String> e : qs.entrySet()) {
                    if ("token".equals(e.getKey())) continue;
                    String v = e.getValue();
                    try { targs.put(e.getKey(), Integer.parseInt(v)); }
                    catch (Exception notInt) {
                        try { targs.put(e.getKey(), v); } catch (Exception ignored) { }
                    }
                }
            }
            writeJson(sock, 200, DevTools.call(ctx, tname, targs).toString());
        } else if ("/ping".equals(path)) {
            writeJson(sock, 200, pingJson(ctx).toString());
        } else if ("/media".equals(path)) {
            writeJson(sock, 200, mediaJson(ctx, intOf(qs, "limit", 60), intOf(qs, "offset", 0)).toString());
        } else if ("/files".equals(path)) {
            writeJson(sock, 200, filesJson(qs.get("path")).toString());
        } else if ("/sms".equals(path)) {
            final int lim0 = intOf(qs, "limit", 60);
            writeJson(sock, 200, cached("sms:" + lim0, 5000, new Gen() {
                public JSONObject make() { return smsJson(ctx, lim0); }
            }).toString());
        } else if ("/contacts".equals(path)) {
            final int lim1 = intOf(qs, "limit", 500);
            writeJson(sock, 200, cached("contacts:" + lim1, 10000, new Gen() {
                public JSONObject make() { return contactsJson(ctx, lim1); }
            }).toString());
        } else if ("/calls".equals(path)) {
            final int lim2 = intOf(qs, "limit", 60);
            writeJson(sock, 200, cached("calls:" + lim2, 5000, new Gen() {
                public JSONObject make() { return callsJson(ctx, lim2); }
            }).toString());
        } else if ("/tasks".equals(path)) {
            if (isTaskWrite) {
                writeJson(sock, 200, taskWrite(ctx, readBody(in, head)).toString());
                // 本地任务变了：列表缓存和变更日志都要立刻反映出来
                invalidateTasks();
            } else {
                writeJson(sock, 200, tasksJson(ctx).toString());
            }
        } else if ("/run".equals(path)) {
            writeJson(sock, 200, runTask(ctx, readBody(in, head)).toString());
            invalidateTasks();
        } else if ("/weather".equals(path)) {
            writeJson(sock, 200, Weather.all(ctx).toString());
        } else if ("/weather/search".equals(path)) {
            writeJson(sock, 200, Weather.search(qs.get("q")).toString());
        } else if ("/weather/city".equals(path)) {
            writeJson(sock, 200, weatherCity(ctx, readBody(in, head)).toString());
        } else if ("/calendar".equals(path)) {
            writeJson(sock, 200, calendarJson(ctx, intOf(qs, "days", 60)).toString());
        } else if ("/calendar-add".equals(path)) {
            writeJson(sock, 200, addCalendarEvent(ctx, readBody(in, head)).toString());
        } else if ("/upload".equals(path)) {
            writeJson(sock, 200, uploadFile(in, head, qs.get("path"), qs.get("name")).toString());
        } else if ("/amoo-send".equals(path)) {
            JSONObject body = new JSONObject(readBody(in, head));
            String r = AmooUi.send(ctx, body.optString("title", ""), body.optString("text", ""));
            JSONObject out = new JSONObject();
            out.put("ok", r.startsWith("已发送"));
            out.put("result", r);
            out.put("tasks", TaskStore.list(ctx));
            writeJson(sock, 200, out.toString());
        } else if ("/probe-perm".equals(path)) {
            writeJson(sock, 200, DataProbe.perm(ctx, qs.get("name")).toString());
        } else if ("/probe".equals(path)) {
            writeJson(sock, 200, DataProbe.scan(ctx, qs.get("q")).toString());
        } else if ("/probe-one".equals(path)) {
            writeJson(sock, 200, DataProbe.query(ctx, qs.get("uri")).toString());
        } else if ("/text".equals(path)) {
            if ("1".equals(qs.get("probe"))) {
                // 打字不生效时用它看看到底抓到了哪个输入框
                String info = "{\"ok\":false}";
                try {
                    A11yService svc0 = A11yService.get();
                    if (svc0 != null) info = svc0.probeFocus();
                } catch (Throwable ignored) {
                }
                writeJson(sock, 200, info);
                return;
            }
            String txt = qs.getOrDefault("t", "");
            int delN = intOf(qs, "del", 0);
            if ("1".equals(qs.get("del"))) delN = 1;
            boolean enter = "1".equals(qs.get("enter"));
            boolean ok = false;
            try {
                A11yService svc = A11yService.get();
                if (svc != null) ok = svc.typeText(txt, delN, enter);
            } catch (Throwable ignored) {
            }
            writeJson(sock, 200, "{\"ok\":" + ok + "}");
        } else if ("/tap".equals(path)) {
            int[] hit = doTap(ctx, intOf(qs, "x", 0), intOf(qs, "y", 0),
                    intOf(qs, "cw", 0), intOf(qs, "ch", 0));
            int[] scr = screenSize(ctx);
            writeJson(sock, 200, "{\"ok\":" + (hit[0] == 1) + ",\"x\":" + hit[1] + ",\"y\":" + hit[2]
                    + ",\"sw\":" + scr[0] + ",\"sh\":" + scr[1] + "}");
        } else if ("/cast/request".equals(path)) {
            // 电脑端点「控制」时调这里：没在投屏就让手机把授权弹窗拉起来
            boolean already = Cast.isRunning();
            if (!already) {
                try { MainActivity.requestCastPermission(); } catch (Throwable ignored) {}
            }
            writeJson(sock, 200, "{\"ok\":true,\"running\":" + already + "}");
        } else if ("/casth264".equals(path)) {
            // H.264 裸流：每帧前面 4 字节长度，电脑端用 WebCodecs 解
            if (!Cast.hasEncoder()) {
                writeJson(sock, 200, "{\"ok\":false,\"error\":\"没有 H.264 投屏，先在手机上点允许\"}");
                return;
            }
            try { sock.setSoTimeout(0); } catch (Exception ignored) {}
            hijacked.add(sock);
            final Socket fSock = sock;
            Thread vt = new Thread(new Runnable() {
                public void run() {
                    try {
                        streamH264(fSock);
                    } catch (Throwable ignored) {
                    } finally {
                        hijacked.remove(fSock);
                        try { fSock.close(); } catch (IOException ignored) {}
                    }
                }
            }, "steplink-h264");
            vt.setDaemon(true);
            vt.start();
        } else if ("/cast.jpg".equals(path)) {
            // 投屏那一帧（比无障碍截图快得多）
            byte[] f = Cast.latestJpeg();
            if (f == null) {
                writeJson(sock, 200, "{\"ok\":false,\"error\":\"还没开始投屏\"}");
            } else {
                writeBytes(sock, 200, "image/jpeg", f);
            }
        } else if ("/cast/state".equals(path)) {
            writeJson(sock, 200, castStateJson());
        } else if ("/cast/stop".equals(path)) {
            Cast.stop();
            writeJson(sock, 200, "{\"ok\":true,\"running\":false}");
        } else if ("/castmjpg".equals(path)) {
            if (!Cast.isRunning()) {
                writeJson(sock, 200, "{\"ok\":false,\"error\":\"还没开始投屏，先在手机上点允许\"}");
                return;
            }
            // 长连接：交给独立线程一直推，socket 不能被请求线程回收
            try { sock.setSoTimeout(0); } catch (Exception ignored) {}
            hijacked.add(sock);
            final Socket fSock = sock;
            Thread ct = new Thread(new Runnable() {
                public void run() {
                    try {
                        streamMjpeg(fSock);
                    } catch (Throwable ignored) {
                    } finally {
                        hijacked.remove(fSock);
                        try { fSock.close(); } catch (IOException ignored) {}
                    }
                }
            }, "steplink-cast");
            ct.setDaemon(true);
            ct.start();
        } else if ("/screen.jpg".equals(path)) {
            // 远程操控用：截屏 -> 缩到指定宽度 -> 直接回 JPEG，不落盘、不 base64
            int sw = intOf(qs, "w", 720);
            int sq = intOf(qs, "q", 60);
            byte[] jpg = shotJpeg(sw, sq);
            if (jpg == null) {
                writeJson(sock, 200, "{\"ok\":false,\"error\":\"截图不可用：需要 Android 11+ 且无障碍服务已连接\"}");
            } else {
                writeBytes(sock, 200, "image/jpeg", jpg);
            }
        } else if ("/swipe".equals(path)) {
            boolean okSwipe = doSwipe(ctx, intOf(qs, "x1", 0), intOf(qs, "y1", 0),
                    intOf(qs, "x2", 0), intOf(qs, "y2", 0), intOf(qs, "ms", 220),
                    intOf(qs, "cw", 0), intOf(qs, "ch", 0));
            writeJson(sock, 200, "{\"ok\":" + okSwipe + "}");
        } else if ("/key".equals(path)) {
            String which = qs.containsKey("name") ? qs.get("name") : "";
            boolean okKey = doKey(which);
            writeJson(sock, 200, "{\"ok\":" + okKey + ",\"key\":\"" + which + "\"}");
        } else if ("/ui-dump".equals(path)) {
            StringBuilder sb = new StringBuilder();
            try {
                A11yService svc = A11yService.get();
                android.view.accessibility.AccessibilityNodeInfo rt = svc == null ? null : svc.getRootInActiveWindow();
                if (rt == null) {
                    sb.append("no-root");
                } else {
                    dumpNode(rt, sb, 0);
                }
            } catch (Throwable e) {
                sb.append("err:").append(e);
            }
            writeJson(sock, 200, "{\"ok\":true,\"tree\":\"" + escapeJson(sb.toString()) + "\"}");
        } else if ("/gw-tasks".equals(path)) {
            writeJson(sock, 200, gwTasks(ctx, intOf(qs, "limit", 500)).toString());
        } else if ("/gw-sync".equals(path)) {
            writeJson(sock, 200, gwSync(ctx, intOf(qs, "since", 0), intOf(qs, "limit", 500)).toString());
        } else if ("/l2-media".equals(path)) {
            // 传输层 v1：按 hash 取本地那份原图/文件
            String lk = qs.containsKey("kind") ? qs.get("kind") : "file";
            String lh = qs.containsKey("hash") ? qs.get("hash") : "";
            String ln = qs.containsKey("name") ? qs.get("name") : "";
            byte[] ldata = LinkMedia.read(lk, lh, ln);
            if (ldata == null || ldata.length == 0) {
                // 媒体目录里没有：按 hash / 文件名回原始位置找（老消息、刚发出的都走这里）
                String alt = LinkSession.pathOfHash(lh);
                if (alt.length() == 0) alt = LinkSession.pathOfName(ln);
                if (alt.length() > 0) {
                    java.io.File af = new java.io.File(alt);
                    if (af.exists()) {
                        ldata = new byte[(int) af.length()];
                        java.io.FileInputStream fin = new java.io.FileInputStream(af);
                        int off2 = 0;
                        while (off2 < ldata.length) {
                            int r2 = fin.read(ldata, off2, ldata.length - off2);
                            if (r2 <= 0) break;
                            off2 += r2;
                        }
                        fin.close();
                    }
                }
            }
            if (ldata == null || ldata.length == 0) {
                writeJson(sock, 404, "{\"ok\":false,\"error\":\"本地没有这份文件\"}");
            } else {
                writeFileBytes(sock, ldata, mimeOfName(ln));
            }
        } else if ("/sync".equals(path)) {
            writeJson(sock, 200, amooSync(ctx, qs.containsKey("key") ? qs.get("key") : "", intOf(qs, "since", 0)).toString());
        } else if ("/amoo-meta".equals(path)) {
            String k = qs.containsKey("key") ? qs.get("key") : "";
            if (k.length() == 0) {
                writeJson(sock, 400, "{\"ok\":false,\"error\":\"缺少 key\"}");
                return;
            }
            if (qs.containsKey("pinned")) {
                AmooMeta.put(ctx, k, "pinned", "1".equals(qs.get("pinned")));
            }
            if (qs.containsKey("alias")) {
                AmooMeta.put(ctx, k, "alias", qs.get("alias"));
            }
            if (qs.containsKey("hidden")) {
                AmooMeta.put(ctx, k, "hidden", "1".equals(qs.get("hidden")));
            }
            // 补标记：老版本留下的、其实是电脑发起的会话，让电脑端把 key 报过来
            if (qs.containsKey("pcOwned")) {
                if ("1".equals(qs.get("pcOwned"))) AmooMeta.markPcOwned(ctx, k);
                else AmooMeta.put(ctx, k, "pcOwned", false);
            }
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("pinned", AmooMeta.pinned(ctx, k));
            ok.put("alias", AmooMeta.alias(ctx, k));
            ok.put("hidden", AmooMeta.hidden(ctx, k));
            ok.put("pcOwned", AmooMeta.pcOwned(ctx, k));
            writeJson(sock, 200, ok.toString());
            invalidateTasks();
            App.fireMetaChanged();
        } else if ("/gw-history".equals(path)) {
            JSONObject pr = new JSONObject();
            String k = qs.containsKey("key") ? qs.get("key") : "";
            pr.put("sessionKey", k);
            pr.put("sessionId", k);
            pr.put("limit", intOf(qs, "limit", 60));
            writeJson(sock, 200, OpenClawClient.call(ctx, "chat.history", pr, 12000).toString());
        } else if ("/gw-stream".equals(path)) {
            String k2 = qs.containsKey("key") ? qs.get("key") : "";
            writeJson(sock, 200, OpenClawClient.stream(k2, 4000).toString());
        } else if ("/gw-token".equals(path)) {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", true);
                o.put("token", OpenClawClient.token(ctx));
            } catch (Throwable e) {
                try { o.put("ok", false); o.put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
            }
            writeJson(sock, 200, o.toString());
        } else if ("/gw-send".equals(path)) {
            JSONObject body = new JSONObject(readBody(in, head));
            String k = body.optString("key", "");
            String tx = body.optString("text", "");
            // 默认走后台：不抢手机屏幕，消息秒到会话；要面板自己发才传 mode=auto
            String mode = body.optString("mode", "bus");
            String src = body.optString("src", "phone");
            // 只有电脑「新建」的会话才标成电脑发起：往用户自己的任务里发消息不能改它的归属，
            // 否则一条电脑消息就把整个会话从手机列表里藏掉了
            if ("pc".equals(src) && k.length() > 0 && body.optBoolean("newSession", false)) {
                AmooMeta.markPcOwned(ctx, k);
            }
            String title = body.optString("title", "");
            if (title.length() == 0) title = titleOfKey(ctx, k);
            JSONObject out = null;
            String uiErr = "";
            String[] ui_err_holder = new String[]{""};
            // 优先从 Amoo 面板本身发出去：面板自己发的消息它自己一定会显示
            if (!"bus".equals(mode) && title.length() > 0) {
                String r = AmooUi.send(ctx, title, tx);
                // 面板说发了不算数，回会话里核对一遍，真的进去了才认
                if (r != null && r.startsWith("已发送") && !historyHasText(ctx, k, tx)) {
                    r = null;
                    ui_err_holder[0] = "面板那边没真正发出去";
                }
                if (r != null && r.startsWith("已发送")) {
                    out = new JSONObject();
                    out.put("ok", true);
                    out.put("method", "panel");
                    out.put("result", r);
                    JSONObject pl = new JSONObject();
                    pl.put("status", "sent");
                    pl.put("via", "panel");
                    out.put("payload", pl);
                } else {
                    uiErr = ui_err_holder[0].length() > 0 ? ui_err_holder[0] : (r == null ? "面板发送失败" : r);
                }
            }
            if (out == null) {
                // 电脑端发来的消息：和手机端走同一套判定——
                // 这一轮没在跑就直接发，在跑才排队（之前这里无条件排队，白白慢 1 秒多）
                out = AmooQueue.fastSend(ctx, k, tx, src);
                if (uiErr.length() > 0) out.put("uiError", uiErr);
            }
            writeJson(sock, 200, out.toString());
        } else if ("/amoo-usage".equals(path)) {
            writeJson(sock, 200, amooUsage(ctx, intOf(qs, "limit", 40)).toString());
        } else if ("/amoo-queue".equals(path)) {
            // 电脑端看排队中的消息
            String qk = qs.containsKey("key") ? qs.get("key") : "";
            writeJson(sock, 200, AmooQueue.stateOf(qk).toString());
        } else if ("/amoo-queue-cancel".equals(path)) {
            JSONObject o = new JSONObject();
            boolean done = AmooQueue.cancel(qs.containsKey("key") ? qs.get("key") : "",
                    qs.containsKey("id") ? qs.get("id") : "");
            o.put("ok", done);
            if (!done) o.put("error", "这条已经发出去了");
            writeJson(sock, 200, o.toString());
        } else if ("/amoo-abort".equals(path)) {
            // 中止这个会话正在跑的这一轮（发错了、不想让它继续跑）
            String k = qs.containsKey("key") ? qs.get("key") : "";
            writeJson(sock, 200, amooAbort(ctx, k).toString());
        } else if ("/amoo-delete".equals(path)) {
            // 真删：连 Amoo 那边的会话一起删掉
            String k = qs.containsKey("key") ? qs.get("key") : "";
            writeJson(sock, 200, amooDelete(ctx, k).toString());
        } else if ("/notifs".equals(path)) {
            // 通知列表：电脑端拿来展示和直接回复
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("items", Notifs.list(intOf(qs, "limit", 50)));
            o.put("listener", Notifs.ready());
            writeJson(sock, 200, o.toString());
        } else if ("/notif-reply".equals(path)) {
            JSONObject body = new JSONObject(readBody(in, head));
            writeJson(sock, 200, Notifs.reply(body.optString("key", ""), body.optString("text", "")).toString());
        } else if ("/sms-send".equals(path)) {
            JSONObject body = new JSONObject(readBody(in, head));
            writeJson(sock, 200, sendSms(ctx, body.optString("to", ""), body.optString("text", "")).toString());
        } else if ("/link2-reset".equals(path)) {
            // 电脑端发现两边对不上号：把这条会话的本地副本清掉，下次重拉就是 Amoo 的原样
            String lk = qs.containsKey("key") ? qs.get("key") : "";
            boolean lok = lk.length() > 0;
            if (lok) LinkSession.store().purge(lk);
            JSONObject lo = new JSONObject();
            lo.put("ok", lok);
            if (!lok) lo.put("error", "缺少 key");
            writeJson(sock, 200, lo.toString());
        } else if ("/amoo-tasks".equals(path)) {
            writeJson(sock, 200, AmooSessions.json(ctx).toString());
        } else if ("/thumb".equals(path)) {
            sendThumb(ctx, sock, qs.get("id"));
        } else if ("/fs-del".equals(path)) {
            writeJson(sock, 200, fsDelete(qs.get("path")).toString());
        } else if ("/fs-copy".equals(path)) {
            writeJson(sock, 200, fsTransfer(qs.get("from"), qs.get("to"), false).toString());
        } else if ("/fs-move".equals(path)) {
            writeJson(sock, 200, fsTransfer(qs.get("from"), qs.get("to"), true).toString());
        } else if ("/fs-zip".equals(path)) {
            sendZip(sock, qs.get("path"), qs.get("name"));
        } else if ("/file".equals(path)) {
            sendFile(ctx, sock, qs.get("path"));
        } else if ("/media-file".equals(path)) {
            sendMediaFile(ctx, sock, qs.get("id"));
        } else {
            writeJson(sock, 404, "{\"ok\":false,\"error\":\"没有这个接口\"}");
        }
    }

    /* ---------------- 各接口 ---------------- */

    /** 系统里有没有把「通知使用权」给到本应用 */
    private static boolean notificationAccessOn(Context ctx) {
        try {
            String flat = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), "enabled_notification_listeners");
            if (flat == null) return false;
            return flat.toLowerCase().contains(ctx.getPackageName().toLowerCase());
        } catch (Throwable e) {
            return false;
        }
    }

    /** 给中转通道用的入口 */
    public static JSONObject pingInfo(Context ctx) {
        return pingJson(ctx);
    }

    private static JSONObject pingJson(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("name", Prefs.device(ctx));
            o.put("room", Prefs.room(ctx));
            o.put("port", PORT);
            o.put("model", Build.MODEL);
            o.put("android", Build.VERSION.RELEASE);
            o.put("ts", System.currentTimeMillis());
            JSONArray caps = new JSONArray();
            caps.put("media");
            caps.put("files");
            caps.put("sms");
            caps.put("calls");
            caps.put("contacts");
            caps.put("tasks");
            caps.put("run");
            o.put("caps", caps);
            o.put("a11y", A11yService.ready());
        try {
            String raw = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            o.put("a11yRaw", raw == null ? "" : (raw.length() > 300 ? raw.substring(0, 300) : raw));
        } catch (Throwable e) {
            o.put("a11yRaw", "读取失败");
        }
        // 系统无障碍管理器眼里的真实状态：我们到底在不在「已启用」清单里
        try {
            android.view.accessibility.AccessibilityManager am =
                    (android.view.accessibility.AccessibilityManager)
                            ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            StringBuilder sb = new StringBuilder();
            java.util.List<android.accessibilityservice.AccessibilityServiceInfo> list =
                    am.getEnabledAccessibilityServiceList(
                            android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            for (int i = 0; i < list.size(); i++) {
                android.content.pm.ResolveInfo ri = list.get(i).getResolveInfo();
                if (ri != null && ri.serviceInfo != null) {
                    sb.append(ri.serviceInfo.packageName).append('/')
                      .append(ri.serviceInfo.name).append(',');
                }
            }
            o.put("a11yManagerOn", am.isEnabled());
            o.put("a11yEnabledList", sb.toString());
        } catch (Throwable e) {
            o.put("a11yEnabledList", "读取失败：" + e.getMessage());
        }
        o.put("proxy", proxyOk);
            o.put("addr", Lan.ip(ctx) + ":" + PORT);
            o.put("ip", Lan.ip(ctx));
            try {
                android.content.IntentFilter f = new android.content.IntentFilter(
                        android.content.Intent.ACTION_BATTERY_CHANGED);
                android.content.Intent bi = ctx.registerReceiver(null, f);
                if (bi != null) {
                    int lv = bi.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
                    int sc = bi.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1);
                    int st = bi.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
                    if (lv >= 0 && sc > 0) {
                        o.put("battery", lv * 100 / sc);
                        o.put("charging", st == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                                || st == android.os.BatteryManager.BATTERY_STATUS_FULL);
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                java.io.File d = android.os.Environment.getDataDirectory();
                android.os.StatFs st2 = new android.os.StatFs(d.getPath());
                long total = st2.getBlockCountLong() * st2.getBlockSizeLong();
                long free = st2.getAvailableBlocksLong() * st2.getBlockSizeLong();
                o.put("storageTotal", total);
                o.put("storageFree", free);
            } catch (Throwable ignored) {
            }
        } catch (Exception ignored) {}
        return o;
    }

    /** Amoo 会话（任务）列表：直接问 OpenClaw 网关，不读界面 */
    private static void dumpNode(android.view.accessibility.AccessibilityNodeInfo n, StringBuilder sb, int depth) {
        if (n == null || depth > 30 || sb.length() > 40000) return;
        String t = n.getText() == null ? "" : n.getText().toString().replace("\n", " ");
        String d = n.getContentDescription() == null ? "" : n.getContentDescription().toString().replace("\n", " ");
        android.graphics.Rect r = new android.graphics.Rect();
        n.getBoundsInScreen(r);
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(n.getClassName() == null ? "?" : n.getClassName().toString());
        sb.append(" t=[").append(t.length() > 40 ? t.substring(0, 40) : t).append("]");
        sb.append(" d=[").append(d.length() > 40 ? d.substring(0, 40) : d).append("]");
        sb.append(" clk=").append(n.isClickable() ? 1 : 0);
        sb.append(" ed=").append(n.isEditable() ? 1 : 0);
        sb.append(" b=").append(r.left).append(",").append(r.top).append(",").append(r.right).append(",").append(r.bottom);
        sb.append("\n");
        for (int i = 0; i < n.getChildCount(); i++) dumpNode(n.getChild(i), sb, depth + 1);
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else if (c == '\t') b.append("\\t");
            else b.append(c);
        }
        return b.toString();
    }

    /** 核对：这句话是不是真的进了会话 */
    private static boolean historyHasText(Context ctx, String key, String text) {
        if (key == null || key.length() == 0 || text == null || text.length() == 0) return false;
        String probe = text.trim();
        if (probe.length() > 10) probe = probe.substring(0, 10);
        try {
            Thread.sleep(1500);
        } catch (InterruptedException ignored) {
        }
        try {
            JSONObject pr = new JSONObject();
            pr.put("sessionKey", key);
            pr.put("sessionId", key);
            pr.put("limit", 8);
            JSONObject r = OpenClawClient.call(ctx, "chat.history", pr, 15000);
            JSONObject pl = r.optJSONObject("payload");
            JSONArray msgs = pl == null ? null : pl.optJSONArray("messages");
            if (msgs == null) return false;
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                String t = m.optString("text", "");
                if (t != null && t.indexOf(probe) >= 0) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 按会话 key 找到它在 Amoo 面板上的标题，用来让面板自己把消息发出去 */
    private static String titleOfKey(Context ctx, String key) {
        if (key == null || key.length() == 0) return "";
        try {
            JSONObject params = new JSONObject();
            params.put("limit", 300);
            JSONObject r = OpenClawClient.call(ctx, "sessions.list", params, 15000);
            JSONObject pl = r.optJSONObject("payload");
            JSONArray rows = pl == null ? null : pl.optJSONArray("sessions");
            if (rows == null) return "";
            for (int i = 0; i < rows.length(); i++) {
                JSONObject o = rows.optJSONObject(i);
                if (o == null) continue;
                if (key.equals(o.optString("key", ""))) return o.optString("title", "");
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /* ---------- Amoo token 用量 ---------- */

    private static JSONObject usageAgg = null;
    private static long usageAggAt = 0;
    private static volatile boolean usageBusy = false;
    // key -> {updatedAt, input, output, total, cacheRead}
    private static final java.util.HashMap<String, long[]> usageCache = new java.util.HashMap<String, long[]>();

    /** 用量汇总：先返回上一次算好的，后台再慢慢刷新，不卡界面 */
    private static boolean usageLoaded = false;
    private static java.io.File usageFile(Context c) {
        return new java.io.File(c.getFilesDir(), "amoo-usage.json");
    }
    private static synchronized void loadUsageCache(Context c) {
        if (usageLoaded) return;
        usageLoaded = true;
        try {
            java.io.File f = usageFile(c);
            if (!f.exists()) return;
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            in.read(b);
            in.close();
            JSONObject all = new JSONObject(new String(b, "UTF-8"));
            for (java.util.Iterator<String> it = all.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONArray a = all.optJSONArray(k);
                if (a == null || a.length() < 9) continue;
                long[] v = new long[9];
                for (int i = 0; i < 9; i++) v[i] = a.optLong(i, 0);
                usageCache.put(k, v);
            }
        } catch (Throwable ignored) {
        }
    }
    private static synchronized void saveUsageCache(Context c) {
        try {
            JSONObject all = new JSONObject();
            for (java.util.Map.Entry<String, long[]> e : usageCache.entrySet()) {
                long[] v = e.getValue();
                JSONArray a = new JSONArray();
                for (int i = 0; i < v.length; i++) a.put(v[i]);
                all.put(e.getKey(), a);
            }
            java.io.File f = usageFile(c);
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(all.toString().getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
        }
    }

    public static JSONObject amooUsage(Context ctx, int limit) {
        JSONObject out = null;
        synchronized (LocalServer.class) {
            out = usageAgg;
        }
        if (out == null) {
            out = new JSONObject();
            try {
                out.put("ok", true);
                out.put("loading", true);
                out.put("input", 0);
                out.put("output", 0);
                out.put("total", 0);
                out.put("sessions", 0);
            } catch (Exception ignored) {
            }
        }
        boolean start = false;
        synchronized (LocalServer.class) {
            if (!usageBusy && (usageAgg == null || System.currentTimeMillis() - usageAggAt > 30000)) {
                usageBusy = true;
                start = true;
            }
        }
        if (start) {
            final Context app = ctx.getApplicationContext();
            final int lim = limit <= 0 ? 2000 : Math.min(limit, 2000);
            Thread th = new Thread(new Runnable() {
                public void run() {
                    try {
                        computeUsage(app, lim);
                    } catch (Throwable ignored) {
                    } finally {
                        usageBusy = false;
                    }
                }
            }, "amoo-usage");
            th.setDaemon(true);
            th.start();
        }
        return out;
    }

    private static void computeUsage(Context ctx, int limit) {
        loadUsageCache(ctx);
        long begin = System.currentTimeMillis();
        long in = 0, outTok = 0, total = 0, cacheRead = 0;
        long mIn = 0, mOut = 0, mTotal = 0;
        int counted = 0;
        int totalSessions = 0;
        try {
            JSONObject pr = new JSONObject();
            pr.put("limit", limit);
            JSONObject r = OpenClawClient.call(ctx, "sessions.list", pr, 20000);
            JSONObject pl = r.optJSONObject("payload");
            JSONArray rows = pl == null ? null : pl.optJSONArray("sessions");
            if (rows == null) return;
            totalSessions = rows.length();
            for (int i = 0; i < rows.length() && i < limit; i++) {
                if (System.currentTimeMillis() - begin > 90000) break;
                JSONObject s0 = rows.optJSONObject(i);
                if (s0 == null) continue;
                String key = s0.optString("key", "");
                if (key.length() == 0) continue;
                long up = s0.optLong("updatedAt", 0);
                long[] cached = null;
                synchronized (LocalServer.class) {
                    cached = usageCache.get(key);
                }
                long[] v = null;
                if (cached != null && cached[0] == up) {
                    v = cached;
                } else {
                    v = new long[]{up, 0, 0, 0, 0, 0, 0, 0, 0};
                    JSONObject hp = new JSONObject();
                    hp.put("sessionKey", key);
                    hp.put("sessionId", key);
                    JSONObject h = OpenClawClient.call(ctx, "chat.usage", hp, 30000);
                    JSONObject upl = h.optJSONObject("payload");
                    if (upl != null) {
                        v[1] = upl.optLong("input", 0);
                        v[2] = upl.optLong("output", 0);
                        v[3] = upl.optLong("total", 0);
                        v[4] = upl.optLong("cacheRead", 0);
                        v = new long[]{up, v[1], v[2], v[3], v[4],
                                upl.optLong("monthInput", 0), upl.optLong("monthOutput", 0),
                                upl.optLong("monthTotal", 0)};
                    }
                    synchronized (LocalServer.class) {
                        usageCache.put(key, v);
                    }
                }
                in += v[1];
                outTok += v[2];
                total += v[3];
                cacheRead += v[4];
                if (v.length > 7) {
                    mIn += v[5];
                    mOut += v[6];
                    mTotal += v[7];
                }
                counted++;
            }
        } catch (Throwable ignored) {
        } finally {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", true);
                o.put("input", in);
                o.put("output", outTok);
                o.put("total", total > 0 ? total : in + outTok);
                o.put("cacheRead", cacheRead);
                o.put("monthInput", mIn);
                o.put("monthOutput", mOut);
                o.put("monthTotal", mTotal);
                o.put("sessions", counted);
                o.put("sessionsTotal", totalSessions);
                o.put("partial", totalSessions > 0 && counted < totalSessions);
                o.put("ts", System.currentTimeMillis());
            } catch (Exception ignored) {
            }
            synchronized (LocalServer.class) {
                usageAgg = o;
                usageAggAt = System.currentTimeMillis();
            }
            saveUsageCache(ctx);
        }
    }

    /** 置顶/改名/隐藏：内网直连和中转共用 */
    public static JSONObject amooMeta(Context ctx, String key, Boolean pinned, String alias, Boolean hidden) {
        JSONObject out = new JSONObject();
        try {
            if (key == null || key.length() == 0) {
                out.put("ok", false);
                out.put("error", "缺少 key");
                return out;
            }
            if (pinned != null) AmooMeta.put(ctx, key, "pinned", pinned);
            if (alias != null) AmooMeta.put(ctx, key, "alias", alias);
            if (hidden != null) AmooMeta.put(ctx, key, "hidden", hidden);
            out.put("ok", true);
            out.put("pinned", AmooMeta.pinned(ctx, key));
            out.put("alias", AmooMeta.alias(ctx, key));
            out.put("hidden", AmooMeta.hidden(ctx, key));
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 直接把一句话发进某个 Amoo 会话（不抢屏幕），中转通道也走这里 */
    // 中转传文件：电脑端把图分片推过来，这里按片写盘
    private static final java.util.HashMap<String, ByteArrayOutputStream> fileBufs =
            new java.util.HashMap<String, ByteArrayOutputStream>();
    private static final java.util.HashMap<String, Integer> fileGot =
            new java.util.HashMap<String, Integer>();

    /** 收一片；最后一片时落盘，返回文件绝对路径 */
    public static String fileChunkPut(String name, int idx, int total, String b64) {
        try {
            String safe = name == null ? "" : name.replace("/", "_").replace("\\", "_");
            if (safe.length() == 0) safe = "file-" + System.currentTimeMillis();
            ByteArrayOutputStream buf;
            synchronized (fileBufs) {
                buf = fileBufs.get(safe);
                if (buf == null || idx == 0) {
                    buf = new ByteArrayOutputStream();
                    fileBufs.put(safe, buf);
                    fileGot.put(safe, 0);
                }
            }
            byte[] part = android.util.Base64.decode(b64 == null ? "" : b64, android.util.Base64.NO_WRAP);
            buf.write(part);
            synchronized (fileBufs) {
                Integer n = fileGot.get(safe);
                fileGot.put(safe, (n == null ? 0 : n) + 1);
            }
            if (idx + 1 >= total) {
                File dir = new File("/storage/emulated/0/StepLink");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, safe);
                java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                buf.writeTo(fo);
                fo.close();
                synchronized (fileBufs) {
                    fileBufs.remove(safe);
                    fileGot.remove(safe);
                }
                return f.getAbsolutePath();
            }
            return "";
        } catch (Throwable e) {
            return null;
        }
    }

    /** 取一片（电脑端要原图时用） */
    public static JSONObject fileChunkGet(String path, int idx, int chunk) {
        JSONObject o = new JSONObject();
        try {
            File f = new File(path);
            if (!f.exists() || !f.canRead()) {
                o.put("ok", false);
                o.put("error", "文件不存在");
                return o;
            }
            if (chunk <= 0) chunk = 96 * 1024;
            long total = f.length();
            long off = (long) idx * chunk;
            FileInputStream fi = new FileInputStream(f);
            long skip = off;
            while (skip > 0) {
                long sk = fi.skip(skip);
                if (sk <= 0) break;
                skip -= sk;
            }
            byte[] buf = new byte[chunk];
            int n = 0;
            int r;
            while (n < chunk && (r = fi.read(buf, n, chunk - n)) > 0) n += r;
            fi.close();
            o.put("ok", true);
            o.put("size", total);
            o.put("chunk", chunk);
            o.put("data", android.util.Base64.encodeToString(
                    n == chunk ? buf : java.util.Arrays.copyOf(buf, n), android.util.Base64.NO_WRAP));
            o.put("done", off + n >= total);
        } catch (Throwable e) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    /**
     * 取一片媒体（按 kind/hash/name，外网走中转拉原图时用）。
     * 和 fileChunkGet 一样按 96KB 切片，电脑端拼起来落盘。
     */
    public static JSONObject mediaChunkGet(String kind, String hash, String name, int idx, int chunk) {
        JSONObject o = new JSONObject();
        try {
            java.io.File f = LinkMedia.fileOf(kind, hash, name);
            byte[] data = LinkMedia.read(kind, hash, name);
            if (data == null || data.length == 0) {
                // 媒体目录里没有：按 hash / 文件名回原始位置找
                String alt = LinkSession.pathOfHash(hash);
                if (alt.length() == 0) alt = LinkSession.pathOfName(name);
                if (alt.length() > 0) {
                    java.io.File af = new java.io.File(alt);
                    if (af.exists() && af.canRead() && af.length() > 0) {
                        data = new byte[(int) af.length()];
                        java.io.FileInputStream fin = new java.io.FileInputStream(af);
                        int off0 = 0;
                        while (off0 < data.length) {
                            int r0 = fin.read(data, off0, data.length - off0);
                            if (r0 <= 0) break;
                            off0 += r0;
                        }
                        fin.close();
                    }
                }
            }
            if (data == null || data.length == 0) {
                o.put("ok", false);
                o.put("error", "没有这份文件");
                return o;
            }
            if (chunk <= 0) chunk = 96 * 1024;
            int off = idx * chunk;
            if (off < 0) off = 0;
            if (off >= data.length && data.length > 0) {
                o.put("ok", false);
                o.put("error", "超出范围");
                return o;
            }
            int end = Math.min(off + chunk, data.length);
            o.put("ok", true);
            o.put("size", data.length);
            o.put("chunk", chunk);
            o.put("data", android.util.Base64.encodeToString(
                    java.util.Arrays.copyOfRange(data, off, end), android.util.Base64.NO_WRAP));
            o.put("done", end >= data.length);
            if (f != null) o.put("path", f.getAbsolutePath());
            return o;
        } catch (Throwable e) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    /** 给中转通道用的发短信入口 */
    public static JSONObject smsSendStatic(Context ctx, String to, String text) {
        return sendSms(ctx, to, text);
    }

    /** 发短信：电脑端直接发，不用碰手机 */
    private static JSONObject sendSms(Context ctx, String to, String text) {
        JSONObject out = new JSONObject();
        try {
            String num = to == null ? "" : to.trim();
            String body = text == null ? "" : text.trim();
            if (num.length() == 0 || body.length() == 0) {
                out.put("ok", false);
                out.put("error", "收件人或内容为空");
                return out;
            }
            if (ctx.checkSelfPermission(android.Manifest.permission.SEND_SMS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                out.put("ok", false);
                out.put("error", "还没拿到发短信权限，去手机的应用权限里给 StepLink 打开");
                return out;
            }
            android.telephony.SmsManager sm = android.telephony.SmsManager.getDefault();
            sm.sendTextMessage(num, null, body, null, null);
            out.put("ok", true);
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 删除会话：Amoo 那边的会话真删掉，本地缓存一起清 */
    public static JSONObject amooDelete(Context ctx, String key) {
        JSONObject out = new JSONObject();
        try {
            if (key == null || key.trim().length() == 0) {
                out.put("ok", false);
                out.put("error", "缺少会话 key");
                return out;
            }
            JSONObject pr = new JSONObject();
            pr.put("sessionKey", key);
            pr.put("sessionId", key);
            pr.put("deleteFromDisk", true);
            JSONObject r = OpenClawClient.call(ctx, "sessions.delete", pr, 20000);
            boolean ok = r.optBoolean("ok", false);
            out.put("ok", ok);
            if (!ok) out.put("error", r.optString("error", "删除失败"));
            if (ok) {
                try { AmooQueue.clear(key); } catch (Throwable ignored) {}
                try { WsServer.dropKey(key); } catch (Throwable ignored) {}
            }
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 某个会话排队中的消息（内网、中转都走这里） */
    public static org.json.JSONArray amooQueueList(String key) {
        return AmooQueue.list(key);
    }

    /** 中止某个会话正在跑的这一轮，并清掉该会话的排队 */
    public static JSONObject amooAbort(Context ctx, String key) {
        JSONObject out = new JSONObject();
        try {
            JSONObject pr = new JSONObject();
            pr.put("sessionKey", key);
            pr.put("sessionId", key);
            JSONObject r = OpenClawClient.call(ctx, "chat.abort", pr, 25000);
            JSONObject pl = r.optJSONObject("payload");
            boolean aborted = r.optBoolean("ok", false);
            out.put("ok", aborted);
            if (pl != null) out.put("aborted", pl.optBoolean("aborted", false));
            if (!aborted) out.put("error", r.optString("error", "中止失败"));
            else AmooQueue.releaseNow(key);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    public static JSONObject amooSend(Context ctx, String key, String text, String src) {
        JSONObject out = new JSONObject();
        try {
            JSONObject pr = new JSONObject();
            pr.put("sessionId", key);
            pr.put("sessionKey", key);
            pr.put("text", text);
            pr.put("src", src == null || src.length() == 0 ? "phone" : src);
            // 前缀决定这条消息算谁发的：slc=电脑，slp=手机
            pr.put("idempotencyKey", ("pc".equals(src) ? "slc-" : "slp-")
                    + System.currentTimeMillis() + "-" + (int) (Math.random() * 10000));
            String s2 = src == null || src.length() == 0 ? "phone" : src;
            JSONObject r = AmooQueue.fastSend(ctx, key, text, s2);
            out = new JSONObject();
            out.put("ok", r.optBoolean("ok", false));
            out.put("method", r.optBoolean("direct", false) ? "direct" : "queue");
            if (r.has("why")) out.put("why", r.optString("why", ""));
            if (!r.optBoolean("ok", false)) out.put("error", r.optString("error", ""));
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** Amoo 会话增量：内网直连和走中转都调这一个 */
    public static JSONObject amooSync(Context ctx, String key, int since) {
        JSONObject out = new JSONObject();
        try {
            JSONObject pr = new JSONObject();
            pr.put("sessionKey", key);
            pr.put("sessionId", key);
            pr.put("since", since);
            JSONObject r = OpenClawClient.call(ctx, "chat.sync", pr, 15000);
            boolean ok = r.optBoolean("ok", false);
            JSONObject pl = r.optJSONObject("payload");
            out.put("ok", ok);
            JSONArray msgs = pl == null ? null : pl.optJSONArray("messages");
            out.put("messages", msgs == null ? new JSONArray() : msgs);
            out.put("seq", pl == null ? 0 : pl.optInt("seq", 0));
            if (!ok) out.put("error", r.optString("error", "读不到对话"));
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("messages", new JSONArray());
                out.put("seq", 0);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** Amoo 整段历史：走中转时用 */
    public static JSONObject amooHistory(Context ctx, String key, int limit) {
        JSONObject out = new JSONObject();
        try {
            JSONObject pr = new JSONObject();
            pr.put("sessionKey", key);
            pr.put("sessionId", key);
            pr.put("limit", limit <= 0 ? 80 : limit);
            JSONObject r = OpenClawClient.call(ctx, "chat.history", pr, 20000);
            boolean ok = r.optBoolean("ok", false);
            JSONObject pl = r.optJSONObject("payload");
            JSONArray msgs = pl == null ? null : pl.optJSONArray("messages");
            out.put("ok", ok);
            out.put("messages", msgs == null ? new JSONArray() : msgs);
            if (!ok) out.put("error", r.optString("error", "读不到对话"));
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("messages", new JSONArray());
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 给中转通道用的任务/会话清单 */
    public static JSONObject amooTasks(Context ctx, int limit) {
        return gwTasks(ctx, limit);
    }

    private static JSONArray ownCache;
    private static long ownCacheAt = 0;

    /** 本地任务清单：1 秒内复用，推送线程每秒来一次不会一直读盘 */
    private static JSONArray ownTasks(Context ctx) {
        synchronized (GW_LOCK) {
            long now = System.currentTimeMillis();
            if (ownCache != null && (now - ownCacheAt) < 1000) return ownCache;
            JSONArray a = TaskStore.list(ctx);
            ownCache = a;
            ownCacheAt = now;
            return a;
        }
    }

    /**
     * 电脑端看到的任务列表 = 手机本地任务 + Amoo 会话，这里拼成一份再进变更日志，
     * 否则只比会话会把本地任务误当成「被删掉」。
     */
    private static JSONArray mergedTaskList(Context ctx, JSONArray amoo) {
        JSONArray merged = new JSONArray();
        java.util.HashSet<String> have = new java.util.HashSet<String>();
        try {
            JSONArray own = ownTasks(ctx);
            for (int i = 0; i < own.length(); i++) {
                JSONObject t = own.optJSONObject(i);
                if (t == null) continue;
                String id = t.optString("id", "");
                if (id.length() == 0 || have.contains(id)) continue;
                have.add(id);
                merged.put(t);
            }
        } catch (Throwable ignored) {
        }
        if (amoo != null) {
            for (int i = 0; i < amoo.length(); i++) {
                JSONObject it = amoo.optJSONObject(i);
                if (it == null) continue;
                String id = it.optString("id", "");
                if (id.length() == 0 || have.contains(id)) continue;
                have.add(id);
                merged.put(it);
            }
        }
        return merged;
    }

    /**
     * 会话增量：把这次拉到的完整快照记进变更日志，再按 since 取增量。
     * 第一次来（since<=0）或对方游标太旧（事件已被裁掉）时，reset=true 并直接带回整份列表，
     * 省掉「先全量再对齐游标」的第二次往返。
     */
    public static JSONObject gwSync(Context ctx, int since, int limit) {
        JSONObject out = new JSONObject();
        try {
            if (limit < 500) limit = 500;
            JSONObject snap = gwTasks(ctx, limit);
            if (!snap.optBoolean("ok", false)) return snap;
            JSONArray items = mergedTaskList(ctx, snap.optJSONArray("items"));
            SyncLog.diff(ctx, items);
            JSONObject st = SyncLog.since(ctx, since);
            out.put("ok", true);
            out.put("seq", st.optInt("seq", 0));
            out.put("oldest", st.optInt("oldest", 0));
            out.put("reset", st.optBoolean("reset", false));
            out.put("events", st.optJSONArray("events") == null ? new JSONArray() : st.optJSONArray("events"));
            out.put("total", snap.optInt("total", 0));
            if (st.optBoolean("reset", false)) {
                out.put("items", items == null ? new JSONArray() : items);
            }
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static final Object GW_LOCK = new Object();
    private static JSONObject gwCache;
    private static long gwCacheAt = 0;
    private static int gwCacheLimit = -1;

    /** 本地改了置顶/改名/隐藏就立刻作废，别让缓存拖住 */
    public static void invalidateTasks() {
        synchronized (GW_LOCK) {
            gwCache = null;
            gwCacheAt = 0;
            gwCacheLimit = -1;
            ownCache = null;
            ownCacheAt = 0;
        }
    }

    /**
     * 会话清单带缓存：WS 推送线程每秒都会来问一次，不能每次都打到 Amoo 网关。
     * 3 秒内复用同一份，本地改动通过 invalidateTasks() 立刻失效。
     */
    public static JSONObject gwTasks(Context ctx, int limit) {
        synchronized (GW_LOCK) {
            long now = System.currentTimeMillis();
            if (gwCache != null && gwCacheLimit == limit && (now - gwCacheAt) < 3000) {
                return gwCache;
            }
            JSONObject r = gwTasksRaw(ctx, limit);
            if (r.optBoolean("ok", false)) {
                gwCache = r;
                gwCacheAt = now;
                gwCacheLimit = limit;
            }
            return r;
        }
    }

    private static JSONObject gwTasksRaw(Context ctx, int limit) {
        JSONObject out = new JSONObject();
        try {
            if (limit <= 0) limit = 500;
            if (limit > 2000) limit = 2000;
            JSONObject pr = new JSONObject();
            pr.put("limit", limit);
            JSONObject r = OpenClawClient.call(ctx, "sessions.list", pr, 12000);
            if (!r.optBoolean("ok")) {
                out.put("ok", false);
                out.put("error", r.optString("error", "连不上 Amoo 网关"));
                return out;
            }
            JSONObject payload = r.optJSONObject("payload");
            JSONArray rows = payload == null ? null : payload.optJSONArray("sessions");
            java.util.ArrayList<JSONObject> keep = new java.util.ArrayList<JSONObject>();
            if (rows != null) {
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject s = rows.optJSONObject(i);
                    if (s == null) continue;
                    String key = s.optString("key", "");
                    if (key.length() == 0) continue;
                    // 手机端隐藏掉的，电脑端也别再列出来
                    if (AmooMeta.hidden(ctx, key)) continue;
                    // 电脑发起的会话只属于那台电脑，手机这边的列表（含对外接口）都不列出
                    if (AmooMeta.pcOwned(ctx, key)) continue;
                    JSONObject o = new JSONObject();
                    o.put("id", "amoo:" + key);
                    o.put("key", key);
                    String al = AmooMeta.alias(ctx, key);
                    String t = al != null ? al.trim() : "";
                    if (t.length() == 0) t = s.optString("title", "");
                    if (t.length() == 0) t = s.optString("displayName", "");
                    if (t.length() == 0) t = s.optString("name", "");
                    if (t.length() == 0) t = "未命名任务";
                    o.put("title", t);
                    o.put("updatedAt", s.optLong("updatedAt", s.optLong("updated_at", 0)));
                    o.put("pinned", AmooMeta.pinned(ctx, key));
                    o.put("status", "pending");
                    o.put("source", "amoo");
                    keep.add(o);
                }
            }
            // 和手机界面一致：置顶在最前，其余按最近更新
            java.util.Collections.sort(keep, new java.util.Comparator<JSONObject>() {
                public int compare(JSONObject a, JSONObject b) {
                    boolean pa = a.optBoolean("pinned", false);
                    boolean pb = b.optBoolean("pinned", false);
                    if (pa != pb) return pa ? -1 : 1;
                    return Long.compare(b.optLong("updatedAt", 0), a.optLong("updatedAt", 0));
                }
            });
            JSONArray items = new JSONArray();
            for (int i = 0; i < keep.size(); i++) items.put(keep.get(i));
            out.put("ok", true);
            out.put("items", items);
            out.put("total", items.length());
            out.put("gateway", r.optString("gateway", ""));
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 任务列表：电脑端「我的手机」读的就是这个 */
    private static JSONObject tasksJson(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("tasks", TaskStore.list(ctx));
            o.put("stats", TaskStore.stats(ctx));
            o.put("device", Prefs.device(ctx));
        } catch (Exception ignored) {}
        return o;
    }

    /**
     * 电脑端在任务详情里说的话，直接在这台手机上执行。
     * 任务只存手机这一份，执行完把结果写回同一条任务，电脑端再拉一次就能看到。
     */
    private static JSONObject runTask(Context ctx, String body) {
        JSONObject out = new JSONObject();
        String id = "";
        String text = "";
        try {
            JSONObject in = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
            id = in.optString("id", "");
            text = in.optString("text", "");
            if (text.length() == 0) text = in.optString("detail", "");
            if (text.length() == 0) text = in.optString("title", "");
        } catch (Exception ignored) {
        }
        String result;
        try {
            if (text.trim().length() == 0) {
                result = "没说要做什么";
            } else if (A11yService.ready() || Exec.commandOf(text.trim()) != null) {
                // 命令不需要无障碍；界面操作才需要
                result = Exec.run(ctx, text);
            } else if (startsWithAction(text)) {
                result = "手机上的执行能力还没打开：请在系统设置 → 无障碍里打开「StepLink 执行」，再发一次";
            } else {
                result = Exec.run(ctx, text);
            }
        } catch (Throwable e) {
            result = "执行出错：" + Exec.shortErr(e);
        }
        try {
            String title = "";
            if (id.length() == 0) title = text.length() > 40 ? text.substring(0, 40) : text;
            TaskStore.upsert(ctx, id, title, result, "done");
            out.put("ok", true);
            out.put("result", result);
            out.put("a11y", A11yService.ready());
            out.put("tasks", TaskStore.list(ctx));
            out.put("stats", TaskStore.stats(ctx));
            out.put("device", Prefs.device(ctx));
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "写回任务失败");
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static boolean startsWithAction(String t) {
        String[] keys = {"打开", "启动", "进入", "运行", "点", "按", "输入", "打字", "填",
                "返回", "后退", "回退", "桌面", "主页", "看看屏幕", "屏幕上有什么", "读屏",
                "上滑", "下滑", "左滑", "右滑"};
        for (String k : keys) {
            if (t.startsWith(k)) return true;
        }
        return false;
    }

    /** 电脑端在手机上新建 / 改状态 / 删除任务 */
    private static JSONObject taskWrite(Context ctx, String body) {
        JSONObject out = new JSONObject();
        try {
            JSONObject in = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
            String op = in.optString("op", "upsert");
            String id = in.optString("id", "");
            if ("delete".equals(op)) {
                if (id.startsWith("amoo:")) {
                    // amoo 来源：会话在本机隐藏 + 让 Amoo 那边一起删，两边数据源一次清干净
                    String key = id.substring(5);
                    JSONObject r = amooDelete(ctx, key);
                    boolean busOk = r.optBoolean("ok", false);
                    AmooMeta.put(ctx, key, "hidden", true);
                    TaskStore.markDeleted(ctx, id);
                    out.put("ok", true);
                    out.put("amooDeleted", busOk);
                    if (!busOk) out.put("warn", r.optString("error", "Amoo 那边没删掉，已在本机隐藏"));
                } else {
                    boolean ok = TaskStore.remove(ctx, id);
                    out.put("ok", ok);
                    if (!ok) out.put("error", "没有这条任务");
                }
            } else if ("edit".equals(op)) {
                boolean ok = false;
                if (in.has("title")) ok = TaskStore.setTitle(ctx, id, in.optString("title", ""));
                if (in.has("pinned")) {
                    boolean on = in.optBoolean("pinned", false);
                    ok = TaskStore.setPinned(ctx, id, on) || ok;
                }
                out.put("ok", ok);
                if (!ok) out.put("error", "没有这条任务");
            } else if ("pin".equals(op)) {
                boolean ok = TaskStore.setPinned(ctx, id, in.optBoolean("pinned", true));
                out.put("ok", ok);
                if (!ok) out.put("error", "没有这条任务");
            } else if ("status".equals(op)) {
                boolean ok = TaskStore.setStatus(ctx, id, in.optString("status", "done"));
                out.put("ok", ok);
                if (!ok) out.put("error", "没有这条任务");
            } else {
                JSONObject t = TaskStore.upsert(ctx, id, in.optString("title", ""),
                        in.optString("detail", ""), in.optString("status", ""));
                out.put("ok", true);
                out.put("task", t);
            }
            out.put("tasks", TaskStore.list(ctx));
            out.put("stats", TaskStore.stats(ctx));
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", "请求格式不对"); } catch (Exception ignored) {}
        }
        return out;
    }

    /** 读请求体（按 Content-Length） */
    private static String readBody(InputStream in, String head) {
        int len = 0;
        for (String line : head.split("\r\n")) {
            int i = line.indexOf(':');
            if (i > 0 && "content-length".equalsIgnoreCase(line.substring(0, i).trim())) {
                try { len = Integer.parseInt(line.substring(i + 1).trim()); } catch (Exception ignored) {}
                break;
            }
        }
        if (len <= 0) return "";
        if (len > 1 << 20) len = 1 << 20;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int got = 0;
            while (got < len) {
                int n = in.read(buf, 0, Math.min(buf.length, len - got));
                if (n <= 0) break;
                bos.write(buf, 0, n);
                got += n;
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static JSONObject mediaJson(Context ctx, int limit, int offset) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        Uri uri = MediaStore.Files.getContentUri("external");
        String[] proj = {
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_ADDED,
                MediaStore.Files.FileColumns.MEDIA_TYPE,
                MediaStore.Files.FileColumns.DATA
        };
        String where = MediaStore.Files.FileColumns.MEDIA_TYPE + " in (" +
                MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE + "," +
                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")";
        Cursor c = null;
        try {
            String order = MediaStore.Files.FileColumns.DATE_ADDED + " DESC";
            if (Build.VERSION.SDK_INT >= 26) {
                // 新版 MediaStore 不认 sortOrder 里的 LIMIT，要用 Bundle 传分页参数
                android.os.Bundle args = new android.os.Bundle();
                args.putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, where);
                args.putString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER, order);
                args.putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, Math.max(1, limit));
                args.putInt(android.content.ContentResolver.QUERY_ARG_OFFSET, Math.max(0, offset));
                try {
                    c = ctx.getContentResolver().query(uri, proj, args, null);
                } catch (Exception ignored) {
                    c = null;
                }
            }
            boolean sqlPaged = c != null;
            if (c == null) {
                // 老系统或 Bundle 查询失败时退回普通查询 + 跳过
                c = ctx.getContentResolver().query(uri, proj, where, null, order);
            }
            if (c != null) {
                int n = 0;
                while (c.moveToNext() && arr.length() < limit) {
                    if (!sqlPaged && n++ < offset) continue;
                    JSONObject o = new JSONObject();
                    long id = c.getLong(0);
                    o.put("id", id);
                    o.put("name", c.getString(1));
                    o.put("mime", c.getString(2));
                    o.put("size", c.getLong(3));
                    o.put("date", c.getLong(4) * 1000L);
                    int type = c.getInt(5);
                    o.put("video", type == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO);
                    o.put("path", c.getString(6));
                    arr.put(o);
                }
            }
            out.put("ok", true);
            out.put("items", arr);
            out.put("total", arr.length());
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "读相册失败：" + e.getMessage());
            } catch (Exception ignored) {}
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    private static JSONObject filesJson(String path) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            String p = (path == null || path.length() == 0) ? "/storage/emulated/0" : path;
            File dir = new File(p);
            out.put("ok", true);
            out.put("path", dir.getAbsolutePath());
            out.put("parent", dir.getParent());
            File[] list = dir.listFiles();
            if (list != null) {
                java.util.Arrays.sort(list, new java.util.Comparator<File>() {
                    public int compare(File a, File b) {
                        if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                        return a.getName().compareToIgnoreCase(b.getName());
                    }
                });
                for (File f : list) {
                    JSONObject o = new JSONObject();
                    o.put("name", f.getName());
                    o.put("path", f.getAbsolutePath());
                    o.put("dir", f.isDirectory());
                    o.put("size", f.isDirectory() ? 0 : f.length());
                    o.put("mtime", f.lastModified());
                    arr.put(o);
                }
            }
            out.put("items", arr);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "读目录失败：" + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    /** 日历：往后 days 天的日程，电脑端「日历」页读的就是这个 */
    private static JSONObject calendarJson(Context ctx, int days) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        Cursor c = null;
        long from = System.currentTimeMillis() - 86400000L;
        long to = from + Math.max(1, days) * 86400000L;
        try {
            Uri uri = Uri.parse("content://com.android.calendar/events");
            String[] proj = {"_id", "title", "dtstart", "dtend", "allDay", "eventLocation", "calendar_id", "description"};
            c = ctx.getContentResolver().query(uri, proj,
                    "dtstart >= ? AND dtstart <= ?", new String[]{String.valueOf(from), String.valueOf(to)},
                    "dtstart ASC");
            if (c != null) {
                while (c.moveToNext()) {
                    JSONObject o = new JSONObject();
                    o.put("id", c.getLong(0));
                    o.put("title", c.getString(1) == null ? "（无标题）" : c.getString(1));
                    o.put("start", c.getLong(2));
                    o.put("end", c.getLong(3));
                    o.put("allDay", c.getInt(4) == 1);
                    o.put("location", c.getString(5) == null ? "" : c.getString(5));
                    o.put("calendarId", c.getLong(6));
                    String desc = c.getString(7);
                    o.put("desc", desc == null ? "" : desc);
                    arr.put(o);
                }
            }
            out.put("ok", true);
            out.put("items", arr);
            out.put("days", days);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "读日历失败（可能没开日历权限）：" + e.getMessage());
                out.put("needPermission", true);
            } catch (Exception ignored) {}
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    /** 电脑端加城市 / 删城市 */
    private static JSONObject weatherCity(Context ctx, String body) {
        JSONObject out = new JSONObject();
        try {
            JSONObject in = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
            String op = in.optString("op", "add");
            String name = in.optString("name", "");
            if ("remove".equals(op)) {
                out = Weather.removeCity(ctx, name);
            } else {
                out = Weather.addCity(ctx, name, in.optDouble("lat", 0), in.optDouble("lon", 0));
            }
            out.put("cities", Weather.savedCities(ctx));
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "请求格式不对");
            } catch (Exception ignored) {}
        }
        return out;
    }

    /** 电脑端点加号新建的日程，直接写进手机日历 */
    private static JSONObject addCalendarEvent(Context ctx, String body) {
        JSONObject out = new JSONObject();
        try {
            JSONObject in = new JSONObject(body == null || body.length() == 0 ? "{}" : body);
            String title = in.optString("title", "").trim();
            long start = in.optLong("start", 0);
            long end = in.optLong("end", 0);
            boolean allDay = in.optBoolean("allDay", false);
            String loc = in.optString("location", "");
            String desc = in.optString("desc", "");
            int remind = in.optInt("remindMinutes", 10);
            String repeat = in.optString("repeat", "").trim();
            if (title.length() == 0) {
                out.put("ok", false); out.put("error", "标题不能为空");
                return out;
            }
            if (start <= 0) {
                out.put("ok", false); out.put("error", "日期不对");
                return out;
            }
            if (end <= start) end = start + 3600000L;
            long calId = writableCalendarId(ctx);
            if (calId <= 0) {
                out.put("ok", false);
                out.put("error", "手机上没有可写入的日历账户，先在系统日历里建一个本地日历");
                return out;
            }
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put("calendar_id", calId);
            cv.put("title", title);
            cv.put("dtstart", start);
            cv.put("dtend", end);
            cv.put("allDay", allDay ? 1 : 0);
            if (loc.length() > 0) cv.put("eventLocation", loc);
            if (desc.length() > 0) cv.put("description", desc);
            cv.put("eventTimezone", java.util.TimeZone.getDefault().getID());
            if (repeat.length() > 0) {
                cv.put("rrule", "FREQ=" + repeat);
                cv.put("duration", "P" + Math.max(1, (end - start) / 1000) + "S");
            }
            Uri u = ctx.getContentResolver().insert(Uri.parse("content://com.android.calendar/events"), cv);
            if (u == null) {
                out.put("ok", false); out.put("error", "写入日历失败");
                return out;
            }
            String evId = u.getLastPathSegment();
            // 提醒
            if (remind >= 0) {
                try {
                    android.content.ContentValues rv = new android.content.ContentValues();
                    rv.put("event_id", Long.parseLong(evId));
                    rv.put("minutes", remind);
                    rv.put("method", 1);          // 通知
                    ctx.getContentResolver().insert(
                            Uri.parse("content://com.android.calendar/reminders"), rv);
                } catch (Exception ignored) {}
            }
            out.put("ok", true);
            out.put("id", evId);
            out.put("calendarId", calId);
            out.put("remindMinutes", remind);
            out.put("repeat", repeat);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "写日历失败（可能没给日历写入权限）：" + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    /** 找一个能写的日历账户 */
    private static long writableCalendarId(Context ctx) {
        Cursor c = null;
        try {
            Uri uri = Uri.parse("content://com.android.calendar/calendars");
            c = ctx.getContentResolver().query(uri, new String[]{"_id", "calendar_access_level", "visible"},
                    null, null, null);
            long best = -1;
            if (c != null) {
                while (c.moveToNext()) {
                    long id = c.getLong(0);
                    int level = c.getInt(1);
                    if (level >= 500) {         // 可以新增事件
                        best = id;
                        break;
                    }
                    if (best < 0) best = id;
                }
            }
            return best;
        } catch (Exception e) {
            return -1;
        } finally {
            if (c != null) c.close();
        }
    }

    /** 按文件头判断类型，返回 .jpg/.png/.gif/.webp/.mp4，认不出返回空 */
    static String sniffExt(File f) {
        try {
            java.io.FileInputStream fi = new java.io.FileInputStream(f);
            byte[] b = new byte[12];
            int n = fi.read(b);
            fi.close();
            if (n >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return ".jpg";
            if (n >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return ".png";
            if (n >= 3 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return ".gif";
            if (n >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                    && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return ".webp";
            if (n >= 2 && b[0] == 'B' && b[1] == 'M') return ".bmp";
            if (n >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
                String brand = new String(b, 8, Math.min(4, n - 8), "UTF-8");
                if (brand.startsWith("heic") || brand.startsWith("heix") || brand.startsWith("mif1")) return ".heic";
                return ".mp4";
            }
            if (n >= 2 && b[0] == 'I' && b[1] == 'I') return ".tiff";
            if (n >= 4 && b[0] == 'M' && b[1] == 'M' && b[2] == 0) return ".tiff";
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 电脑端拖过来的文件，落到手机存储里 */
    private static JSONObject uploadFile(InputStream in, String head, String dirPath, String name) {
        JSONObject out = new JSONObject();
        try {
            String dir = (dirPath == null || dirPath.length() == 0)
                    ? "/storage/emulated/0/StepLink" : dirPath;
            File d = new File(dir);
            if (!d.exists()) d.mkdirs();
            String fn = (name == null || name.length() == 0) ? ("收到-" + System.currentTimeMillis()) : name;
            fn = fn.replace("/", "_").replace("\\", "_");
            File f = new File(d, fn);
            int i = 1;
            while (f.exists()) {
                String base = fn;
                String ext = "";
                int dot = fn.lastIndexOf('.');
                if (dot > 0) {
                    base = fn.substring(0, dot);
                    ext = fn.substring(dot);
                }
                f = new File(d, base + "-" + (i++) + ext);
            }
            long len = contentLength(head);
            OutputStream os = new java.io.BufferedOutputStream(new java.io.FileOutputStream(f));
            byte[] buf = new byte[32 * 1024];
            long got = 0;
            while (got < len) {
                int want = (int) Math.min(buf.length, len - got);
                int n = in.read(buf, 0, want);
                if (n <= 0) break;
                os.write(buf, 0, n);
                got += n;
            }
            os.flush();
            os.close();
            // 名字没有扩展名时，按文件头补一个，不然两端都认不出是图片
            if (f.getName().lastIndexOf('.') <= 0) {
                String ext = sniffExt(f);
                if (ext.length() > 0) {
                    File nf = new File(d, f.getName() + ext);
                    if (!nf.exists() && f.renameTo(nf)) f = nf;
                }
            }
            out.put("ok", got > 0 || len == 0);
            out.put("path", f.getAbsolutePath());
            out.put("name", f.getName());
            out.put("size", got);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "接收文件失败：" + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static long contentLength(String head) {
        for (String line : head.split("\r\n")) {
            int i = line.indexOf(':');
            if (i > 0 && "content-length".equalsIgnoreCase(line.substring(0, i).trim())) {
                try {
                    return Long.parseLong(line.substring(i + 1).trim());
                } catch (Exception ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static JSONObject smsJson(Context ctx, int limit) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    Uri.parse("content://sms"),
                    new String[]{"_id", "address", "body", "date", "type", "read"},
                    null, null, "date DESC");
            if (c != null) {
                while (c.moveToNext() && arr.length() < limit) {
                    JSONObject o = new JSONObject();
                    o.put("id", c.getLong(0));
                    o.put("address", c.getString(1));
                    o.put("body", c.getString(2));
                    o.put("date", c.getLong(3));
                    o.put("type", c.getInt(4));
                    o.put("read", c.getInt(5) == 1);
                    String nm = ContactNames.of(ctx, c.getString(1));
                    if (nm.length() > 0) o.put("name", nm);
                    arr.put(o);
                }
            }
            out.put("ok", true);
            out.put("items", arr);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "读短信失败：" + e.getMessage());
            } catch (Exception ignored) {}
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    private static JSONObject callsJson(Context ctx, int limit) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    CallLog.Calls.CONTENT_URI,
                    new String[]{"_id", "number", "name", "type", "duration", "date"},
                    null, null, "date DESC");
            if (c != null) {
                while (c.moveToNext() && arr.length() < limit) {
                    JSONObject o = new JSONObject();
                    o.put("id", c.getLong(0));
                    o.put("number", c.getString(1));
                    String cn = c.getString(2);
                    if (cn == null || cn.trim().length() == 0) cn = ContactNames.of(ctx, c.getString(1));
                    if (cn != null && cn.trim().length() > 0) o.put("name", cn.trim());
                    o.put("type", c.getInt(3));
                    o.put("duration", c.getLong(4));
                    o.put("date", c.getLong(5));
                    arr.put(o);
                }
            }
            out.put("ok", true);
            out.put("items", arr);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "读通话记录失败：" + e.getMessage());
            } catch (Exception ignored) {}
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    private static JSONObject contactsJson(Context ctx, int limit) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{
                            android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER,
                            android.provider.ContactsContract.CommonDataKinds.Phone.CONTACT_ID},
                    null, null,
                    android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC");
            if (c != null) {
                while (c.moveToNext() && arr.length() < limit) {
                    JSONObject o = new JSONObject();
                    o.put("name", c.getString(0));
                    o.put("number", c.getString(1));
                    o.put("id", c.getString(2));
                    arr.put(o);
                }
            }
            out.put("ok", true);
            out.put("items", arr);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "读通讯录失败：" + e.getMessage());
            } catch (Exception ignored) {}
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    private static void sendThumb(Context ctx, Socket sock, String id) throws Exception {
        if (id == null) { writeJson(sock, 400, "{\"ok\":false}"); return; }
        long mediaId = Long.parseLong(id);
        if (Build.VERSION.SDK_INT >= 29) {
            // API 29+ 直接让系统给缩略图，不必解整张原图
            try {
                android.util.Size size = new android.util.Size(360, 360);
                android.graphics.Bitmap b = ctx.getContentResolver()
                        .loadThumbnail(Uri.withAppendedPath(MediaStore.Files.getContentUri("external"),
                                String.valueOf(mediaId)), size, null);
                if (b != null) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    b.compress(Bitmap.CompressFormat.JPEG, 80, bos);
                    b.recycle();
                    writeBytes(sock, bos.toByteArray());
                    return;
                }
            } catch (Exception ignored) {}
        }
        Uri base = Build.VERSION.SDK_INT >= 29
                ? MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Files.getContentUri("external");
        Uri uri = Uri.withAppendedPath(base, String.valueOf(mediaId));
        InputStream is = null;
        try {
            is = ctx.getContentResolver().openInputStream(uri);
            if (is == null) { writeJson(sock, 404, "{\"ok\":false,\"error\":\"找不到这张图\"}"); return; }
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inSampleSize = 4;
            Bitmap bmp = BitmapFactory.decodeStream(is, null, opt);
            if (bmp == null) { writeJson(sock, 404, "{\"ok\":false}"); return; }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 78, bos);
            bmp.recycle();
            byte[] data = bos.toByteArray();
            OutputStream os = sock.getOutputStream();
            String head = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " +
                    data.length + "\r\nCache-Control: max-age=60\r\n\r\n";
            os.write(head.getBytes("UTF-8"));
            os.write(data);
            os.flush();
        } finally {
            if (is != null) try { is.close(); } catch (IOException ignored) {}
        }
    }

    /** 相册里的原图/原视频，按 MediaStore id 取，绕开路径拿不到的情况 */
    private static void writeBytes(Socket sock, byte[] data) throws Exception {
        OutputStream os = sock.getOutputStream();
        String head = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " +
                data.length + "\r\nCache-Control: max-age=600\r\nConnection: close\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        os.write(data);
        os.flush();
    }

    private static void writeFileBytes(Socket sock, byte[] data, String mime) throws Exception {
        OutputStream os = sock.getOutputStream();
        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + (mime == null ? "application/octet-stream" : mime) +
                "\r\nContent-Length: " + data.length +
                "\r\nCache-Control: private, max-age=86400\r\nConnection: close\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        os.write(data);
        os.flush();
    }

    static String mimeOfName(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".txt") || n.endsWith(".md")) return "text/plain; charset=utf-8";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        return "application/octet-stream";
    }

    private static void sendMediaFile(Context ctx, Socket sock, String id) throws Exception {
        if (id == null) { writeJson(sock, 400, "{\"ok\":false}"); return; }
        Uri uri = Uri.withAppendedPath(MediaStore.Files.getContentUri("external"), id);
        InputStream is = null;
        String name = "media-" + id;
        String mime = "application/octet-stream";
        long len = -1;
        try {
            String[] proj = {MediaStore.Files.FileColumns.DISPLAY_NAME, MediaStore.Files.FileColumns.MIME_TYPE,
                    MediaStore.Files.FileColumns.SIZE};
            Cursor c = ctx.getContentResolver().query(uri, proj, null, null, null);
            if (c != null) {
                if (c.moveToFirst()) {
                    if (c.getString(0) != null) name = c.getString(0);
                    if (c.getString(1) != null) mime = c.getString(1);
                    len = c.getLong(2);
                }
                c.close();
            }
            is = ctx.getContentResolver().openInputStream(uri);
        } catch (Exception e) {
            writeJson(sock, 404, "{\"ok\":false,\"error\":\"取不到这个文件\"}");
            return;
        }
        if (is == null) { writeJson(sock, 404, "{\"ok\":false,\"error\":\"取不到这个文件\"}"); return; }
        OutputStream os = sock.getOutputStream();
        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + mime + "\r\nContent-Length: " + len +
                "\r\nContent-Disposition: attachment; filename=\"" + URLEncoder(name) + "\"\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        byte[] buf = new byte[32 * 1024];
        int n;
        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        is.close();
        os.flush();
    }

    /* ---------------- 文件管理：删除 / 复制 / 移动 / 打包下载 ---------------- */

    private static JSONObject fsDelete(String path) {
        JSONObject o = new JSONObject();
        try {
            if (path == null || path.trim().length() == 0) {
                o.put("ok", false);
                o.put("error", "缺少路径");
                return o;
            }
            File f = new File(path);
            if (!f.exists()) {
                o.put("ok", false);
                o.put("error", "这个已经不在原位了");
                return o;
            }
            boolean ok = deleteTree(f);
            o.put("ok", ok);
            if (!ok) o.put("error", "删不掉，可能没有权限");
        } catch (Throwable e) {
            try {
                o.put("ok", false);
                o.put("error", "删除失败：" + e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    /** 递归删除，返回是否全部删掉 */
    private static boolean deleteTree(File f) {
        if (f == null) return false;
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (int i = 0; i < cs.length; i++) deleteTree(cs[i]);
        }
        return f.delete();
    }

    /** move=true 移动，false 复制；目标是文件夹，重名自动加 (1) */
    private static JSONObject fsTransfer(String from, String to, boolean move) {
        JSONObject o = new JSONObject();
        try {
            if (from == null || to == null || from.length() == 0 || to.length() == 0) {
                o.put("ok", false);
                o.put("error", "缺少路径");
                return o;
            }
            File src = new File(from);
            if (!src.exists()) {
                o.put("ok", false);
                o.put("error", "源已经不在原位了");
                return o;
            }
            File dir = new File(to);
            if (!dir.isDirectory()) {
                o.put("ok", false);
                o.put("error", "目标不是文件夹");
                return o;
            }
            String sp = src.getAbsolutePath();
            String dp = dir.getAbsolutePath();
            // 不能把文件夹放进它自己或它的子目录里
            if (dp.equals(sp) || dp.startsWith(sp + File.separator)) {
                o.put("ok", false);
                o.put("error", "不能放进它自己里面");
                return o;
            }
            File dst = uniqueTarget(dir, src.getName());
            boolean ok;
            if (move) {
                ok = src.renameTo(dst);
                if (!ok) {
                    ok = copyTree(src, dst);
                    if (ok) deleteTree(src);
                }
            } else {
                ok = copyTree(src, dst);
            }
            o.put("ok", ok);
            if (ok) o.put("to", dst.getAbsolutePath());
            else o.put("error", (move ? "移动" : "复制") + "失败，可能没有权限");
        } catch (Throwable e) {
            try {
                o.put("ok", false);
                o.put("error", "操作失败：" + e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    private static boolean copyTree(File src, File dst) throws Exception {
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) return false;
            File[] cs = src.listFiles();
            if (cs != null) {
                for (int i = 0; i < cs.length; i++) {
                    if (!copyTree(cs[i], new File(dst, cs[i].getName()))) return false;
                }
            }
            return true;
        }
        FileInputStream in = new FileInputStream(src);
        try {
            FileOutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        return true;
    }

    /** 同一目录里重名就加 (1)(2)…，别把人家原来的覆盖掉 */
    private static File uniqueTarget(File dir, String name) {
        File t = new File(dir, name);
        if (!t.exists()) return t;
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 999; i++) {
            File c = new File(dir, base + "(" + i + ")" + ext);
            if (!c.exists()) return c;
        }
        return new File(dir, base + "-" + System.currentTimeMillis() + ext);
    }

    /**
     * 文件夹打包下载：边压边发（chunked），不先在手机上落一份临时压缩包。
     * 电脑端把这个流原样转给浏览器，拖到桌面就是一个 zip。
     */
    private static void sendZip(Socket sock, String path, String name) {
        File root = (path == null || path.length() == 0) ? null : new File(path);
        if (root == null || !root.exists()) {
            try {
                writeJson(sock, 404, "{\"ok\":false,\"error\":\"文件夹不存在\"}");
            } catch (Exception ignored) {
            }
            return;
        }
        String zipName = (name == null || name.length() == 0 ? root.getName() : name) + ".zip";
        try {
            OutputStream os = sock.getOutputStream();
            String head = "HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\n" +
                    "Content-Disposition: attachment; filename=\"" + URLEncoder(zipName) + "\"\r\n" +
                    "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
            os.write(head.getBytes("UTF-8"));
            ChunkedStream co = new ChunkedStream(os);
            BufferedOutputStream bos = new BufferedOutputStream(co, 64 * 1024);
            java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(bos);
            String base = (name == null || name.length() == 0 ? root.getName() : name);
            if (root.isDirectory()) addZipDir(zos, root, base);
            else addZipFile(zos, root, base);
            zos.finish();
            bos.flush();
            co.finish();
            os.flush();
        } catch (Throwable ignored) {
        }
    }

    private static void addZipDir(java.util.zip.ZipOutputStream zos, File dir, String base) throws Exception {
        File[] cs = dir.listFiles();
        if (cs == null) return;
        for (int i = 0; i < cs.length; i++) {
            File c = cs[i];
            String entry = base + "/" + c.getName();
            if (c.isDirectory()) addZipDir(zos, c, entry);
            else addZipFile(zos, c, entry);
        }
    }

    private static void addZipFile(java.util.zip.ZipOutputStream zos, File f, String entry) throws Exception {
        zos.putNextEntry(new java.util.zip.ZipEntry(entry));
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
        } finally {
            in.close();
        }
        zos.closeEntry();
    }

    /** chunked 编码：每块前面带十六进制长度 */
    private static final class ChunkedStream extends OutputStream {
        private final OutputStream out;

        ChunkedStream(OutputStream o) {
            out = o;
        }

        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        public void write(byte[] b, int off, int len) throws IOException {
            if (len <= 0) return;
            out.write((Integer.toHexString(len) + "\r\n").getBytes("UTF-8"));
            out.write(b, off, len);
            out.write("\r\n".getBytes("UTF-8"));
        }

        public void flush() throws IOException {
            out.flush();
        }

        void finish() throws IOException {
            out.write("0\r\n\r\n".getBytes("UTF-8"));
            out.flush();
        }
    }

    private static void sendFile(Context ctx, Socket sock, String path) throws Exception {
        if (path == null) { writeJson(sock, 400, "{\"ok\":false}"); return; }
        // 相册/文件管理器选出来的是 content:// 或 file://，不能当普通路径读，
        // 否则电脑端取图必然失败，界面上就是一块色块
        if (path.startsWith("content://") || path.startsWith("file://")) {
            sendUriFile(ctx, sock, path);
            return;
        }
        File f = new File(path);
        if (!f.exists() || f.isDirectory()) {
            writeJson(sock, 404, "{\"ok\":false,\"error\":\"文件不存在\"}");
            return;
        }
        OutputStream os = sock.getOutputStream();
        // 按文件头给出正确的 Content-Type，电脑端才能当图片直接显示
        String ct = "application/octet-stream";
        String ext = sniffExt(f);
        if (".jpg".equals(ext)) ct = "image/jpeg";
        else if (".png".equals(ext)) ct = "image/png";
        else if (".gif".equals(ext)) ct = "image/gif";
        else if (".webp".equals(ext)) ct = "image/webp";
        else if (".bmp".equals(ext)) ct = "image/bmp";
        else if (".mp4".equals(ext)) ct = "video/mp4";
        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + ct + "\r\nContent-Length: " +
                f.length() + "\r\nContent-Disposition: inline; filename=\"" +
                URLEncoder(f.getName()) + "\"\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        FileInputStream fis = new FileInputStream(f);
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
        fis.close();
        os.flush();
    }


    /** content:// 与 file:// 通过 ContentResolver 读出来再发，电脑端才拿得到 */
    private static void sendUriFile(Context ctx, Socket sock, String raw) throws Exception {
        android.net.Uri uri = android.net.Uri.parse(raw);
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
            sendFile(ctx, sock, uri.getPath());
            return;
        }
        java.io.InputStream in = null;
        try {
            in = ctx.getContentResolver().openInputStream(uri);
        } catch (Throwable e) {
            writeJson(sock, 404, "{\"ok\":false,\"error\":\"读不到这个文件\"}");
            return;
        }
        if (in == null) {
            writeJson(sock, 404, "{\"ok\":false,\"error\":\"读不到这个文件\"}");
            return;
        }
        byte[] data = readAll(in);
        in.close();
        String ct = "application/octet-stream";
        try {
            String mime = ctx.getContentResolver().getType(uri);
            if (mime != null && mime.length() > 0) ct = mime;
        } catch (Throwable ignored) {
        }
        String name = "file";
        try {
            String[] proj = {android.provider.OpenableColumns.DISPLAY_NAME};
            android.database.Cursor c = ctx.getContentResolver().query(uri, proj, null, null, null);
            if (c != null) {
                if (c.moveToFirst()) name = c.getString(0);
                c.close();
            }
        } catch (Throwable ignored) {
        }
        OutputStream os = sock.getOutputStream();
        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + ct + "\r\nContent-Length: " +
                data.length + "\r\nContent-Disposition: inline; filename=\"" +
                URLEncoder(name) + "\"\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        os.write(data);
        os.flush();
    }

    private static byte[] readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /* ---------------- 工具 ---------------- */

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int prev = -1, cur;
        while ((cur = in.read()) != -1) {
            bos.write(cur);
            if (prev == '\r' && cur == '\n') {
                // 空行结束：最后四个字节必须是 \r\n\r\n
                if (bos.size() >= 4) {
                    byte[] b = bos.toByteArray();
                    if (b[b.length - 4] == '\r' && b[b.length - 3] == '\n'
                            && b[b.length - 2] == '\r' && b[b.length - 1] == '\n') break;
                } else if (bos.size() == 2) {
                    byte[] b = bos.toByteArray();
                    if (b[0] == '\r' && b[1] == '\n') break;
                }
            }
            prev = cur;
            if (bos.size() > 16384) break;
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<String, String>();
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            try {
                if (i > 0) m.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
                else if (i < 0 && kv.length() > 0) m.put(kv, "");
            } catch (Exception ignored) {}
        }
        return m;
    }

    private static int intOf(Map<String, String> m, String k, int def) {
        try {
            String v = m.get(k);
            return v == null ? def : Integer.parseInt(v);
        } catch (Exception e) {
            return def;
        }
    }

    private static String URLEncoder(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return "file";
        }
    }

    // 远程操控截图：串行线程池复用，避免每次新建线程池泄漏
    private static final java.util.concurrent.ExecutorService SCREEN_POOL =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** 把「画面坐标」换回真实屏幕坐标；没给 cw/ch 就当成已经是屏幕坐标 */
    /** 点一下：坐标按画面尺寸换算成屏幕坐标，中转通道和局域网通道共用 */
    public static int[] doTap(Context ctx, int x, int y, int cw, int ch) {
        int[] p = mapToScreen(ctx, x, y, cw, ch);
        boolean ok = false;
        try {
            A11yService svc = A11yService.get();
            if (svc != null && p[0] >= 0 && p[1] >= 0) {
                android.graphics.Path pth = new android.graphics.Path();
                pth.moveTo(p[0], p[1]);
                android.accessibilityservice.GestureDescription.Builder b =
                        new android.accessibilityservice.GestureDescription.Builder();
                b.addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(pth, 0, 60));
                ok = svc.dispatchGesture(b.build(), null, null);
            }
        } catch (Throwable ignored) {
        }
        return new int[]{ok ? 1 : 0, p[0], p[1]};
    }

    public static boolean doSwipe(Context ctx, int x1, int y1, int x2, int y2, int ms, int cw, int ch) {
        int[] a = mapToScreen(ctx, x1, y1, cw, ch);
        int[] b2 = mapToScreen(ctx, x2, y2, cw, ch);
        try {
            A11yService sv = A11yService.get();
            if (sv != null) {
                android.graphics.Path pth = new android.graphics.Path();
                pth.moveTo(a[0], a[1]);
                pth.lineTo(b2[0], b2[1]);
                android.accessibilityservice.GestureDescription.Builder b =
                        new android.accessibilityservice.GestureDescription.Builder();
                b.addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(
                        pth, 0, Math.max(60, Math.min(1200, ms))));
                return sv.dispatchGesture(b.build(), null, null);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static boolean doKey(String which) {
        try {
            A11yService sv = A11yService.get();
            if (sv != null) {
                if ("back".equals(which)) {
                    return sv.performGlobalAction(
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
                } else if ("home".equals(which)) {
                    return sv.performGlobalAction(
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME);
                } else if ("recents".equals(which)) {
                    return sv.performGlobalAction(
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS);
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static byte[] shotJpeg(int w, int q) {
        return grabJpeg(w, q);
    }

    /** 投屏状态，中转通道与局域网接口共用同一份数据 */
    public static String castStateJson() {
        int[] sz = Cast.size();
        return "{\"ok\":true,\"running\":" + Cast.isRunning() +
                ",\"h264\":" + Cast.hasEncoder() +
                ",\"frames\":" + Cast.frames() +
                ",\"age\":" + (Cast.latestAt() == 0 ? -1 : (System.currentTimeMillis() - Cast.latestAt())) +
                ",\"width\":" + sz[0] + ",\"height\":" + sz[1] + "}";
    }

    /** 真实屏幕分辨率 */
    private static int[] screenSize(Context ctx) {
        try {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            android.view.WindowManager wm =
                    (android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null && wm.getDefaultDisplay() != null) {
                wm.getDefaultDisplay().getRealMetrics(dm);
                if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                    return new int[]{dm.widthPixels, dm.heightPixels};
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            android.util.DisplayMetrics dm2 = ctx.getResources().getDisplayMetrics();
            return new int[]{dm2.widthPixels, dm2.heightPixels};
        } catch (Throwable t) {
            return new int[]{0, 0};
        }
    }

    private static int[] mapToScreen(Context ctx, int x, int y, int cw, int ch) {
        if (cw <= 0 || ch <= 0) return new int[]{x, y};
        try {
            int sw, sh;
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            // 必须用真实分辨率：应用窗口尺寸不含导航栏，换算会整体上移
            android.view.Display d = null;
            try {
                android.view.WindowManager wm =
                        (android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) d = wm.getDefaultDisplay();
            } catch (Throwable ignored) {
            }
            if (d == null) {
                try { d = ctx.getDisplay(); } catch (Throwable ignored) {
                }
            }
            boolean got = false;
            if (d != null) {
                try {
                    d.getRealMetrics(dm);
                    got = dm.widthPixels > 0 && dm.heightPixels > 0;
                } catch (Throwable ignored) {
                }
            }
            if (!got) dm = ctx.getResources().getDisplayMetrics();
            sw = dm.widthPixels;
            sh = dm.heightPixels;
            // 画面可能是横的也可能是竖的，取宽高比更接近的那种对应关系
            float sx = sw / (float) cw;
            float sy = sh / (float) ch;
            // 画面和屏幕宽高比基本一致时按同一比例缩，避开编码器高度对齐的几像素误差
            float arScreen = sh / (float) sw;
            float arPic = ch / (float) cw;
            if (arScreen > 0 && Math.abs(arScreen - arPic) / arScreen < 0.02f) sy = sx;
            int rx = Math.round(x * sx);
            int ry = Math.round(y * sy);
            if (rx < 0) rx = 0;
            if (ry < 0) ry = 0;
            if (rx > sw - 1) rx = sw - 1;
            if (ry > sh - 1) ry = sh - 1;
            return new int[]{rx, ry};
        } catch (Throwable t) {
            return new int[]{x, y};
        }
    }

    /** 截一张屏，按宽度缩放后压成 JPEG；失败返回 null */
    private static byte[] grabJpeg(final int maxW, final int quality) {
        if (Build.VERSION.SDK_INT < 30) return null;
        final A11yService sv = A11yService.get();
        if (sv == null) return null;
        final Object[] box = new Object[1];
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                public void run() {
                    try {
                        sv.takeScreenshot(android.view.Display.DEFAULT_DISPLAY, SCREEN_POOL,
                                new android.accessibilityservice.AccessibilityService.TakeScreenshotCallback() {
                                    public void onSuccess(android.accessibilityservice.AccessibilityService.ScreenshotResult r) {
                                        Bitmap soft = null;
                                        try {
                                            Bitmap bm = Bitmap.wrapHardwareBuffer(r.getHardwareBuffer(), r.getColorSpace());
                                            if (bm != null) soft = bm.copy(Bitmap.Config.ARGB_8888, false);
                                            if (soft == null) { box[0] = null; return; }
                                            int w = soft.getWidth(), h = soft.getHeight();
                                            if (maxW > 0 && w > maxW) {
                                                int nh = Math.max(1, (int) (h * (maxW / (float) w)));
                                                Bitmap sc = Bitmap.createScaledBitmap(soft, maxW, nh, true);
                                                if (sc != soft) { soft.recycle(); soft = sc; }
                                            }
                                            ByteArrayOutputStream bo = new ByteArrayOutputStream();
                                            soft.compress(Bitmap.CompressFormat.JPEG,
                                                    Math.max(30, Math.min(90, quality)), bo);
                                            box[0] = bo.toByteArray();
                                        } catch (Throwable t) {
                                            box[0] = null;
                                        } finally {
                                            if (soft != null) soft.recycle();
                                            done.countDown();
                                        }
                                    }

                                    public void onFailure(int errorCode) {
                                        box[0] = null;
                                        done.countDown();
                                    }
                                });
                    } catch (Throwable t) {
                        box[0] = null;
                        done.countDown();
                    }
                }
            });
        } catch (Throwable t) {
            return null;
        }
        try {
            done.await(2500, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        return (byte[]) box[0];
    }

    /** H.264 裸流：边编边发，每帧带 4 字节长度前缀 */
    private static void streamH264(Socket sock) throws IOException {
        OutputStream os = sock.getOutputStream();
        String head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/octet-stream\r\n" +
                "Cache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        os.flush();
        while (Cast.isRunning()) {
            // 等不到新帧不动刀：画面静止时本来就不出帧，
            // 只有投屏真的停了（isRunning=false）才结束这条流
            byte[] f = Cast.takeFrame(800);
            if (f == null) continue;
            os.write(f);
            os.flush();
        }
    }

    /** multipart/x-mixed-replace 连续推帧：浏览器用 <img> 就能直接播，不用解码 */
    private static void streamMjpeg(Socket sock) throws IOException {
        OutputStream os = sock.getOutputStream();
        final String boundary = "slframe";
        String head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=" + boundary + "\r\n" +
                "Cache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        os.flush();
        long lastAt = 0, lastFrameAt = System.currentTimeMillis();
        while (Cast.isRunning()) {
            byte[] f = Cast.latestJpeg();
            long at = Cast.latestAt();
            if (f != null && at != lastAt) {
                lastAt = at;
                lastFrameAt = System.currentTimeMillis();
                os.write(("--" + boundary + "\r\nContent-Type: image/jpeg\r\nContent-Length: " +
                        f.length + "\r\n\r\n").getBytes("UTF-8"));
                os.write(f);
                os.write("\r\n".getBytes("UTF-8"));
                os.flush();
            } else {
                // 5 秒没新帧说明投屏被系统收了，收摊别再占着连接
                if (System.currentTimeMillis() - lastFrameAt > 5000) break;
                try { Thread.sleep(15); } catch (InterruptedException ignored) {}
            }
        }
        try {
            os.write(("--" + boundary + "--\r\n").getBytes("UTF-8"));
            os.flush();
        } catch (Throwable ignored) {
        }
    }

    private static void writeBytes(Socket sock, int code, String ctype, byte[] data) throws IOException {
        OutputStream os = sock.getOutputStream();
        String head = "HTTP/1.1 " + code + " OK\r\n" +
                "Content-Type: " + ctype + "\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Content-Length: " + data.length + "\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        os.write(data);
        os.flush();
    }

    private static void writeJson(Socket sock, int code, String body) throws IOException {
        byte[] data = body.getBytes("UTF-8");
        OutputStream os = sock.getOutputStream();
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "ERR") + "\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Content-Length: " + data.length + "\r\nConnection: close\r\n\r\n";
        os.write(head.getBytes("UTF-8"));
        os.write(data);
        os.flush();
    }

    /** 当前 Wi-Fi 的 IPv4 地址 */
    public static final class Lan {
        public static String ip(Context ctx) {
            try {
                // 必须确认当前真的连着 Wi-Fi：只用 5G 时如果还报旧的内网地址，
                // 电脑端会照旧地址连内网，连不上就一直卡在“思考中”
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                        ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                android.net.Network n = cm == null ? null : cm.getActiveNetwork();
                android.net.NetworkCapabilities cap = n == null ? null : cm.getNetworkCapabilities(n);
                if (cap == null || !cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
                    return "";
                }
                android.net.LinkProperties lp = cm.getLinkProperties(n);
                if (lp != null) {
                    for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                        java.net.InetAddress a = la.getAddress();
                        if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                            String s = a.getHostAddress();
                            if (s != null && s.indexOf(':') < 0) return s;
                        }
                    }
                }
                WifiManager wm = (WifiManager) ctx.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                int ipInt = wm.getConnectionInfo().getIpAddress();
                if (ipInt == 0) return "";
                return String.format(Locale.US, "%d.%d.%d.%d",
                        ipInt & 0xff, (ipInt >> 8) & 0xff, (ipInt >> 16) & 0xff, (ipInt >> 24) & 0xff);
            } catch (Exception e) {
                return "";
            }
        }
    }
}
