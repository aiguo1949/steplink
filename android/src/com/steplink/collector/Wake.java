package com.steplink.collector;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 唤醒 Amoo 通道：8688 那个 python 转发服务跑在系统侧（uid=1000）的 Linux 环境里，
 * 普通应用起不了它；但同一台机器上的 openclaw 网关（默认 127.0.0.1:18789）是系统身份，
 * 它带一个本地 exec 接口。App 拿网关令牌调用它，就能让转发服务自己起来。
 *
 * 网关地址和令牌现在可以在设置里改（新手机换了端口、或指向别的机器都用得上）；
 * 令牌留空时仍然读 Amoo 侧维护的 /sdcard/StepLink/gateway.token。
 */
public final class Wake {

    private static final String DEF_GATEWAY = "127.0.0.1:18789";
    private static final String TOKEN_FILE = "/sdcard/StepLink/gateway.token";
    /**
     * 唤醒命令：系统侧 /root 里没有看门狗，就先把 /sdcard/StepLink 下的那份复制过去再起。
     * 新手机（系统侧还没铺过）靠这一步自举，不用另外手动部署。
     */
    private static final String WAKE_CMD =
            "test -f /root/abus-watch.sh || { cp -f /sdcard/StepLink/abus_watch.sh /root/abus-watch.sh; "
                    + "cp -f /sdcard/StepLink/abus.py /root/abus.py; chmod 755 /root/abus-watch.sh; }; "
                    + "setsid nohup /root/abus-watch.sh </dev/null >/dev/null 2>&1 &";

    /** 上一次失败的具体原因，设置页直接显示这句，免得只有一句笼统的失败提示 */
    public static volatile String lastReason = "";

    private Wake() {
    }

    /** 网关地址：设置里填了就用设置的，没填用默认；允许只写 ip:port 或整条 URL */
    public static String base(Context ctx) {
        String a = Prefs.get(ctx, "gwAddr", "");
        if (a == null) a = "";
        a = a.trim();
        if (a.length() == 0) a = DEF_GATEWAY;
        if (!a.startsWith("http://") && !a.startsWith("https://")) a = "http://" + a;
        while (a.length() > 0 && a.endsWith("/")) a = a.substring(0, a.length() - 1);
        return a;
    }

    /** 令牌：设置里填了优先用设置里的，否则读文件 */
    public static String token(Context ctx) {
        String t = Prefs.get(ctx, "gwToken", "");
        if (t != null && t.trim().length() > 0) return t.trim();
        BufferedReader br = null;
        try {
            File f = new File(TOKEN_FILE);
            if (!f.exists()) return "";
            br = new BufferedReader(new FileReader(f));
            String s = br.readLine();
            return s == null ? "" : s.trim();
        } catch (Throwable e) {
            return "";
        } finally {
            try { if (br != null) br.close(); } catch (Exception ignored) {}
        }
    }

    /** 系统侧网关是否活着（它活着才有权限拉起转发服务） */
    public static boolean gatewayAlive(Context ctx) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base(ctx) + "/health").openConnection();
            c.setConnectTimeout(1200);
            c.setReadTimeout(1500);
            int code = c.getResponseCode();
            try { c.getInputStream().close(); } catch (Exception ignored) {}
            return code == 200;
        } catch (Throwable e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 8688 转发服务是否健康 */
    public static boolean channelHealth() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:8688/health").openConnection();
            c.setConnectTimeout(1200);
            c.setReadTimeout(1500);
            int code = c.getResponseCode();
            try { c.getInputStream().close(); } catch (Exception ignored) {}
            return code == 200;
        } catch (Throwable e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 让网关在系统侧把转发服务拉起来 */
    public static boolean wake(Context ctx) {
        String t = token(ctx);
        if (t.length() == 0) {
            lastReason = "没拿到网关令牌：设置里没填，" + TOKEN_FILE + " 也不存在。在手机上对 Amoo 说一句「把网关令牌写到 /sdcard/StepLink/gateway.token」就行";
            return false;
        }
        HttpURLConnection c = null;
        try {
            byte[] body = ("{\"command\":[\"sh\",\"-c\",\""
                    + WAKE_CMD.replace("\\", "\\\\").replace("\"", "\\\"")
                    + "\"]}").getBytes("UTF-8");
            c = (HttpURLConnection) new URL(base(ctx) + "/plugins/stepclaw-exec/run").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(2000);
            c.setReadTimeout(8000);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Authorization", "Bearer " + t);
            OutputStream os = c.getOutputStream();
            os.write(body);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) {
                lastReason = "网关没有返回内容（HTTP " + code + "）";
                return false;
            }
            byte[] buf = new byte[512];
            int n = in.read(buf);
            in.close();
            if (code == 401 || code == 403) {
                lastReason = "网关拒绝了令牌（HTTP " + code + "），令牌和网关当前的不一致";
                return false;
            }
            if (code != 200) {
                lastReason = "网关返回 HTTP " + code;
                return false;
            }
            if (n <= 0) {
                lastReason = "网关收到了请求但没有回执";
                return false;
            }
            return true;
        } catch (Throwable e) {
            lastReason = "调不动网关 " + base(ctx) + "：" + e.getClass().getSimpleName();
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 通道是否可用；不可用就尝试唤醒，最多等 waitMs 毫秒。
     * 返回最终是否健康。
     */
    public static boolean ensure(Context ctx, int waitMs) {
        lastReason = "";
        // 唤醒前先把 App 自带的那两个脚本铺到 /sdcard/StepLink，系统侧才有东西可复制
        try { App.ensureGatewayFiles(ctx); } catch (Throwable ignored) {}
        if (channelHealth()) return true;
        if (!gatewayAlive(ctx)) {
            lastReason = "网关 " + base(ctx) + " 连不上，要么没在跑，要么地址端口不对";
            return false;
        }
        if (!wake(ctx)) {
            if (lastReason.length() == 0) lastReason = "唤醒请求没被接受";
            return false;
        }
        long deadline = System.currentTimeMillis() + Math.max(1000, waitMs);
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(700); } catch (InterruptedException e) { return channelHealth(); }
            if (channelHealth()) return true;
        }
        lastReason = "网关收到了唤醒请求，但 8688 没起来：确认系统侧 /root/abus-watch.sh 和 /root/abus.py 在不在";
        return false;
    }
}
