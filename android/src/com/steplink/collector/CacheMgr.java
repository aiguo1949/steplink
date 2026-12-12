package com.steplink.collector;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 手机端缓存：聊天里的图片和文件都落在 link2 的 images / files 下。
 * 直接传输之后这里会稳定变大，所以给用户一个能看大小、按日期清、直接打开目录的地方。
 */
public final class CacheMgr {

    private CacheMgr() {}

    /** 要管的目录：本机媒体缓存 + 老版本留在私有目录的 + 电脑端推过来的收件目录 */
    public static List<File> dirs() {
        List<File> out = new ArrayList<File>();
        try {
            File base = LinkSession.dir();
            if (base != null) {
                out.add(new File(base, "images"));
                out.add(new File(base, "files"));
            }
        } catch (Throwable ignored) {
        }
        // 1.0.42 之前缓存在应用私有目录，升级后老文件还躺在那儿，一并管起来
        try {
            File ext = App.get() == null ? null : App.get().getExternalFilesDir(null);
            if (ext != null) {
                File legacy = new File(ext, "link2");
                out.add(new File(legacy, "images"));
                out.add(new File(legacy, "files"));
            }
        } catch (Throwable ignored) {
        }
        // 电脑端发过来的文件直接落在收件目录，也算缓存。
        // 注意这个目录里还有网关令牌和 cache 子目录，扫描时必须跳过，
        // 否则清缓存会把令牌删掉、cache 也会被算两遍。
        try {
            File inbox = new File("/storage/emulated/0/StepLink");
            if (inbox.exists()) out.add(inbox);
        } catch (Throwable ignored) {
        }
        List<File> uniq = new ArrayList<File>();
        for (File f : out) {
            if (f == null) continue;
            boolean dup = false;
            for (File g : uniq) {
                if (g.getAbsolutePath().equals(f.getAbsolutePath())) { dup = true; break; }
            }
            if (!dup) uniq.add(f);
        }
        return uniq;
    }

    public static File primaryDir() {
        List<File> ds = dirs();
        return ds.isEmpty() ? null : ds.get(0);
    }

    /** 总大小（字节） */
    public static long totalBytes() {
        long n = 0;
        for (File d : dirs()) n += sizeOf(d);
        return n;
    }

    /** 收件目录里不能当缓存清掉的东西：目录 cache 和令牌文件等 */
    private static boolean protectedEntry(File f) {
        String n = f.getName();
        if (f.isDirectory()) return n.equals("cache");
        String ln = n.toLowerCase(Locale.US);
        return ln.endsWith(".token") || ln.equals("gateway.token");
    }

    private static long sizeOf(File d) {
        if (d == null || !d.exists()) return 0;
        long n = 0;
        File[] fs = d.listFiles();
        if (fs == null) return 0;
        for (File f : fs) {
            if (protectedEntry(f)) continue;
            if (f.isDirectory()) n += sizeOf(f);
            else n += f.length();
        }
        return n;
    }

    public static int count() {
        int n = 0;
        for (File d : dirs()) n += countOf(d);
        return n;
    }

    private static int countOf(File d) {
        if (d == null || !d.exists()) return 0;
        int n = 0;
        File[] fs = d.listFiles();
        if (fs == null) return 0;
        for (File f : fs) {
            if (protectedEntry(f)) continue;
            if (f.isDirectory()) n += countOf(f);
            else if (!f.getName().endsWith(".tmp")) n++;
        }
        return n;
    }

    /** 清掉某天及更早的缓存，返回 [删除个数, 释放字节] */
    public static long[] cleanBefore(int year, int month, int dayOfMonth) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd", Locale.US);
        int limit;
        try {
            Date d = new SimpleDateFormat("yyyyMMdd", Locale.US)
                    .parse(String.format(Locale.US, "%04d%02d%02d", year, month, dayOfMonth));
            limit = Integer.parseInt(fmt.format(d));
        } catch (Exception e) {
            return new long[]{0, 0};
        }
        long removed = 0, freed = 0;
        for (File d : dirs()) {
            long[] r = cleanDir(d, limit);
            removed += r[0];
            freed += r[1];
        }
        return new long[]{removed, freed};
    }

    private static long[] cleanDir(File dir, int limit) {
        long removed = 0, freed = 0;
        if (dir == null || !dir.exists()) return new long[]{0, 0};
        File[] fs = dir.listFiles();
        if (fs == null) return new long[]{0, 0};
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd", Locale.US);
        for (File f : fs) {
            if (protectedEntry(f)) continue;
            if (f.isDirectory()) {
                long[] r = cleanDir(f, limit);
                removed += r[0];
                freed += r[1];
                continue;
            }
            int day = Integer.parseInt(fmt.format(new Date(f.lastModified())));
            if (day <= limit && f.delete()) {
                removed++;
                freed += f.length();
            }
        }
        return new long[]{removed, freed};
    }

    /**
     * 直接打开缓存目录：走系统文件管理器（DocumentsUI）。
     * 注意不能用 file:// —— Android 7 起禁止跨应用传 file URI，会直接抛异常，
     * 之前"打不开、只复制了路径"就是这个原因。这里改成 SAF 的目录 URI。
     */
    public static void openDir(Context ctx) {
        File d = primaryDir();
        if (d == null) {
            Toast.makeText(ctx, "缓存目录还没建好", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!d.exists()) d.mkdirs();
        // SAF 只认相对外部存储根目录的路径，例如 StepLink/cache/images
        String rel = relToStorage(d.getAbsolutePath());
        if (rel.length() > 0) {
            try {
                Uri uri = android.provider.DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents", "primary:" + rel);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(uri, android.provider.DocumentsContract.Document.MIME_TYPE_DIR);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return;
            } catch (Throwable ignored) {
            }
        }
        // 私有目录（Android/data/...）系统文件管理器从 Android 11 起不让进。
        // 根因是没给"所有文件访问"权限，导致缓存只能放私有目录——先把人要的权限要过来
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                if (!android.os.Environment.isExternalStorageManager()) {
                    Toast.makeText(ctx, "先给一次「所有文件访问」权限，缓存就能放到文件管理器能打开的目录",
                            Toast.LENGTH_LONG).show();
                    Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    i.setData(Uri.parse("package:" + ctx.getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        copyPath(ctx, d.getAbsolutePath());
    }

    /** /storage/emulated/0/StepLink/cache -> StepLink/cache；不在公共存储下返回空 */
    private static String relToStorage(String abs) {
        String[] roots = {"/storage/emulated/0/", "/sdcard/"};
        for (String r : roots) {
            if (abs.startsWith(r)) {
                String rel = abs.substring(r.length());
                if (rel.startsWith("Android/")) return "";   // 私有目录，SAF 打不开
                return rel;
            }
        }
        return "";
    }

    private static void copyPath(Context ctx, String path) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("stepLink", path));
            Toast.makeText(ctx, "路径已复制，缓存位置：" + path, Toast.LENGTH_LONG).show();
        } catch (Throwable e) {
            Toast.makeText(ctx, "缓存位置：" + path, Toast.LENGTH_LONG).show();
        }
    }

    public static String human(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return (n / 1024) + " KB";
        if (n < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", n / 1024.0 / 1024.0);
        return String.format(Locale.US, "%.2f GB", n / 1024.0 / 1024.0 / 1024.0);
    }
}
