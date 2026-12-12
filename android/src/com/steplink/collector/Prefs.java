package com.steplink.collector;

import android.content.Context;
import android.content.SharedPreferences;

/** 配置读写 */
public final class Prefs {
    private static final String NAME = "steplink";
    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }
    public static String get(Context c, String k, String def) {
        return sp(c).getString(k, def);
    }
    public static void set(Context c, String k, String v) {
        sp(c).edit().putString(k, v).apply();
    }
    public static int getInt(Context c, String k, int def) {
        return sp(c).getInt(k, def);
    }
    public static void setInt(Context c, String k, int v) {
        sp(c).edit().putInt(k, v).apply();
    }

    // 没填过就用出厂预置：新手机装完打开就能连，不用先到设置里抄一堆参数
    public static String server(Context c) {
        String v = get(c, "server", "");
        return (v == null || v.trim().length() == 0) ? Preset.SERVER : v;
    }
    public static String room(Context c) {
        String v = get(c, "room", "");
        return (v == null || v.trim().length() == 0) ? Preset.ROOM : v;
    }
    public static String token(Context c) {
        String v = get(c, "token", "");
        return (v == null || v.trim().length() == 0) ? Preset.TOKEN : v;
    }
    public static String device(Context c) {
        String v = get(c, "device", "");
        if (v != null && v.trim().length() > 0) return v;
        // 默认用机型，两台手机不会都叫「我的手机」在列表里分不清
        String m = android.os.Build.MODEL;
        return (m == null || m.trim().length() == 0) ? "我的手机" : m.trim();
    }

    /** 这台手机固定的设备 id：重连、重复点保存都还是同一台，中转端不会越攒越多 */
    public static synchronized String deviceId(Context c) {
        String id = get(c, "deviceId", "");
        if (id != null && id.length() >= 6) return id;
        StringBuilder sb = new StringBuilder("p-");
        java.util.Random r = new java.util.Random();
        String abc = "abcdefghijklmnopqrstuvwxyz0123456789";
        for (int i = 0; i < 9; i++) sb.append(abc.charAt(r.nextInt(abc.length())));
        id = sb.toString();
        set(c, "deviceId", id);
        return id;
    }
    /** 采集：手机端是否收集通知（存手机本地） */
    public static boolean enabled(Context c) { return sp(c).getBoolean("enabled", true); }
    public static void setEnabled(Context c, boolean b) { sp(c).edit().putBoolean("enabled", b).apply(); }

    /** 上报：采集到的通知要不要发给电脑。关掉后只在手机本地留着，不占网络 */
    public static boolean report(Context c) { return sp(c).getBoolean("report", true); }
    public static void setReport(Context c, boolean b) { sp(c).edit().putBoolean("report", b).apply(); }

    /** 只读模式：打开后不再轮询会话，避免占住官方 Amoo 的接收位置 */
    public static boolean readOnly(Context c) { return sp(c).getBoolean("readOnly", false); }
    public static void setReadOnly(Context c, boolean b) { sp(c).edit().putBoolean("readOnly", b).apply(); }
}
