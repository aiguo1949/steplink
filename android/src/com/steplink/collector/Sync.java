package com.steplink.collector;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CallLog;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 外网时的保底手段：手机不在同一个 Wi-Fi，电脑没法直连，就把最近一批
 * 短信、通话记录、相册元数据打包上传到电脑端（或中转），电脑那边照样能看。
 */
public final class Sync {
    private static final String TAG = "StepLinkSync";
    public static volatile String lastResult = "";
    public static volatile long lastAt = 0;
    public static volatile int lastCount = 0;

    private Sync() {}

    public static void start(final Context ctx) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        if (Prefs.enabled(ctx) && Prefs.report(ctx)) upload(ctx);
                    } catch (Exception e) {
                        Log.w(TAG, "upload", e);
                    }
                    try {
                        Thread.sleep(5 * 60 * 1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "steplink-sync");
        t.setDaemon(true);
        t.start();
    }

    private static void upload(Context ctx) {
        JSONObject body = new JSONObject();
        try {
            body.put("token", Prefs.token(ctx));
            body.put("device", Prefs.device(ctx));
            body.put("room", Prefs.room(ctx));
            body.put("sms", sms(ctx, 40));
            body.put("calls", calls(ctx, 40));
            body.put("media", media(ctx, 40));
            body.put("updated", System.currentTimeMillis());
        } catch (Exception e) {
            return;
        }

        HttpURLConnection conn = null;
        try {
            String base = Prefs.server(ctx).trim();
            if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            if (!base.startsWith("http")) base = "http://" + base;
            URL url = new URL(base + "/api/phone/upload");
            byte[] raw = body.toString().getBytes("UTF-8");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Content-Length", String.valueOf(raw.length));
            OutputStream os = conn.getOutputStream();
            os.write(raw);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            lastAt = System.currentTimeMillis();
            lastCount = (body.optJSONArray("sms") == null ? 0 : body.optJSONArray("sms").length());
            lastResult = code == 200 ? "已同步到电脑" : "同步失败 HTTP " + code;
        } catch (Exception e) {
            lastResult = "同步失败：" + e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static JSONArray sms(Context ctx, int limit) {
        JSONArray arr = new JSONArray();
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(Uri.parse("content://sms"),
                    new String[]{"address", "body", "date", "type"}, null, null, "date DESC");
            if (c != null) {
                while (c.moveToNext() && arr.length() < limit) {
                    JSONObject o = new JSONObject();
                    o.put("address", c.getString(0));
                    o.put("body", c.getString(1));
                    o.put("date", c.getLong(2));
                    o.put("type", c.getInt(3));
                    arr.put(o);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return arr;
    }

    private static JSONArray calls(Context ctx, int limit) {
        JSONArray arr = new JSONArray();
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(CallLog.Calls.CONTENT_URI,
                    new String[]{"number", "name", "type", "duration", "date"},
                    null, null, "date DESC");
            if (c != null) {
                while (c.moveToNext() && arr.length() < limit) {
                    JSONObject o = new JSONObject();
                    o.put("number", c.getString(0));
                    o.put("name", c.getString(1));
                    o.put("type", c.getInt(2));
                    o.put("duration", c.getLong(3));
                    o.put("date", c.getLong(4));
                    arr.put(o);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return arr;
    }

    private static JSONArray media(Context ctx, int limit) {
        JSONArray arr = new JSONArray();
        Cursor c = null;
        try {
            Uri uri = MediaStore.Files.getContentUri("external");
            String where = MediaStore.Files.FileColumns.MEDIA_TYPE + " in (" +
                    MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE + "," +
                    MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")";
            c = ctx.getContentResolver().query(uri,
                    new String[]{
                            MediaStore.Files.FileColumns._ID,
                            MediaStore.Files.FileColumns.DISPLAY_NAME,
                            MediaStore.Files.FileColumns.SIZE,
                            MediaStore.Files.FileColumns.DATE_ADDED,
                            MediaStore.Files.FileColumns.MEDIA_TYPE},
                    where, null, MediaStore.Files.FileColumns.DATE_ADDED + " DESC");
            if (c != null) {
                while (c.moveToNext() && arr.length() < limit) {
                    JSONObject o = new JSONObject();
                    o.put("id", c.getLong(0));
                    o.put("name", c.getString(1));
                    o.put("size", c.getLong(2));
                    o.put("date", c.getLong(3) * 1000L);
                    o.put("video", c.getInt(4) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO);
                    arr.put(o);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return arr;
    }
}
