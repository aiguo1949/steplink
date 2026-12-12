package com.steplink.collector;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;

/**
 * 文件信箱：给云端 agent 一条不依赖网络端口的调用通道。
 *
 * 原来 agent 靠 /sdcard/StepCtrl 下的命令文件驱动 StepCtrl；现在 StepCtrl 那套能力
 * 已经并进 StepLink，信箱也搬到 /sdcard/StepLink，语义保持一致：
 *
 *   cmd/<id>.json     {"tool":"tap_text","args":{"text":"发送"}}
 *   result/<id>.json  {"ok":true,"tool":"...","result":{...}}  执行完写入
 *
 * 命令文件读走即删；result 不自动清（由调用方自己收拾，便于失败重查）。
 * 轮询 400ms，单次只处理一个文件，避免多条命令同时抢界面。
 */
public final class Mailbox {

    private static final String ROOT = "/storage/emulated/0/StepLink";
    private static final String CMD = ROOT + "/cmd";
    private static final String RES = ROOT + "/result";
    private static volatile boolean running = false;

    private Mailbox() {
    }

    public static void start(final Context ctx) {
        if (running) return;
        running = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                File cmdDir = new File(CMD);
                File resDir = new File(RES);
                if (!cmdDir.exists()) cmdDir.mkdirs();
                if (!resDir.exists()) resDir.mkdirs();
                while (true) {
                    try {
                        String[] names = cmdDir.list();
                        if (names != null && names.length > 0) {
                            Arrays.sort(names);
                            handleOne(ctx, cmdDir, resDir, names[0]);
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        Thread.sleep(400);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "steplink-mailbox");
        t.setDaemon(true);
        t.start();
    }

    private static void handleOne(Context ctx, File cmdDir, File resDir, String name) {
        File f = new File(cmdDir, name);
        String id = name.endsWith(".json") ? name.substring(0, name.length() - 5) : name;
        String body = "";
        try {
            body = readAll(f);
            JSONObject cmd = new JSONObject(body);
            String tool = cmd.optString("tool", "");
            JSONObject args = cmd.optJSONObject("args");
            if (args == null) args = new JSONObject();
            JSONObject out = DevTools.call(ctx, tool, args);
            out.put("id", id);
            write(resDir, id, out.toString());
        } catch (Throwable e) {
            try {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("id", id);
                err.put("error", "命令解析失败：" + e);
                write(resDir, id, err.toString());
            } catch (Throwable ignored) {
            }
        } finally {
            try {
                f.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String readAll(File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        byte[] buf = new byte[(int) f.length()];
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n <= 0) break;
            off += n;
        }
        in.close();
        return new String(buf, 0, off, "UTF-8");
    }

    private static void write(File dir, String id, String text) {
        try {
            FileOutputStream fo = new FileOutputStream(new File(dir, id + ".json"));
            fo.write(text.getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {
        }
    }
}
