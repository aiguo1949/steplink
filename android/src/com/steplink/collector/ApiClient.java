package com.steplink.collector;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * 手机端访问电脑端 / 中转端的小工具。
 * 只做 GET，读设备列表和任务列表用。
 */
public final class ApiClient {

    private ApiClient() {}

    private static String base(Context c) {
        String b = Prefs.server(c).trim();
        if (b.length() == 0) return "";
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        if (!b.startsWith("http://") && !b.startsWith("https://")) b = "http://" + b;
        return b;
    }

    public static String get2(Context ctx, String path, String query) throws Exception {
        String b = base(ctx);
        if (b.length() == 0) throw new Exception("还没填电脑地址");
        String url = b + path;
        if (query != null && query.length() > 0) url += (path.indexOf('?') >= 0 ? "&" : "?") + query;

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("GET");
            String tk = Prefs.token(ctx);
            if (tk != null && tk.length() > 0) conn.setRequestProperty("X-Token", tk);
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = readAll(is);
            if (code >= 400) throw new Exception("HTTP " + code + (text.length() > 0 ? " " + text : ""));
            return text;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static JSONObject get(Context ctx, String path) throws Exception {
        return new JSONObject(get2(ctx, path, null));
    }

    public static JSONObject getQ(Context ctx, String path, String key, String value) throws Exception {
        return new JSONObject(get2(ctx, path, URLEncoder.encode(key, "UTF-8") + "="
                + URLEncoder.encode(value == null ? "" : value, "UTF-8")));
    }

    /** 上传一个文件到电脑的指定目录（下载 / 图片） */

    /** 从电脑拉一个文件（inline 模式，图片可直接解码），用于界面缩略图/看原图 */
    public static byte[] download(Context ctx, String path) throws Exception {
        String b = base(ctx);
        if (b.length() == 0) throw new Exception("还没填电脑地址");
        String url = b + "/api/fs/download?inline=1&path=" + URLEncoder.encode(path, "UTF-8");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(20000);
            String tk = Prefs.token(ctx);
            if (tk != null && tk.length() > 0) conn.setRequestProperty("X-Token", tk);
            int code = conn.getResponseCode();
            if (code >= 400) throw new Exception("HTTP " + code);
            InputStream is = conn.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 16 * 1024 * 1024) break;
            }
            is.close();
            return bos.toByteArray();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static JSONObject upload(Context ctx, String dir, String name, byte[] data) throws Exception {
        String b = base(ctx);
        if (b.length() == 0) throw new Exception("还没填电脑地址");
        String url = b + "/api/fs/upload?path=" + URLEncoder.encode(dir, "UTF-8")
                + "&name=" + URLEncoder.encode(name, "UTF-8");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(30000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(data.length);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            String tk = Prefs.token(ctx);
            if (tk != null && tk.length() > 0) conn.setRequestProperty("X-Token", tk);
            java.io.OutputStream os = conn.getOutputStream();
            os.write(data);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = readAll(is);
            if (code >= 400) throw new Exception("HTTP " + code);
            return new JSONObject(text);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** POST 一段 JSON */
    public static JSONObject post(Context ctx, String path, JSONObject body) throws Exception {
        String b = base(ctx);
        if (b.length() == 0) throw new Exception("还没填电脑地址");
        byte[] raw = body.toString().getBytes("UTF-8");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(b + path).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(raw.length);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            String tk = Prefs.token(ctx);
            if (tk != null && tk.length() > 0) conn.setRequestProperty("X-Token", tk);
            java.io.OutputStream os = conn.getOutputStream();
            os.write(raw);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = readAll(is);
            if (code >= 400) throw new Exception("HTTP " + code + (text.length() > 0 ? " " + text : ""));
            return new JSONObject(text);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return new String(bos.toByteArray(), "UTF-8");
    }
}
