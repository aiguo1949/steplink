package com.steplink.collector;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.widget.Toast;

/**
 * 投屏专用前台服务。
 * Android 14（targetSdk 34）起，用 MediaProjection 必须挂一个
 * foregroundServiceType=mediaProjection 的前台服务，否则授权拿到的
 * resultData 一用就抛 SecurityException，表现就是「投屏开启失败」。
 */
public class CastService extends Service {
    private static final String CH = "steplink_cast";
    private static final int ID = 4321;
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_DATA = "data";

    private static volatile CastService inst;

    public static CastService get() {
        return inst;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel c = new NotificationChannel(CH, "投屏给电脑",
                        NotificationManager.IMPORTANCE_LOW);
                c.setShowBadge(false);
                c.setSound(null, null);
                nm.createNotificationChannel(c);
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification build() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CH);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setContentTitle("StepLink 正在投屏")
                .setContentText("电脑端可以看到手机画面，点此可回到应用")
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setOngoing(true)
                .build();
    }

    @Override
    public int onStartCommand(Intent it, int flags, int startId) {
        int code = it == null ? 0 : it.getIntExtra(EXTRA_CODE, 0);
        Intent data = null;
        try {
            if (it != null && Build.VERSION.SDK_INT >= 33) {
                data = it.getParcelableExtra(EXTRA_DATA, Intent.class);
            } else if (it != null) {
                data = (Intent) it.getParcelableExtra(EXTRA_DATA);
            }
        } catch (Throwable ignored) {
        }

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(ID, build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(ID, build());
            }
        } catch (Throwable e) {
            Cast.logError("startForeground 失败：" + e);
            Toast.makeText(this, "投屏服务起不来：" + e.getClass().getSimpleName(), Toast.LENGTH_LONG).show();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (code != 0 && data != null) {
            // 服务进前台之后才能用授权结果，否则就是 SecurityException
            boolean ok = Cast.start(this, code, data, 720);
            Toast.makeText(this, ok ? "投屏已开，电脑端可以看画面了" : "投屏开启失败，详情见 cast.log",
                    Toast.LENGTH_SHORT).show();
            if (!ok) {
                stopSelf();
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        try { Cast.stop(); } catch (Throwable ignored) {}
        inst = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
