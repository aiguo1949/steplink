package com.steplink.collector;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * 前台服务：压测里应用被系统回收过一次（24 并发时进程被杀，全接口断 2 秒）。
 * 挂一个前台服务能明显降低被杀概率，被杀后也能被系统按 START_STICKY 拉回来。
 */
public class KeepAliveService extends Service {

    private static final String CH = "steplink_keep";
    private static final int ID = 4210;

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel c = new NotificationChannel(CH, "后台运行",
                        NotificationManager.IMPORTANCE_MIN);
                c.setShowBadge(false);
                c.setSound(null, null);
                nm.createNotificationChannel(c);
            }
            Notification n;
            if (Build.VERSION.SDK_INT >= 26) {
                n = new Notification.Builder(this, CH)
                        .setContentTitle("StepLink 正在后台运行")
                        .setContentText("保持与电脑端的连接")
                        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                        .setOngoing(true)
                        .build();
            } else {
                n = new Notification.Builder(this)
                        .setContentTitle("StepLink 正在后台运行")
                        .setContentText("保持与电脑端的连接")
                        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                        .setOngoing(true)
                        .build();
            }
            startForeground(ID, n);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 被系统回收后自动重建：服务一回来就把本地服务拉起来，电脑端 1 秒内就能重连
        try {
            LocalServer.start(this);
            Mailbox.start(this);
        } catch (Throwable ignored) {
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
