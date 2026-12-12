package com.steplink.collector;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;

/**
 * 会话变更日志：给电脑端提供「按 seq 增量」和「删除墓碑」。
 *
 * 落盘在 filesDir/sync_log.json，结构和内容是：
 *   seq     单调递增的版本号，只增不减
 *   events  最近若干条变更事件 {seq, type:add|update|del, id, key, item, ts}
 *   state   key -> 上次快照的指纹（标题/更新时间/置顶/状态），用来判断这轮变了什么
 *
 * 电脑端只需要记住上次收到的 seq，下次带 since 过来，就只拿增量。
 * 删掉的会话会留一条 del 墓碑，对方才知道要把它去掉，而不是永远等不到更新。
 */
public final class SyncLog {

    private static final String FILE = "sync_log.json";
    private static final int MAX_EVENTS = 600;
    private static final Object LOCK = new Object();
    // 每次比对都要读一次文件太浪费，进程内留一份，App 重启才重新读盘
    private static JSONObject CACHED;

    private SyncLog() {
    }

    private static JSONObject fresh() {
        JSONObject o = new JSONObject();
        try {
            o.put("seq", 0);
            o.put("events", new JSONArray());
            o.put("state", new JSONObject());
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject load(Context ctx) {
        if (CACHED != null) return CACHED;
        File f = new File(ctx.getApplicationContext().getFilesDir(), FILE);
        if (!f.exists()) return fresh();
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            JSONObject o = new JSONObject(new String(bo.toByteArray(), "UTF-8"));
            if (o.optJSONArray("events") == null) o.put("events", new JSONArray());
            if (o.optJSONObject("state") == null) o.put("state", new JSONObject());
            CACHED = o;
            return o;
        } catch (Throwable e) {
            CACHED = fresh();
            return CACHED;
        }
    }

    private static void save(Context ctx, JSONObject o) {
        CACHED = o;
        File dir = ctx.getApplicationContext().getFilesDir();
        File f = new File(dir, FILE);
        File tmp = new File(dir, FILE + ".tmp");
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(o.toString().getBytes("UTF-8"));
            out.flush();
            out.close();
            if (f.exists() && !f.delete()) {
                // 删不掉就直接覆盖写，别因为一个旧文件把整条同步链卡死
            }
            if (!tmp.renameTo(f)) {
                FileOutputStream out2 = new FileOutputStream(f);
                out2.write(o.toString().getBytes("UTF-8"));
                out2.flush();
                out2.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 一条会话的指纹：任意一项变了就算一次更新 */
    private static String sig(JSONObject it) {
        return it.optString("title", "") + "\u0001"
                + it.optLong("updatedAt", 0) + "\u0001"
                + (it.optBoolean("pinned", false) ? "1" : "0") + "\u0001"
                + it.optString("status", "");
    }

    /**
     * 拿一份完整快照和上次的比，产出变更事件并把游标往前推。
     * 只应该传完整快照（limit 500 那种），传半份会把没出现的会话误判成删除。
     */
    public static JSONObject diff(Context ctx, JSONArray items) {
        synchronized (LOCK) {
            try {
            JSONObject db = load(ctx);
            int seq = db.optInt("seq", 0);
            JSONObject state = db.optJSONObject("state");
            JSONArray events = db.optJSONArray("events");
            JSONObject next = new JSONObject();
            JSONArray produced = new JSONArray();
            HashSet<String> seen = new HashSet<String>();
            long now = System.currentTimeMillis();

            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    if (it == null) continue;
                    // 统一用 id 当主键：任务用 t-xxx，会话用 amoo:xxx，互不冲突
                    String id = it.optString("id", "");
                    if (id.length() == 0) id = it.optString("key", "");
                    if (id.length() == 0) continue;
                    seen.add(id);
                    String cur = sig(it);
                    String prev = state.optString(id, "");
                    if (prev.length() == 0 || !prev.equals(cur)) {
                        seq++;
                        JSONObject ev = new JSONObject();
                        ev.put("seq", seq);
                        ev.put("type", prev.length() == 0 ? "add" : "update");
                        ev.put("id", id);
                        ev.put("key", it.optString("key", ""));
                        ev.put("item", it);
                        ev.put("ts", now);
                        events.put(ev);
                        produced.put(ev);
                    }
                    next.put(id, cur);
                }
            }

            // 墓碑：上轮有、这轮没了（删除 / 隐藏 / 改名后被合并都走这里）
            ArrayList<String> gone = new ArrayList<String>();
            Iterator<String> kit = state.keys();
            while (kit.hasNext()) {
                String k = kit.next();
                if (!seen.contains(k)) gone.add(k);
            }
            for (int i = 0; i < gone.size(); i++) {
                String k = gone.get(i);
                seq++;
                JSONObject ev = new JSONObject();
                ev.put("seq", seq);
                ev.put("type", "del");
                ev.put("id", k);
                ev.put("key", k);
                ev.put("ts", now);
                events.put(ev);
                produced.put(ev);
            }

            JSONArray trimmed = new JSONArray();
            int from = events.length() > MAX_EVENTS ? events.length() - MAX_EVENTS : 0;
            for (int i = from; i < events.length(); i++) trimmed.put(events.opt(i));

            boolean changed = produced.length() > 0;
            db.put("seq", seq);
            db.put("state", next);
            db.put("events", trimmed);
            CACHED = db;
            // 没变化就别写盘：推送线程每秒来一次，不能每次都动闪存
            if (changed) {
                db.put("savedAt", now);
                save(ctx, db);
            }

            JSONObject r = new JSONObject();
            r.put("seq", seq);
            r.put("events", produced);
            return r;
            } catch (Throwable e) {
                JSONObject r = new JSONObject();
                return r;
            }
        }
    }

    /**
     * 取 since 之后的增量。
     * reset=true 表示对方游标太旧（事件被裁掉了或第一次来），要按整份快照重来。
     */
    public static JSONObject since(Context ctx, int sinceSeq) {
        synchronized (LOCK) {
            try {
            JSONObject db = load(ctx);
            int seq = db.optInt("seq", 0);
            JSONArray events = db.optJSONArray("events");
            JSONArray out = new JSONArray();
            int oldest = seq + 1;
            if (events != null && events.length() > 0) {
                JSONObject first = events.optJSONObject(0);
                if (first != null) oldest = first.optInt("seq", seq + 1);
            }
            boolean reset = sinceSeq <= 0 || sinceSeq > seq || sinceSeq < oldest - 1;
            if (!reset && events != null) {
                for (int i = 0; i < events.length(); i++) {
                    JSONObject ev = events.optJSONObject(i);
                    if (ev != null && ev.optInt("seq", 0) > sinceSeq) out.put(ev);
                }
            }
            JSONObject r = new JSONObject();
            r.put("seq", seq);
            r.put("oldest", oldest);
            r.put("reset", reset);
            r.put("events", out);
            return r;
            } catch (Throwable e) {
                return new JSONObject();
            }
        }
    }

    /** 当前游标，给 PC 端做全量加载后对齐用 */
    public static int seq(Context ctx) {
        return load(ctx).optInt("seq", 0);
    }
}
