package com.steplink.collector;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 给电脑端用的 WebSocket 通道（手机当服务端）。
 *
 * 设计：手机这边盯着订阅的会话，一有新消息就推给电脑；电脑不需要再轮询。
 * 帧格式走标准 RFC6455（服务端发出的帧不加掩码，收到的帧解掩码）。
 */
public final class WsServer {

    private static final String TAG = "StepLinkWs";
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private static final ArrayList<Conn> clients = new ArrayList<Conn>();
    private static final Set<String> subs = new HashSet<String>();
    private static final HashMap<String, Integer> sinceMap = new HashMap<String, Integer>();
    private static volatile boolean watcherStarted = false;
    // AgentBus 一有变化就记下来，watcher 只处理变过的会话，不再每 200ms 挨个问一遍
    private static final Set<String> dirty = ConcurrentHashMap.newKeySet();
    private static volatile boolean dirtyAll = false;
    private static volatile String dirtyLastKey = "";
    // 最近一次收到 AgentBus 事件的时间：用来判断「事件通道到底通不通」
    private static volatile long lastEventAt = 0;
    // 本机界面也靠这个通知刷新，不再自己定时轮询
    private static volatile Runnable localListener = null;
    private static volatile String localKey = "";

    public static void setLocalListener(Runnable r) { localListener = r; }

    // 推送走单独线程，别让网络写卡住界面线程
    private static final java.util.concurrent.LinkedBlockingQueue<String> outQueue =
            new java.util.concurrent.LinkedBlockingQueue<String>(64);
    private static volatile boolean outStarted = false;

    private static void startOutPump() {
        if (outStarted) return;
        outStarted = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    String text = null;
                    try {
                        text = outQueue.take();
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (text == null) continue;
                    try {
                        int mode = 0;
                        int sep = text.indexOf('\u0001');
                        if (sep > 0) {
                            try {
                                mode = Integer.parseInt(text.substring(0, sep));
                            } catch (Throwable ignored) {
                            }
                            text = text.substring(sep + 1);
                        }
                        broadcast(text, mode);
                    } catch (Throwable ignored) {}
                }
            }
        }, "steplink-ws-out");
        t.setDaemon(true);
        t.start();
    }

    /** 让本机界面也刷一下（状态变了） */
    public static void notifyLocal() {
        Runnable r = localListener;
        if (r != null) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    }

    /** 本机发现新消息：转成标准结构推给电脑端（旧 msgs 通道已停用） */
    public static void pushMsgs(String key, int seq, JSONArray msgs) {
        try {
            if (clientCount() == 0) return;
            if (key == null || key.length() == 0) return;
            JSONArray l2 = LinkSession.ingest(key, msgs, seq);
            if (l2.length() == 0) return;
            JSONObject m = new JSONObject();
            m.put("t", "l2");
            m.put("conv", key);
            m.put("seq", LinkSession.lastSeq(key));
            m.put("msgs", l2);
            startOutPump();
            outQueue.offer("2\u0001" + m.toString());
        } catch (Throwable ignored) {
        }
    }

    /** 会话状态（在跑 / 排队清单）变了：推给电脑端，两边显示一致 */
    public static void pushState(String key) {
        try {
            if (clientCount() == 0) return;
            JSONObject m = new JSONObject();
            m.put("t", "state");
            m.put("key", key == null ? "" : key);
            m.put("state", AmooQueue.stateOf(key));
            startOutPump();
            outQueue.offer("0\u0001" + m.toString());
        } catch (Throwable ignored) {
        }
    }

    /** 某个会话有新动静：通知本机界面重绘（推给电脑由 l2 通道负责） */
    public static void notifyChanged(String key) {
        localKey = key == null ? "" : key;
        Runnable r = localListener;
        if (r != null) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    }
    private static long taskSeq = 0;
    private static Context appCtx;

    private WsServer() {
    }

    static final class Conn {
        Socket sock;
        OutputStream out;
        volatile boolean alive = true;
        // 这个客户端认不认传输层 v1 的标准结构（订阅时声明）。认了就不再给它发旧的 msgs，避免一条消息到两次
        volatile boolean l2 = false;
    }

    public static int clientCount() {
        synchronized (clients) {
            int n = 0;
            for (Conn c : clients) if (c.alive) n++;
            return n;
        }
    }

    /** HTTP 升级成 WebSocket，然后进读循环（这个线程会被一直占用） */
    public static void accept(Context ctx, Socket sock, InputStream in, String head) throws Exception {
        appCtx = ctx.getApplicationContext();
        String key = header(head, "sec-websocket-key");
        if (key == null || key.length() == 0) throw new IOException("缺少 Sec-WebSocket-Key");
        String accept = b64(sha1((key.trim() + GUID).getBytes("UTF-8")));
        OutputStream out = sock.getOutputStream();
        String resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes("UTF-8"));
        out.flush();

        Conn c = new Conn();
        c.sock = sock;
        c.out = out;
        synchronized (clients) {
            clients.add(c);
        }
        Log.i(TAG, "电脑端连上了");
        startWatcher(appCtx);
        try {
            readLoop(c, in);
        } finally {
            c.alive = false;
            synchronized (clients) {
                clients.remove(c);
            }
            Log.i(TAG, "电脑端断开了");
        }
    }

    /* ---------------- 读循环 ---------------- */

    private static void readLoop(Conn c, InputStream in) throws Exception {
        while (c.alive) {
            int b0 = in.read();
            if (b0 < 0) return;
            int b1 = in.read();
            if (b1 < 0) return;
            int opcode = b0 & 0x0f;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7f;
            if (len == 126) {
                len = ((long) in.read() << 8) | in.read();
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | in.read();
            }
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                readFully(in, mask);
            }
            byte[] data = new byte[(int) len];
            readFully(in, data);
            if (mask != null) {
                for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
            }
            if (opcode == 0x8) {           // close
                c.alive = false;
                return;
            } else if (opcode == 0x9) {    // ping
                writeFrame(c, 0xA, data);
                continue;
            } else if (opcode == 0xA) {    // pong
                continue;
            }
            if (opcode == 0x1) {
                try {
                    handleCommand(c, new JSONObject(new String(data, "UTF-8")));
                } catch (Exception e) {
                    Log.w(TAG, "cmd", e);
                }
            }
        }
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n <= 0) throw new IOException("closed");
            off += n;
        }
    }

    /* ---------------- 指令 ---------------- */

    private static void handleCommand(Conn c, JSONObject m) throws Exception {
        String t = m.optString("t", "");
        if ("sub".equals(t)) {
            if (m.optBoolean("l2", false)) c.l2 = true;
            JSONArray keys = m.optJSONArray("keys");
            JSONObject since = m.optJSONObject("since");
            synchronized (subs) {
                if (keys != null) {
                    for (int i = 0; i < keys.length(); i++) {
                        String k = keys.optString(i, "");
                        if (k.length() > 0) subs.add(k);
                    }
                }
                if (since != null) {
                    java.util.Iterator<String> it = since.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        if (!sinceMap.containsKey(k)) sinceMap.put(k, since.optInt(k, 0));
                    }
                }
            }
            JSONObject ack = new JSONObject();
            ack.put("t", "subok");
            send(c, ack.toString());
            return;
        }
        if ("l2-sync".equals(t)) {
            // 新客户端连上/重连：给一次增量，游标对不上就给全量
            String conv = m.optString("conv", "");
            long since = m.optLong("since", -1);
            long last = LinkSession.lastSeq(conv);
            boolean reset = since > last;
            JSONArray msgs = since < 0 || reset
                    ? LinkSession.snapshot(conv, 200)
                    : LinkSession.since(conv, since);
            JSONObject r = new JSONObject();
            r.put("t", "l2");
            r.put("conv", conv);
            r.put("seq", last);
            r.put("reset", reset);
            r.put("msgs", msgs);
            send(c, r.toString());
            return;
        }
        if ("ping".equals(t)) {
            JSONObject p = new JSONObject();
            p.put("t", "pong");
            send(c, p.toString());
            return;
        }
        if ("unsub".equals(t)) {
            String k = m.optString("key", "");
            synchronized (subs) {
                subs.remove(k);
            }
            return;
        }
    }

    /** 现在有没有电脑连着实时通道 */
    public static boolean hasClient() {
        ArrayList<Conn> list;
        synchronized (clients) {
            list = new ArrayList<Conn>(clients);
        }
        for (Conn c : list) {
            if (c.alive) return true;
        }
        return false;
    }

    /** 会话被删了：取消订阅，别再盯着它 */
    public static void dropKey(String key) {
        if (key == null) return;
        synchronized (subs) {
            subs.remove(key);
            sinceMap.remove(key);
        }
    }

    /* ---------------- 盯会话、推增量 ---------------- */

    private static void startWatcher(final Context ctx) {
        if (watcherStarted) return;
        watcherStarted = true;
        // 传输层 v1：消息顺序/去重/媒体目录都在这一层
        LinkSession.init(ctx);
        Thread th = new Thread(new Runnable() {
            public void run() {
                long lastTasks = 0;
                long lastSweep = 0;
                HashMap<String, Long> lastSyncAt = new HashMap<String, Long>();
                while (true) {
                    try {
                        if (clientCount() == 0) {
                            dirty.clear();
                            dirtyAll = false;
                            Thread.sleep(500);
                            continue;
                        }
                        ArrayList<String> keys;
                        synchronized (subs) {
                            keys = new ArrayList<String>(subs);
                        }
                        lastSyncAt.keySet().retainAll(keys);   // 取消订阅的会话别留在节流表里
                        // 取出这一轮要同步的会话：有事件就是事件点名的那些
                        boolean all = dirtyAll;
                        dirtyAll = false;
                        ArrayList<String> batch = new ArrayList<String>(dirty);
                        dirty.clear();
                        long now0 = System.currentTimeMillis();
                        // 事件通道通不通：60 秒内收到过事件就算通
                        boolean eventMode = lastEventAt > 0 && (now0 - lastEventAt) < 60000;
                        if (all) {
                            batch = keys;
                            lastSweep = now0;
                        } else if (batch.isEmpty()) {
                            // 事件模式：10 秒兜底扫一遍（订阅通常只有 1 个会话，成本可忽略，
                            // 但能兜住事件漏帧）；事件通道不通：退回原来的 200ms 轮询，保证不比以前慢
                            long gap = eventMode ? 10000 : 200;
                            if (now0 - lastSweep > gap) {
                                lastSweep = now0;
                                batch = keys;
                            }
                        }
                        for (String k : batch) {
                            if (!keys.contains(k)) continue;                    // 没订阅的会话不推
                            Long prev = lastSyncAt.get(k);
                            if (prev != null && now0 - prev < 120) continue;    // 同一会话 120ms 内只同步一次
                            lastSyncAt.put(k, now0);
                            int since;
                            synchronized (subs) {
                                Integer v = sinceMap.get(k);
                                since = v == null ? 0 : v;
                            }
                            JSONObject r = LocalServer.amooSync(ctx, k, since);
                            JSONArray msgs = r.optJSONArray("messages");
                            if (msgs != null && msgs.length() > 0) {
                                int seq = r.optInt("seq", since);
                                synchronized (subs) {
                                    sinceMap.put(k, seq);
                                }
                                // 传输层 v1：这一批数据已经拿到了，顺手转成标准结构推给新客户端
                                JSONArray l2 = LinkSession.ingest(k, msgs, seq);
                                if (l2.length() > 0) {
                                    JSONObject m2 = new JSONObject();
                                    m2.put("t", "l2");
                                    m2.put("conv", k);
                                    m2.put("seq", LinkSession.lastSeq(k));
                                    m2.put("msgs", l2);
                                    broadcast(m2.toString(), 2);   // 新结构：只给认 l2 的客户端
                                }
                                localKey = k;
                                Runnable lr = localListener;
                                if (lr != null) { try { lr.run(); } catch (Throwable ignored) {} }
                            }
                        }
                        // 任务列表：跟上一份比出增量再推，电脑端不用再轮询
                        long now = System.currentTimeMillis();
                        if (now - lastTasks > 1000) {
                            lastTasks = now;
                            JSONObject sync = LocalServer.gwSync(ctx, (int) taskSeq, 500);
                            if (sync.optBoolean("ok", false)) {
                                int seq = sync.optInt("seq", 0);
                                boolean reset = sync.optBoolean("reset", false);
                                JSONArray evs = sync.optJSONArray("events");
                                taskSeq = seq;
                                JSONObject tj = new JSONObject();
                                tj.put("t", "tasks");
                                tj.put("seq", seq);
                                if (reset) {
                                    // 我们这边的游标跟不上了，让电脑端自己重拉一份全量
                                    tj.put("reset", true);
                                    broadcast(tj.toString());
                                } else if (evs != null && evs.length() > 0) {
                                    tj.put("events", evs);
                                    broadcast(tj.toString());
                                }
                            }
                        }
                        // 有活就马上下一轮，没活就歇一下（不产生任何 RPC）
                        Thread.sleep(batch.isEmpty() ? (eventMode ? 150 : 60) : 20);
                    } catch (InterruptedException e) {
                        return;
                    } catch (Throwable e) {
                        try {
                            Thread.sleep(500);
                        } catch (InterruptedException ignored) {
                            return;
                        }
                    }
                }
            }
        }, "steplink-ws-watch");
        th.setDaemon(true);
        th.start();
    }

    /* ---------------- 消息归一 ---------------- */

    /** 网关的原始消息拍成两端通用的形状：who / seq / ts / thinking / tools 都要有 */

    private static JSONObject normOne(JSONObject m) throws Exception {
        String role = m.optString("role", "");
        String text = plainText(m.opt("content"));
        if (text.length() == 0) text = m.optString("text", "");
        StringBuilder th = new StringBuilder();
        Object think = m.opt("thinking");
        if (think instanceof JSONArray) {
            JSONArray a = (JSONArray) think;
            for (int i = 0; i < a.length(); i++) {
                if (th.length() > 0) th.append("\n");
                th.append(String.valueOf(a.opt(i)));
            }
        } else if (think != null) {
            th.append(String.valueOf(think));
        }
        JSONArray tools = new JSONArray();
        JSONArray tcs = m.optJSONArray("toolCalls");
        if (tcs != null) {
            for (int i = 0; i < tcs.length(); i++) {
                JSONObject tc = tcs.optJSONObject(i);
                if (tc != null && tc.optString("name", "").length() > 0) tools.put(tc.optString("name"));
            }
        }
        if (text.trim().length() == 0 && th.toString().trim().length() == 0 && tools.length() == 0) {
            return null;
        }
        JSONObject n = new JSONObject();
        boolean isUser = "user".equals(role);
        n.put("who", isUser ? "me" : "amoo");
        String rid = m.optString("runId", "");
        String src = "amoo";
        if (isUser) src = rid.startsWith("slc") ? "pc" : "phone";
        n.put("src", src);
        JSONObject sc = m.optJSONObject("__stepclaw");
        n.put("seq", sc == null ? 0 : sc.optInt("seq", 0));
        n.put("text", text);
        n.put("thinking", th.toString());
        n.put("tools", tools);
        n.put("stopReason", m.optString("stopReason", ""));
        n.put("timestamp", m.optLong("timestamp", 0));
        return n;
    }

    /** content 可能是字符串，也可能是 [{type,text}] 数组 */
    private static String plainText(Object c) {
        if (c == null) return "";
        if (c instanceof String) return (String) c;
        if (c instanceof JSONArray) {
            JSONArray a = (JSONArray) c;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                Object it = a.opt(i);
                if (it instanceof JSONObject) {
                    JSONObject o = (JSONObject) it;
                    String s = o.optString("text", "");
                    if (s.length() == 0) s = o.optString("content", "");
                    if (s.length() > 0) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(s);
                    }
                } else if (it != null) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(String.valueOf(it));
                }
            }
            return sb.toString();
        }
        return String.valueOf(c);
    }

    /* ---------------- 发帧 ---------------- */

    public static void broadcast(String text) {
        broadcast(text, 0);
    }

    /**
     * mode: 0 = 所有人；1 = 只要不支持新结构的（旧 msgs）；2 = 只要支持新结构的（l2）
     * 这样新旧客户端各拿一份，同一条消息不会再送到同一个客户端两次。
     */
    public static void broadcast(String text, int mode) {
        ArrayList<Conn> list;
        synchronized (clients) {
            list = new ArrayList<Conn>(clients);
        }
        for (Conn c : list) {
            if (!c.alive) continue;
            if (mode == 1 && c.l2) continue;
            if (mode == 2 && !c.l2) continue;
            try {
                writeFrame(c, 0x1, text.getBytes("UTF-8"));
            } catch (Throwable e) {
                c.alive = false;
            }
        }
    }

    private static void send(Conn c, String text) {
        try {
            writeFrame(c, 0x1, text.getBytes("UTF-8"));
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void writeFrame(Conn c, int opcode, byte[] payload) throws IOException {
        OutputStream out = c.out;
        if (out == null) throw new IOException("no out");
        int len = payload.length;
        byte[] head;
        if (len < 126) {
            head = new byte[]{(byte) (0x80 | opcode), (byte) len};
        } else if (len < 65536) {
            head = new byte[]{(byte) (0x80 | opcode), 126, (byte) (len >> 8), (byte) len};
        } else {
            head = new byte[]{(byte) (0x80 | opcode), 127,
                    0, 0, 0, 0,
                    (byte) (len >> 24), (byte) (len >> 16), (byte) (len >> 8), (byte) len};
        }
        out.write(head);
        out.write(payload);
        out.flush();
    }

    /* ---------------- 小工具 ---------------- */

    private static String header(String head, String name) {
        if (head == null) return null;
        String[] lines = head.split("\r\n");
        for (String ln : lines) {
            int i = ln.indexOf(':');
            if (i <= 0) continue;
            if (ln.substring(0, i).trim().equalsIgnoreCase(name)) {
                return ln.substring(i + 1).trim();
            }
        }
        return null;
    }

    private static byte[] sha1(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        return md.digest(data);
    }

    private static String b64(byte[] data) {
        return android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP);
    }
}
