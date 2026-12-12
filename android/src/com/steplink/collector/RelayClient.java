package com.steplink.collector;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.Random;

/**
 * 连中转端（也连得上电脑端）的长连接。
 * 只做最必要的事：打个招呼、报自己在哪个房间、收任务指令、把任务清单回过去。
 * 协议是标准 WebSocket，但只用 JDK 自带的 Socket 手写，不引第三方库，APK 不会变大。
 */
public final class RelayClient {
    private static final String TAG = "StepLinkRelay";

    private static volatile boolean running = false;
    // 每次 restart 换一代；老线程发现代变了就自己退出，避免重复连接把中转端设备表撑大
    private static volatile int gen = 0;
    // 收到新消息时通知界面，不用界面自己轮询
    public interface MsgListener { void onRelayMessage(org.json.JSONObject m); }
    private static volatile MsgListener msgListener = null;

    public static void setMsgListener(MsgListener l) { msgListener = l; }

    // 任务有变化（哪台设备都算），界面据此立刻刷新
    public interface TasksListener { void onTasksChanged(String device); }
    private static volatile TasksListener tasksListener = null;
    public static void setTasksListener(TasksListener l) { tasksListener = l; }
    private static volatile boolean online = false;
    private static volatile String lastError = "";
    private static volatile long lastSeen = 0;
    private static volatile String relayDesc = "";
    private static Thread worker;
    private static Socket sock;
    // 当前连接的发包口，供界面改完任务后主动通知电脑刷新
    private static volatile OutputStream curOut = null;

    private RelayClient() {}

    public static boolean online() { return online; }
    public static String lastError() { return lastError; }
    public static long lastSeen() { return lastSeen; }
    public static String desc() { return relayDesc; }

    /** 按当前设置里的服务器地址连过去；地址变了就先断开重连 */
    public static synchronized void restart(Context c) {
        stop();
        String base = Prefs.server(c).trim();
        if (base.length() == 0) {
            relayDesc = "没填服务器地址";
            return;
        }
        relayDesc = base;
        final Context app = c.getApplicationContext();
        running = true;
        final int myGen = ++gen;
        worker = new Thread(new Runnable() {
            public void run() { loop(app, myGen); }
        }, "steplink-relay");
        worker.setDaemon(true);
        worker.start();
    }

    public static synchronized void stop() {
        running = false;
        gen++;
        online = false;
        try { if (sock != null) sock.close(); } catch (Exception ignored) {}
        sock = null;
        if (worker != null) worker.interrupt();
        worker = null;
    }

    private static void loop(Context c, int myGen) {
        long backoff = 2000;
        while (running && gen == myGen) {
            try {
                // 这条连接承载任务列表与聊天，跟「采集通知」开关无关，不能跟着停
                String url = Prefs.server(c).trim();
                if (url.length() == 0) { sleep(3000); continue; }
                HostPort hp = parse(url);
                if (hp == null) { lastError = "服务器地址不对"; sleep(3000); continue; }
                connectAndServe(c, hp, myGen);
                backoff = 2000;
            } catch (Throwable t) {
                lastError = shortErr(t);
                online = false;
                Log.w(TAG, "relay failed: " + t);
            }
            if (!running || gen != myGen) return;
            sleep(backoff);
            backoff = Math.min(backoff * 2, 30000);
        }
    }

    private static final class HostPort {
        String host; int port;
    }

    private static HostPort parse(String raw) {
        String v = raw.trim();
        String[] bad = {"ws://", "wss://", "http://", "https://"};
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String b : bad) {
                if (v.toLowerCase().startsWith(b)) { v = v.substring(b.length()); changed = true; }
            }
        }
        int slash = v.indexOf('/');
        if (slash >= 0) v = v.substring(0, slash);
        HostPort hp = new HostPort();
        int colon = v.lastIndexOf(':');
        if (colon > 0) {
            try { hp.port = Integer.parseInt(v.substring(colon + 1)); } catch (Exception e) { return null; }
            hp.host = v.substring(0, colon);
        } else {
            hp.host = v;
            hp.port = 8686;
        }
        if (hp.host.length() == 0 || hp.port <= 0) return null;
        return hp;
    }

    private static void connectAndServe(Context c, HostPort hp, final int myGen) throws Exception {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(hp.host, hp.port), 6000);
        s.setTcpNoDelay(true);
        s.setSoTimeout(0);
        sock = s;
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        curOut = out;

        // 握手
        String key = randomKey();
        String req = "GET /ws HTTP/1.1\r\n" +
                "Host: " + hp.host + ":" + hp.port + "\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: " + key + "\r\n" +
                "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes("UTF-8"));
        out.flush();

        String head = readHeaders(in);
        if (head == null || head.indexOf("101") < 0) {
            lastError = "中转端没接受连接";
            throw new Exception("handshake " + (head == null ? "no response" : head.split("\r\n")[0]));
        }

        // 打招呼
        JSONObject hello = new JSONObject();
        hello.put("t", "hello");
        hello.put("role", "mobile");
        hello.put("room", Prefs.room(c));
        hello.put("token", Prefs.token(c));
        hello.put("name", Prefs.device(c));
        hello.put("id", Prefs.deviceId(c));
        // 顺手把内网地址报给中转：电脑端拿到就能直连，手机不用一直广播
        try {
            String lip = LocalServer.Lan.ip(c);
            if (lip != null && lip.length() > 0) {
                hello.put("lan", lip + ":" + LocalServer.PORT);
            }
        } catch (Throwable ignored) {}
        sendText(out, hello.toString());

        if (gen == myGen) {
            online = true;
            lastError = "";
        }
        lastSeen = System.currentTimeMillis();

        // 心跳线程
        final OutputStream heartbeat = out;
        Thread hb = new Thread(new Runnable() {
            public void run() {
                while (running && gen == myGen && online) {
                    try {
                        sleep(20000);
                        if (!online || gen != myGen) return;
                        sendFrame(heartbeat, 0x9, new byte[0]);
                        // 顺带把内网地址再报一次：换 Wi-Fi / IP 变了也能及时更新
                        try {
                            // 空值也要发：切到 5G 时要把原来的内网地址清掉，
                            // 不然电脑端会一直拿旧地址连内网，任务卡在“思考中”
                            String lip = LocalServer.Lan.ip(c);
                            JSONObject ad = new JSONObject();
                            ad.put("t", "addr");
                            ad.put("lan", (lip == null || lip.length() == 0) ? "" : (lip + ":" + LocalServer.PORT));
                            sendText(heartbeat, ad.toString());
                        } catch (Throwable ignored) {}
                    } catch (Exception e) {
                        return;
                    }
                }
            }
        }, "steplink-relay-hb");
        hb.setDaemon(true);
        hb.start();

        // 收消息
        while (running && gen == myGen) {
            Frame f = readFrame(in);
            if (f == null) break;
            lastSeen = System.currentTimeMillis();
            if (f.op == 0x9) { sendFrame(out, 0xA, f.payload); continue; }
            if (f.op == 0xA) { continue; }
            if (f.op == 0x8) { break; }
            if (f.op != 0x1 && f.op != 0x2) continue;
            String text = new String(f.payload, "UTF-8");
            try {
                handle(c, out, new JSONObject(text));
            } catch (Exception e) {
                Log.w(TAG, "handle failed", e);
            }
        }
        if (gen == myGen) {
            online = false;
            stopFramePush();
        }
    }

    /* ---------------- 收到指令 ---------------- */

    private static void handle(Context c, OutputStream out, JSONObject m) throws Exception {
        String t = m.optString("t", "");
        if ("task".equals(t)) {
            String action = m.optString("action", "");
            if ("result".equals(action)) return;  // 别人的回执，不管
            String from = m.optString("from", "");
            String reqId = m.optString("reqId", "");
            JSONObject reply = new JSONObject();
            reply.put("t", "task");
            reply.put("action", "result");
            reply.put("from", Prefs.device(c));
            reply.put("reqId", reqId);
            reply.put("ok", true);

            // 跨网远程操控：电脑端不在同一个 Wi-Fi 时，画面和点按都走这条长连接
            if ("ctl".equals(action)) {
                handleCtl(c, out, m, reply, from);
                return;
            }

            // 内网连不上时，电脑端就靠这几条走中转读 Amoo 会话
            if ("gwPing".equals(action)) {
                JSONObject ping = LocalServer.pingInfo(c);
                try {
                    reply.put("info", ping);
                } catch (Exception ignored) {
                }
                reply.put("ok", true);
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwUsage".equals(action)) {
                JSONObject u = LocalServer.amooUsage(c, m.optInt("limit", 40));
                try {
                    reply.put("usage", u);
                } catch (Exception ignored) {
                }
                reply.put("ok", true);
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwSend".equals(action)) {
                JSONObject r = LocalServer.amooSend(c, m.optString("key", ""), m.optString("text", ""), m.optString("src", "pc"));
                reply.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) reply.put("error", r.optString("error", ""));
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwQueue".equals(action)) {
                reply.put("items", LocalServer.amooQueueList(m.optString("key", "")));
                reply.put("ok", true);
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwAbort".equals(action)) {
                JSONObject r = LocalServer.amooAbort(c, m.optString("key", ""));
                reply.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) reply.put("error", r.optString("error", ""));
                reply.put("dropped", r.optInt("dropped", 0));
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwDelete".equals(action)) {
                JSONObject r = LocalServer.amooDelete(c, m.optString("key", ""));
                reply.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) reply.put("error", r.optString("error", ""));
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwNotifReply".equals(action)) {
                JSONObject r = Notifs.reply(m.optString("key", ""), m.optString("text", ""));
                reply.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) reply.put("error", r.optString("error", ""));
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwSmsSend".equals(action)) {
                JSONObject r = LocalServer.smsSendStatic(c, m.optString("num", ""), m.optString("text", ""));
                reply.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) reply.put("error", r.optString("error", ""));
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwFilePut".equals(action)) {
                String p = LocalServer.fileChunkPut(m.optString("name", ""),
                        m.optInt("idx", 0), m.optInt("total", 1), m.optString("data", ""));
                reply.put("ok", p != null);
                if (p != null) reply.put("path", p);
                else reply.put("error", "写入失败");
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwFileGet".equals(action)) {
                JSONObject g = LocalServer.fileChunkGet(m.optString("path", ""),
                        m.optInt("idx", 0), m.optInt("chunk", 0));
                reply.put("ok", g.optBoolean("ok", false));
                if (g.optBoolean("ok", false)) {
                    reply.put("data", g.optString("data", ""));
                    reply.put("size", g.optLong("size", 0));
                    reply.put("chunk", g.optInt("chunk", 0));
                    reply.put("done", g.optBoolean("done", true));
                } else {
                    reply.put("error", g.optString("error", "读取失败"));
                }
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwMedia".equals(action)) {
                JSONObject g = LocalServer.mediaChunkGet(m.optString("kind", "file"),
                        m.optString("hash", ""), m.optString("name", ""),
                        m.optInt("idx", 0), m.optInt("chunk", 0));
                reply.put("ok", g.optBoolean("ok", false));
                if (g.optBoolean("ok", false)) {
                    reply.put("data", g.optString("data", ""));
                    reply.put("size", g.optLong("size", 0));
                    reply.put("chunk", g.optInt("chunk", 0));
                    reply.put("done", g.optBoolean("done", true));
                } else {
                    reply.put("error", g.optString("error", "读取失败"));
                }
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwMeta".equals(action)) {
                Boolean pin = m.has("pinned") ? Boolean.valueOf(m.optBoolean("pinned", false)) : null;
                Boolean hid = m.has("hidden") ? Boolean.valueOf(m.optBoolean("hidden", false)) : null;
                String al = m.has("alias") ? m.optString("alias", "") : null;
                JSONObject r = LocalServer.amooMeta(c, m.optString("key", ""), pin, al, hid);
                reply.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) reply.put("error", r.optString("error", ""));
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwTasksSync".equals(action)) {
                JSONObject r = LocalServer.gwSync(c, m.optInt("since", 0), m.optInt("limit", 500));
                reply.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) reply.put("error", r.optString("error", ""));
                reply.put("seq", r.optInt("seq", 0));
                reply.put("oldest", r.optInt("oldest", 0));
                reply.put("reset", r.optBoolean("reset", false));
                reply.put("total", r.optInt("total", 0));
                reply.put("events", r.optJSONArray("events") == null ? new JSONArray() : r.optJSONArray("events"));
                JSONArray its = r.optJSONArray("items");
                if (its != null) reply.put("items", its);
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            if ("gwSync".equals(action) || "gwHistory".equals(action) || "gwTasks".equals(action)) {
                JSONObject r;
                if ("gwSync".equals(action)) {
                    r = LocalServer.amooSync(c, m.optString("key", ""), m.optInt("since", 0));
                    reply.put("messages", r.optJSONArray("messages") == null ? new JSONArray() : r.optJSONArray("messages"));
                    reply.put("seq", r.optInt("seq", 0));
                } else if ("gwHistory".equals(action)) {
                    r = LocalServer.amooHistory(c, m.optString("key", ""), m.optInt("limit", 80));
                    reply.put("messages", r.optJSONArray("messages") == null ? new JSONArray() : r.optJSONArray("messages"));
                    reply.put("payload", new JSONObject().put("messages", reply.optJSONArray("messages")));
                } else {
                    r = LocalServer.amooTasks(c, m.optInt("limit", 500));
                    reply.put("items", r.optJSONArray("items") == null ? new JSONArray() : r.optJSONArray("items"));
                }
                reply.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) reply.put("error", r.optString("error", ""));
                reply.put("to", from);
                sendText(out, reply.toString());
                return;
            }
            try {
                String id = m.optString("id", "");
                if ("list".equals(action)) {
                    // 只是要看清单
                } else if ("delete".equals(action)) {
                    if (id.startsWith("amoo:")) {
                        String key = id.substring(5);
                        LocalServer.amooDelete(c, key);
                        AmooMeta.put(c, key, "hidden", true);
                        TaskStore.markDeleted(c, id);
                    } else {
                        TaskStore.remove(c, id);
                    }
                } else if ("update".equals(action)) {
                    String st = m.optString("status", "");
                    if (st.length() > 0) TaskStore.setStatus(c, id, st);
                } else if ("edit".equals(action)) {
                    if (m.has("title")) TaskStore.setTitle(c, id, m.optString("title", ""));
                    if (m.has("pinned")) TaskStore.setPinned(c, id, m.optBoolean("pinned", false));
                } else if ("run".equals(action)) {
                    String text = m.optString("text", m.optString("detail", ""));
                    String result;
                    try {
                        result = Exec.run(c, text);
                    } catch (Throwable e) {
                        result = "执行出错：" + Exec.shortErr(e);
                    }
                    reply.put("result", result);
                    if (id.length() > 0) TaskStore.upsert(c, id, "", result, "done");
                } else {
                    // create：建一条
                    String title = m.optString("title", "");
                    String detail = m.optString("detail", "");
                    if (title.length() > 0 || detail.length() > 0) {
                        TaskStore.upsert(c, id, title, detail, "");
                    }
                }
            } catch (Exception e) {
                reply.put("ok", false);
                reply.put("error", "处理失败：" + Exec.shortErr(e));
            }
            reply.put("tasks", TaskStore.list(c));
            reply.put("stats", TaskStore.stats(c));
            reply.put("device", Prefs.device(c));
            reply.put("to", from);
            sendText(out, reply.toString());
            // 任务变了，顺手告诉房间里的电脑/界面刷新一下（推送，不靠轮询）
            JSONObject chg = new JSONObject();
            chg.put("t", "tasks-changed");
            chg.put("device", Prefs.deviceId(c));
            sendText(out, chg.toString());
            return;
        }
        if ("tasks-changed".equals(t)) {
            TasksListener l = tasksListener;
            if (l != null) {
                try { l.onTasksChanged(m.optString("device", "")); } catch (Throwable ignored) {}
            }
            return;
        }
        if ("msg".equals(t) || "file".equals(t)) {
            // 有新消息就推给界面，界面据此立刻刷新，不再靠定时轮询
            MsgListener l = msgListener;
            if (l != null) {
                try { l.onRelayMessage(m); } catch (Throwable ignored) {}
            }
            return;
        }
        if ("ping".equals(t)) {
            JSONObject pong = new JSONObject();
            pong.put("t", "pong");
            sendText(out, pong.toString());
        }
    }

    /* ---------------- 跨网远程操控 ---------------- */

    /** 电脑端经中转发来的操控指令，动作和局域网那套接口一一对应 */
    private static void handleCtl(Context c, OutputStream out, JSONObject m, JSONObject reply, String from)
            throws Exception {
        String op = m.optString("op", "");
        String selfAs = m.optString("to", "");   // 电脑端认我的 id，推帧时原样带回去
        if ("caststate".equals(op)) {
            JSONObject st = new JSONObject(LocalServer.castStateJson());
            java.util.Iterator<String> it = st.keys();
            while (it.hasNext()) {
                String k = it.next();
                reply.put(k, st.get(k));
            }
        } else if ("caststart".equals(op)) {
            boolean running = Cast.isRunning();
            if (!running) {
                try { MainActivity.requestCastPermission(); } catch (Throwable ignored) {}
            }
            reply.put("ok", true);
            reply.put("running", running);
        } else if ("caststop".equals(op)) {
            stopFramePush();
            Cast.stop();
            reply.put("ok", true);
        } else if ("castframes".equals(op)) {
            boolean on = m.optBoolean("on", true);
            if (on) startFramePush(out, from, selfAs);
            else stopFramePush();
            reply.put("ok", true);
        } else if ("screen".equals(op)) {
            byte[] jpg = LocalServer.shotJpeg(m.optInt("w", 720), m.optInt("q", 60));
            if (jpg == null) {
                reply.put("ok", false);
                reply.put("error", "截图不可用：要 Android 11+ 且无障碍服务已连接");
            } else {
                reply.put("ok", true);
                reply.put("b64", android.util.Base64.encodeToString(jpg, android.util.Base64.NO_WRAP));
            }
        } else if ("tap".equals(op)) {
            int[] r = LocalServer.doTap(c, m.optInt("x", 0), m.optInt("y", 0),
                    m.optInt("cw", 0), m.optInt("ch", 0));
            reply.put("ok", r[0] == 1);
            reply.put("x", r[1]);
            reply.put("y", r[2]);
        } else if ("swipe".equals(op)) {
            reply.put("ok", LocalServer.doSwipe(c, m.optInt("x1", 0), m.optInt("y1", 0),
                    m.optInt("x2", 0), m.optInt("y2", 0), m.optInt("ms", 220),
                    m.optInt("cw", 0), m.optInt("ch", 0)));
        } else if ("key".equals(op)) {
            reply.put("ok", LocalServer.doKey(m.optString("name", "")));
        } else if ("text".equals(op)) {
            boolean ok = false;
            try {
                A11yService sv = A11yService.get();
                if (sv != null) {
                    ok = sv.typeText(m.optString("t", ""), m.optInt("del", 0), m.optBoolean("enter", false));
                }
            } catch (Throwable ignored) {
            }
            reply.put("ok", ok);
        } else {
            reply.put("ok", false);
            reply.put("error", "不支持的操控动作");
        }
        reply.put("to", from);
        sendText(out, reply.toString());
    }

    // 推帧线程：跨网没有内网直连，只能把编码好的帧塞进这条长连接
    private static volatile boolean pushing = false;
    private static volatile int pushGen = 0;
    private static volatile OutputStream pushOut = null;
    private static volatile String pushPeer = "", pushSelf = "";

    private static synchronized void startFramePush(OutputStream out, String peer, String selfAs) {
        stopFramePush();
        pushing = true;
        pushOut = out;
        pushPeer = peer == null ? "" : peer;
        pushSelf = selfAs == null ? "" : selfAs;
        final int myGen = ++pushGen;
        Thread t = new Thread(new Runnable() {
            public void run() {
                long lastJpeg = 0;
                while (pushing && pushGen == myGen) {
                    OutputStream o = pushOut;
                    if (o == null) break;
                    boolean h264 = Cast.hasEncoder();
                    byte[] data = null;
                    boolean isH = h264;
                    if (h264) {
                        data = Cast.takeFrame(400);
                    } else {
                        // 没拿到硬件编码就退到投屏 JPEG，5 帧/秒够看清
                        long now = System.currentTimeMillis();
                        if (now - lastJpeg >= 200) {
                            lastJpeg = now;
                            data = Cast.latestJpeg();
                        } else {
                            sleep(60);
                            continue;
                        }
                    }
                    if (data == null || data.length == 0) {
                        if (!h264) sleep(120);
                        continue;
                    }
                    try {
                        JSONObject f = new JSONObject();
                        f.put("t", "task");
                        f.put("action", "castframe");
                        f.put("from", pushSelf);
                        f.put("to", pushPeer);
                        f.put("h", isH);
                        f.put("d", android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP));
                        long t0 = System.currentTimeMillis();
                        sendText(o, f.toString());
                        long cost = System.currentTimeMillis() - t0;
                        // 上行慢就按发送耗时退让，别把这条长连接堵死、也别把流量打满
                        if (cost > 90) sleep(Math.min(cost, 400));
                    } catch (Throwable e) {
                        break;   // 连接断了，等下次请求再拉起
                    }
                }
            }
        }, "steplink-castpush");
        t.setDaemon(true);
        t.start();
    }

    public static synchronized void stopFramePush() {
        pushing = false;
        pushGen++;
        pushOut = null;
    }

    /* ---------------- WebSocket 帧 ---------------- */

    private static final class Frame {
        int op; byte[] payload;
    }

    private static String randomKey() {
        byte[] b = new byte[16];
        new Random().nextBytes(b);
        return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
    }

    private static String readHeaders(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int prev = -1, cur;
        while ((cur = in.read()) >= 0) {
            bos.write(cur);
            if (prev == '\r' && cur == '\n' && bos.size() >= 4) {
                byte[] a = bos.toByteArray();
                int n = a.length;
                if (a[n - 4] == '\r' && a[n - 3] == '\n') break;
            }
            prev = cur;
            if (bos.size() > 8192) break;
        }
        return bos.size() == 0 ? null : new String(bos.toByteArray(), "UTF-8");
    }

    /** 任务/会话有改动时主动告诉房间里其它设备，让它们立刻刷新 */
    public static void notifyTasksChanged(Context c) {
        OutputStream o = curOut;
        if (o == null || !online) return;
        try {
            JSONObject chg = new JSONObject();
            chg.put("t", "tasks-changed");
            chg.put("device", Prefs.deviceId(c));
            sendText(o, chg.toString());
        } catch (Throwable ignored) {
        }
    }

    private static void sendText(OutputStream out, String text) throws Exception {
        sendFrame(out, 0x1, text.getBytes("UTF-8"));
    }

    private static synchronized void sendFrame(OutputStream out, int op, byte[] payload) throws Exception {
        int n = payload.length;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0x80 | op);
        if (n < 126) {
            b.write(0x80 | n);
        } else if (n < 65536) {
            b.write(0x80 | 126);
            b.write((n >> 8) & 0xff);
            b.write(n & 0xff);
        } else {
            b.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) b.write((int) ((long) n >> (8 * i)) & 0xff);
        }
        byte[] mask = new byte[4];
        new Random().nextBytes(mask);
        b.write(mask);
        for (int i = 0; i < n; i++) b.write(payload[i] ^ mask[i % 4]);
        out.write(b.toByteArray());
        out.flush();
    }

    private static Frame readFrame(InputStream in) throws Exception {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = in.read();
        if (b1 < 0) return null;
        Frame f = new Frame();
        f.op = b0 & 0x0f;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7f;
        if (len == 126) {
            len = ((long) readByte(in) << 8) | readByte(in);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in);
        }
        if (len < 0 || len > 8 * 1024 * 1024) throw new Exception("frame too large");
        byte[] mask = null;
        if (masked) {
            mask = new byte[4];
            readFully(in, mask, 4);
        }
        byte[] data = new byte[(int) len];
        readFully(in, data, (int) len);
        if (mask != null) {
            for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
        }
        f.payload = data;
        return f;
    }

    private static int readByte(InputStream in) throws Exception {
        int v = in.read();
        if (v < 0) throw new Exception("eof");
        return v;
    }

    private static void readFully(InputStream in, byte[] buf, int len) throws Exception {
        int got = 0;
        while (got < len) {
            int n = in.read(buf, got, len - got);
            if (n <= 0) throw new Exception("eof");
            got += n;
        }
    }

    private static String shortErr(Throwable t) {
        String m = t.getMessage();
        if (m == null) m = t.getClass().getSimpleName();
        return m.length() > 80 ? m.substring(0, 80) : m;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { }
    }
}
