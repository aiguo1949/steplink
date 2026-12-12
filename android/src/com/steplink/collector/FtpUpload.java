package com.steplink.collector;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 把图片传到自建中转站（FTP），并把下载链接带回消息里。
 *
 * 以前发图只是把手机本地路径塞进文字，云端那边根本收不到图。
 * 这里在发图前先把图压一下、传到 FTP，消息里带上 http 直链，
 * 云端拿去就能直接看。
 */
public final class FtpUpload {

    public static final String HOST = "127.0.0.1";
    public static final int PORT = 55533;
    public static final String USER = "amoo";
    public static final String PASS = "amoo123";
    /** 下载前缀：FTP 根目录对应这个 HTTP 服务 */
    public static final String HTTP = "http://127.0.0.1:55534/";

    private FtpUpload() {
    }

    /** 大图先缩一下，长边不超过 maxSide，返回 JPEG 字节 */
    public static byte[] shrink(byte[] raw, int maxSide, int quality) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
            int w = o.outWidth, h = o.outHeight;
            if (w <= 0 || h <= 0) return raw;
            int scale = 1;
            int longSide = Math.max(w, h);
            while (longSide / scale > maxSide * 2) scale *= 2;

            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = scale;
            Bitmap bm = BitmapFactory.decodeByteArray(raw, 0, raw.length, o2);
            if (bm == null) return raw;

            longSide = Math.max(bm.getWidth(), bm.getHeight());
            if (longSide > maxSide) {
                float r = (float) maxSide / (float) longSide;
                Bitmap small = Bitmap.createScaledBitmap(bm,
                        Math.max(1, Math.round(bm.getWidth() * r)),
                        Math.max(1, Math.round(bm.getHeight() * r)), true);
                if (small != bm) bm.recycle();
                bm = small;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            bm.recycle();
            return bos.toByteArray();
        } catch (Throwable e) {
            return raw;
        }
    }

    /**
     * 传一张图到 FTP，返回可下载的 http 链接；失败返回空串。
     * 只用标准库，不引第三方。
     */
    public static String put(String remoteName, byte[] data) {
        Socket ctrl = null;
        try {
            ctrl = new Socket();
            ctrl.connect(new InetSocketAddress(HOST, PORT), 12000);
            ctrl.setSoTimeout(20000);
            DataInputStream in = new DataInputStream(ctrl.getInputStream());
            OutputStream out = ctrl.getOutputStream();

            if (!code(readLine(in)).startsWith("2")) return "";
            send(out, "USER " + USER);
            String r = readLine(in);
            if (code(r).startsWith("3")) {
                send(out, "PASS " + PASS);
                r = readLine(in);
            }
            if (!code(r).startsWith("2")) return "";

            send(out, "TYPE I");
            readLine(in);

            // 被动模式：让服务器给个数据端口
            send(out, "PASV");
            String pasv = readLine(in);
            if (!code(pasv).startsWith("2")) return "";
            int a = pasv.indexOf('(');
            int b = pasv.indexOf(')');
            if (a < 0 || b <= a) return "";
            String[] parts = pasv.substring(a + 1, b).split(",");
            if (parts.length < 6) return "";
            String ip = parts[0].trim() + "." + parts[1].trim() + "."
                    + parts[2].trim() + "." + parts[3].trim();
            int dport = Integer.parseInt(parts[4].trim()) * 256 + Integer.parseInt(parts[5].trim());

            Socket dataSock = new Socket();
            dataSock.connect(new InetSocketAddress(ip, dport), 12000);
            dataSock.setSoTimeout(30000);
            send(out, "STOR " + remoteName);
            String stor = readLine(in);
            if (!code(stor).startsWith("1") && !code(stor).startsWith("2")) {
                try { dataSock.close(); } catch (Throwable ignored) {}
                return "";
            }
            OutputStream dos = dataSock.getOutputStream();
            dos.write(data);
            dos.flush();
            try { dataSock.close(); } catch (Throwable ignored) {}
            String done = readLine(in);
            if (!code(done).startsWith("2")) return "";

            try {
                send(out, "QUIT");
            } catch (Throwable ignored) {}
            return HTTP + remoteName;
        } catch (Throwable e) {
            return "";
        } finally {
            if (ctrl != null) try { ctrl.close(); } catch (Throwable ignored) {}
        }
    }

    private static void send(OutputStream out, String s) throws Exception {
        out.write((s + "\r\n").getBytes("UTF-8"));
        out.flush();
    }

    private static String code(String line) {
        if (line == null || line.length() < 3) return "000";
        return line.substring(0, 3);
    }

    /** 读到一行完整响应（处理多行 220-... 的情况） */
    private static String readLine(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                String s = sb.toString().replace("\r", "");
                if (s.length() > 3 && s.charAt(3) == '-') {
                    sb.setLength(0);
                    continue;
                }
                return s;
            }
            sb.append((char) c);
            if (sb.length() > 4096) break;
        }
        return sb.toString();
    }
}
