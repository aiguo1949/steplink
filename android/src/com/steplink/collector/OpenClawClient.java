package com.steplink.collector;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * 读 Amoo 的会话/消息，走手机本机的 Amoo 转发服务（127.0.0.1:8688）。
 *
 * 为什么不让 App 直接连抽象套接字：Amoo 的 AgentBus 以系统身份创建，
 * 普通应用直接连接会被系统拒绝（Permission denied）。所以由系统侧的
 * 一个小转发服务把 AgentBus 翻成普通 HTTP，App 只跟本机 loopback 说话。
 */
public final class OpenClawClient {

    private static final int PORT = 8688;

    private OpenClawClient() {
    }

    /** 有结果的调用（method 对应转发服务的路径） */
    public static JSONObject call(Context ctx, String method, JSONObject params, int timeoutMs) {
        JSONObject out = new JSONObject();
        try {
            if ("sessions.list".equals(method)) {
                int limit = params == null ? 100 : params.optInt("limit", 100);
                JSONObject r = get("/gw-tasks?limit=" + limit, timeoutMs);
                JSONObject payload = new JSONObject();
                org.json.JSONArray sessions = new org.json.JSONArray();
                org.json.JSONArray rows = r.optJSONArray("items");
                if (rows != null) {
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject it = rows.optJSONObject(i);
                        if (it == null) continue;
                        JSONObject o = new JSONObject();
                        o.put("key", it.optString("key", ""));
                        o.put("title", it.optString("title", ""));
                        o.put("updatedAt", it.optLong("updatedAt", 0));
                        o.put("status", it.optString("status", ""));
                        sessions.put(o);
                    }
                }
                payload.put("sessions", sessions);
                payload.put("count", sessions.length());
                JSONObject res = new JSONObject();
                res.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) res.put("error", r.optString("error", "读不到 Amoo 会话"));
                res.put("payload", payload);
                return res;
            }
            if ("chat.history".equals(method)) {
                String key = params == null ? "" : params.optString("sessionKey", params.optString("sessionId", ""));
                int limit = params == null ? 60 : params.optInt("limit", 60);
                JSONObject r = get("/gw-history?key=" + URLEncoder.encode(key, "UTF-8") + "&limit=" + limit, timeoutMs);
                JSONObject payload = new JSONObject();
                org.json.JSONArray msgs = new org.json.JSONArray();
                org.json.JSONArray rows = r.optJSONArray("messages");
                if (rows != null) {
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject it = rows.optJSONObject(i);
                        if (it == null) continue;
                        msgs.put(it);
                    }
                }
                payload.put("messages", msgs);
                payload.put("count", msgs.length());
                JSONObject res = new JSONObject();
                res.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) res.put("error", r.optString("error", "读不到对话"));
                res.put("payload", payload);
                return res;
            }
            if ("sessions.delete".equals(method)) {
                String key = params == null ? "" : params.optString("sessionKey", params.optString("sessionId", ""));
                JSONObject body = new JSONObject();
                body.put("key", key);
                JSONObject r = post("/gw-delete", body.toString(), Math.max(timeoutMs, 20000));
                JSONObject res = new JSONObject();
                res.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) res.put("error", r.optString("error", "删除失败"));
                return res;
            }
            if ("chat.sync".equals(method)) {
                String key = params == null ? "" : params.optString("sessionKey", params.optString("sessionId", ""));
                int since = params == null ? 0 : params.optInt("since", 0);
                String enc = URLEncoder.encode(key, "UTF-8");
                // wait>0 才走长轮询：界面自己轮询时用，能让服务端挂着等新增；
                // 电脑端/中转这类一次一问的调用方不传 wait，保持秒回，不会把队列堵住
                int wait = params == null ? 0 : params.optInt("wait", 0);
                JSONObject r;
                if (wait > 0) {
                    r = get("/events?key=" + enc + "&since=" + since + "&wait=" + wait, timeoutMs);
                    if (!r.optBoolean("ok", false) || !r.has("messages")) {
                        // 老版本服务端没有 /events，退回增量读
                        r = get("/sync?key=" + enc + "&since=" + since, Math.max(timeoutMs, 8000));
                    }
                } else {
                    r = get("/sync?key=" + enc + "&since=" + since, timeoutMs);
                }
                JSONObject res = new JSONObject();
                res.put("ok", r.optBoolean("ok", false));
                if (!r.optBoolean("ok", false)) res.put("error", r.optString("error", "读不到对话"));
                JSONObject payload = new JSONObject();
                payload.put("messages", r.optJSONArray("messages") == null ? new org.json.JSONArray() : r.optJSONArray("messages"));
                payload.put("seq", r.optInt("seq", since));
                res.put("payload", payload);
                return res;
            }
            if ("chat.usage".equals(method)) {
                String key = params == null ? "" : params.optString("sessionKey", params.optString("sessionId", ""));
                JSONObject r = get("/usage?key=" + URLEncoder.encode(key, "UTF-8"), timeoutMs);
                JSONObject res = new JSONObject();
                res.put("ok", r.optBoolean("ok", false));
                if (r.optBoolean("ok", false)) res.put("payload", r);
                else res.put("error", r.optString("error", "读不到用量"));
                return res;
            }
            if ("chat.abort".equals(method)) {
                String key = params == null ? "" : params.optString("sessionKey", params.optString("sessionId", ""));
                JSONObject body = new JSONObject();
                body.put("key", key);
                JSONObject r = post("/gw-abort", body.toString(), Math.max(timeoutMs, 25000));
                JSONObject res = new JSONObject();
                res.put("ok", r.optBoolean("ok", false));
                if (r.optBoolean("ok", false)) {
                    res.put("payload", r.optJSONObject("payload") == null ? new JSONObject() : r.optJSONObject("payload"));
                } else {
                    res.put("error", r.optString("error", "中止失败"));
                }
                return res;
            }
            if ("chat.sync".equals(method)) {
                String key = params == null ? "" : params.optString("sessionKey", params.optString("sessionId", ""));
                int since = params == null ? 0 : params.optInt("since", 0);
                JSONObject r = get("/sync?key=" + URLEncoder.encode(key, "UTF-8") + "&since=" + since, timeoutMs);
                JSONObject payload = new JSONObject();
                payload.put("messages", r.optJSONArray("messages") == null ? new org.json.JSONArray() : r.optJSONArray("messages"));
                payload.put("seq", r.optInt("seq", since));
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("payload", payload);
                return res;
            }
            if ("chat.send".equals(method)) {
                String key = params == null ? "" : params.optString("sessionId", params.optString("sessionKey", ""));
                String text = params == null ? "" : params.optString("text", params.optString("message", ""));
                JSONObject body = new JSONObject();
                body.put("key", key);
                body.put("text", text);
                body.put("src", params == null ? "phone" : params.optString("src", "phone"));
                JSONObject r = post("/gw-send", body.toString(), Math.max(timeoutMs, 40000));
                JSONObject res = new JSONObject();
                res.put("ok", r.optBoolean("ok", false));
                if (r.optBoolean("ok", false)) {
                    res.put("payload", r.optJSONObject("payload") == null ? new JSONObject() : r.optJSONObject("payload"));
                } else {
                    res.put("error", r.optString("error", "发送失败"));
                }
                return res;
            }
            out.put("ok", false);
            out.put("error", "不支持的方法");
        } catch (Throwable e) {
            try {
                out = new JSONObject();
                out.put("ok", false);
                out.put("error", msg(e));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 兼容旧代码 */
    /** 当前正在生成的文本/正在调用的工具（给电脑端显示“思考中”） */
    public static JSONObject stream(String key, int timeoutMs) {
        try {
            String q = java.net.URLEncoder.encode(key == null ? "" : key, "UTF-8");
            return get("/stream?key=" + q, timeoutMs);
        } catch (Throwable e) {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", false);
                o.put("error", msg(e));
            } catch (Throwable ignore) {
            }
            return o;
        }
    }

    public static String token(Context ctx) {
        return "";
    }

    private static String msg(Throwable e) {
        String s = e == null ? "" : e.getMessage();
        if (s == null || s.length() == 0) s = e == null ? "unknown" : e.getClass().getSimpleName();
        return s;
    }

    /** 转发服务（127.0.0.1:8688）是否可用 */
    public static boolean proxyAlive() {
        try {
            JSONObject r = get("/health", 2500);
            return r.optBoolean("ok", false);
        } catch (Throwable e) {
            return false;
        }
    }

    /** GET 转发服务，返回解析好的 JSON（失败也返回带 ok=false 的对象，不抛异常） */
    private static JSONObject get(String path, int timeoutMs) {
        return request("GET", path, null, timeoutMs);
    }

    /** POST 转发服务 */
    private static JSONObject post(String path, String body, int timeoutMs) {
        return request("POST", path, body, timeoutMs);
    }

    private static JSONObject request(String method, String path, String body, int timeoutMs) {
        JSONObject out = new JSONObject();
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://127.0.0.1:" + PORT + path);
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(Math.min(timeoutMs, 5000));
            c.setReadTimeout(Math.max(timeoutMs, 5000));
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] b = body.getBytes("UTF-8");
                c.setFixedLengthStreamingMode(b.length);
                OutputStream os = c.getOutputStream();
                os.write(b);
                os.flush();
                os.close();
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                in.close();
            }
            String txt = new String(bo.toByteArray(), "UTF-8");
            try {
                out = new JSONObject(txt);
            } catch (Throwable e) {
                out = new JSONObject();
                out.put("ok", false);
                out.put("error", "返回不是 JSON（HTTP " + code + "）");
            }
        } catch (Throwable e) {
            try {
                out = new JSONObject();
                out.put("ok", false);
                out.put("error", msg(e));
            } catch (Exception ignored) {
            }
        } finally {
            if (c != null) c.disconnect();
        }
        return out;
    }

}
