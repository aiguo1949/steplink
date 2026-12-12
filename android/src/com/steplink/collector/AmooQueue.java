package com.steplink.collector;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;

/**
 * 会话发送队列：上一个任务还在跑的时候，新消息先排队，等这一轮落完结果再自动发出去。
 * 手机端自己发的、电脑端发来的都走这里，保证两边行为一致。
 *
 * 要点：
 * 1. 队列落盘（amoo-queue.json），进程被杀/重启后照样还在，不会凭空消失；
 * 2. 发送失败不立刻丢，隔一会儿重试，最多试 3 次；
 * 3. 判断「上一轮结束没有」多留几手，读不到时不要急着发。
 */
public final class AmooQueue {

    private static final long POLL_MS = 1200;                 // 忙的时候多久看一次进度
    private static final long RETRY_GAP_MS = 20 * 1000;       // 发送失败后隔多久再试
    private static final long GIVE_UP_MS = 10 * 60 * 1000;    // 一条消息最多重试 10 分钟
    private static final int MAX_TRIES = 200;                 // 实际靠上面的时间兜底
    private static final HashMap<String, String> lastErr = new HashMap<String, String>();
    // 刚中止过这一轮：下一轮判定直接当作「已结束」，让排队消息立刻发出去
    private static final HashMap<String, Boolean> forceIdle = new HashMap<String, Boolean>();
    private static final String FILE = "amoo-queue.json";

    // 每项: {id, text, src, tries, nextAt}
    private static final HashMap<String, ArrayList<String[]>> pending =
            new HashMap<String, ArrayList<String[]>>();
    private static final HashMap<String, Boolean> working = new HashMap<String, Boolean>();
    private static boolean loopStarted = false;
    private static Context appCtx = null;

    private AmooQueue() {
    }

    /** 进程起来时调一次：把上次没发完的队列读回来 */
    public static void init(Context ctx) {
        if (ctx == null) return;
        appCtx = ctx.getApplicationContext();
        synchronized (pending) {
            load();
            if (hasWork()) startWorker();
        }
    }

    /** 排进队列；key 是会话，text 是要发的话，src 是 pc / phone */
    public static void enqueue(Context ctx, String key, String text, String src) {
        enqueue(ctx, key, text, src, null);
    }

    /** 带幂等键入队：直发超时转队列时沿用同一个键，服务端才不会当成两条 */
    public static void enqueue(Context ctx, String key, String text, String src, String itemId) {
        key = norm(key);
        if (key.length() == 0 || text == null || text.trim().length() == 0) return;
        if (ctx != null) appCtx = ctx.getApplicationContext();
        synchronized (pending) {
            ArrayList<String[]> list = pending.get(key);
            if (list == null) {
                list = new ArrayList<String[]>();
                pending.put(key, list);
            }
            // 内网和中转可能把同一条消息各送一遍，这里按内容去重，别重复排队
            String dup = text.trim();
            long now0 = System.currentTimeMillis();
            for (String[] it : list) {
                if (!it[1].trim().equals(dup)) continue;
                long born = parseLong(it[0].split("-")[0]);
                int tr = it.length > 3 ? parseInt(it[3]) : 0;
                if (tr == 0 && (born == 0 || now0 - born < 120000)) return;
            }
            String qid = (itemId != null && itemId.length() > 0) ? itemId
                    : System.currentTimeMillis() + "-" + (int) (Math.random() * 1000);
            list.add(new String[]{qid,
                    text, src == null || src.length() == 0 ? "phone" : src, "0", "0", "0"});
            save();
            startWorker();
            pending.notifyAll();
        }
        try { WsServer.notifyChanged(key); } catch (Throwable ignored) {}
        publishState(key);
    }

    /** 排队中的消息（界面显示在输入框上面） */
    public static JSONArray list(String key) {
        JSONArray out = new JSONArray();
        key = norm(key);
        synchronized (pending) {
            ArrayList<String[]> list = pending.get(key);
            if (list == null) return out;
            for (String[] it : list) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", it[0]);
                    o.put("text", it[1]);
                    o.put("src", it[2]);
                    o.put("tries", it.length > 3 ? parseInt(it[3]) : 0);
                    String er = lastErr.get(key);
                    if (er != null && er.length() > 0) o.put("err", er);
                    out.put(o);
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    /** 撤销一条还没发出去的排队消息 */
    public static boolean cancel(String key, String id) {
        key = norm(key);
        synchronized (pending) {
            ArrayList<String[]> list = pending.get(key);
            if (list == null) return false;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i)[0].equals(id)) {
                    list.remove(i);
                    if (list.isEmpty()) pending.remove(key);
                    save();
                    synchronized (cancelled) {
                        cancelled.add(id);
                        if (cancelled.size() > 200) cancelled.clear();
                    }
                    publishState(key);
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 快速发送：这一轮没在跑就直接发出去，不进队列，省掉排队那一两秒。
     * 只有确实在跑、或者队列里已经积压时才排队，保证顺序。
     */
    public static JSONObject fastSend(Context ctx, String key, String text, String src) {
        String k = norm(key);
        JSONObject out = new JSONObject();
        try {
            synchronized (pending) {
                ArrayList<String[]> l = pending.get(k);
                if (l != null && !l.isEmpty()) {
                    enqueue(ctx, k, text, src);
                    out.put("ok", true);
                    out.put("queued", true);
                    out.put("why", "前面还有没发出去的");
                    return out;
                }
            }
            // 上一轮还在跑（本地标记）：排队，等它回完再发，界面会显示「排队中」
            if (isRunning(k)) {
                enqueue(ctx, k, text, src);
                out.put("ok", true);
                out.put("queued", true);
                out.put("why", "上一轮还在跑");
                return out;
            }
            // 幂等键在「按下发送」这一刻定死：直发、转队列、重试全都复用它，
            // 服务端只认键不认内容，中途换键就会落两条（之前重复消息就是这么来的）
            String idem = ("pc".equals(src) ? "slc-" : "slp-") + System.currentTimeMillis()
                    + "-" + (int) (Math.random() * 10000);
            String err = send(k, text, src, idem);
            if (err == null) {
                markRunning(k);
                out.put("ok", true);
                out.put("direct", true);
                return out;
            }
            enqueue(ctx, k, text, src, idem);    // 直发失败才排队，重试沿用同一个键
            out.put("ok", true);
            out.put("queued", true);
            out.put("why", err);
            return out;
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
            return out;
        }
    }

    /* ---------------- 本地“这一轮还在跑”标记 ---------------- */
    // 不去问服务器（那次往返几百毫秒到十几秒，之前就是因为这个把排队判定删了），
    // 只记“我最近发过一条、还没看到 Amoo 的回复”。看到回复就清掉。
    private static final java.util.HashMap<String, Long> runningAt =
            new java.util.HashMap<String, Long>();
    // 已经被用户撤销的条目：就算已经出队、正在发送线程手里，也要拦住
    private static final java.util.HashSet<String> cancelled =
            new java.util.HashSet<String>();
    // 连续读不到历史次数：读不到就不该无限期压着队列
    private static final java.util.HashMap<String, Integer> busyFails =
            new java.util.HashMap<String, Integer>();

    static void markRunning(String key) {
        synchronized (runningAt) {
            runningAt.put(norm(key), System.currentTimeMillis());
        }
        publishState(key);
    }

    static void markIdle(String key) {
        synchronized (runningAt) {
            runningAt.remove(norm(key));
        }
        // 叫醒排队线程，让它立刻检查能不能发下一条
        synchronized (pending) {
            pending.notifyAll();
        }
        publishState(key);
    }

    static boolean isRunning(String key) {
        Long t;
        synchronized (runningAt) {
            t = runningAt.get(norm(key));
        }
        if (t == null) return false;
        // 超过 3 分钟没动静就当它跑完了，别一直把消息压在队列里
        return System.currentTimeMillis() - t < 180000;
    }

    static boolean isCancelled(String itemId) {
        synchronized (cancelled) {
            return itemId != null && cancelled.contains(itemId);
        }
    }

    /** 这个会话当前状态：在不在跑 + 排队里的消息。两端都靠它保持一致 */
    public static JSONObject stateOf(String key) {
        String k = norm(key);
        JSONObject o = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            synchronized (pending) {
                ArrayList<String[]> l = pending.get(k);
                if (l != null) {
                    for (String[] it : l) {
                        if (it == null) continue;
                        JSONObject q = new JSONObject();
                        q.put("id", it[0] == null ? "" : it[0]);
                        q.put("text", it.length > 1 && it[1] != null ? it[1] : "");
                        q.put("src", it.length > 2 && it[2] != null ? it[2] : "");
                        q.put("tries", it.length > 3 ? parseInt(it[3]) : 0);
                        arr.put(q);
                    }
                }
            }
            o.put("ok", true);
            o.put("running", isRunning(k));
            o.put("items", arr);
        } catch (Throwable e) {
            try {
                o.put("ok", false);
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    /** 状态一变就推给电脑端，两边显示保持一致 */
    static void publishState(String key) {
        try {
            WsServer.pushState(norm(key));
        } catch (Throwable ignored) {
        }
        try {
            WsServer.notifyLocal();
        } catch (Throwable ignored) {
        }
    }

    /** 中止后放行：这一轮已经叫停了，排队里的下一条可以立刻发 */
    public static void releaseNow(String key) {
        key = norm(key);
        synchronized (forceIdle) {
            forceIdle.put(key, Boolean.TRUE);
        }
        markIdle(key);
        synchronized (pending) {
            pending.notifyAll();
        }
    }

    /** 清空某个会话的排队（中止任务时用），返回清掉几条 */
    public static int clear(String key) {
        key = norm(key);
        synchronized (pending) {
            ArrayList<String[]> list = pending.remove(key);
            int n = list == null ? 0 : list.size();
            if (n > 0) save();
            return n;
        }
    }

    /** 这个会话还有几条在排队（界面可以显示提示） */
    public static int pendingCount(String key) {
        key = norm(key);
        synchronized (pending) {
            ArrayList<String[]> list = pending.get(key);
            return list == null ? 0 : list.size();
        }
    }

    private static String norm(String key) {
        String k = key == null ? "" : key.trim();
        if (k.startsWith("amoo:")) k = k.substring(5);
        return k;
    }

    private static boolean hasWork() {
        for (String k : pending.keySet()) {
            ArrayList<String[]> l = pending.get(k);
            if (l != null && !l.isEmpty()) return true;
        }
        return false;
    }

    private static void startWorker() {
        if (loopStarted) return;
        loopStarted = true;
        Thread th = new Thread(new Runnable() {
            public void run() {
                work();
            }
        }, "amoo-queue");
        th.setDaemon(true);
        th.start();
    }

    private static void work() {
        // 一轮一轮扫所有会话；每个会话各自一个线程去发，互不耽误
        while (true) {
            try {
                tick();
            } catch (Throwable ignored) {
            }
            synchronized (pending) {
                try {
                    pending.wait(POLL_MS);   // 有新消息会立刻唤醒，不用等满
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    private static void tick() {
        java.util.List<String> keys;
        synchronized (pending) {
            keys = new ArrayList<String>(pending.keySet());
        }
        for (String k : keys) {
            final String key = k;
            final String[] item;
            synchronized (pending) {
                if (working.containsKey(k)) continue;
                ArrayList<String[]> l = pending.get(k);
                if (l == null || l.isEmpty()) continue;
                String[] head = l.get(0);
                long nextAt = head.length > 4 ? parseLong(head[4]) : 0;
                if (nextAt > System.currentTimeMillis()) continue;   // 等重试时间
                working.put(k, Boolean.TRUE);
                item = head;
            }
            // 一个会话一个线程：A 会话在长任务时，B 会话的消息照样马上发
            Thread th = new Thread(new Runnable() {
                public void run() {
                    try {
                        long now0 = System.currentTimeMillis();
                        long firstAt0 = item.length > 5 ? parseLong(item[5]) : 0;
                        if (firstAt0 == 0) firstAt0 = now0;
                        // 其实早就到了（Amoo 自己记进历史了），不重复发
                        if (alreadyInHistory(key, item[1], firstAt0)) {
                            drop(key, item[0], null);
                            return;
                        }
                        // 用户已经撤销了这条：直接丢掉，绝不发出去
                        if (isCancelled(item[0])) {
                            drop(key, item[0], null);
                            return;
                        }
                        // 这个会话上一轮还在跑：等下一轮再看，不占着别的会话
                        if (busyState(key) != 0) return;
                        String err = send(key, item[1], item[2], item[0]);
                        if (err == null) markRunning(key);
                        drop(key, item[0], err);
                    } catch (Throwable ignored) {
                    } finally {
                        synchronized (pending) {
                            working.remove(key);
                            save();
                        }
                    }
                }
            }, "amoo-send");
            th.setDaemon(true);
            th.start();
        }
    }

    /** 把队头那条处理掉：成功就出队；失败按时间重试，超时就放弃并记下原因 */
    private static void drop(String key, String itemId, String err) {
        synchronized (pending) {
            ArrayList<String[]> list = pending.get(key);
            if (list == null || list.isEmpty()) return;
            String[] head = list.get(0);
            if (itemId != null && !itemId.equals(head[0])) return;   // 队头换了（被撤销/插队），别乱删
            int tries = head.length > 3 ? parseInt(head[3]) : 0;
            long first = head.length > 5 ? parseLong(head[5]) : 0;
            tries++;
            long nowMs = System.currentTimeMillis();
            if (first == 0) first = nowMs;
            boolean giveUp = tries >= MAX_TRIES || (nowMs - first) >= GIVE_UP_MS;
            if (err == null) {
                lastErr.remove(key);
                list.remove(0);
                if (list.isEmpty()) pending.remove(key);
            } else if (giveUp) {
                lastErr.put(key, err);
                list.remove(0);
                if (list.isEmpty()) pending.remove(key);
            } else if (head.length > 5) {
                lastErr.put(key, err);
                head[3] = String.valueOf(tries);
                head[5] = String.valueOf(first);
                head[4] = String.valueOf(nowMs + RETRY_GAP_MS);
                if (list.size() > 1) {
                    list.remove(0);
                    list.add(head);
                }
            }
            save();
        }
    }

    /**
     * 这一轮结束没有：1 还在跑，0 结束了，-1 读不到
     */
    private static int busyState(String key) {
        synchronized (forceIdle) {
            if (forceIdle.remove(key) != null) return 0;
        }
        JSONObject r = null;
        for (int i = 0; i < 2; i++) {
            try {
                JSONObject pr = new JSONObject();
                pr.put("sessionKey", key);
                pr.put("sessionId", key);
                pr.put("limit", 4);
                r = OpenClawClient.call(appCtx, "chat.history", pr, 15000);
            } catch (Throwable e) {
                r = null;
            }
            if (r != null && r.optBoolean("ok", false)) break;
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
            }
        }
        // 读不到就先当还没结束；但连续读不到几次就别死等，直接放行，
        // 否则遇到读不出历史的会话，队列会一直卡着不发
        if (r == null || !r.optBoolean("ok", false)) {
            int f = 0;
            synchronized (busyFails) {
                Integer v = busyFails.get(key);
                f = v == null ? 1 : v.intValue() + 1;
                busyFails.put(key, Integer.valueOf(f));
                if (f >= 3) busyFails.remove(key);
            }
            return f >= 3 ? 0 : 1;
        }
        synchronized (busyFails) {
            busyFails.remove(key);
        }
        JSONObject pl = r.optJSONObject("payload");
        if (pl != null && (pl.optBoolean("running", false) || pl.optBoolean("busy", false))) return 1;
        JSONArray msgs = pl == null ? null : pl.optJSONArray("messages");
        if (msgs == null || msgs.length() == 0) return 0;
        JSONObject last = msgs.optJSONObject(msgs.length() - 1);
        if (last == null) return 0;
        String role = last.optString("role", "");
        if ("user".equals(role)) return 1;                        // 用户那条还没有回复
        String stop = last.optString("stopReason", "");
        if (stop.length() == 0) stop = last.optString("stop_reason", "");
        // 谁在调工具就说明还在跑
        if ("TOOL_CALLS".equals(stop) || "tool_use".equals(stop)
                || stop.toLowerCase().startsWith("tool")) return 1;
        // 走到这里：最后一条是助手的完整回复，这一轮结束了
        return 0;
    }

    /** 这条消息是不是已经在会话历史里了（Amoo 可能自己就记进去了，别重复发） */
    private static boolean alreadyInHistory(String key, String text, long since) {
        if (key == null || key.length() == 0 || text == null) return false;
        String probe = text.trim();
        if (probe.length() == 0) return false;
        if (probe.length() > 12) probe = probe.substring(0, 12);
        JSONObject r = null;
        try {
            JSONObject pr = new JSONObject();
            pr.put("sessionKey", key);
            pr.put("sessionId", key);
            pr.put("limit", 12);
            r = OpenClawClient.call(appCtx, "chat.history", pr, 15000);
        } catch (Throwable e) {
            r = null;
        }
        if (r == null || !r.optBoolean("ok", false)) return false;
        JSONObject pl = r.optJSONObject("payload");
        JSONArray msgs = pl == null ? null : pl.optJSONArray("messages");
        if (msgs == null) return false;
        for (int i = msgs.length() - 1; i >= 0; i--) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            if (!"user".equals(m.optString("role", ""))) continue;
            long ts = m.optLong("timestamp", 0);
            if (since > 0 && ts > 0 && ts < since - 120000) continue;
            String t = textOf(m).trim();
            if (t.length() > 12) t = t.substring(0, 12);
            if (t.equals(probe)) return true;
        }
        return false;
    }

    private static String textOf(JSONObject m) {
        try {
            Object c = m.opt("content");
            if (c == null) return "";
            if (c instanceof String) return (String) c;
            if (c instanceof JSONArray) {
                StringBuilder sb = new StringBuilder();
                JSONArray a = (JSONArray) c;
                for (int i = 0; i < a.length(); i++) {
                    Object o = a.opt(i);
                    if (o instanceof JSONObject) sb.append(((JSONObject) o).optString("text", ""));
                    else if (o != null) sb.append(o);
                }
                return sb.toString();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String send(String key, String text, String src, String itemId) {
        try {
            JSONObject pr = new JSONObject();
            pr.put("sessionId", key);
            pr.put("sessionKey", key);
            pr.put("text", text);
            pr.put("src", src);
            // 同一条排队消息永远用同一个幂等键：重试、内网+中转双通道都只会落一条
            String idem;
            if (itemId != null && (itemId.startsWith("slp-") || itemId.startsWith("slc-")
                    || itemId.startsWith("slq-"))) {
                idem = itemId;
            } else {
                idem = "slq-" + (itemId == null ? System.currentTimeMillis() : itemId);
            }
            pr.put("idempotencyKey", idem);
            JSONObject r = OpenClawClient.call(appCtx, "chat.send", pr, 60000);
            if (r == null) return "没有返回";
            if (r.optBoolean("ok", true)) return null;
            String er = r.optString("error", "");
            if (er.length() == 0) {
                JSONObject eb = r.optJSONObject("error");
                if (eb != null) er = eb.optString("message", "");
            }
            return er.length() == 0 ? "发送被拒" : er;
        } catch (Throwable e) {
            return String.valueOf(e.getMessage());
        }
    }

    /* ---------- 落盘 ---------- */

    private static File file() {
        if (appCtx == null) return null;
        return new File(appCtx.getFilesDir(), FILE);
    }

    private static void save() {
        File f = file();
        if (f == null) return;
        try {
            JSONObject root = new JSONObject();
            for (String k : pending.keySet()) {
                ArrayList<String[]> l = pending.get(k);
                if (l == null || l.isEmpty()) continue;
                JSONArray arr = new JSONArray();
                for (String[] it : l) {
                    JSONObject o = new JSONObject();
                    o.put("id", it[0]);
                    o.put("text", it[1]);
                    o.put("src", it[2]);
                    o.put("tries", it.length > 3 ? parseInt(it[3]) : 0);
                    o.put("nextAt", it.length > 4 ? parseLong(it[4]) : 0);
                    o.put("firstAt", it.length > 5 ? parseLong(it[5]) : 0);
                    arr.put(o);
                }
                root.put(k, arr);
            }
            FileOutputStream fo = new FileOutputStream(f);
            fo.write(root.toString().getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {
        }
    }

    private static void load() {
        File f = file();
        if (f == null || !f.exists()) return;
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream fi = new FileInputStream(f);
            int n = fi.read(buf);
            fi.close();
            if (n <= 0) return;
            JSONObject root = new JSONObject(new String(buf, 0, n, "UTF-8"));
            Iterator<String> it = root.keys();
            while (it.hasNext()) {
                String k = it.next();
                JSONArray arr = root.optJSONArray(k);
                if (arr == null) continue;
                ArrayList<String[]> l = new ArrayList<String[]>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String t = o.optString("text", "");
                    if (t.length() == 0) continue;
                    l.add(new String[]{o.optString("id", String.valueOf(System.currentTimeMillis())),
                            t, o.optString("src", "phone"),
                            String.valueOf(o.optInt("tries", 0)),
                            String.valueOf(o.optLong("nextAt", 0)),
                            String.valueOf(o.optLong("firstAt", 0))});
                }
                if (!l.isEmpty()) pending.put(norm(k), l);
            }
        } catch (Throwable ignored) {
        }
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable e) {
            return 0;
        }
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (Throwable e) {
            return 0;
        }
    }
}
