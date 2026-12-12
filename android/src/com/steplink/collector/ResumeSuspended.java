package com.steplink.collector;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 挂起会话自动清理：启动后和运行期间定期扫任务列表，状态是 suspended（挂起）的，
 * 直接调 chat.abort 把这轮中止掉，不再往里发「继续执行」。
 *
 * 为什么改：挂起的会话末条通常是 approval（等授权），新消息只会排在它后面，
 * 发了也进不去，反而越积越多。中止是唯一能把它解开的手段。
 *
 * 节流：同一会话 10 分钟内只中止一次，避免反复 abort 打网关。
 */
public final class ResumeSuspended {

    private static final String TAG = "StepLinkResume";
    private static final int CHECK_COUNT = 12;
    private static final long THROTTLE_MS = 10 * 60 * 1000L;
    private static final long IDLE_BEFORE_ABORT_MS = 15 * 60 * 1000L;
    private static final long SCAN_PERIOD_MS = 120 * 1000L;
    private static final String PREFIX = "aborted_at_";

    private ResumeSuspended() {
    }

    /** App 启动时调一次：等通道就绪后先扫一遍，然后每 2 分钟扫一次 */
    public static void start(final Context ctx) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(6000);   // 让通道先连上，别抢
                } catch (InterruptedException ignored) {
                }
                try {
                    if (!Wake.ensure(ctx, 12000)) return;   // 通道没起来就等下次启动
                } catch (Throwable ignored) {
                }
                while (true) {
                    try {
                        ResumeSuspended.run(ctx);
                    } catch (Throwable e) {
                        Log.w(TAG, "scan", e);
                    }
                    try {
                        Thread.sleep(SCAN_PERIOD_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "abort-suspended").start();
    }

    /** 扫一遍，挂起的直接中止；返回这次中止了几个 */
    public static int run(Context ctx) {
        int aborted = 0;
        try {
            JSONObject pr = new JSONObject();
            pr.put("limit", CHECK_COUNT);
            JSONObject r = OpenClawClient.call(ctx, "sessions.list", pr, 15000);
            if (!r.optBoolean("ok", false)) return 0;
            JSONObject pl = r.optJSONObject("payload");
            JSONArray arr = pl == null ? null : pl.optJSONArray("sessions");
            if (arr == null) return 0;
            long now = System.currentTimeMillis();
            int n = Math.min(arr.length(), CHECK_COUNT);
            for (int i = 0; i < n; i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                String key = it.optString("key", "");
                String status = it.optString("status", "");
                if (key.length() == 0) continue;
                if (key.indexOf(":cron:") >= 0) continue;      // 常驻定时会话，不碰
                if (!"suspended".equalsIgnoreCase(status)) continue;
                // 只在「没动静」的挂起会话上动手：15 分钟内有过更新的，可能正在跑，别误杀
                long upd = it.optLong("updatedAt", 0);
                if (upd > 0 && now - upd < IDLE_BEFORE_ABORT_MS) continue;
                long last = 0;
                try { last = Long.parseLong(Prefs.get(ctx, PREFIX + key, "0")); } catch (Throwable ignored) {}
                if (now - last < THROTTLE_MS) continue;
                if (abort(ctx, key)) {
                    Prefs.set(ctx, PREFIX + key, String.valueOf(now));
                    aborted++;
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "run", e);
        }
        return aborted;
    }

    private static boolean abort(Context ctx, String key) {
        try {
            JSONObject pr = new JSONObject();
            pr.put("sessionKey", key);
            pr.put("sessionId", key);
            JSONObject r = OpenClawClient.call(ctx, "chat.abort", pr, 20000);
            boolean ok = r.optBoolean("ok", false);
            if (ok) {
                A11yService.log("abort suspended: " + key);
            } else {
                Log.w(TAG, "abort 失败 " + key + " " + r.optString("error", ""));
            }
            return ok;
        } catch (Throwable e) {
            return false;
        }
    }
}
