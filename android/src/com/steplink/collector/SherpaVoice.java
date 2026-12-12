package com.steplink.collector;

import android.content.Context;
import android.media.MediaPlayer;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig;
import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OnlineLMConfig;
import com.k2fsa.sherpa.onnx.OnlineCtcFstDecoderConfig;
import com.k2fsa.sherpa.onnx.HomophoneReplacerConfig;
import com.k2fsa.sherpa.onnx.EndpointConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig;
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig;
import com.k2fsa.sherpa.onnx.OnlineNeMoCtcModelConfig;
import com.k2fsa.sherpa.onnx.OnlineToneCtcModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizerResult;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import com.k2fsa.sherpa.onnx.QnnConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 离线语音播报：sherpa-onnx + 中文 vits 模型，全本地推理，不联网、不依赖系统 TTS 引擎。
 * 这台机器（StepX 自家 ROM）没有 TTS 引擎也没有识别服务，只能自带。
 *
 * 模型不进 APK：121MB 的 onnx 塞进包里安装包会翻十倍，改成首次使用从自建中转站下载到私有目录。
 */
public final class SherpaVoice {

    /** 模型放在中转站根目录，见 docs/DEVLOG「离线语音」 */
    private static final String BASE = "http://127.0.0.1:55534/";

    /**
     * 远程文件名、本地文件名、字节数（大小对不上就重下）。
     * 远程一律用 .bin：中转站的 HTTP 只放行少数扩展名，onnx/fst 会直接 404。
     */
    private static final String[][] FILES = {
            // 播报
            {"voice-tts-fanchen.bin", "tts.onnx", "121266652"},
            {"voice-tts-lexicon.txt", "lexicon.txt", "2457843"},
            {"voice-tts-tokens.txt", "tokens.txt", "331"},
            {"voice-tts-date.bin", "date.fst", "59154"},
            // 识别（流式 zipformer 中文，25MB）
            {"voice-asr-encoder.bin", "asr-encoder.onnx", "21621684"},
            {"voice-asr-decoder.bin", "asr-decoder.onnx", "1888682"},
            {"voice-asr-joiner.bin", "asr-joiner.onnx", "1795562"},
            {"voice-asr-tokens.txt", "asr-tokens.txt", "48697"},
    };

    private static final Object LOCK = new Object();
    private static volatile OfflineTts tts;
    private static volatile boolean loading = false;
    private static volatile String lastError = "";
    private static volatile int progress = -1;      // 0-100，-1 表示没在下
    private static MediaPlayer player;

    /** 关键步骤记到 /sdcard/StepLink/voice.log：native 崩了拿不到 logcat，只能靠自己留痕 */
    static void trace(String s) {
        try {
            java.io.File f = new java.io.File("/sdcard/StepLink/voice.log");
            long sz = f.length();
            if (sz > 256 * 1024) f.delete();
            java.io.FileOutputStream o = new java.io.FileOutputStream(f, true);
            String ts = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA)
                    .format(new java.util.Date());
            o.write((ts + " " + s + "\n").getBytes("UTF-8"));
            o.close();
        } catch (Throwable ignored) {
        }
    }

    private SherpaVoice() {
    }

    public static File dir(Context c) {
        File d = new File(c.getFilesDir(), "sherpa");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 播报那 4 个文件齐不齐 */
    public static boolean ttsFilesReady(Context c) {
        File d = dir(c);
        for (int i = 0; i < 4; i++) {
            File x = new File(d, FILES[i][1]);
            if (!x.exists() || x.length() != Long.parseLong(FILES[i][2])) return false;
        }
        return true;
    }

    /** 识别那 4 个文件齐不齐 */
    public static boolean asrFilesReady(Context c) {
        File d = dir(c);
        for (int i = 4; i < FILES.length; i++) {
            File x = new File(d, FILES[i][1]);
            if (!x.exists() || x.length() != Long.parseLong(FILES[i][2])) return false;
        }
        return true;
    }

    /** 模型齐不齐（大小都对上才算齐） */
    public static boolean ready(Context c) {
        return ttsFilesReady(c) && asrFilesReady(c);
    }

    public static int progress() {
        return progress;
    }

    public static String lastError() {
        return lastError;
    }

    public static boolean engineReady() {
        return tts != null;
    }

    /** 下模型；cb 在主线程回调进度（-1 表示出错） */
    public static void download(final Context ctx, final Progress cb) {
        if (ready(ctx)) {
            if (cb != null) cb.onProgress(100, "");
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                File d = dir(ctx);
                try {
                    int total = FILES.length;
                    for (int i = 0; i < total; i++) {
                        String[] f = FILES[i];
                        File dst = new File(d, f[1]);
                        long want = Long.parseLong(f[2]);
                        if (dst.exists() && dst.length() == want) {
                            post(cb, (i + 1) * 100 / total, "");
                            continue;
                        }
                        HttpURLConnection c = (HttpURLConnection) new URL(BASE + f[0]).openConnection();
                        c.setConnectTimeout(15000);
                        c.setReadTimeout(120000);
                        int code = c.getResponseCode();
                        if (code != 200) throw new RuntimeException("HTTP " + code + " " + f[0]);
                        long len = c.getContentLength();
                        InputStream in = c.getInputStream();
                        File tmp = new File(d, f[1] + ".part");
                        FileOutputStream out = new FileOutputStream(tmp);
                        byte[] buf = new byte[64 * 1024];
                        long got = 0;
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            got += n;
                            if (len > 0) {
                                int p = (int) ((i * 100 + got * 100 / len) / total);
                                post(cb, p, "");
                            }
                        }
                        out.close();
                        in.close();
                        c.disconnect();
                        if (tmp.length() != want) {
                            tmp.delete();
                            throw new RuntimeException("大小不对：" + f[1]);
                        }
                        if (dst.exists()) dst.delete();
                        if (!tmp.renameTo(dst)) throw new RuntimeException("落盘失败：" + f[1]);
                        post(cb, (i + 1) * 100 / total, "");
                    }
                    post(cb, 100, "");
                } catch (Throwable e) {
                    lastError = String.valueOf(e.getMessage());
                    post(cb, -1, lastError);
                }
            }
        }, "voice-download").start();
    }

    private static void post(final Progress cb, final int p, final String err) {
        if (cb == null) return;
        progress = p;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            public void run() {
                cb.onProgress(p, err);
            }
        });
    }

    public interface Progress {
        void onProgress(int percent, String error);
    }

    /** 加载模型（几十兆，放后台）；加载完才能播 */
    public static boolean ensureEngine(final Context ctx) {
        if (tts != null) return true;
        if (!ready(ctx)) return false;
        synchronized (LOCK) {
            if (tts != null) return true;
            if (loading) return false;
            loading = true;
            try {
                File d = dir(ctx);
                OfflineTtsVitsModelConfig vits = new OfflineTtsVitsModelConfig(
                        new File(d, "tts.onnx").getAbsolutePath(),
                        new File(d, "lexicon.txt").getAbsolutePath(),
                        new File(d, "tokens.txt").getAbsolutePath(),
                        "", "", 0.667f, 0.8f, 1.0f);
                OfflineTtsModelConfig mc = new OfflineTtsModelConfig(
                        vits, null, null, null, null, null, null, 2, false, "cpu");
                OfflineTtsConfig cfg = new OfflineTtsConfig(
                        mc, new File(d, "date.fst").getAbsolutePath(), "", 1, 0.2f);
                trace("播报 config 建好，new OfflineTts");
                tts = new OfflineTts(ctx.getAssets(), cfg);
                trace("OfflineTts 建成");
                lastError = "";
                return true;
            } catch (Throwable e) {
                lastError = "加载失败：" + e;
                tts = null;
                return false;
            } finally {
                loading = false;
            }
        }
    }

    /* ---------------- 离线识别（流式，边录边出字） ---------------- */

    public interface AsrCb {
        void onPartial(String text);
        void onFinal(String text);
        void onError(String msg);
    }

    private static volatile OnlineRecognizer asr;
    private static volatile boolean asrRunning = false;
    private static android.media.AudioRecord asrRec;
    private static Thread asrThread;

    public static boolean asrEngineReady() {
        return asr != null;
    }

    /** 加载识别模型（25MB，很快），失败返回 false 并记原因 */
    public static boolean ensureAsr(final Context ctx) {
        if (asr != null) return true;
        trace("ensureAsr 开始");
        synchronized (LOCK) {
            if (asr != null) return true;
            try {
                File d = dir(ctx);
                File enc = new File(d, "asr-encoder.onnx");
                File dec = new File(d, "asr-decoder.onnx");
                File joi = new File(d, "asr-joiner.onnx");
                File tok = new File(d, "asr-tokens.txt");
                if (!enc.exists() || !dec.exists() || !joi.exists() || !tok.exists()) {
                    lastError = "识别模型还没下载";
                    return false;
                }
                trace("识别模型文件就绪，开始建 config");
                OnlineTransducerModelConfig tr = new OnlineTransducerModelConfig(
                        enc.getAbsolutePath(), dec.getAbsolutePath(), joi.getAbsolutePath(),
                        new QnnConfig());
                OnlineModelConfig mc = new OnlineModelConfig(tr,
                        new OnlineParaformerModelConfig(), new OnlineZipformer2CtcModelConfig(),
                        new OnlineNeMoCtcModelConfig(), new OnlineToneCtcModelConfig(),
                        tok.getAbsolutePath(), 2, false, "cpu", "", "", "");
                OnlineRecognizerConfig cfg = new OnlineRecognizerConfig(
                        new FeatureConfig(16000, 80, 0f), mc,
                        new OnlineLMConfig(), new OnlineCtcFstDecoderConfig(),
                        new HomophoneReplacerConfig(), new EndpointConfig(),
                        true, "greedy_search", 4, "", 0f, "", "", 0f);
                trace("config 建好，new OnlineRecognizer");
                asr = new OnlineRecognizer(ctx.getAssets(), cfg);
                trace("OnlineRecognizer 建成");
                lastError = "";
                return true;
            } catch (Throwable e) {
                trace("识别引擎加载失败：" + e);
                lastError = "识别引擎加载失败：" + e;
                asr = null;
                return false;
            }
        }
    }

    /** 开始收音识别；说话停下来（端点检测）会自动回调 onFinal 并重新开始一段 */
    public static boolean startAsr(final Context ctx, final AsrCb cb) {
        if (asrRunning) return true;
        if (!ensureAsr(ctx)) {
            if (cb != null) cb.onError(lastError);
            return false;
        }
        asrRunning = true;
        asrThread = new Thread(new Runnable() {
            public void run() {
                android.media.AudioRecord rec = null;
                OnlineStream stream = null;
                try {
                    int sr = 16000;
                    int min = android.media.AudioRecord.getMinBufferSize(sr,
                            android.media.AudioFormat.CHANNEL_IN_MONO,
                            android.media.AudioFormat.ENCODING_PCM_16BIT);
                    int bufBytes = Math.max(min, 8192);
                    rec = new android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC,
                            sr, android.media.AudioFormat.CHANNEL_IN_MONO,
                            android.media.AudioFormat.ENCODING_PCM_16BIT, bufBytes * 2);
                    if (rec.getState() != android.media.AudioRecord.STATE_INITIALIZED) {
                        throw new RuntimeException("麦克风打不开");
                    }
                    asrRec = rec;
                    rec.startRecording();
                    trace("麦克风已开始采集");
                    stream = asr.createStream("");
                    short[] buf = new short[Math.max(bufBytes / 2, 1600)];
                    String lastPartial = "";
                    long silentMs = 0;
                    long lastVoice = System.currentTimeMillis();
                    while (asrRunning) {
                        int n = rec.read(buf, 0, buf.length);
                        if (n <= 0) continue;
                        float[] f = new float[n];
                        float peak = 0;
                        for (int i = 0; i < n; i++) {
                            f[i] = buf[i] / 32768.0f;
                            float a = Math.abs(f[i]);
                            if (a > peak) peak = a;
                        }
                        stream.acceptWaveform(f, sr);
                        while (asr.isReady(stream)) asr.decode(stream);
                        String text = asr.getResult(stream).getText();
                        if (text != null && text.length() > 0 && !text.equals(lastPartial)) {
                            lastPartial = text;
                            if (cb != null) cb.onPartial(text);
                        }
                        if (peak > 0.02f) lastVoice = System.currentTimeMillis();
                        // 一句说完了
                        if (asr.isEndpoint(stream)) {
                            if (lastPartial.length() > 0 && cb != null) cb.onFinal(lastPartial);
                            asr.reset(stream);
                            lastPartial = "";
                            lastVoice = System.currentTimeMillis();
                            continue;
                        }
                        // 兜底：一直没断句但已经十几秒没声音，就当说完
                        silentMs = System.currentTimeMillis() - lastVoice;
                        if (silentMs > 2500 && lastPartial.length() > 0) {
                            if (cb != null) cb.onFinal(lastPartial);
                            asr.reset(stream);
                            lastPartial = "";
                            lastVoice = System.currentTimeMillis();
                        }
                    }
                } catch (Throwable e) {
                    trace("采集循环异常：" + e);
                    if (cb != null) cb.onError("识别出错：" + e);
                } finally {
                    asrRunning = false;
                    try { if (rec != null) { rec.stop(); rec.release(); } } catch (Throwable ignored) {}
                    asrRec = null;
                    try { if (stream != null) stream.release(); } catch (Throwable ignored) {}
                }
            }
        }, "voice-asr");
        asrThread.start();
        return true;
    }

    public static void stopAsr() {
        asrRunning = false;
        try {
            android.media.AudioRecord r = asrRec;
            if (r != null) r.stop();
        } catch (Throwable ignored) {}
        // 不 join：这个方法可能从界面线程调，等线程退出会把界面卡住
        asrThread = null;
    }

    public static boolean asrRunning() {
        return asrRunning;
    }

    /** 念一段话；念完（或失败）回调 onDone，没有引擎就返回 false */
    public static boolean speak(final Context ctx, final String text, final Runnable onDone) {
        if (text == null || text.trim().length() == 0) {
            if (onDone != null) onDone.run();
            return true;
        }
        final String say = fixWords(text);
        new Thread(new Runnable() {
            public void run() {
                boolean ok = false;
                try {
                    if (ensureEngine(ctx)) {
                        GeneratedAudio a = tts.generate(say, 0, 1.0f);
                        if (a != null && a.getSamples() != null && a.getSamples().length > 0) {
                            File wav = new File(ctx.getCacheDir(), "tts_say.wav");
                            a.save(wav.getAbsolutePath());
                            ok = play(ctx, wav, onDone);
                        }
                    }
                } catch (Throwable e) {
                    lastError = "合成失败：" + e;
                }
                if (!ok && onDone != null) {
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                        public void run() { onDone.run(); }
                    });
                }
            }
        }, "voice-speak").start();
        return true;
    }

    /** 模型不认的英文词换成中文读音，免得整词被丢掉 */
    private static String fixWords(String s) {
        String t = s;
        t = t.replace("Amoo", "阿木");
        t = t.replace("amoo", "阿木");
        t = t.replace("StepLink", "斯戴普林克");
        t = t.replace("OpenClaw", "欧盆克劳");
        t = t.replace("AI", "诶哎");
        return t;
    }

    private static boolean play(Context ctx, final File wav, final Runnable onDone) {
        try {
            stopPlay();
            final MediaPlayer mp = new MediaPlayer();
            mp.setDataSource(wav.getAbsolutePath());
            mp.prepare();
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                public void onCompletion(MediaPlayer m) {
                    stopPlay();
                    if (onDone != null) onDone.run();
                }
            });
            mp.start();
            player = mp;
            return true;
        } catch (Throwable e) {
            lastError = "播放失败：" + e;
            return false;
        }
    }

    public static void stopPlay() {
        MediaPlayer mp = player;
        player = null;
        if (mp != null) {
            try { if (mp.isPlaying()) mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        }
    }
}
