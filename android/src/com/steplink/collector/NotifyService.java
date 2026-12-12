package com.steplink.collector;

import android.app.Notification;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** 监听系统通知，攒进上报队列 */
public class NotifyService extends NotificationListenerService {
    private static final String TAG = "StepLinkNotify";

    /* 同一个 key 上内容没变就不重复上报 */
    private final Map<String, String> lastSeen = new HashMap<String, String>();
    /* 这些包名不采集：自己的、系统的常驻 */
    private static final Set<String> IGNORE = new HashSet<String>();

    static {
        IGNORE.add("android");
        IGNORE.add("com.android.systemui");
        IGNORE.add("com.steplink.collector");
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Sender.ensureWorker();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            handle(sbn);
        } catch (Throwable t) {
            Log.w(TAG, "handle failed", t);
        }
    }

    private void handle(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || IGNORE.contains(pkg)) return;
        // 采集只跟「启用采集」有关；有没有房间号、要不要发给电脑，是「上报通知」那一步的事
        if (!Prefs.enabled(this)) return;

        Notification n = sbn.getNotification();
        if (n == null) return;

        // 跳过常驻的前台服务通知（音乐播放器、下载进度那类），它们不是"消息"
        boolean ongoing = (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        boolean group = (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
        if (group) return;

        Bundle ex = n.extras;
        String title = str(ex.getCharSequence(Notification.EXTRA_TITLE));
        String text = str(ex.getCharSequence(Notification.EXTRA_TEXT));
        if (TextUtils.isEmpty(text)) text = str(ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
        if (TextUtils.isEmpty(text)) text = str(ex.getCharSequence(Notification.EXTRA_SUB_TEXT));
        String senderHint = "";
        if (TextUtils.isEmpty(text)) {
            // 微信/QQ 这类用 MessagingStyle：正文在 EXTRA_MESSAGES 里，一条一个 Bundle
            try {
                android.os.Parcelable[] arr =
                        (android.os.Parcelable[]) ex.getParcelableArray(Notification.EXTRA_MESSAGES);
                if (arr != null && arr.length > 0) {
                    Object last = arr[arr.length - 1];
                    if (last instanceof Bundle) {
                        Bundle mb = (Bundle) last;
                        CharSequence t = mb.getCharSequence("text");
                        if (t != null) text = t.toString().trim();
                        Object sender = mb.getParcelable("sender_person");
                        if (sender instanceof android.app.Person) {
                            CharSequence nm = ((android.app.Person) sender).getName();
                            if (nm != null) senderHint = nm.toString().trim();
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (TextUtils.isEmpty(text)) {
            CharSequence[] lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (lines != null && lines.length > 0) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < Math.min(lines.length, 3); i++) {
                    if (i > 0) sb.append('\n');
                    sb.append(str(lines[i]));
                }
                text = sb.toString();
            }
        }
        if (TextUtils.isEmpty(text) && TextUtils.isEmpty(title)) return;
        if (ongoing && TextUtils.isEmpty(text)) return;

        // 会话名：优先系统给的会话标题，其次是通知标题，最后从「张三: 内容」里拆
        String app = appName(pkg);
        String conv = "";
        try {
            CharSequence ct = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);
            if (!TextUtils.isEmpty(ct)) conv = ct.toString().trim();
        } catch (Throwable ignored) {
        }
        if (TextUtils.isEmpty(conv)) {
            conv = senderHint;
        }
        if (TextUtils.isEmpty(conv)) {
            String t = title == null ? "" : title.trim();
            // 标题就是应用名（有些应用如此），不能当会话名
            if (!TextUtils.isEmpty(t) && !t.equalsIgnoreCase(app) && !"微信".equals(t)
                    && !"消息".equals(t) && !"新消息".equals(t)) {
                conv = t;
            }
        }
        if (TextUtils.isEmpty(conv)) {
            // 「张三: 你好」「群名：内容」这种，取冒号前面当会话名
            String tx = text == null ? "" : text.trim();
            int c = tx.indexOf(':');
            if (c < 0) c = tx.indexOf('：');
            if (c > 0 && c <= 24) {
                String head = tx.substring(0, c).trim();
                if (head.length() > 0) conv = head;
            }
        }
        if (conv.length() > 40) conv = conv.substring(0, 40);

        String key = sbn.getKey();
        String sig = (title == null ? "" : title) + "|" + (text == null ? "" : text);
        String prev = lastSeen.get(key);
        if (sig.equals(prev)) return;
        lastSeen.put(key, sig);
        if (lastSeen.size() > 400) lastSeen.clear();

        JSONObject item = new JSONObject();
        try {
            item.put("key", key);
            item.put("pkg", pkg);
            item.put("app", app);
            item.put("conv", conv);
            item.put("title", title == null ? "" : title);
            item.put("text", text == null ? "" : text);
            item.put("ts", sbn.getPostTime() > 0 ? sbn.getPostTime() : System.currentTimeMillis());
            item.put("ongoing", ongoing);
            // 电脑端要靠这个字段决定给不给回复框
            item.put("replyable", Notifs.canReply(sbn));
        } catch (Exception e) {
            return;
        }
        Notifs.record(key, item);
        Sender.enqueue(item);
    }

    private String str(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    private String appName(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            return label == null ? pkg : label.toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        Notifs.bind(this);
        Log.i(TAG, "通知监听已连接");
    }

    @Override
    public void onListenerDisconnected() {
        Notifs.unbind(this);
        super.onListenerDisconnected();
    }
}
