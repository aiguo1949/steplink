package com.steplink.collector;

import java.util.ArrayList;
import java.util.List;

/**
 * 把对话正文切成 普通文本 / 代码块 / 表格 三种片段。
 * 故意不依赖 Android，方便用 javac 单独跑测试。
 */
final class RichTextSplit {

    static final int KIND_TEXT = 0;
    static final int KIND_CODE = 1;
    static final int KIND_TABLE = 2;

    static final class Seg {
        int kind;
        String text = "";
        String lang = "text";
        String code = "";
        List<String[]> rows;
    }

    private RichTextSplit() {}

    static List<Seg> split(String body) {
        List<Seg> out = new ArrayList<Seg>();
        String src = body == null ? "" : body;
        String[] lines = src.split("\n", -1);
        StringBuilder buf = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.trim();

            if (isFenceOpen(trimmed)) {
                flushText(out, buf);
                String lang = trimmed.substring(3).trim();
                StringBuilder code = new StringBuilder();
                i++;
                while (i < lines.length && !lines[i].trim().startsWith("```")) {
                    if (code.length() > 0) code.append('\n');
                    code.append(lines[i]);
                    i++;
                }
                if (i < lines.length) i++;
                Seg s = new Seg();
                s.kind = KIND_CODE;
                s.lang = lang.length() == 0 ? "text" : lang;
                s.code = code.toString();
                out.add(s);
                continue;
            }

            if (trimmed.startsWith("|") && i + 1 < lines.length && isTableSep(lines[i + 1])) {
                flushText(out, buf);
                List<String[]> rows = new ArrayList<String[]>();
                while (i < lines.length && lines[i].trim().startsWith("|")) {
                    rows.add(splitRow(lines[i]));
                    i++;
                }
                if (rows.size() >= 2) {
                    List<String[]> data = new ArrayList<String[]>();
                    data.add(rows.get(0));
                    for (int k = 2; k < rows.size(); k++) data.add(rows.get(k));
                    Seg s = new Seg();
                    s.kind = KIND_TABLE;
                    s.rows = data;
                    out.add(s);
                } else {
                    buf.append(joinRows(rows));
                }
                continue;
            }

            buf.append(line);
            if (i < lines.length - 1) buf.append('\n');
            i++;
        }
        flushText(out, buf);
        return out;
    }

    private static void flushText(List<Seg> out, StringBuilder buf) {
        if (buf.length() == 0) return;
        String t = buf.toString();
        buf.setLength(0);
        if (t.trim().length() == 0) return;
        Seg s = new Seg();
        s.kind = KIND_TEXT;
        s.text = t;
        out.add(s);
    }

    /** ```text / ```bash / ```json 这种；单独一行 ``` 也算开 */
    private static boolean isFenceOpen(String t) {
        if (!t.startsWith("```")) return false;
        String rest = t.substring(3).trim();
        return rest.length() == 0 || rest.matches("[A-Za-z0-9_+\\-]{1,16}");
    }

    private static boolean isTableSep(String line) {
        String t = line.trim();
        if (!t.startsWith("|")) return false;
        return t.matches("\\|[\\s:|\\-]+\\|?");
    }

    private static String[] splitRow(String line) {
        String t = line.trim();
        if (t.startsWith("|")) t = t.substring(1);
        if (t.endsWith("|")) t = t.substring(0, t.length() - 1);
        String[] parts = t.split("\\|", -1);
        String[] out = new String[parts.length];
        for (int i = 0; i < parts.length; i++) out[i] = parts[i].trim();
        return out;
    }

    private static String joinRows(List<String[]> rows) {
        StringBuilder sb = new StringBuilder();
        for (String[] r : rows) {
            sb.append('|');
            for (int i = 0; i < r.length; i++) {
                if (i > 0) sb.append(" | ");
                sb.append(r[i]);
            }
            sb.append("|\n");
        }
        return sb.toString();
    }
}
