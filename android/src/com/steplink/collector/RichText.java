package com.steplink.collector;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * 对话正文里的富文本渲染：代码块和表格。
 * 官方 Amoo 的对话会把 ``` 代码画成带语言标签、复制按钮、行号的卡片，
 * 表格画成真正的表格；StepLink 之前一律当纯文本，命令得自己选中复制，很难用。
 * 切分逻辑在 RichTextSplit（纯 Java，可单测），这里只负责画。
 */
final class RichText {

    static final int KIND_TEXT = RichTextSplit.KIND_TEXT;
    static final int KIND_CODE = RichTextSplit.KIND_CODE;
    static final int KIND_TABLE = RichTextSplit.KIND_TABLE;

    private RichText() {}

    static List<RichTextSplit.Seg> split(String body) {
        return RichTextSplit.split(body);
    }

    private static int dp(Context ctx, int v) {
        float d = ctx.getResources().getDisplayMetrics().density;
        return Math.max(1, (int) (v * d + 0.5f));
    }

    /** 代码卡片：顶部语言 + 复制，正文等宽 + 行号，长行可横向滑动 */
    static View codeCard(final Context ctx, String lang, String code) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF16191F);
        bg.setCornerRadius(dp(ctx, 10));
        bg.setStroke(1, 0xFF262C37);
        box.setBackground(bg);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBackgroundColor(0xFF1D2129);
        head.setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6));

        TextView tvLang = new TextView(ctx);
        tvLang.setText(lang == null || lang.length() == 0 ? "text" : lang);
        tvLang.setTextSize(11);
        tvLang.setTextColor(0xFF98A2B3);
        head.addView(tvLang, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvCopy = new TextView(ctx);
        tvCopy.setText("复制");
        tvCopy.setTextSize(11);
        tvCopy.setTextColor(0xFFC3CAD6);
        tvCopy.setPadding(dp(ctx, 8), dp(ctx, 2), dp(ctx, 8), dp(ctx, 2));
        GradientDrawable cbg = new GradientDrawable();
        cbg.setColor(0x00000000);
        cbg.setCornerRadius(dp(ctx, 6));
        cbg.setStroke(1, 0xFF3E4757);
        tvCopy.setBackground(cbg);
        final String toCopy = code == null ? "" : code;
        tvCopy.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                MainActivity.copyToClipboardStatic(ctx, toCopy);
            }
        });
        head.addView(tvCopy);
        box.addView(head);

        HorizontalScrollView hs = new HorizontalScrollView(ctx);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setFillViewport(false);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(ctx, 8), 0, dp(ctx, 8));

        String[] lines = (code == null ? "" : code).replaceAll("\\s+$", "").split("\n", -1);
        int digits = String.valueOf(lines.length).length();
        StringBuilder nums = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) nums.append('\n');
            // 行号右对齐：位数不一样时也不会把代码挤歪
            for (int k = String.valueOf(i + 1).length(); k < digits; k++) nums.append(' ');
            nums.append(i + 1);
        }

        TextView tvNum = new TextView(ctx);
        tvNum.setText(nums.toString());
        tvNum.setTextSize(12f);
        tvNum.setTextColor(0xFF7A8494);
        tvNum.setTypeface(Typeface.MONOSPACE);
        tvNum.setPadding(dp(ctx, 10), 0, dp(ctx, 10), 0);
        tvNum.setLineSpacing(dp(ctx, 3), 1f);
        row.addView(tvNum, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView tvCode = new TextView(ctx);
        tvCode.setText(code == null ? "" : code);
        tvCode.setTextSize(12f);
        tvCode.setTextColor(0xFFD7DDE8);
        tvCode.setTypeface(Typeface.MONOSPACE);
        tvCode.setPadding(0, 0, dp(ctx, 12), 0);
        tvCode.setLineSpacing(dp(ctx, 3), 1f);
        tvCode.setSingleLine(false);
        tvCode.setTextIsSelectable(true);
        // 宽度不限，长命令交给横向滑动，不能折行（折了行号就跟文字错位）
        row.addView(tvCode, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        hs.addView(row, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT));
        box.addView(hs);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(ctx, 8);
        blp.rightMargin = dp(ctx, 4);
        box.setLayoutParams(blp);
        return box;
    }

    /**
     * 表格：首行表头，横向可滚动。
     * 关键在先量一遍所有单元格、按列取最大宽度，再让每一行都用同一套列宽；
     * 否则每行各排各的，列边界必然错位（1.0.48 的毛病）。
     */
    static View tableView(Context ctx, List<String[]> rows) {
        int nRow = rows.size();
        if (nRow == 0) return new View(ctx);
        int nCol = 0;
        for (String[] r : rows) nCol = Math.max(nCol, r == null ? 0 : r.length);
        if (nCol == 0) return new View(ctx);

        int sw = ctx.getResources().getDisplayMetrics().widthPixels;
        // 单元格最大宽度：再长就换行，避免一列把整张表撑到屏幕外
        int capW = Math.max(dp(ctx, 96), (int) (sw * 0.46f));
        int availW = sw - dp(ctx, 36); // 左边距 + 卡片右边留白

        TextView[][] cells = new TextView[nRow][nCol];
        int[] colW = new int[nCol];
        for (int r = 0; r < nRow; r++) {
            String[] src = rows.get(r) == null ? new String[0] : rows.get(r);
            for (int c = 0; c < nCol; c++) {
                String text = c < src.length && src[c] != null ? src[c] : "";
                TextView cell = new TextView(ctx);
                cell.setText(text);
                cell.setTextSize(12.5f);
                cell.setTextColor(r == 0 ? 0xFFB9C2D0 : 0xFFD7DDE8);
                if (r == 0) cell.setTypeface(null, Typeface.BOLD);
                cell.setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6));
                cell.setSingleLine(false);
                cells[r][c] = cell;
                cell.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                int w = Math.min(cell.getMeasuredWidth(), capW);
                if (w > colW[c]) colW[c] = w;
            }
        }

        colW = TableCols.compute(colW, capW, dp(ctx, 48), availW);

        LinearLayout table = new LinearLayout(ctx);
        table.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable tbg = new GradientDrawable();
        tbg.setColor(0xFF15181E);
        tbg.setCornerRadius(dp(ctx, 10));
        tbg.setStroke(1, 0xFF2D3441);
        table.setBackground(tbg);
        table.setClipToOutline(true);

        for (int r = 0; r < nRow; r++) {
            LinearLayout line = new LinearLayout(ctx);
            line.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < nCol; c++) {
                TextView cell = cells[r][c];
                GradientDrawable cbg = new GradientDrawable();
                cbg.setColor(r == 0 ? 0xFF1D2129 : 0x00000000);
                cbg.setStroke(1, 0xFF232A35);
                cell.setBackground(cbg);
                cell.setMaxLines(Integer.MAX_VALUE);
                line.addView(cell, new LinearLayout.LayoutParams(
                        colW[c], LinearLayout.LayoutParams.MATCH_PARENT));
            }
            table.addView(line, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        HorizontalScrollView hs = new HorizontalScrollView(ctx);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setFillViewport(false);
        hs.addView(table);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 8);
        lp.rightMargin = dp(ctx, 4);
        hs.setLayoutParams(lp);
        return hs;
    }
}
