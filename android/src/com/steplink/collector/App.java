package com.steplink.collector;

import android.app.Application;
import android.content.Context;

public class App extends Application {
    private static Context ctx;

    @Override
    public void onCreate() {
        super.onCreate();
        ctx = this;
        installCrashLog();
        A11yService.log("app onCreate pid=" + android.os.Process.myPid());
        // 把自带的 Amoo 通道脚本铺到 /sdcard/StepLink，新手机装上就有，不用另外拷
        ensureGatewayFiles(this);
        Sender.ensureWorker();
        // 排队中的消息要能扛住进程被杀：启动时读回上次没发完的
        AmooQueue.init(this);
        // 内置 Amoo 通道：启动就连上，没连上就过一会再试几次（不用再靠打开终端/手点重连）
        new Thread(new Runnable() {
            public void run() {
                long[] waits = {0L, 15000L, 45000L, 120000L, 300000L};
                for (int i = 0; i < waits.length; i++) {
                    try {
                        if (waits[i] > 0) Thread.sleep(waits[i]);
                    } catch (Throwable ignored) {}
                    try {
                        // 直连拿不到系统身份，改让系统侧网关把转发服务拉起来
                        if (Wake.ensure(App.get(), 8000)) return;
                    } catch (Throwable ignored) {}
                }
            }
        }, "amoo-bus-connect").start();
        // 启动续跑：任务列表前 5 个会话里挂起的，自动发一句「继续执行」
        ResumeSuspended.start(this);
        // 前台服务：扛住系统回收，被杀后自动重建
        try {
            android.content.Intent svc = new android.content.Intent(this, KeepAliveService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Throwable ignored) {}
        // 同一个 Wi-Fi 下电脑要能直连手机取相册、文件、短信、通话
        LocalServer.start(this);
        // 文件信箱：/sdcard/StepLink/cmd 下放命令文件就能操作界面（原 StepCtrl 那套通道）
        Mailbox.start(this);
        // 外网时把最近数据传到电脑端，内网时走直连
        Sync.start(this);
        // 连中转端（也连得上电脑端）：中转日志里能看到手机，跨网也能派任务
        RelayClient.restart(this);
    }

    /** 兜底：任何线程未捕获的异常都先落一份堆栈到 /sdcard/StepLink/crash.log，方便定位闪退 */
    private void installCrashLog() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    java.io.File dir = new java.io.File("/sdcard/StepLink");
                    if (!dir.exists()) dir.mkdirs();
                    java.io.File f = new java.io.File(dir, "crash.log");
                    // 太大就重开一份，免得一直涨
                    if (f.exists() && f.length() > 512 * 1024) f.delete();
                    java.io.FileOutputStream out = new java.io.FileOutputStream(f, true);
                    String head = "\n===== "
                            + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date())
                            + " thread=" + (t == null ? "?" : t.getName())
                            + " pid=" + android.os.Process.myPid() + " =====\n";
                    out.write(head.getBytes("UTF-8"));
                    java.io.PrintWriter pw = new java.io.PrintWriter(
                            new java.io.OutputStreamWriter(out, "UTF-8"));
                    e.printStackTrace(pw);
                    pw.flush();
                    out.close();
                } catch (Throwable ignored) {
                }
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }

    /**
     * 内置的 Amoo 通道脚本：放到 /sdcard/StepLink/ 下，
     * 唤醒时系统侧会把它们复制到 /root 再启动，新手机不用再手动传文件。
     */
    static void ensureGatewayFiles(Context c) {
        try {
            java.io.File dir = new java.io.File("/sdcard/StepLink");
            if (!dir.exists()) dir.mkdirs();
            copyAsset(c, "gateway/abus.py", new java.io.File(dir, "abus.py"));
            copyAsset(c, "gateway/abus_watch.sh", new java.io.File(dir, "abus_watch.sh"));
        } catch (Throwable ignored) {
        }
    }

    /** 大小一样就不动，避免每次启动都重写一遍 */
    private static void copyAsset(Context c, String name, java.io.File dst) {
        java.io.InputStream in = null;
        java.io.OutputStream out = null;
        try {
            in = c.getAssets().open(name);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            in = null;
            byte[] data = bo.toByteArray();
            if (dst.exists() && dst.length() == data.length) return;
            out = new java.io.FileOutputStream(dst);
            out.write(data);
            out.flush();
        } catch (Throwable ignored) {
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
            try { if (out != null) out.close(); } catch (Exception ignored) {}
        }
    }

    public static Context get() {
        return ctx;
    }

    // 会话置顶/改名/隐藏有改动时，通知界面自己刷一下（电脑端改的时候用）
    private static volatile Runnable metaChanged = null;
    public static void setMetaChanged(Runnable r) { metaChanged = r; }
    public static void fireMetaChanged() {
        Runnable r = metaChanged;
        if (r != null) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    }
}
