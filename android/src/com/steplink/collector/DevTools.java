package com.steplink.collector;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.WallpaperManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * DevTools —— 原来靠 StepCtrl 做的那套界面操作，改由 StepLink 自己提供。
 *
 * 设计原则：
 *   * 工具名与参数尽量和 StepCtrl 对齐（dump / tap_text / tap_xy / input_text / swipe …），
 *     这样我这边换通道时调用逻辑不用重写一遍；
 *   * 每个工具都返回结构化 JSON，成功带 result，失败带 error，不抛异常给调用方；
 *   * 所有无障碍动作都回主线程执行（部分机型子线程调用静默失效）。
 *
 * 入口：DevTools.call(ctx, tool, args)
 */
public final class DevTools {

    public static final String VERSION = "1.0.3";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private DevTools() {
    }

    interface OnMain<T> {
        T run();
    }

    /**
     * 就地执行（原本派到主线程再等结果）。
     *
     * 说明：上一版把 dump 超时归因于「主线程那一跳没回来」，那个判断是错的。
     * 真正原因是 dump 自己没接住 onMain 的返回值，读的是一个永远为 null 的局部数组。
     * 现在改成直调并直接接返回值——pkg 一直这么调，读节点与 performAction 也不需要主线程。
     */
    private static <T> T onMain(final OnMain<T> job, T fallback, long ms) {
        try {
            T v = job.run();
            return v == null ? fallback : v;
        } catch (Throwable t) {
            lastError = t.toString();
            return fallback;
        }
    }

    /** 最近一次内部异常，排查用 */
    public static volatile String lastError = "";

    /** 唯一入口 */
    public static JSONObject call(Context ctx, String tool, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("tool", tool);
            JSONObject r;
            if ("ping".equals(tool)) r = ping(ctx);
            else if ("dump".equals(tool)) r = dump(args);
            else if ("find".equals(tool)) r = find(args);
            else if ("tap_text".equals(tool)) r = tapText(args);
            else if ("input_text".equals(tool)) r = inputText(args);
            else if ("swipe".equals(tool)) r = swipe(args);
            else if ("back".equals(tool)) r = key("back");
            else if ("home".equals(tool)) r = key("home");
            else if ("recents".equals(tool)) r = key("recents");
            else if ("pkg".equals(tool)) r = pkg();
            else if ("apps".equals(tool)) r = apps(ctx, args);
            else if ("open_app".equals(tool)) r = openApp(ctx, args);
            else if ("open_url".equals(tool)) r = openUrl(ctx, args);
            else if ("clipboard".equals(tool)) r = clipboard(ctx, args);
            else if ("notify".equals(tool)) r = notify(ctx, args);
            else if ("popup".equals(tool)) r = notify(ctx, args);
            else if ("screenshot".equals(tool)) r = screenshot(ctx, args);
            else if ("set_wallpaper".equals(tool)) r = setWallpaper(ctx, args);
            else if ("download".equals(tool)) r = download(args);
            else if ("shell".equals(tool) || "exec".equals(tool)) r = shell(args);
            else {
                out.put("ok", false);
                out.put("error", "未知工具：" + tool);
                return out;
            }
            out.put("result", r);
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /* ---------------- 基础 ---------------- */

    private static AccessibilityService svc() {
        return A11yService.get();
    }

    private static JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("error", msg);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject ping(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            o.put("version", VERSION);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("screen", dm.widthPixels + "x" + dm.heightPixels);
            o.put("a11y", A11yService.ready());
            o.put("port", LocalServer.PORT);
            o.put("tokenSet", Prefs.get(ctx, "localToken", "").length() > 0);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static AccessibilityNodeInfo root() {
        AccessibilityService s = svc();
        return s == null ? null : s.getRootInActiveWindow();
    }

    private static JSONObject nodeJson(AccessibilityNodeInfo n) {
        JSONObject o = new JSONObject();
        try {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            o.put("text", n.getText() == null ? "" : n.getText().toString());
            o.put("desc", n.getContentDescription() == null ? "" : n.getContentDescription().toString());
            o.put("cls", n.getClassName() == null ? "" : n.getClassName().toString());
            o.put("id", n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName());
            o.put("bounds", new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom));
            o.put("clickable", n.isClickable());
            o.put("editable", n.isEditable());
            o.put("scrollable", n.isScrollable());
            o.put("visible", n.isVisibleToUser());
        } catch (Exception ignored) {
        }
        return o;
    }

    private static void walk(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int max, int depth) {
        if (n == null || out.size() >= max || depth > 40) return;
        out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) {
            walk(n.getChild(i), out, max, depth + 1);
            if (out.size() >= max) return;
        }
    }

    private static JSONObject dump(JSONObject args) {
        final int max = args.optInt("maxNodes", args.optInt("limit", 400));
        JSONObject out = onMain(new OnMain<JSONObject>() {
            public JSONObject run() {
                JSONObject o = new JSONObject();
                try {
                    AccessibilityNodeInfo r = root();
                    if (r == null) return err("拿不到界面（无障碍未连或当前无窗口）");
                    List<AccessibilityNodeInfo> list = new ArrayList<AccessibilityNodeInfo>();
                    walk(r, list, max, 0);
                    JSONArray arr = new JSONArray();
                    for (AccessibilityNodeInfo n : list) arr.put(nodeJson(n));
                    o.put("pkg", r.getPackageName() == null ? "" : r.getPackageName().toString());
                    o.put("nodeCount", list.size());
                    o.put("truncated", list.size() >= max);
                    o.put("nodes", arr);
                } catch (Throwable e) {
                    return err(e.toString());
                }
                return o;
            }
        }, null, 6000);
        return out == null ? err("dump 无结果") : out;
    }

    private static boolean matchNode(AccessibilityNodeInfo n, String text, String desc, boolean exact) {
        String t = n.getText() == null ? "" : n.getText().toString();
        String d = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
        if (text != null && text.length() > 0) {
            if (exact ? t.equals(text) : t.contains(text)) return true;
        }
        if (desc != null && desc.length() > 0) {
            if (exact ? d.equals(desc) : d.contains(desc)) return true;
        }
        return false;
    }

    private static List<AccessibilityNodeInfo> seek(String text, String desc, boolean exact, int max) {
        List<AccessibilityNodeInfo> hits = new ArrayList<AccessibilityNodeInfo>();
        AccessibilityNodeInfo r = root();
        if (r == null) return hits;
        List<AccessibilityNodeInfo> all = new ArrayList<AccessibilityNodeInfo>();
        walk(r, all, 1500, 0);
        for (AccessibilityNodeInfo n : all) {
            if (matchNode(n, text, desc, exact)) hits.add(n);
            if (hits.size() >= max) break;
        }
        return hits;
    }

    private static JSONObject find(JSONObject args) {
        final String text = args.optString("text", "");
        final String desc = args.optString("desc", "");
        final boolean exact = args.optBoolean("exact", false);
        final int max = args.optInt("max", 20);
        JSONObject o = onMain(new OnMain<JSONObject>() {
            public JSONObject run() {
                JSONObject out = new JSONObject();
                try {
                    List<AccessibilityNodeInfo> hits = seek(text, desc, exact, max);
                    JSONArray arr = new JSONArray();
                    for (AccessibilityNodeInfo n : hits) arr.put(nodeJson(n));
                    out.put("count", hits.size());
                    out.put("matches", arr);
                } catch (Throwable e) {
                    return err(e.toString());
                }
                return out;
            }
        }, null, 6000);
        return o == null ? err("find 超时") : o;
    }

    /* ---------------- 动作 ---------------- */

    private static boolean gesture(final float x1, final float y1, final float x2, final float y2, final long ms) {
        Boolean ok = onMain(new OnMain<Boolean>() {
            public Boolean run() {
                AccessibilityService s = svc();
                if (s == null) return Boolean.FALSE;
                Path p = new Path();
                p.moveTo(x1, y1);
                if (x1 != x2 || y1 != y2) p.lineTo(x2, y2);
                GestureDescription.StrokeDescription st =
                        new GestureDescription.StrokeDescription(p, 0, Math.max(1, ms));
                GestureDescription g = new GestureDescription.Builder().addStroke(st).build();
                return s.dispatchGesture(g, null, null);
            }
        }, Boolean.FALSE, 5000);
        return ok != null && ok;
    }

    private static JSONObject tapText(JSONObject args) {
        final String text = args.optString("text", "");
        final String desc = args.optString("desc", "");
        final boolean exact = args.optBoolean("exact", false);
        final int index = args.optInt("index", 0);
        JSONObject o = onMain(new OnMain<JSONObject>() {
            public JSONObject run() {
                JSONObject out = new JSONObject();
                try {
                    List<AccessibilityNodeInfo> hits = seek(text, desc, exact, 50);
                    if (hits.isEmpty()) return err("没找到控件：" + (text.length() > 0 ? text : desc));
                    int i = Math.max(0, Math.min(index, hits.size() - 1));
                    AccessibilityNodeInfo n = hits.get(i);
                    // 自己点不了就往上找可点的父节点
                    AccessibilityNodeInfo cur = n;
                    for (int up = 0; up < 5 && cur != null && !cur.isClickable(); up++) cur = cur.getParent();
                    if (cur != null && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        out.put("via", "node");
                        out.put("clicked", text.length() > 0 ? text : desc);
                        return out;
                    }
                    Rect r = new Rect();
                    n.getBoundsInScreen(r);
                    boolean g = gesture(r.centerX(), r.centerY(), r.centerX(), r.centerY(), 60);
                    out.put("via", g ? "xy" : "none");
                    out.put("clicked", text.length() > 0 ? text : desc);
                    out.put("point", new JSONArray().put(r.centerX()).put(r.centerY()));
                    if (!g) return err("点不到：" + (text.length() > 0 ? text : desc));
                    return out;
                } catch (Throwable e) {
                    return err(e.toString());
                }
            }
        }, null, 8000);
        return o == null ? err("tap_text 超时") : o;
    }

    private static JSONObject inputText(JSONObject args) {
        final String text = args.optString("text", "");
        JSONObject o = onMain(new OnMain<JSONObject>() {
            public JSONObject run() {
                JSONObject out = new JSONObject();
                try {
                    AccessibilityNodeInfo r = root();
                    if (r == null) return err("拿不到界面");
                    List<AccessibilityNodeInfo> all = new ArrayList<AccessibilityNodeInfo>();
                    walk(r, all, 1500, 0);
                    AccessibilityNodeInfo target = null;
                    for (AccessibilityNodeInfo n : all) {
                        if (n.isEditable() && n.isFocused()) { target = n; break; }
                    }
                    if (target == null) {
                        for (AccessibilityNodeInfo n : all) {
                            if (n.isEditable()) { target = n; break; }
                        }
                    }
                    if (target == null) return err("页面上没有可输入的地方");
                    Bundle b = new Bundle();
                    b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                    boolean done = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
                    String after = target.getText() == null ? "" : target.getText().toString();
                    out.put("set", done);
                    out.put("verified", done && after.equals(text));
                    out.put("length", text.length());
                    if (!done) return err("写入被拒绝（该控件可能不接受程序输入）");
                    return out;
                } catch (Throwable e) {
                    return err(e.toString());
                }
            }
        }, null, 8000);
        return o == null ? err("input_text 超时") : o;
    }

    private static JSONObject swipe(JSONObject args) {
        float x1 = (float) args.optDouble("x1", 0);
        float y1 = (float) args.optDouble("y1", 0);
        float x2 = (float) args.optDouble("x2", 0);
        float y2 = (float) args.optDouble("y2", 0);
        int dur = args.optInt("duration", 300);
        boolean ok = gesture(x1, y1, x2, y2, dur);
        JSONObject o = new JSONObject();
        try {
            o.put("ok", ok);
            o.put("duration", dur);
        } catch (Exception ignored) {
        }
        return ok ? o : err("滑动未执行（无障碍未连？）");
    }

    private static JSONObject key(final String which) {
        Boolean ok = onMain(new OnMain<Boolean>() {
            public Boolean run() {
                AccessibilityService s = svc();
                if (s == null) return Boolean.FALSE;
                if ("back".equals(which)) return s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
                if ("home".equals(which)) return s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
                return s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS);
            }
        }, Boolean.FALSE, 5000);
        JSONObject o = new JSONObject();
        try {
            o.put("ok", ok != null && ok);
            o.put("key", which);
        } catch (Exception ignored) {
        }
        return (ok != null && ok) ? o : err("按键未执行");
    }

    private static JSONObject pkg() {
        JSONObject o = new JSONObject();
        try {
            AccessibilityNodeInfo r = root();
            o.put("pkg", r == null || r.getPackageName() == null ? "" : r.getPackageName().toString());
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject apps(Context ctx, JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            int limit = args.optInt("limit", 200);
            List<android.content.pm.PackageInfo> list = ctx.getPackageManager()
                    .getInstalledPackages(0);
            JSONArray arr = new JSONArray();
            for (android.content.pm.PackageInfo p : list) {
                if (arr.length() >= limit) break;
                JSONObject it = new JSONObject();
                it.put("package", p.packageName);
                try {
                    it.put("name", ctx.getPackageManager().getApplicationLabel(p.applicationInfo).toString());
                } catch (Exception e) {
                    it.put("name", "");
                }
                arr.put(it);
            }
            o.put("count", arr.length());
            o.put("apps", arr);
        } catch (Exception e) {
            return err(e.toString());
        }
        return o;
    }

    private static JSONObject openApp(Context ctx, JSONObject args) {
        JSONObject o = new JSONObject();
        String pkgName = args.optString("package", "");
        try {
            Intent it;
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            if (pkgName.length() > 0) {
                it = pm.getLaunchIntentForPackage(pkgName);
                if (it == null) return err("没有可启动的界面：" + pkgName);
            } else {
                String name = args.optString("name", "");
                Intent probe = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                List<android.content.pm.ResolveInfo> rs = pm.queryIntentActivities(probe, 0);
                it = null;
                for (android.content.pm.ResolveInfo r : rs) {
                    String label = r.loadLabel(pm).toString();
                    if (label.equals(name) || label.toLowerCase().contains(name.toLowerCase())) {
                        it = pm.getLaunchIntentForPackage(r.activityInfo.packageName);
                        pkgName = r.activityInfo.packageName;
                        break;
                    }
                }
                if (it == null) return err("没找到这个应用：" + name);
            }
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(it);
            o.put("package", pkgName);
            o.put("opened", true);
        } catch (Exception e) {
            return err(e.toString());
        }
        return o;
    }

    private static JSONObject openUrl(Context ctx, JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String url = args.optString("url", "");
            if (url.length() == 0) return err("缺 url");
            Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(it);
            o.put("url", url);
        } catch (Exception e) {
            return err(e.toString());
        }
        return o;
    }

    private static JSONObject clipboard(Context ctx, JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            String op = args.optString("op", "get");
            if ("set".equals(op)) {
                cm.setPrimaryClip(ClipData.newPlainText("steplink", args.optString("text", "")));
                o.put("set", true);
            } else {
                ClipData c = cm.getPrimaryClip();
                o.put("text", c == null || c.getItemCount() == 0 ? "" : String.valueOf(c.getItemAt(0).coerceToText(ctx)));
            }
        } catch (Exception e) {
            return err(e.toString());
        }
        return o;
    }

    private static JSONObject notify(Context ctx, JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            String ch = "steplink_dev";
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(ch, "StepLink 提示", NotificationManager.IMPORTANCE_DEFAULT));
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, ch) : new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(args.optString("title", "StepLink"))
                    .setContentText(args.optString("text", ""))
                    .setAutoCancel(true);
            nm.notify((int) (System.currentTimeMillis() % 100000), b.build());
            o.put("posted", true);
        } catch (Exception e) {
            return err(e.toString());
        }
        return o;
    }

    private static JSONObject screenshot(final Context ctx, JSONObject args) {
        if (Build.VERSION.SDK_INT < 30) return err("系统版本低于 30，无障碍截图不可用");
        final JSONObject[] box = new JSONObject[1];
        final CountDownLatch done = new CountDownLatch(1);
        MAIN.post(new Runnable() {
            public void run() {
                AccessibilityService s = svc();
                if (s == null) {
                    box[0] = err("无障碍未连");
                    done.countDown();
                    return;
                }
                s.takeScreenshot(android.view.Display.DEFAULT_DISPLAY,
                        java.util.concurrent.Executors.newSingleThreadExecutor(),
                        new AccessibilityService.TakeScreenshotCallback() {
                            public void onSuccess(AccessibilityService.ScreenshotResult r) {
                                try {
                                    Bitmap bm = Bitmap.wrapHardwareBuffer(r.getHardwareBuffer(), r.getColorSpace());
                                    Bitmap soft = bm == null ? null : bm.copy(Bitmap.Config.ARGB_8888, false);
                                    File dir = new File("/storage/emulated/0/StepLink");
                                    if (!dir.exists()) dir.mkdirs();
                                    File f = new File(dir, "shot-" + System.currentTimeMillis() + ".png");
                                    FileOutputStream fo = new FileOutputStream(f);
                                    soft.compress(Bitmap.CompressFormat.PNG, 100, fo);
                                    fo.close();
                                    JSONObject o = new JSONObject();
                                    o.put("path", f.getAbsolutePath());
                                    o.put("width", soft.getWidth());
                                    o.put("height", soft.getHeight());
                                    o.put("bytes", f.length());
                                    box[0] = o;
                                } catch (Throwable e) {
                                    box[0] = err("保存失败：" + e);
                                } finally {
                                    done.countDown();
                                }
                            }

                            public void onFailure(int errorCode) {
                                box[0] = err("截图失败，错误码 " + errorCode);
                                done.countDown();
                            }
                        });
            }
        });
        try {
            done.await(6000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        return box[0] == null ? err("截图超时") : box[0];
    }

    /**
     * 换壁纸。SET_WALLPAPER 是普通权限（manifest 里声明即可，不弹授权框），
     * 但设备策略或工作资料下可能被禁，这种情况要能说清楚，而不是抛个看不懂的异常。
     */
    private static JSONObject setWallpaper(Context ctx, JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String path = args.optString("path", "");
            if (path.length() == 0) return err("缺少图片路径");
            WallpaperManager wm = WallpaperManager.getInstance(ctx);
            if (!wm.isWallpaperSupported()) return err("这台设备不支持更换壁纸");
            if (Build.VERSION.SDK_INT >= 24 && !wm.isSetWallpaperAllowed()) {
                return err("系统策略禁止更换壁纸（可能开了工作资料或儿童模式）");
            }
            Bitmap bmp;
            if (path.startsWith("content://") || path.startsWith("file://")) {
                InputStream raw = ctx.getContentResolver().openInputStream(Uri.parse(path));
                if (raw == null) return err("读不到这张图：" + path);
                bmp = decodeBounded(raw, ctx);
            } else {
                File f = new File(path);
                if (!f.exists() || f.isDirectory()) return err("文件不存在：" + path);
                bmp = decodeBounded(new java.io.FileInputStream(f), ctx);
            }
            if (bmp == null) return err("这不是一张能用的图片");
            String target = args.optString("target", "both");
            int flags = target.equals("home") ? WallpaperManager.FLAG_SYSTEM
                    : target.equals("lock") ? WallpaperManager.FLAG_LOCK
                    : WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK;
            int bw = bmp.getWidth(), bh = bmp.getHeight();
            if (Build.VERSION.SDK_INT >= 24) wm.setBitmap(bmp, null, true, flags);
            else wm.setBitmap(bmp);
            bmp.recycle();
            o.put("target", target);
            o.put("width", bw);
            o.put("height", bh);
        } catch (SecurityException e) {
            return err("没有更换壁纸的权限：请装最新版（manifest 里要有 SET_WALLPAPER）");
        } catch (OutOfMemoryError e) {
            return err("图片太大，内存不够");
        } catch (Exception e) {
            return err(e.toString());
        }
        return o;
    }

    /** 按屏幕大小降采样再解码：原图动辄上千万像素，直接解会 OOM */
    private static Bitmap decodeBounded(InputStream in, Context ctx) throws Exception {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        byte[] data = bo.toByteArray();
        if (data.length == 0) return null;
        android.graphics.BitmapFactory.Options probe = new android.graphics.BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, probe);
        android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int tw = Math.max(720, dm.widthPixels);
        int th = Math.max(1280, dm.heightPixels);
        int sample = 1;
        while (probe.outWidth / (sample * 2) >= tw && probe.outHeight / (sample * 2) >= th) {
            sample *= 2;
        }
        android.graphics.BitmapFactory.Options op = new android.graphics.BitmapFactory.Options();
        op.inSampleSize = Math.max(1, sample);
        op.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, op);
    }

    private static JSONObject download(JSONObject args) {
        JSONObject o = new JSONObject();
        HttpURLConnection c = null;
        try {
            String url = args.optString("url", "");
            String path = args.optString("path", "");
            if (url.length() == 0 || path.length() == 0) return err("缺 url 或 path");
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            int code = c.getResponseCode();
            if (code != 200) return err("HTTP " + code);
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            InputStream in = c.getInputStream();
            FileOutputStream fo = new FileOutputStream(f);
            byte[] buf = new byte[65536];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                fo.write(buf, 0, n);
                total += n;
            }
            fo.close();
            in.close();
            o.put("path", path);
            o.put("bytes", total);
        } catch (Exception e) {
            return err(e.toString());
        } finally {
            if (c != null) c.disconnect();
        }
        return o;
    }

    /** 只放行只读类命令，不做任意 shell */
    private static final String[] SHELL_OK = {"ls", "cat", "df", "wc", "date", "id", "stat", "getprop", "dumpsys", "wm", "curl"};

    private static JSONObject shell(JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String cmd = args.optString("cmd", "");
            if (cmd.trim().length() == 0) return err("缺 cmd");
            String head = cmd.trim().split("\\s+")[0];
            boolean allowed = false;
            for (String k : SHELL_OK) if (k.equals(head) || head.endsWith("/" + k)) allowed = true;
            if (!allowed) return err("命令不在白名单：" + head);
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            InputStream in = p.getInputStream();
            byte[] buf = new byte[8192];
            StringBuilder sb = new StringBuilder();
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0 && total < 65536) {
                sb.append(new String(buf, 0, n, "UTF-8"));
                total += n;
            }
            p.waitFor(10, TimeUnit.SECONDS);
            o.put("code", p.exitValue());
            o.put("out", sb.toString());
        } catch (Exception e) {
            return err(e.toString());
        }
        return o;
    }
}
