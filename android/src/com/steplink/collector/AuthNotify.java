package com.steplink.collector;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 授权请求的系统通知。
 *
 * 会话里的卡片只管「App 在前台」这一种情况；
 * 用户退到桌面、切到别的应用时，App 的界面根本不在屏幕上，
 * 这时只能靠状态栏通知把人叫回来，并且通知上直接带三个可点的按钮。
 */
public final class AuthNotify {

    private static final String CHANNEL = "auth_ask";
    private static final int BASE_ID = 8800;

    private AuthNotify() {
    }

    private static NotificationManager nm(Context c) {
        return (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    private static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager m = nm(c);
            if (m == null || m.getNotificationChannel(CHANNEL) != null) return;
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "需要你确认", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("任务在等你授权时提醒你");
            ch.enableVibration(true);
            m.createNotificationChannel(ch);
        } catch (Throwable ignored) {
        }
    }

    private static int notifId(String id) {
        if (id == null) id = "";
        return BASE_ID + Math.abs(id.hashCode() % 500);
    }

    private static Notification.Action action(Context c, String id, String session,
                                              String label, int seq) {
        Intent i = new Intent(c, AuthActionReceiver.class);
        i.setAction(AuthActionReceiver.ACTION_AUTH);
        i.putExtra("id", id);
        i.putExtra("session", session);
        i.putExtra("choice", label);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(c, (id + label).hashCode() + seq, i, flags);
        return new Notification.Action.Builder(android.R.drawable.ic_menu_send, label, pi).build();
    }

    /** 弹一条授权通知；同 id 的重复调用只是更新，不会叠一堆 */
    public static void show(Context c, String id, String session, String title, String detail) {
        try {
            ensureChannel(c);
            NotificationManager m = nm(c);
            if (m == null) return;

            Intent open = new Intent(c, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            open.putExtra("session", session);
            int pf = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) pf |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(c, 1, open, pf);

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(c, CHANNEL)
                    : new Notification.Builder(c);

            String text = detail == null || detail.length() == 0 ? title : detail;
            b.setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle("需要你确认：" + (title == null ? "" : title))
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(false)
                    .setOngoing(true)
                    .setShowWhen(true)
                    .setContentIntent(pi)
                    .addAction(action(c, id, session, "允许一次", 1))
                    .addAction(action(c, id, session, "始终允许", 2))
                    .addAction(action(c, id, session, "拒绝", 3));

            m.notify(notifId(id), b.build());
        } catch (Throwable ignored) {
        }
    }

    /** 处理完 / 已经没人等了就把通知收掉 */
    public static void clear(Context c, String id) {
        try {
            NotificationManager m = nm(c);
            if (m != null) m.cancel(notifId(id));
        } catch (Throwable ignored) {
        }
    }
}
