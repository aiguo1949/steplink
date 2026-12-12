package com.steplink.collector;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通知缓存 + 直接回复。
 *
 * 电脑端要能「不打开 App 就回微信/QQ」，靠的是通知自带的 RemoteInput：
 * 微信、QQ、短信这类通知里都带「回复」动作，把文字塞进 RemoteInput 再触发
 * 那个 PendingIntent，消息就发出去了，全程不用碰界面。
 */
public final class Notifs {

    private static final int MAX = 200;
    private static final LinkedHashMap<String, JSONObject> items =
            new LinkedHashMap<String, JSONObject>(64, 0.75f, false) {
                protected boolean removeEldestEntry(Map.Entry<String, JSONObject> eldest) {
                    return size() > MAX;
                }
            };

    private static volatile NotifyService service;

    private Notifs() {
    }

    static void bind(NotifyService s) {
        service = s;
    }

    static void unbind(NotifyService s) {
        if (service == s) service = null;
    }

    static boolean ready() {
        return service != null;
    }

    /** 记一条（供电脑端列表和回复用），key 是系统通知 key */
    static void record(String key, JSONObject item) {
        if (key == null || item == null) return;
        synchronized (items) {
            try {
                item.put("key", key);
            } catch (Exception ignored) {
            }
            items.remove(key);
            items.put(key, item);
        }
    }

    /** 新的排前面 */
    static JSONArray list(int limit) {
        if (limit <= 0) limit = 50;
        ArrayList<JSONObject> all = new ArrayList<JSONObject>();
        synchronized (items) {
            for (JSONObject o : items.values()) all.add(o);
        }
        JSONArray out = new JSONArray();
        for (int i = all.size() - 1; i >= 0 && out.length() < limit; i--) {
            out.put(all.get(i));
        }
        return out;
    }

    static JSONObject drop(String key) {
        JSONObject out = new JSONObject();
        try {
            synchronized (items) {
                items.remove(key);
            }
            out.put("ok", true);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 这个通知支不支持直接回复 */
    static boolean canReply(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return false;
        return findReplyAction(sbn.getNotification()) != null;
    }

    private static Notification.Action findReplyAction(Notification n) {
        if (n == null || n.actions == null) return null;
        for (Notification.Action a : n.actions) {
            if (a == null) continue;
            RemoteInput[] rs = a.getRemoteInputs();
            if (rs == null || rs.length == 0) continue;
            for (RemoteInput r : rs) {
                if (r != null && r.getAllowFreeFormInput()) return a;
            }
            return a;
        }
        return null;
    }

    /** 用通知自带的「回复」动作把文字发出去（不用打开 App） */
    static JSONObject reply(String key, String text) {
        JSONObject out = new JSONObject();
        try {
            if (key == null || key.length() == 0) {
                out.put("ok", false);
                out.put("error", "缺少通知 key");
                return out;
            }
            if (text == null || text.trim().length() == 0) {
                out.put("ok", false);
                out.put("error", "回复内容为空");
                return out;
            }
            NotifyService s = service;
            if (s == null) {
                out.put("ok", false);
                out.put("error", "通知监听没连上，去系统里把「通知使用权」打开");
                return out;
            }
            StatusBarNotification target = null;
            StatusBarNotification[] all = s.getActiveNotifications();
            if (all != null) {
                for (StatusBarNotification n : all) {
                    if (n != null && key.equals(n.getKey())) {
                        target = n;
                        break;
                    }
                }
            }
            if (target == null) {
                out.put("ok", false);
                out.put("error", "这条通知已经消失了，等新消息来了再回");
                return out;
            }
            Notification n = target.getNotification();
            Notification.Action action = findReplyAction(n);
            if (action == null) {
                out.put("ok", false);
                out.put("error", "这个应用的通知不支持直接回复");
                return out;
            }
            RemoteInput[] rs = action.getRemoteInputs();
            Intent intent = new Intent();
            Bundle results = new Bundle();
            for (RemoteInput r : rs) {
                if (r == null) continue;
                results.putCharSequence(r.getResultKey(), text);
            }
            RemoteInput.addResultsToIntent(rs, intent, results);
            action.actionIntent.send(s, 0, intent);
            // 回完把这条从列表里拿掉：系统那边马上会更新成新内容
            synchronized (items) {
                items.remove(key);
            }
            out.put("ok", true);
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }
}
