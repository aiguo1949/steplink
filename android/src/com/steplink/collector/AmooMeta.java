package com.steplink.collector;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * Amoo 对话在本机的附加信息：置顶、自定义名字、隐藏。
 *
 * Amoo 那边没有提供改会话的接口，所以这三样只存在手机本地，
 * 列表按这里的设置展示，不影响 Amoo 面板本身。
 */
public final class AmooMeta {

    private static final String FILE = "amoo-meta.json";

    private AmooMeta() {
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), FILE);
    }

    public static synchronized JSONObject all(Context c) {
        try {
            File f = file(c);
            if (!f.exists()) return new JSONObject();
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            String s = new String(bos.toByteArray(), "UTF-8");
            if (s.trim().length() == 0) return new JSONObject();
            return new JSONObject(s);
        } catch (Throwable e) {
            return new JSONObject();
        }
    }

    public static synchronized JSONObject of(Context c, String key) {
        JSONObject m = all(c).optJSONObject(key);
        return m == null ? new JSONObject() : m;
    }

    private static synchronized void save(Context c, JSONObject all) {
        try {
            FileOutputStream out = new FileOutputStream(file(c));
            out.write(all.toString().getBytes("UTF-8"));
            out.flush();
            out.close();
        } catch (Throwable ignored) {
        }
    }

    public static synchronized void put(Context c, String key, String field, Object value) {
        if (key == null || key.length() == 0) return;
        JSONObject all = all(c);
        JSONObject one = all.optJSONObject(key);
        if (one == null) one = new JSONObject();
        try {
            if (value == null) one.remove(field);
            else one.put(field, value);
            all.put(key, one);
            save(c, all);
        } catch (Throwable ignored) {
        }
        // 置顶/改名/隐藏都算改动，通知电脑端刷新列表
        RelayClient.notifyTasksChanged(c);
    }

    public static boolean pinned(Context c, String key) {
        return of(c, key).optBoolean("pinned", false);
    }

    public static boolean hidden(Context c, String key) {
        return of(c, key).optBoolean("hidden", false);
    }

    /** 这条会话是电脑发起的：手机上不显示，只在对应电脑的任务列表里出现 */
    public static boolean pcOwned(Context c, String key) {
        return of(c, key).optBoolean("pcOwned", false);
    }

    /**
     * 标记某条会话是电脑发起的。
     * 已经标过就直接返回，不反复写文件、也不惊动电脑端刷新（电脑发一条消息只该标一次）。
     */
    public static synchronized boolean markPcOwned(Context c, String key) {
        if (key == null || key.length() == 0) return false;
        JSONObject all = all(c);
        JSONObject one = all.optJSONObject(key);
        if (one != null && one.optBoolean("pcOwned", false)) return false;
        if (one == null) one = new JSONObject();
        try {
            one.put("pcOwned", true);
            all.put(key, one);
            save(c, all);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    public static String alias(Context c, String key) {
        return of(c, key).optString("alias", "");
    }
}
