package com.steplink.collector;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 授权请求的处理记录。
 *
 * 端上弹出的授权卡，谁点过就记在这里，重新渲染时不再冒出来。
 * 另一端点过的情况不靠这里，靠会话里那条「授权｜…」消息自动收起。
 */
public final class AuthStore {

    private static final String FILE = "auth-handled.json";

    private AuthStore() {
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), FILE);
    }

    private static synchronized JSONObject all(Context c) {
        try {
            File f = file(c);
            if (!f.exists()) return new JSONObject();
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            String s = new String(bos.toByteArray(), "UTF-8").trim();
            if (s.length() == 0) return new JSONObject();
            return new JSONObject(s);
        } catch (Throwable e) {
            return new JSONObject();
        }
    }

    /** 这个授权请求在本机点过了吗 */
    public static boolean handled(Context c, String id) {
        if (id == null || id.length() == 0) return false;
        return all(c).optJSONObject(id) != null;
    }

    /** 记一笔：谁点的、点的什么，顺便把太大的记录清掉 */
    public static synchronized void markHandled(Context c, String id, String choice) {
        if (id == null || id.length() == 0) return;
        JSONObject all = all(c);
        try {
            JSONObject one = new JSONObject();
            one.put("choice", choice == null ? "" : choice);
            one.put("at", System.currentTimeMillis());
            all.put(id, one);

            // 只留最近 200 条
            if (all.length() > 200) {
                JSONArray names = all.names();
                java.util.List<String> keys = new java.util.ArrayList<String>();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) keys.add(names.optString(i, ""));
                }
                java.util.Collections.sort(keys);
                JSONObject next = new JSONObject();
                int start = Math.max(0, keys.size() - 200);
                for (int i = start; i < keys.size(); i++) {
                    JSONObject v = all.optJSONObject(keys.get(i));
                    if (v != null) next.put(keys.get(i), v);
                }
                all = next;
            }

            FileOutputStream out = new FileOutputStream(file(c));
            out.write(all.toString().getBytes("UTF-8"));
            out.flush();
            out.close();
        } catch (Throwable ignored) {
        }
    }
}
