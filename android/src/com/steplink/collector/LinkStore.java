package com.steplink.collector;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 消息数据层（协议 v1）。
 *
 * 三件事：按 seq 排序、按 id 去重、按 seq 出增量。
 * 落盘用追加式 JSONL（一条一行），崩溃最多丢最后一行，不会整库损坏。
 *
 * 规则：
 * - 顺序只认 seq，不认本地时间；
 * - 同一条消息（同 id）重复到达只保留一份；
 * - 本地发出、还没拿到服务端 seq 的消息挂在 pending，拿到 seq 后回填。
 */
public final class LinkStore {

    private static final int MAX_PER_CONV = 500;

    /** conv -> (seq -> msg) */
    private final Map<String, TreeMap<Long, LinkMsg>> convs = new HashMap<String, TreeMap<Long, LinkMsg>>();
    /** 幂等去重：按「会话 + id」记，不能全局一张表——
     *  不同会话的消息 id 会撞（都从 1 开始编号就撞），全局记会把后到的那条当成重复丢掉，
     *  表现出来就是某条任务的对话少一大截、或者打开看到的不是自己那条。 */
    private final Set<String> ids = new HashSet<String>();
    /** 本地已显示但还没确认的消息：localId -> msg */
    private final Map<String, LinkMsg> pending = new HashMap<String, LinkMsg>();

    private File dir = null;
    private long ver = 0;

    public synchronized void attach(File baseDir) {
        dir = baseDir;
        if (dir != null && !dir.exists()) dir.mkdirs();
    }

    /** 数据版本号：界面用它判断要不要重绘 */
    public synchronized long version() {
        return ver;
    }

    private TreeMap<Long, LinkMsg> tree(String conv) {
        TreeMap<Long, LinkMsg> t = convs.get(conv);
        if (t == null) {
            t = new TreeMap<Long, LinkMsg>();
            convs.put(conv, t);
        }
        return t;
    }

    /** 装一条消息；返回 true 表示真的新增/更新了（界面需要重绘） */
    public synchronized boolean put(LinkMsg m) {
        if (m == null || m.conv.length() == 0) return false;
        // 幂等：同一条来第二次直接忽略
        if (m.id.length() > 0) {
            String ik = idKey(m.conv, m.id);
            if (ids.contains(ik)) return false;
            ids.add(ik);
        }
        TreeMap<Long, LinkMsg> t = tree(m.conv);
        long key = m.seq > 0 ? m.seq : nextLocalKey(t);
        m.seq = key;
        t.put(key, m);
        while (t.size() > MAX_PER_CONV) t.remove(t.firstKey());
        append(m);
        ver++;
        return true;
    }

    private static String idKey(String conv, String id) {
        return (conv == null ? "" : conv) + "||" + (id == null ? "" : id);
    }

    private long nextLocalKey(TreeMap<Long, LinkMsg> t) {
        // 本地占位用负数，天然排在最前，等拿到真 seq 再回填
        long k = -1;
        while (t.containsKey(k)) k--;
        return k;
    }

    /** 本地先显示一条，返回它的 id；真消息回来时用 confirm 顶掉 */
    public synchronized String addPending(LinkMsg m) {
        if (m == null || m.conv.length() == 0) return "";
        if (m.id.length() == 0) {
            m.id = LinkMsg.deriveId("local", System.nanoTime(), m.text);
        }
        m.state = LinkMsg.ST_SENDING;
        put(m);
        pending.put(m.id, m);
        return m.id;
    }

    /** 服务端确认：把本地占位换成真消息（同 id 或同文本视为同一条） */
    public synchronized boolean confirm(String localId, LinkMsg real) {
        LinkMsg local = pending.remove(localId);
        if (local == null) return false;
        TreeMap<Long, LinkMsg> t = tree(local.conv);
        t.values().remove(local);
        ids.remove(idKey(local.conv, local.id));
        if (real.id.length() == 0) real.id = local.id;
        put(real);
        return true;
    }

    public synchronized void fail(String localId) {
        LinkMsg m = pending.get(localId);
        if (m != null) {
            m.state = LinkMsg.ST_FAILED;
            ver++;
        }
    }

    public synchronized java.util.List<LinkMsg> pendingOf(String conv) {
        ArrayList<LinkMsg> out = new ArrayList<LinkMsg>();
        for (LinkMsg m : pending.values()) {
            if (m.conv.equals(conv)) out.add(m);
        }
        return out;
    }

    /** 会话全量（按 seq 升序） */
    public synchronized ArrayList<LinkMsg> list(String conv, int limit) {
        ArrayList<LinkMsg> out = new ArrayList<LinkMsg>();
        TreeMap<Long, LinkMsg> t = convs.get(conv);
        if (t == null) return out;
        for (LinkMsg m : t.values()) out.add(m);
        if (limit > 0 && out.size() > limit) {
            return new ArrayList<LinkMsg>(out.subList(out.size() - limit, out.size()));
        }
        return out;
    }

    /** 增量：seq 之后的消息（断线重连补差用） */
    public synchronized ArrayList<LinkMsg> since(String conv, long seq) {
        ArrayList<LinkMsg> out = new ArrayList<LinkMsg>();
        TreeMap<Long, LinkMsg> t = convs.get(conv);
        if (t == null) return out;
        for (LinkMsg m : t.tailMap(seq, false).values()) {
            if (m.seq > 0) out.add(m);
        }
        return out;
    }

    public synchronized long lastSeq(String conv) {
        TreeMap<Long, LinkMsg> t = convs.get(conv);
        if (t == null) return 0;
        for (Long k : t.descendingKeySet()) {
            if (k > 0) return k;
        }
        return 0;
    }

    public synchronized void clear(String conv) {
        TreeMap<Long, LinkMsg> t = convs.remove(conv);
        if (t != null) {
            for (LinkMsg m : t.values()) ids.remove(idKey(conv, m.id));
        }
        ver++;
    }

    /** 连内存带落盘一起清掉：从 Amoo 整段重拉前用，不然重启又把旧副本读回来 */
    public synchronized void purge(String conv) {
        clear(conv);
        File f = fileOf(conv);
        if (f != null && f.exists()) {
            // 删不掉就清空，别让旧内容再被读回来
            if (!f.delete()) {
                try {
                    FileOutputStream out = new FileOutputStream(f, false);
                    out.write(new byte[0]);
                    out.flush();
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
        ver++;
    }

    /* ---------------- 落盘 ---------------- */

    private File fileOf(String conv) {
        if (dir == null) return null;
        return new File(dir, LinkMsg.deriveId("conv", 0, conv) + ".jsonl");
    }

    private void append(LinkMsg m) {
        // 还没确认的本地占位不落盘：重启后它既发不出去，又会被当成真消息显示
        if (LinkMsg.ST_SENDING.equals(m.state)) return;
        File f = fileOf(m.conv);
        if (f == null) return;
        try {
            FileOutputStream out = new FileOutputStream(f, true);
            OutputStreamWriter w = new OutputStreamWriter(out, "UTF-8");
            w.write(m.toJson().toString());
            w.write("\n");
            w.flush();
            w.close();
        } catch (Throwable ignored) {
        }
    }

    /** 启动时读回：坏行跳过，不影响其它 */
    public synchronized void load(String conv) {
        File f = fileOf(conv);
        if (f == null || !f.exists()) return;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.length() == 0) continue;
                try {
                    LinkMsg m = LinkMsg.fromJson(new JSONObject(line));
                    if (m.conv.length() == 0) m.conv = conv;
                    if (LinkMsg.ST_SENDING.equals(m.state)) continue;
                    if (m.id.length() > 0) {
                        String ik = idKey(m.conv, m.id);
                        if (ids.contains(ik)) continue;
                        ids.add(ik);
                    }
                    tree(m.conv).put(m.seq, m);
                } catch (Throwable skip) {
                }
            }
            r.close();
            ver++;
        } catch (Throwable ignored) {
        }
    }

    /** 给界面的一次性快照 */
    public synchronized JSONArray snapshot(String conv, int limit) {
        JSONArray a = new JSONArray();
        for (LinkMsg m : list(conv, limit)) a.put(m.toJson());
        return a;
    }
}
