package com.steplink.collector;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 媒体文件层（协议 v1）。
 *
 * 目录：<base>/images/ab/<hash>.jpg、<base>/files/ab/<hash>.<ext>
 * 用 hash 当文件名：天然去重，两端算出来的名字一致，不需要额外的映射表。
 *
 * 落盘一律「先写临时文件 -> 校验大小 -> 原子改名」，绝不出现半截文件。
 */
public final class LinkMedia {

    public static final int THUMB_EDGE = 320;      // 缩略图长边
    public static final int THUMB_QUALITY = 72;
    public static final int THUMB_INLINE_MAX = 40 * 1024;  // 内联进消息的上限（字节）

    private static File images;
    private static File files;

    public static void attach(File base) {
        if (base == null) return;
        images = new File(base, "images");
        files = new File(base, "files");
        if (!images.exists()) images.mkdirs();
        if (!files.exists()) files.mkdirs();
    }

    /* ---------------- 路径 ---------------- */

    private static File rootOf(String kind) {
        return LinkMsg.F_IMAGE.equals(kind) ? images : files;
    }

    /** hash -> 本地文件；分两级目录，避免单目录文件过多 */
    public static File fileOf(String kind, String hash, String name) {
        File root = rootOf(kind);
        if (root == null || hash == null || hash.length() < 4) return null;
        String bucket = hash.substring(0, 2);
        String ext = extOf(name, LinkMsg.F_IMAGE.equals(kind) ? ".jpg" : "");
        File d = new File(root, bucket);
        if (!d.exists()) d.mkdirs();
        return new File(d, hash + ext);
    }

    public static boolean exists(String kind, String hash, String name) {
        File f = fileOf(kind, hash, name);
        return f != null && f.exists() && f.length() > 0;
    }

    public static boolean delete(String kind, String hash, String name) {
        File f = fileOf(kind, hash, name);
        return f != null && f.exists() && f.delete();
    }

    static String extOf(String name, String fallback) {
        if (name != null) {
            int i = name.lastIndexOf('.');
            if (i > 0 && name.length() - i <= 8) return name.substring(i).toLowerCase();
        }
        return fallback == null ? "" : fallback;
    }

    /* ---------------- 落盘 ---------------- */

    /**
     * 原子写入：临时文件写完、大小对上了，才改名成正式文件名。
     * 返回 true 表示本地已有可用文件。
     */
    public static boolean save(String kind, String hash, String name, byte[] data) {
        File dst = fileOf(kind, hash, name);
        if (dst == null || data == null || data.length == 0) return false;
        if (dst.exists() && dst.length() == data.length) return true;
        File tmp = new File(dst.getParentFile(), hash + ".tmp");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(data);
            out.flush();
            out.close();
            out = null;
            if (tmp.length() != data.length) {
                tmp.delete();
                return false;
            }
            if (dst.exists()) dst.delete();
            return tmp.renameTo(dst);
        } catch (Throwable e) {
            try {
                if (out != null) out.close();
            } catch (Throwable ignored) {
            }
            tmp.delete();
            return false;
        }
    }

    /** 把外部文件复制进媒体目录（按 hash 命名），已存在就跳过 */
    public static boolean copyIn(String kind, String hash, String name, File src) {
        if (src == null || !src.exists() || src.length() == 0) return false;
        File dst = fileOf(kind, hash, name);
        if (dst == null) return false;
        if (dst.exists() && dst.length() == src.length()) return true;
        if (src.getAbsolutePath().equals(dst.getAbsolutePath())) return true;
        FileInputStream in = null;
        FileOutputStream out = null;
        File tmp = new File(dst.getParentFile(), hash + ".tmp");
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            out.close();
            out = null;
            in.close();
            in = null;
            if (tmp.length() != src.length()) {
                tmp.delete();
                return false;
            }
            if (dst.exists()) dst.delete();
            return tmp.renameTo(dst);
        } catch (Throwable e) {
            try {
                if (out != null) out.close();
            } catch (Throwable ignored) {
            }
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
            tmp.delete();
            return false;
        }
    }

    public static byte[] read(String kind, String hash, String name) {
        File f = fileOf(kind, hash, name);
        if (f == null || !f.exists()) return null;
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return bos.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }

    /* ---------------- 内容 hash ---------------- */

    /**
     * 内容 hash（16 位十六进制）。
     * 小文件读全文；超过 8MB 只读「大小 + 首尾各 512KB」，避免把手机卡住。
     */
    public static String hashOf(File f) {
        if (f == null || !f.exists()) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long size = f.length();
            FileInputStream in = new FileInputStream(f);
            if (size <= 8L * 1024 * 1024) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            } else {
                byte[] head = new byte[512 * 1024];
                int got = 0;
                while (got < head.length) {
                    int n = in.read(head, got, head.length - got);
                    if (n <= 0) break;
                    got += n;
                }
                md.update(head, 0, Math.max(got, 0));
                long skipTo = size - 512 * 1024;
                if (skipTo > 0) in.skip(skipTo - Math.max(got, 0));
                byte[] tail = new byte[512 * 1024];
                got = 0;
                while (got < tail.length) {
                    int n = in.read(tail, got, tail.length - got);
                    if (n <= 0) break;
                    got += n;
                }
                md.update(tail, 0, Math.max(got, 0));
            }
            in.close();
            md.update(Long.toString(size).getBytes("UTF-8"));
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format(java.util.Locale.ROOT, "%02x", d[i] & 255));
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    public static String hashOf(byte[] data) {
        if (data == null || data.length == 0) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(data);
            md.update(Integer.toString(data.length).getBytes("UTF-8"));
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format(java.util.Locale.ROOT, "%02x", d[i] & 255));
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    /* ---------------- 缩略图 ---------------- */

    /**
     * 生成可内联进消息的缩略图 base64（长边 320、JPEG）。
     * 超过上限就继续降质量，再不行返回空串（对端会按需拉原图）。
     */
    public static String thumbBase64(String path) {
        try {
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, opt);
            if (opt.outWidth <= 0 || opt.outHeight <= 0) return "";
            int sample = 1;
            int longEdge = Math.max(opt.outWidth, opt.outHeight);
            while (longEdge / sample > THUMB_EDGE * 2) sample *= 2;
            BitmapFactory.Options dec = new BitmapFactory.Options();
            dec.inSampleSize = sample;
            Bitmap bm = BitmapFactory.decodeFile(path, dec);
            if (bm == null) return "";
            int w = bm.getWidth(), h = bm.getHeight();
            float scale = (float) THUMB_EDGE / Math.max(w, h);
            if (scale < 1f) {
                bm = Bitmap.createScaledBitmap(bm, Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)), true);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, bos);
            byte[] data = bos.toByteArray();
            if (data.length > THUMB_INLINE_MAX) {
                bos.reset();
                bm.compress(Bitmap.CompressFormat.JPEG, 48, bos);
                data = bos.toByteArray();
            }
            int fw = bm.getWidth(), fh = bm.getHeight();
            bm.recycle();
            if (data.length > THUMB_INLINE_MAX) return "";
            return "w" + fw + "h" + fh + ":" + Base64.encodeToString(data, Base64.NO_WRAP);
        } catch (Throwable e) {
            return "";
        }
    }

    /** 从内联串里取原始宽高（w<宽>h<高>:base64） */
    public static int[] dimsOf(String thumb) {
        if (thumb == null) return new int[]{0, 0};
        int c = thumb.indexOf(':');
        if (c <= 1) return new int[]{0, 0};
        String head = thumb.substring(1, c);
        try {
            int h = head.indexOf('h');
            if (h <= 0) return new int[]{0, 0};
            return new int[]{Integer.parseInt(head.substring(0, h)), Integer.parseInt(head.substring(h + 1))};
        } catch (Throwable e) {
            return new int[]{0, 0};
        }
    }

    public static byte[] thumbBytes(String thumb) {
        if (thumb == null) return null;
        int c = thumb.indexOf(':');
        if (c < 0 || c + 1 >= thumb.length()) return null;
        try {
            return Base64.decode(thumb.substring(c + 1), Base64.NO_WRAP);
        } catch (Throwable e) {
            return null;
        }
    }

    /* ---------------- 清理 ---------------- */

    /**
     * 按最后访问时间清掉最久没用的文件。
     * 只清到 keepBytes 以内，返回清掉的文件数。
     */
    public static int trim(long keepBytes) {
        List<File> all = new ArrayList<File>();
        collect(images, all);
        collect(files, all);
        if (all.isEmpty()) return 0;
        Collections.sort(all, new Comparator<File>() {
            public int compare(File a, File b) {
                return Long.valueOf(a.lastModified()).compareTo(Long.valueOf(b.lastModified()));
            }
        });
        long total = 0;
        for (File f : all) total += f.length();
        int removed = 0;
        for (File f : all) {
            if (total <= keepBytes) break;
            long len = f.length();
            if (f.delete()) {
                total -= len;
                removed++;
            }
        }
        return removed;
    }

    private static void collect(File dir, List<File> out) {
        if (dir == null || !dir.exists()) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) collect(f, out);
            else out.add(f);
        }
    }

    public static long totalBytes() {
        List<File> all = new ArrayList<File>();
        collect(images, all);
        collect(files, all);
        long total = 0;
        for (File f : all) total += f.length();
        return total;
    }

    public static String dirImages() {
        return images == null ? "" : images.getAbsolutePath();
    }

    public static String dirFiles() {
        return files == null ? "" : files.getAbsolutePath();
    }
}
