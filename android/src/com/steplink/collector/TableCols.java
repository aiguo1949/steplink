package com.steplink.collector;

/**
 * 表格列宽计算（纯 Java，不依赖 Android，便于单测）。
 * 先按每列内容的最大自然宽度取列宽，超过 cap 的截到 cap（交给换行），
 * 不足 min 的补到 min；合计不满一屏时等比铺满，超过一屏就保持原样、由外层横向滚动。
 */
final class TableCols {

    private TableCols() {}

    /**
     * @param desired 每列内容的最大自然宽度（px，已含左右内边距）
     * @param cap     单列上限，超出换行
     * @param min     单列下限
     * @param avail   一屏可用宽度
     * @return 与 desired 等长的列宽数组
     */
    static int[] compute(int[] desired, int cap, int min, int avail) {
        if (desired == null || desired.length == 0) return new int[0];
        int n = desired.length;
        int[] w = new int[n];
        int total = 0;
        for (int i = 0; i < n; i++) {
            int v = desired[i];
            if (v > cap) v = cap;
            if (v < min) v = min;
            w[i] = v;
            total += v;
        }
        if (total < avail && total > 0) {
            int extra = avail - total;
            int each = extra / n;
            for (int i = 0; i < n; i++) w[i] += each;
            // 除不尽的余数补到最后一列，避免右侧差几像素
            w[n - 1] += avail - (total + each * n);
        }
        return w;
    }
}
