package com.steplink.collector;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 手机端的 Amoo 任务清单。
 * 电脑端点开「我的手机」时，就是读这份清单（走 LocalServer 的 /tasks）。
 * 存成 tasks.json，重启不丢。
 */
public final class TaskStore {

    private static final String FILE = "tasks.json";
    /** 已删除的 id：amoo 清单每次读都会重新合并，只删文件不够，得留个墓碑挡住 */
    private static final String DEL_FILE = "tasks-deleted.json";

    private TaskStore() {}

    private static File delFile(Context c) {
        return new File(c.getFilesDir(), DEL_FILE);
    }

    private static synchronized JSONArray loadDeleted(Context c) {
        JSONArray out = new JSONArray();
        File f = delFile(c);
        if (!f.exists()) return out;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            String s = new String(bos.toByteArray(), "UTF-8").trim();
            if (s.length() > 0) out = new JSONArray(s);
        } catch (Exception ignored) {
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
        return out;
    }

    private static synchronized void saveDeleted(Context c, JSONArray arr) {
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(delFile(c));
            out.write(arr.toString().getBytes("UTF-8"));
            out.flush();
        } catch (Exception ignored) {
        } finally {
            if (out != null) try { out.close(); } catch (Exception ignored) {}
        }
    }

    /** 记一条墓碑（同一个 id 只留一条，最多 500 条） */
    public static synchronized void markDeleted(Context c, String id) {
        if (id == null || id.length() == 0) return;
        JSONArray arr = loadDeleted(c);
        for (int i = 0; i < arr.length(); i++) {
            if (id.equals(arr.optString(i))) return;
        }
        JSONArray next = new JSONArray();
        next.put(id);
        for (int i = 0; i < arr.length() && next.length() < 500; i++) next.put(arr.optString(i));
        saveDeleted(c, next);
    }

    /** 撤墓碑：同 id 被重新创建时用 */
    public static synchronized void clearDeleted(Context c, String id) {
        if (id == null || id.length() == 0) return;
        JSONArray arr = loadDeleted(c);
        JSONArray next = new JSONArray();
        boolean hit = false;
        for (int i = 0; i < arr.length(); i++) {
            String x = arr.optString(i);
            if (id.equals(x)) { hit = true; continue; }
            next.put(x);
        }
        if (hit) saveDeleted(c, next);
    }

    private static boolean isDeleted(JSONArray dels, String id) {
        if (id == null || id.length() == 0) return false;
        for (int i = 0; i < dels.length(); i++) {
            if (id.equals(dels.optString(i))) return true;
        }
        return false;
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), FILE);
    }

    public static synchronized JSONArray load(Context c) {
        JSONArray out = new JSONArray();
        File f = file(c);
        if (!f.exists()) return out;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            String s = new String(bos.toByteArray(), "UTF-8");
            if (s.trim().length() > 0) out = new JSONArray(s);
        } catch (Exception ignored) {
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
        return out;
    }

    private static synchronized void save(Context c, JSONArray arr) {
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(file(c));
            out.write(arr.toString().getBytes("UTF-8"));
            out.flush();
        } catch (Exception ignored) {
        } finally {
            if (out != null) try { out.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * 助手（Amoo）把所有 Amoo 任务写在这些位置，逐个读、全部合并，
     * 不再「谁先有内容用谁」——旧文件残留会把新清单挡掉。
     */
    private static File[] amooFiles(Context c) {
        java.util.List<File> list = new java.util.ArrayList<File>();
        try {
            File ext = c.getExternalFilesDir(null);
            if (ext != null) list.add(new File(ext, "amoo-tasks.json"));
        } catch (Exception ignored) {
        }
        list.add(new File("/sdcard/StepLink/amoo-tasks.json"));
        list.add(new File("/storage/emulated/0/StepLink/amoo-tasks.json"));
        list.add(new File("/sdcard/Download/amoo-tasks.json"));
        return list.toArray(new File[0]);
    }

    /** 读所有 Amoo 清单文件，按 id 去重合并 */
    public static JSONArray loadAmoo(Context c) {
        JSONArray out = new JSONArray();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (File f : amooFiles(c)) {
            if (f == null) continue;
            try {
                if (!f.exists() || f.length() <= 2) continue;
            } catch (Exception ignored) {
                continue;
            }
            FileInputStream in = null;
            try {
                in = new FileInputStream(f);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                String s = new String(bos.toByteArray(), "UTF-8").trim();
                if (s.length() == 0) continue;
                JSONArray src = new JSONArray(s);
                for (int i = 0; i < src.length(); i++) {
                    JSONObject o = src.optJSONObject(i);
                    if (o == null) continue;
                    String id = o.optString("id", "");
                    if (id.length() == 0) {
                        id = "amoo-" + f.getName() + "-" + i;
                        o.put("id", id);
                    }
                    if (seen.contains(id)) continue;
                    seen.add(id);
                    if (!o.has("status")) o.put("status", "pending");
                    o.put("source", "amoo");
                    if (!o.has("updatedAt")) o.put("updatedAt", o.optLong("createdAt", 0));
                    out.put(o);
                }
            } catch (Exception ignored) {
            } finally {
                if (in != null) try { in.close(); } catch (Exception ignored) {}
            }
        }
        return out;
    }

    /** 列表：手机自己的任务 + 助手（Amoo）在手机上跑的任务，按更新时间倒序 */
    public static JSONArray list(Context c) {
        JSONArray dels = loadDeleted(c);
        JSONArray arr = load(c);
        List<JSONObject> tmp = new ArrayList<JSONObject>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (isDeleted(dels, o.optString("id", ""))) continue;
            tmp.add(o);
        }
        JSONArray amoo = loadAmoo(c);
        for (int i = 0; i < amoo.length(); i++) {
            JSONObject o = amoo.optJSONObject(i);
            if (o == null) continue;
            if (isDeleted(dels, o.optString("id", ""))) continue;
            boolean dup = false;
            for (JSONObject x : tmp) {
                if (x.optString("id").equals(o.optString("id"))) {
                    dup = true;
                    break;
                }
            }
            if (!dup) tmp.add(o);
        }
        java.util.Collections.sort(tmp, new java.util.Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                boolean pa = a.optBoolean("pinned", false), pb = b.optBoolean("pinned", false);
                if (pa != pb) return pa ? -1 : 1;
                if (pa && pb) return Long.compare(b.optLong("pinnedAt"), a.optLong("pinnedAt"));
                return Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt"));
            }
        });
        JSONArray out = new JSONArray();
        for (JSONObject o : tmp) out.put(o);
        return out;
    }

    /** 统计各状态数量 */
    public static JSONObject stats(Context c) {
        JSONObject s = new JSONObject();
        int pending = 0, doing = 0, done = 0;
        JSONArray arr = list(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String st = o.optString("status", "pending");
            if ("done".equals(st)) done++;
            else if ("doing".equals(st)) doing++;
            else pending++;
        }
        try {
            s.put("pending", pending);
            s.put("doing", doing);
            s.put("done", done);
            s.put("total", pending + doing + done);
        } catch (Exception ignored) {}
        return s;
    }

    /** 新建或更新：没 id 就生成一条 */
    public static synchronized JSONObject upsert(Context c, String id, String title, String detail, String status) {
        if (id != null && id.length() > 0) clearDeleted(c, id);
        JSONArray arr = load(c);
        long now = System.currentTimeMillis();
        JSONObject hit = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id != null && id.length() > 0 && id.equals(o.optString("id"))) {
                hit = o;
                break;
            }
        }
        try {
            if (hit == null) {
                hit = new JSONObject();
                hit.put("id", "t" + Long.toString(now, 36) + Integer.toString((int) (Math.random() * 1000)));
                hit.put("createdAt", now);
                if (title != null && title.length() > 0) hit.put("title", title);
                arr.put(hit);
            }
            if (title != null && title.length() > 0) hit.put("title", title);
            if (detail != null && detail.length() > 0) hit.put("detail", detail);
            if (status != null && status.length() > 0) hit.put("status", status);
            if (!hit.has("status")) hit.put("status", "pending");
            hit.put("updatedAt", now);
            hit.put("source", "amoo");
        } catch (Exception ignored) {}
        save(c, arr);
        return hit;
    }

    /** 往任务对话里追加一条（谁：me / amoo） */
    public static synchronized void appendTurn(Context c, String id, String who, String text) {
        if (id == null || id.length() == 0 || text == null) return;
        JSONArray arr = load(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !id.equals(o.optString("id"))) continue;
            try {
                JSONArray log = o.optJSONArray("log");
                if (log == null) log = new JSONArray();
                JSONObject t = new JSONObject();
                t.put("who", who == null ? "amoo" : who);
                t.put("text", text.length() > 4000 ? text.substring(0, 4000) : text);
                t.put("ts", System.currentTimeMillis());
                log.put(t);
                while (log.length() > 300) {
                    JSONArray cut = new JSONArray();
                    for (int k = 1; k < log.length(); k++) cut.put(log.opt(k));
                    log = cut;
                }
                o.put("log", log);
                o.put("updatedAt", System.currentTimeMillis());
            } catch (Exception ignored) {}
            break;
        }
        save(c, arr);
    }

    /** 改状态 */
    public static synchronized boolean setStatus(Context c, String id, String status) {
        JSONArray arr = load(c);
        boolean ok = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id != null && id.equals(o.optString("id"))) {
                try {
                    o.put("status", status);
                    o.put("updatedAt", System.currentTimeMillis());
                    ok = true;
                } catch (Exception ignored) {}
                break;
            }
        }
        if (ok) save(c, arr);
        return ok;
    }

    /** 改名 */
    public static synchronized boolean setTitle(Context c, String id, String title) {
        if (title == null || title.trim().length() == 0) return false;
        JSONArray arr = load(c);
        boolean ok = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id != null && id.equals(o.optString("id"))) {
                try {
                    o.put("title", title.trim());
                    o.put("updatedAt", System.currentTimeMillis());
                    ok = true;
                } catch (Exception ignored) {}
                break;
            }
        }
        if (ok) save(c, arr);
        return ok;
    }

    /** 置顶 / 取消置顶 */
    public static synchronized boolean setPinned(Context c, String id, boolean on) {
        JSONArray arr = load(c);
        boolean ok = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id != null && id.equals(o.optString("id"))) {
                try {
                    o.put("pinned", on);
                    o.put("pinnedAt", on ? System.currentTimeMillis() : 0);
                    o.put("updatedAt", System.currentTimeMillis());
                    ok = true;
                } catch (Exception ignored) {}
                break;
            }
        }
        if (ok) save(c, arr);
        return ok;
    }

    /**
     * 删一条。
     * 清单有两个来源：本机 tasks.json，以及 Amoo 写在外面的 amoo-tasks.json。
     * 只删本机那份的话，下一次读列表 amoo 那边又合并回来，看着就是“删不掉”，
     * 所以两边都要清，并且留墓碑挡住后续的重复合并。
     */
    public static synchronized boolean remove(Context c, String id) {
        if (id == null || id.length() == 0) return false;
        boolean ok = false;

        JSONArray arr = load(c);
        JSONArray next = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (id.equals(o.optString("id"))) {
                ok = true;
                continue;
            }
            next.put(o);
        }
        if (ok) save(c, next);

        // amoo 清单文件里的同名条目也摘掉
        if (removeFromAmooFiles(c, id)) ok = true;

        // 不管这条在哪份清单里，都记墓碑：以后合并进来也会被过滤掉
        markDeleted(c, id);
        return ok;
    }

    /** 从各个 amoo 清单文件里摘掉指定 id，返回是否真的改过 */
    private static boolean removeFromAmooFiles(Context c, String id) {
        boolean changed = false;
        for (File f : amooFiles(c)) {
            if (f == null) continue;
            try {
                if (!f.exists() || f.length() <= 2) continue;
            } catch (Exception ignored) {
                continue;
            }
            FileInputStream in = null;
            FileOutputStream out = null;
            try {
                in = new FileInputStream(f);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                in = null;
                String s = new String(bos.toByteArray(), "UTF-8").trim();
                if (s.length() == 0) continue;
                JSONArray src = new JSONArray(s);
                JSONArray keep = new JSONArray();
                boolean hit = false;
                for (int i = 0; i < src.length(); i++) {
                    JSONObject o = src.optJSONObject(i);
                    if (o == null) continue;
                    if (id.equals(o.optString("id"))) {
                        hit = true;
                        continue;
                    }
                    keep.put(o);
                }
                if (!hit) continue;
                out = new FileOutputStream(f);
                out.write(keep.toString().getBytes("UTF-8"));
                out.flush();
                changed = true;
            } catch (Exception ignored) {
            } finally {
                if (in != null) try { in.close(); } catch (Exception ignored) {}
                if (out != null) try { out.close(); } catch (Exception ignored) {}
            }
        }
        return changed;
    }
}
