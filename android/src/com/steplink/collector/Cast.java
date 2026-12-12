package com.steplink.collector;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * 电脑端实时看屏用：系统投屏（MediaProjection）抓帧，压成 JPEG 存一份最新的。
 * 不走无障碍截图——那个一张要 300 毫秒，投屏这条路一帧只要几十毫秒。
 *
 * 用法：用户在手机上点一次「允许」把投屏打开，之后电脑端随时能取帧；
 * 关掉投屏就自动停，不会一直占着录屏通道。
 */
public final class Cast {
    private static final String TAG = "StepLinkCast";

    private static volatile MediaProjection projection;
    private static volatile VirtualDisplay display;
    private static volatile ImageReader reader;
    private static volatile android.media.MediaCodec encoder;
    private static volatile android.view.Surface inputSurface;
    private static volatile byte[] codecConfig;           // SPS/PPS
    private static final java.util.concurrent.ArrayBlockingQueue<byte[]> nalQ =
            new java.util.concurrent.ArrayBlockingQueue<byte[]>(120);
    private static volatile Thread worker;
    private static volatile boolean running = false;

    // 最新一帧（JPEG）和时间戳：取帧方只拿最新，落后就丢
    private static volatile byte[] latest;
    private static volatile long latestAt = 0;
    private static volatile int frameCount = 0;
    private static volatile int width = 0;
    private static volatile int height = 0;

    /** 失败时把原因写到 /sdcard/StepLink/cast.log，装完打不开时能看 */
    public static void logError(String msg) {
        try {
            java.io.File dir = new java.io.File("/storage/emulated/0/StepLink");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "cast.log");
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss").format(new java.util.Date())
                    + "  " + msg + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }

    public static boolean isRunning() {
        return running;
    }

    public static byte[] latestJpeg() {
        return latest;
    }

    public static long latestAt() {
        return latestAt;
    }

    public static int frames() {
        return frameCount;
    }

    public static int[] size() {
        return new int[]{width, height};
    }

    /** 需要用户在系统弹窗里点「立即开始」；resultCode/data 来自 MediaProjection 授权回调 */
    public static boolean start(Context ctx, int resultCode, Intent data, int maxWidth) {
        if (Build.VERSION.SDK_INT < 21) return false;
        if (running) return true;
        try {
            MediaProjectionManager mgr =
                    (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mgr == null) return false;
            MediaProjection mp = mgr.getMediaProjection(resultCode, data);
            if (mp == null) return false;
            // 必须在开始捕获（createVirtualDisplay）之前注册回调，
            // 否则 Android 14 直接抛：Must register a callback before starting capture
            try {
                mp.registerCallback(new MediaProjection.Callback() {
                    public void onStop() {
                        if (running) stop();
                    }
                }, new Handler(Looper.getMainLooper()));
            } catch (Throwable e) {
                logError("注册投屏回调失败：" + e);
                return false;
            }

            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int w = dm.widthPixels, h = dm.heightPixels, dpi = dm.densityDpi;
            if (maxWidth > 0 && w > maxWidth) {
                h = (int) (h * (maxWidth / (float) w));
                w = maxWidth;
            }
            // 宽高必须是偶数，否则部分机型编码会报错
            if (w % 2 != 0) w--;
            if (h % 2 != 0) h--;

            // 先按 H.264 硬编走：20fps、2.5Mbps，电脑端用 WebCodecs 解，延迟最低
            if (startEncoder(w, h, dpi, mp)) {
                projection = mp;
                width = w;
                height = h;
                running = true;
                Log.i(TAG, "H.264 投屏已启动 " + w + "x" + h);
                return true;
            }

            ImageReader ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            VirtualDisplay vd = mp.createVirtualDisplay("StepLinkCast", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir.getSurface(), null, null);

            projection = mp;
            display = vd;
            reader = ir;
            width = w;
            height = h;
            frameCount = 0;
            latest = null;
            latestAt = 0;
            running = true;

            final Handler hd = new Handler(Looper.getMainLooper());
            ir.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                public void onImageAvailable(ImageReader r) {
                    try {
                        Image img = r.acquireLatestImage();
                        if (img == null) return;
                        try {
                            byte[] jpg = toJpeg(img);
                            if (jpg != null) {
                                latest = jpg;
                                latestAt = System.currentTimeMillis();
                                frameCount++;
                            }
                        } finally {
                            img.close();
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "frame failed", t);
                    }
                }
            }, hd);

            Log.i(TAG, "投屏已启动 " + w + "x" + h);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "start failed", t);
            logError("投屏启动失败：" + t);
            stop();
            return false;
        }
    }

    /** 启动 H.264 硬件编码；成功返回 true，失败就交给截图模式 */
    private static boolean startEncoder(int w, int h, int dpi, MediaProjection mp) {
        try {
            android.media.MediaFormat fmt = android.media.MediaFormat.createVideoFormat("video/avc", w, h);
            fmt.setInteger(android.media.MediaFormat.KEY_BIT_RATE, 2_500_000);
            fmt.setInteger(android.media.MediaFormat.KEY_FRAME_RATE, 20);
            fmt.setInteger(android.media.MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            fmt.setInteger(android.media.MediaFormat.KEY_COLOR_FORMAT,
                    android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(android.media.MediaFormat.KEY_LATENCY, 0);
            // 画面静止时硬件编码器不吐帧，下游会以为断流；
            // 每秒强制补一帧上一帧，静止画面也能保持连接
            fmt.setLong(android.media.MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L);
            if (Build.VERSION.SDK_INT >= 23) {
                fmt.setInteger(android.media.MediaFormat.KEY_PRIORITY, 0); // 实时优先
            }
            android.media.MediaCodec enc = android.media.MediaCodec.createEncoderByType("video/avc");
            enc.configure(fmt, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE);
            android.view.Surface surf = enc.createInputSurface();
            enc.start();

            VirtualDisplay vd = mp.createVirtualDisplay("StepLinkCast", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surf, null, null);

            encoder = enc;
            inputSurface = surf;
            display = vd;
            codecConfig = null;
            nalQ.clear();

            Thread th = new Thread(new Runnable() {
                public void run() { drainLoop(); }
            }, "steplink-encode");
            th.setDaemon(true);
            th.start();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "encoder start failed, fallback to jpeg", t);
            logError("H.264 编码器起不来：" + t);
            try { if (encoder != null) encoder.release(); } catch (Throwable ignored) {}
            encoder = null;
            return false;
        }
    }

    /** 不断把编码器吐出来的 NAL 丢进队列，取帧方只拿最新的 */
    private static void drainLoop() {
        android.media.MediaCodec.BufferInfo bi = new android.media.MediaCodec.BufferInfo();
        java.io.ByteArrayOutputStream carry = new java.io.ByteArrayOutputStream();
        while (running && encoder != null) {
            try {
                int idx = encoder.dequeueOutputBuffer(bi, 500);
                if (idx == android.media.MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (idx == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (idx < 0) continue;
                java.nio.ByteBuffer buf = encoder.getOutputBuffer(idx);
                byte[] out = null;
                if (buf != null && bi.size > 0) {
                    buf.position(bi.offset);
                    out = new byte[bi.size];
                    buf.get(out);
                }
                encoder.releaseOutputBuffer(idx, false);
                if (out == null) continue;
                if ((bi.flags & android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    codecConfig = out;   // SPS/PPS，留着重发
                    continue;
                }
                // 关键帧前面补一份 SPS/PPS，新连上的解码器才解得动
                if ((bi.flags & android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 && codecConfig != null) {
                    carry.reset();
                    carry.write(codecConfig, 0, codecConfig.length);
                    carry.write(out, 0, out.length);
                    out = carry.toByteArray();
                }
                if (!nalQ.offer(out)) {
                    nalQ.poll();          // 满了丢最旧的，宁可丢帧也别积压
                    nalQ.offer(out);
                }
            } catch (Throwable t) {
                Log.w(TAG, "drain failed", t);
                logError("编码输出中断：" + t);
                break;
            }
        }
        logError("编码线程退出（running=" + running + "）");
    }

    /** 取一帧（带 4 字节长度前缀），给 /casth264 用；没有就等一会儿 */
    public static byte[] takeFrame(int waitMs) {
        try {
            byte[] d = nalQ.poll(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (d == null) return null;
            byte[] out = new byte[d.length + 4];
            out[0] = (byte) ((d.length >> 24) & 0xFF);
            out[1] = (byte) ((d.length >> 16) & 0xFF);
            out[2] = (byte) ((d.length >> 8) & 0xFF);
            out[3] = (byte) (d.length & 0xFF);
            System.arraycopy(d, 0, out, 4, d.length);
            return out;
        } catch (InterruptedException e) {
            return null;
        }
    }

    public static boolean hasEncoder() {
        return encoder != null;
    }

    public static void stop() {
        running = false;
        try {
            if (display != null) display.release();
        } catch (Throwable ignored) {
        }
        try {
            if (inputSurface != null) inputSurface.release();
        } catch (Throwable ignored) {
        }
        try {
            if (encoder != null) {
                encoder.stop();
                encoder.release();
            }
        } catch (Throwable ignored) {
        }
        encoder = null;
        inputSurface = null;
        codecConfig = null;
        nalQ.clear();
        try {
            if (reader != null) reader.close();
        } catch (Throwable ignored) {
        }
        try {
            if (projection != null) projection.stop();
        } catch (Throwable ignored) {
        }
        display = null;
        reader = null;
        projection = null;
        latest = null;
        frameCount = 0;
        Log.i(TAG, "投屏已停止");
    }

    /** RGBA_8888 的 Image -> Bitmap -> JPEG；rowStride 不规律时按行搬 */
    private static byte[] toJpeg(Image img) {
        Bitmap bmp = null;
        try {
            int w = img.getWidth(), h = img.getHeight();
            Image.Plane p = img.getPlanes()[0];
            ByteBuffer buf = p.getBuffer();
            int rowStride = p.getRowStride();
            int pixelStride = p.getPixelStride();
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            if (pixelStride == 4 && rowStride == w * 4) {
                bmp.copyPixelsFromBuffer(buf);
            } else {
                int cap = Math.min(buf.remaining(), rowStride * h);
                byte[] src = new byte[cap];
                buf.position(0);
                buf.get(src, 0, cap);
                int[] row = new int[w];
                for (int y = 0; y < h; y++) {
                    int base = y * rowStride;
                    for (int x = 0; x < w; x++) {
                        int o = base + x * pixelStride;
                        if (o + 3 >= cap) {
                            row[x] = 0;
                        } else {
                            int r = src[o] & 0xFF;
                            int g = src[o + 1] & 0xFF;
                            int b = src[o + 2] & 0xFF;
                            int a = src[o + 3] & 0xFF;
                            row[x] = (a << 24) | (r << 16) | (g << 8) | b;
                        }
                    }
                    bmp.setPixels(row, 0, w, 0, y, w, 1);
                }
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 60, bo);
            return bo.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "toJpeg failed", t);
            return null;
        } finally {
            if (bmp != null) bmp.recycle();
        }
    }

    /** 申请投屏授权的 Intent，交给 Activity 去 startActivityForResult */
    public static Intent requestIntent(Context ctx) {
        if (Build.VERSION.SDK_INT < 21) return null;
        MediaProjectionManager mgr =
                (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mgr == null) return null;
        return mgr.createScreenCaptureIntent();
    }
}
