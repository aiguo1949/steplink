package com.steplink.collector;

import android.content.Context;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 读 Amoo（智能体面板）里的会话/任务列表。
 *
 * Amoo 的任务清单存在它自己的私有数据里，别的应用读不到，
 * 所以这里走无障碍：只要面板露过一次面，就把界面上的标题抓下来缓存，
 * 电脑端再来问的时候把缓存给它。
 */
public final class AmooSessions {

    private static final String FILE = "amoo-sessions.json";
    private static final String TITLE_START = "全部任务";
    private static final String[] STOPS = {
            "Amoo Store", "搜索历史会话", "新聊天", "已完成", "展开全部Agent", "设置", "关闭"
    };

    private AmooSessions() {
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), FILE);
    }

    /** 从当前窗口节点里找「全部任务」下面那串标题，抓到了就写缓存 */
    public static void capture(Context c, AccessibilityNodeInfo root) {
        if (root == null) return;
        try {
            List<String> texts = new ArrayList<String>();
            collect(root, texts, 0);
            List<String> titles = parse(texts);
            if (titles.isEmpty()) return;
            save(c, titles);
        } catch (Throwable ignored) {
        }
    }

    private static void collect(AccessibilityNodeInfo node, List<String> out, int depth) {
        if (node == null || depth > 40 || out.size() > 500) return;
        String txt = node.getText() == null ? "" : node.getText().toString().trim();
        String desc = node.getContentDescription() == null ? "" : node.getContentDescription().toString().trim();
        String best = txt.length() > 0 ? txt : desc;
        if (best.length() > 0 && !out.contains(best)) out.add(best);
        for (int i = 0; i < node.getChildCount(); i++) {
            collect(node.getChild(i), out, depth + 1);
        }
    }

    private static boolean isStop(String s) {
        for (String k : STOPS) {
            if (s.equals(k) || s.startsWith(k)) return true;
        }
        return false;
    }

    private static boolean looksLikeTime(String s) {
        return s.equals("刚刚") || s.endsWith("分钟前") || s.endsWith("小时前")
                || s.endsWith("天前") || s.equals("昨天") || s.equals("今天");
    }

    static List<String> parse(List<String> texts) {
        List<String> out = new ArrayList<String>();
        int start = -1;
        for (int i = 0; i < texts.size(); i++) {
            if (TITLE_START.equals(texts.get(i))) {
                start = i + 1;
                break;
            }
        }
        if (start < 0) return out;
        for (int i = start; i < texts.size(); i++) {
            String s = texts.get(i);
            if (isStop(s)) break;
            if (looksLikeTime(s)) continue;
            if (s.length() == 0 || s.length() > 60) continue;
            if (!out.contains(s)) out.add(s);
        }
        return out;
    }

    private static synchronized void save(Context c, List<String> titles) {
        try {
            JSONArray arr = new JSONArray();
            for (String t : titles) {
                JSONObject o = new JSONObject();
                o.put("title", t);
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("ts", System.currentTimeMillis());
            root.put("items", arr);
            FileOutputStream out = new FileOutputStream(file(c));
            out.write(root.toString().getBytes("UTF-8"));
            out.flush();
            out.close();
        } catch (Throwable ignored) {
        }
    }

    private static synchronized JSONObject load(Context c) {
        JSONObject out = new JSONObject();
        File f = file(c);
        if (!f.exists()) return out;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            String s = new String(bos.toByteArray(), "UTF-8").trim();
            if (s.length() > 0) out = new JSONObject(s);
        } catch (Throwable ignored) {
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
        return out;
    }

    /** 给电脑端用：当前缓存的 Amoo 会话清单 */
    /** 直接问 Amoo 要会话列表（走本地通道，不需要打开面板） */
    private static JSONArray fromBus(Context c) {
        try {
            JSONObject r = OpenClawClient.call(c, "sessions.list", new JSONObject().put("limit", 200), 12000);
            JSONObject pl = r.optJSONObject("payload");
            JSONArray rows = pl == null ? null : pl.optJSONArray("sessions");
            if (rows == null || rows.length() == 0) return null;
            JSONArray out = new JSONArray();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject src = rows.optJSONObject(i);
                if (src == null) continue;
                String key = src.optString("key", "");
                if (key.length() == 0) continue;
                JSONObject o = new JSONObject();
                o.put("id", "amoo:" + key);
                o.put("key", key);
                o.put("title", src.optString("title", src.optString("name", "")));
                o.put("updatedAt", src.optLong("updatedAt", 0));
                o.put("status", src.optString("status", ""));
                out.put(o);
            }
            return out.length() == 0 ? null : out;
        } catch (Throwable e) {
            return null;
        }
    }

    public static JSONObject json(Context c) {
        JSONObject res = new JSONObject();
        try {
            JSONObject cache = load(c);
            JSONArray items = cache.optJSONArray("items");
            JSONArray out = new JSONArray();
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject src = items.optJSONObject(i);
                    if (src == null) continue;
                    JSONObject o = new JSONObject();
                    o.put("id", "amoo-sess-" + i);
                    o.put("title", src.optString("title", ""));
                    out.put(o);
                }
            }
            // 无障碍抓到的缓存没有，就直接问 Amoo 要（面板没开过也能拿到）
            if (out.length() == 0) {
                JSONArray live = fromBus(c);
                if (live != null) out = live;
            }
            res.put("ok", true);
            res.put("items", out);
            res.put("ts", cache.optLong("ts", 0));
            res.put("total", out.length());
            if (out.length() == 0) {
                res.put("note", "还没拿到 Amoo 会话：确认手机上 Amoo 能正常打开");
            }
        } catch (Throwable e) {
            try { res.put("ok", false); } catch (Exception ignored) {}
        }
        return res;
    }
}
