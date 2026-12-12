package com.steplink.collector;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 统一消息结构（协议 v1）。
 *
 * 设计原则：
 * 1. 正文只放纯文字，附件是独立数组，路径不进消息体、不进界面；
 * 2. 顺序只认 seq（Amoo 给的），本地时间戳只用于显示；
 * 3. 每条消息一个 id（幂等键），两端按它去重；
 * 4. 手机端是唯一适配器，把 Amoo 原始帧翻成这一份结构，电脑端只消费不转换。
 */
public final class LinkMsg {

    public static final int V = 1;

    /** 消息种类 */
    public static final String KIND_MSG = "msg";

    /** 发送方 */
    public static final String SRC_PHONE = "phone";
    public static final String SRC_PC = "pc";
    public static final String SRC_AMOO = "amoo";

    /** 状态机：本地已显示 -> 对端已收到；失败可重试 */
    public static final String ST_SENDING = "sending";
    public static final String ST_SENT = "sent";
    public static final String ST_FAILED = "failed";

    /** 附件类型 */
    public static final String F_IMAGE = "image";
    public static final String F_FILE = "file";

    public int v = V;
    public String kind = KIND_MSG;
    /** 幂等键：发起端生成，两端去重靠它 */
    public String id = "";
    /** 排序唯一依据，来自 Amoo；本地未确认的消息用 -本地时间占位，回填后覆盖 */
    public long seq = 0;
    /** 会话 key，形如 agent:main:xxx */
    public String conv = "";
    /** user / assistant */
    public String role = "";
    /** phone / pc / amoo */
    public String src = "";
    /** 纯文字正文（不再含附件行、不再含直链） */
    public String text = "";
    /** 附件数组，见 fieldsOfFile() */
    public JSONArray files = new JSONArray();
    public String state = ST_SENT;
    public long ts = 0;
    public String think = "";
    public JSONArray tools = new JSONArray();

    /* ---------------- 附件字段 ---------------- */

    public static JSONObject file(String kind, String hash, String name, long size) {
        JSONObject o = new JSONObject();
        try {
            o.put("kind", kind == null || kind.length() == 0 ? F_FILE : kind);
            o.put("hash", nz(hash));
            o.put("name", nz(name));
            o.put("size", size);
        } catch (Exception ignored) {
        }
        return o;
    }

    public static String fkind(JSONObject f) {
        if (f == null) return F_FILE;
        String k = f.optString("kind", "");
        return k.length() == 0 ? F_FILE : k;
    }

    public static String fhash(JSONObject f) {
        return f == null ? "" : f.optString("hash", "");
    }

    public static String fname(JSONObject f) {
        return f == null ? "" : f.optString("name", "");
    }

    public static long fsize(JSONObject f) {
        return f == null ? 0 : f.optLong("size", 0);
    }

    public static String fthumb(JSONObject f) {
        return f == null ? "" : f.optString("thumb", "");
    }

    /* ---------------- 序列化 ---------------- */

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("v", v);
            o.put("kind", kind);
            o.put("id", nz(id));
            o.put("seq", seq);
            o.put("conv", nz(conv));
            o.put("role", nz(role));
            o.put("src", nz(src));
            o.put("text", nz(text));
            o.put("files", files == null ? new JSONArray() : files);
            o.put("state", nz(state));
            o.put("ts", ts);
            if (think != null && think.length() > 0) o.put("think", think);
            if (tools != null && tools.length() > 0) o.put("tools", tools);
        } catch (Exception ignored) {
        }
        return o;
    }

    public static LinkMsg fromJson(JSONObject o) {
        LinkMsg m = new LinkMsg();
        if (o == null) return m;
        m.v = o.optInt("v", V);
        m.kind = o.optString("kind", KIND_MSG);
        m.id = o.optString("id", "");
        m.seq = o.optLong("seq", 0);
        m.conv = o.optString("conv", "");
        m.role = o.optString("role", "");
        m.src = o.optString("src", "");
        m.text = o.optString("text", "");
        JSONArray f = o.optJSONArray("files");
        m.files = f == null ? new JSONArray() : f;
        m.state = o.optString("state", ST_SENT);
        m.ts = o.optLong("ts", 0);
        m.think = o.optString("think", "");
        JSONArray t = o.optJSONArray("tools");
        m.tools = t == null ? new JSONArray() : t;
        return m;
    }

    /* ---------------- 从 Amoo 原始消息转换 ---------------- */

    /**
     * Amoo / AgentBus 的一条原始消息 -> 标准结构。
     * 这里是全项目唯一一处「原始格式 -> 标准格式」的转换，别处不许再转。
     */
    public static LinkMsg fromBus(JSONObject raw, String conv) {
        LinkMsg m = new LinkMsg();
        if (raw == null) return m;
        m.conv = nz(conv);
        m.seq = raw.optLong("seq", 0);
        m.ts = raw.optLong("timestamp", raw.optLong("ts", 0));

        String who = raw.optString("who", "");
        String role = raw.optString("role", "");
        boolean mine = "me".equals(who) || "user".equals(role);
        m.role = mine ? "user" : "assistant";
        String src = raw.optString("src", "");
        if (src.length() == 0) src = mine ? SRC_PHONE : SRC_AMOO;
        m.src = src;

        String body = raw.optString("text", "");
        // 官方 Amoo 带图消息会把附件元数据塞在正文尾部：<extra>{"attachments":...}</extra>
        // 先把它拆成结构化附件，再删掉这段，否则界面上就是一长串代码
        JSONArray extraFiles = filesFromExtra(body, m.seq, m.id);
        body = stripExtra(body);
        // 老数据里附件和直链揉在正文里：这里一次性拆干净，之后正文只留文字
        m.text = stripAttachLines(body);
        m.files = extraFiles.length() > 0 ? extraFiles : filesFromLegacy(body, m.seq, m.id);
        m.think = plain(raw.optString("thinking", raw.optString("think", "")));
        JSONArray tools = raw.optJSONArray("tools");
        m.tools = tools == null ? new JSONArray() : tools;
        m.state = ST_SENT;
        if (m.id.length() == 0) m.id = deriveId(conv, m.seq, m.text);
        return m;
    }


    /** 正文里 <extra>{...}</extra> 那段元数据整块去掉 */
    public static String stripExtra(String body) {
        if (body == null) return "";
        String out = body;
        for (int i = 0; i < 4; i++) {
            int a = out.indexOf("<extra>");
            if (a < 0) break;
            int b = out.indexOf("</extra>", a);
            if (b < 0) {
                out = out.substring(0, a).trim();
                break;
            }
            out = (out.substring(0, a) + out.substring(b + "</extra>".length())).trim();
        }
        return out;
    }

    /** 从 <extra> 里的 attachments 还原附件数组（devicePath 是手机上的真实路径） */
    public static JSONArray filesFromExtra(String body, long seq, String mid) {
        JSONArray out = new JSONArray();
        if (body == null) return out;
        int a = body.indexOf("<extra>");
        if (a < 0) return out;
        int b = body.indexOf("</extra>", a);
        String js = b > a ? body.substring(a + 7, b) : body.substring(a + 7);
        try {
            JSONObject o = new JSONObject(js.trim());
            JSONArray at = o.optJSONArray("attachments");
            if (at == null) return out;
            for (int i = 0; i < at.length(); i++) {
                JSONObject it = at.optJSONObject(i);
                if (it == null) continue;
                String path = it.optString("devicePath", it.optString("path", ""));
                String name = it.optString("filename", "");
                if (name.length() == 0) {
                    String base = path;
                    int cut = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
                    if (cut >= 0) base = base.substring(cut + 1);
                    name = base;
                }
                String mime = it.optString("mimeType", "");
                String kind = (mime.startsWith("image/") || isImageName(name)) ? F_IMAGE : F_FILE;
                String h = it.optString("id", "");
                if (h.length() == 0) h = deriveId("f", seq, i + "|" + name);
                out.put(file(kind, h, name, it.optLong("size", 0)));
            }
        } catch (Throwable ignore) {
        }
        return out;
    }
    /** 正文里去掉「附件：」「图片直链：」这些老格式行 */
    public static String stripAttachLines(String body) {
        if (body == null) return "";
        String out = body;
        int i = out.indexOf("附件：");
        if (i >= 0) out = out.substring(0, i);
        int j = out.indexOf("图片直链：");
        if (j >= 0) out = out.substring(0, j);
        return out.trim();
    }

    /**
     * 把老格式里的附件名与直链拆成结构化 files。
     * 这个函数只是「兼容老数据」，新消息在发送端就已经是结构化数组了。
     */
    public static JSONArray filesFromLegacy(String body, long seq, String mid) {
        JSONArray out = new JSONArray();
        if (body == null || body.length() == 0) return out;
        List<String> names = new ArrayList<String>();
        int i = body.indexOf("附件：");
        if (i >= 0) {
            String tail = body.substring(i + "附件：".length());
            int nl = tail.indexOf('\n');
            if (nl >= 0) tail = tail.substring(0, nl);
            for (String p : tail.split("、")) {
                p = p.trim();
                if (p.length() > 0) names.add(p);
            }
        }
        if (names.isEmpty()) return out;
        int k = 0;
        for (String p : names) {
            String base = p;
            int cut = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
            if (cut >= 0) base = base.substring(cut + 1);
            String kind = isImageName(base) ? F_IMAGE : F_FILE;
            // 老数据没有 hash：用 会话+seq+序号 派生一个稳定键，保证两端算出来一样
            String h = deriveId("f", seq, String.valueOf(k++) + "|" + base);
            out.put(file(kind, h, base, 0));
        }
        return out;
    }

    public static boolean isImageName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase();
        return n.matches(".*\\.(png|jpe?g|gif|webp|bmp|heic|heif|avif|tiff?)$");
    }

    /** 由内容片段派生稳定 id（两端必须得到同一个值） */
    public static String deriveId(String a, long b, String c) {
        String s = nz(a) + "|" + b + "|" + nz(c);
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format(java.util.Locale.ROOT, "%02x", d[i] & 255));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /* ---------------- 小工具 ---------------- */

    static String plain(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s+", " ").trim();
    }

    static String nz(String s) {
        return s == null ? "" : s;
    }
}
