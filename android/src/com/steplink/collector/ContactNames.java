package com.steplink.collector;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;

import java.util.HashMap;

/** 号码 → 联系人名字。整表读一次缓存 10 分钟，短信/通话都靠它补名字 */
public final class ContactNames {

    private static final long TTL = 10 * 60 * 1000;
    private static HashMap<String, String> map = new HashMap<String, String>();
    private static long loadedAt = 0;

    private ContactNames() {
    }

    private static String norm(String num) {
        if (num == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < num.length(); i++) {
            char ch = num.charAt(i);
            if (ch >= '0' && ch <= '9') sb.append(ch);
        }
        String s = sb.toString();
        if (s.length() > 11) s = s.substring(s.length() - 11);
        return s;
    }

    /** 名字，找不到返回空串 */
    public static String of(Context ctx, String number) {
        String key = norm(number);
        if (key.length() < 5) return "";
        try {
            if (System.currentTimeMillis() - loadedAt > TTL || map.isEmpty()) load(ctx);
        } catch (Throwable ignored) {
        }
        String n = map.get(key);
        return n == null ? "" : n;
    }

    private static synchronized void load(Context ctx) {
        HashMap<String, String> m = new HashMap<String, String>();
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER,
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME},
                    null, null, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String num = norm(c.getString(0));
                    String name = c.getString(1);
                    if (num.length() >= 5 && name != null && name.trim().length() > 0) {
                        if (!m.containsKey(num)) m.put(num, name.trim());
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        map = m;
        loadedAt = System.currentTimeMillis();
    }
}
