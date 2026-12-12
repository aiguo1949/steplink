package com.steplink.collector;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;

/**
 * 传输层 v1 的会话调度（手机端）。
 *
 * 一条链路串到底：
 *   Amoo 原始消息 -> LinkMsg（唯一一次转换） -> LinkStore 排序去重 -> 推给电脑端
 *
 * 约定：这里不做轮询、不做二次缓存分发。谁拿到新消息，谁就调用 ingest()。
 */
public final class LinkSession {

    private static LinkStore store = new LinkStore();
    private static volatile boolean inited = false;
    private static File baseDir = null;

    public static synchronized void init(Context ctx) {
        if (inited) return;
        try {
            // 图片和文件的缓存统一放公共目录：系统文件管理器能直接打开、用户能自己删。
            // 写不进去说明「所有文件访问」没给，设置页会提示去开，不回退到私有目录。
            baseDir = new File("/storage/emulated/0/StepLink/cache");
            try {
                if (!baseDir.exists()) baseDir.mkdirs();
            } catch (Throwable ignored) {
            }
            // 消息记录属于数据不是缓存，仍放应用私有目录，免得被当缓存一起清掉
            File ext2 = ctx.getExternalFilesDir(null);
            File msgBase = new File(ext2 == null ? ctx.getFilesDir() : ext2, "link2");
            if (!msgBase.exists()) msgBase.mkdirs();
            store.attach(new File(msgBase, "msgs"));
            LinkMedia.attach(baseDir);
            inited = true;
        } catch (Throwable ignored) {
        }
    }

    public static LinkStore store() {
        return store;
    }

    public static File dir() {
        return baseDir;
    }

    public static String imagesDir() {
        return LinkMedia.dirImages();
    }

    public static String filesDir() {
        return LinkMedia.dirFiles();
    }

    /* ---------------- 收：原始消息入库 ---------------- */

    /**
     * 吃进一批 Amoo 原始消息。
     * 返回本次真正新增的标准消息（界面只需渲染这些）。
     */
    public static JSONArray ingest(String conv, JSONArray raw, int maxSeq) {
        JSONArray out = new JSONArray();
        if (conv == null || conv.length() == 0 || raw == null) return out;
        for (int i = 0; i < raw.length(); i++) {
            JSONObject r = raw.optJSONObject(i);
            if (r == null) continue;
            LinkMsg m = LinkMsg.fromBus(r, conv);
            if (m.seq <= 0) {
                // 没有 seq 的中间态不参与排序，直接跳过，避免污染游标
                continue;
            }
            if (store.put(m)) out.put(m.toJson());
        }
        return out;
    }

    /** 会话全量快照（新客户端连上时给一次） */
    public static JSONArray snapshot(String conv, int limit) {
        return store.snapshot(conv, limit);
    }

    /** 增量（断线补差） */
    public static JSONArray since(String conv, long seq) {
        JSONArray out = new JSONArray();
        for (LinkMsg m : store.since(conv, seq)) out.put(m.toJson());
        return out;
    }

    public static long lastSeq(String conv) {
        return store.lastSeq(conv);
    }

    /* ---------------- 发：本地先显示，再交给 Amoo ---------------- */

    /**
     * 构造一条待发消息：正文纯文字，附件是结构化数组。
     * 返回这条消息的 JSON（界面立刻渲染），发送由调用方接着做。
     */
    public static JSONObject buildOutgoing(String conv, String text, JSONArray files) {
        LinkMsg m = new LinkMsg();
        m.conv = conv == null ? "" : conv;
        m.role = "user";
        m.src = LinkMsg.SRC_PHONE;
        m.text = text == null ? "" : text;
        m.files = files == null ? new JSONArray() : files;
        m.ts = System.currentTimeMillis();
        m.state = LinkMsg.ST_SENDING;
        store.addPending(m);
        return m.toJson();
    }

    /** 服务端确认：用真消息顶掉本地占位 */
    public static boolean confirm(String localId, JSONObject real) {
        if (localId == null || localId.length() == 0 || real == null) return false;
        LinkMsg m = LinkMsg.fromJson(real);
        return store.confirm(localId, m);
    }

    public static void fail(String localId) {
        store.fail(localId);
    }

    /* ---------------- 发送侧：把附件做成结构化元数据 ---------------- */

    /** hash -> 原始文件路径（取原图时兜底用） */
    private static final java.util.HashMap<String, String> hashPath =
            new java.util.HashMap<String, String>();

    /**
     * 把一条要发出去的消息登记成标准结构：
     * 附件按内容 hash 复制进媒体目录、图片生成内联缩略图，正文只留文字。
     * 返回这条消息的结构化 JSON（界面/电脑端都用它），失败返回 null。
     */
    public static JSONObject recordOutgoing(String conv, String text, List<String> paths) {
        if (conv == null || conv.length() == 0) return null;
        JSONArray files = new JSONArray();
        if (paths != null) {
            for (int i = 0; i < paths.size(); i++) {
                String p = paths.get(i);
                try {
                    File f = new File(p);
                    if (!f.exists() || f.length() == 0) continue;
                    String hash = LinkMedia.hashOf(f);
                    if (hash.length() == 0) continue;
                    String name = f.getName();
                    boolean img = LinkMsg.isImageName(name);
                    String kind = img ? LinkMsg.F_IMAGE : LinkMsg.F_FILE;
                    LinkMedia.copyIn(kind, hash, name, f);
                    synchronized (hashPath) {
                        hashPath.put(hash, p);
                    }
                    JSONObject o = LinkMsg.file(kind, hash, name, f.length());
                    if (img) {
                        String thumb = LinkMedia.thumbBase64(p);
                        if (thumb.length() > 0) o.put("thumb", thumb);
                        int[] d = LinkMedia.dimsOf(thumb);
                        if (d[0] > 0 && d[1] > 0) {
                            o.put("w", d[0]);
                            o.put("h", d[1]);
                        }
                    }
                    files.put(o);
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            LinkMsg m = new LinkMsg();
            m.conv = conv;
            m.role = "user";
            m.src = LinkMsg.SRC_PHONE;
            m.text = text == null ? "" : text;
            m.files = files;
            m.ts = System.currentTimeMillis();
            m.state = LinkMsg.ST_SENDING;
            store.addPending(m);
            return m.toJson();
        } catch (Throwable e) {
            return null;
        }
    }

    /** 按 hash 找原始文件路径（媒体目录里没有时用） */
    public static String pathOfHash(String hash) {
        synchronized (hashPath) {
            return hashPath.get(hash);
        }
    }

    /** 按文件名找一份本地原件（老消息只有名字时兜底） */
    public static String pathOfName(String name) {
        if (name == null || name.length() == 0) return "";
        synchronized (hashPath) {
            for (String p : hashPath.values()) {
                File f = new File(p);
                if (f.getName().equals(name) && f.exists()) return p;
            }
        }
        return "";
    }

    /* ---------------- 媒体 ---------------- */

    /** 这条消息里的图片附件，本地有没有；没有就需要向对端要 */
    public static boolean hasLocal(JSONObject file) {
        if (file == null) return false;
        return LinkMedia.exists(LinkMsg.fkind(file), LinkMsg.fhash(file), LinkMsg.fname(file));
    }

    public static JSONObject mediaInfo(JSONObject file) {
        JSONObject o = new JSONObject();
        if (file == null) return o;
        String kind = LinkMsg.fkind(file);
        String hash = LinkMsg.fhash(file);
        String name = LinkMsg.fname(file);
        try {
            o.put("kind", kind);
            o.put("hash", hash);
            o.put("name", name);
            o.put("local", LinkMedia.exists(kind, hash, name));
            File f = LinkMedia.fileOf(kind, hash, name);
            o.put("path", f == null ? "" : f.getAbsolutePath());
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** 把原图/文件落本地，返回落盘路径 */
    public static String saveMedia(String kind, String hash, String name, byte[] data) {
        if (!LinkMedia.save(kind, hash, name, data)) return "";
        File f = LinkMedia.fileOf(kind, hash, name);
        return f == null ? "" : f.getAbsolutePath();
    }

    public static int trim(long keepBytes) {
        return LinkMedia.trim(keepBytes);
    }

    public static long mediaBytes() {
        return LinkMedia.totalBytes();
    }
}
