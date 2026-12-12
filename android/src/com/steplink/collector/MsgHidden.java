package com.steplink.collector;

import android.content.Context;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 本机隐藏掉的消息（长按删除只是自己这边不显示，Amoo 那边不动）。
 * 用一个简单数组存在应用私有目录。
 */
public final class MsgHidden {

    private static final String FILE = "msg-hidden.json";
    private static final int MAX = 3000;

    private MsgHidden() {
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), FILE);
    }

    private static JSONArray load(Context c) {
        try {
            File f = file(c);
            if (!f.exists()) return new JSONArray();
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            String s = new String(bos.toByteArray(), "UTF-8");
            if (s.trim().length() == 0) return new JSONArray();
            return new JSONArray(s);
        } catch (Throwable e) {
            return new JSONArray();
        }
    }

    private static void save(Context c, JSONArray arr) {
        try {
            FileOutputStream out = new FileOutputStream(file(c));
            out.write(arr.toString().getBytes("UTF-8"));
            out.flush();
            out.close();
        } catch (Throwable ignored) {
        }
    }

    public static synchronized boolean has(Context c, String id) {
        if (id == null || id.length() == 0) return false;
        JSONArray arr = load(c);
        for (int i = 0; i < arr.length(); i++) {
            if (id.equals(arr.optString(i))) return true;
        }
        return false;
    }

    public static synchronized void add(Context c, String id) {
        if (id == null || id.length() == 0) return;
        JSONArray arr = load(c);
        for (int i = 0; i < arr.length(); i++) {
            if (id.equals(arr.optString(i))) return;
        }
        arr.put(id);
        while (arr.length() > MAX) arr.remove(0);
        save(c, arr);
    }
}
