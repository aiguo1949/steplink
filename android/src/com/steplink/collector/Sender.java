package com.steplink.collector;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;

/**
 * 上报队列：攒一小批再 POST，失败退避重试。
 * 用最原始的 HttpURLConnection，不引第三方库，APK 体积小、依赖少。
 */
public final class Sender {
    private static final String TAG = "StepLinkSender";
    private static final LinkedList<JSONObject> QUEUE = new LinkedList<JSONObject>();
    private static final int QUEUE_MAX = 300;
    private static Thread worker;
    private static volatile boolean running = false;
    private static volatile int backoff = 2000;

    public static volatile int sentCount = 0;
    public static volatile long lastSentAt = 0;
    public static volatile String lastError = "";
    public static volatile String lastResult = "";

    private Sender() {}

    public static void enqueue(JSONObject item) {
        synchronized (QUEUE) {
            if (QUEUE.size() >= QUEUE_MAX) QUEUE.removeFirst();
            QUEUE.add(item);
            QUEUE.notifyAll();
        }
        ensureWorker();
    }

    public static int pending() {
        synchronized (QUEUE) {
            return QUEUE.size();
        }
    }

    public static void ensureWorker() {
        if (running) return;
        synchronized (Sender.class) {
            if (running) return;
            running = true;
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "steplink-sender");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private static void loop() {
        while (true) {
            List<JSONObject> batch = new ArrayList<JSONObject>();
            synchronized (QUEUE) {
                if (QUEUE.isEmpty()) {
                    try {
                        QUEUE.wait(30000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    continue;
                }
                // 攒一小批再发，减少请求次数
                long deadline = System.currentTimeMillis() + 1200;
                while (!QUEUE.isEmpty() && batch.size() < 15) {
                    batch.add(QUEUE.removeFirst());
                    if (System.currentTimeMillis() > deadline) break;
                    if (QUEUE.isEmpty()) {
                        try {
                            QUEUE.wait(120);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                }
            }
            if (batch.isEmpty()) continue;

            Context ctx = App.get();
            if (ctx == null) {
                sleep(1000);
                continue;
            }
            if (!Prefs.enabled(ctx)) {
                // 不采集：队列清空，不留任何数据
                batch.clear();
                continue;
            }
            if (!Prefs.report(ctx) || Prefs.room(ctx).length() == 0) {
                // 没开上报，或还没填房间号：先在本机攒着（有上限），不往外发也不报错
                synchronized (QUEUE) {
                    for (int i = batch.size() - 1; i >= 0; i--) QUEUE.addFirst(batch.get(i));
                    while (QUEUE.size() > QUEUE_MAX) QUEUE.removeFirst();
                }
                sleep(3000);
                continue;
            }

            boolean ok = post(ctx, batch);
            if (ok) {
                sentCount += batch.size();
                lastSentAt = System.currentTimeMillis();
                lastError = "";
                lastResult = "正常";
                backoff = 2000;
            } else {
                // 失败放回队首，稍后重试
                synchronized (QUEUE) {
                    for (int i = batch.size() - 1; i >= 0; i--) QUEUE.addFirst(batch.get(i));
                    while (QUEUE.size() > QUEUE_MAX) QUEUE.removeFirst();
                }
                sleep(backoff);
                backoff = Math.min(backoff * 2, 30000);
            }
        }
    }

    public static boolean post(Context ctx, List<JSONObject> items) {
        HttpURLConnection conn = null;
        try {
            String base = Prefs.server(ctx).trim();
            if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            if (!base.startsWith("http://") && !base.startsWith("https://")) base = "http://" + base;
            URL url = new URL(base + "/api/ingest");

            JSONObject body = new JSONObject();
            body.put("room", Prefs.room(ctx));
            body.put("token", Prefs.token(ctx));
            body.put("device", Prefs.device(ctx));
            JSONArray arr = new JSONArray();
            for (JSONObject o : items) arr.put(o);
            body.put("items", arr);

            byte[] raw = body.toString().getBytes("UTF-8");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Content-Length", String.valueOf(raw.length));
            OutputStream os = conn.getOutputStream();
            os.write(raw);
            os.flush();
            os.close();

            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = "";
            if (is != null) {
                byte[] buf = new byte[512];
                int n = is.read(buf);
                if (n > 0) text = new String(buf, 0, n, "UTF-8");
                is.close();
            }
            if (code == 200) {
                lastResult = "已连上电脑";
                return true;
            }
            lastError = "HTTP " + code + " " + text;
            lastResult = code == 401 ? "密钥不对" : "上报失败 " + code;
            Log.w(TAG, lastError);
            return false;
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            lastResult = "连不上服务器";
            Log.w(TAG, "post failed", e);
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static boolean ping(Context ctx) {
        JSONObject probe = new JSONObject();
        try {
            probe.put("pkg", "com.steplink.collector");
            probe.put("app", "StepLink");
            probe.put("title", "连接测试");
            probe.put("text", "采集端已连上电脑");
            probe.put("ts", System.currentTimeMillis());
        } catch (Exception e) {
            return false;
        }
        List<JSONObject> one = new ArrayList<JSONObject>();
        one.add(probe);
        return post(ctx, one);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
        }
    }
}
