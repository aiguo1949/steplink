package com.steplink.collector;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 操作 Amoo 面板：把电脑端发来的话，送进手机 Amoo 的某个会话里。
 *
 * 全程走无障碍：先找到面板上的会话标题，按下坐标点开，
 * 再往输入框塞字，最后点发送。
 */
public final class AmooUi {

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private AmooUi() {
    }

    interface Job<T> {
        T run();
    }

    private static <T> T onMain(final Job<T> job, T fallback, long ms) {
        final Object[] box = new Object[1];
        final CountDownLatch done = new CountDownLatch(1);
        MAIN.post(new Runnable() {
            public void run() {
                try {
                    box[0] = job.run();
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }
        });
        try {
            done.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        if (box[0] == null) return fallback;
        try {
            //noinspection unchecked
            return (T) box[0];
        } catch (Throwable e) {
            return fallback;
        }
    }

    private static AccessibilityNodeInfo root() {
        A11yService s = A11yService.get();
        if (s == null) return null;
        try {
            return s.getRootInActiveWindow();
        } catch (Throwable e) {
            return null;
        }
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo node, String text, boolean exact, int depth) {
        if (node == null || depth > 40) return null;
        String t = node.getText() == null ? "" : node.getText().toString().trim();
        String d = node.getContentDescription() == null ? "" : node.getContentDescription().toString().trim();
        boolean hit = exact ? (t.equals(text) || d.equals(text)) : (t.contains(text) || d.contains(text));
        if (hit) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) continue;
            AccessibilityNodeInfo r = find(c, text, exact, depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    /** 点一个节点：优先无障碍点击，不行就按坐标补一下 */
    private static boolean clickNode(final AccessibilityNodeInfo node) {
        if (node == null) return false;
        Boolean ok = onMain(new Job<Boolean>() {
            public Boolean run() {
                AccessibilityNodeInfo cur = node;
                for (int i = 0; i < 6 && cur != null; i++) {
                    if (cur.isClickable() && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                    cur = cur.getParent();
                }
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                if (r.width() <= 0 || r.height() <= 0) return false;
                return tapAt(r.centerX(), r.centerY());
            }
        }, Boolean.FALSE, 4000);
        return Boolean.TRUE.equals(ok);
    }

    private static boolean tapAt(int x, int y) {
        try {
            A11yService s = A11yService.get();
            if (s == null) return false;
            android.graphics.Path p = new android.graphics.Path();
            p.moveTo(x, y);
            android.accessibilityservice.GestureDescription.Builder b =
                    new android.accessibilityservice.GestureDescription.Builder();
            b.addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(p, 0, 60));
            return s.dispatchGesture(b.build(), null, null);
        } catch (Throwable e) {
            return false;
        }
    }

    /** 从屏幕上边往下拉，把 Amoo 面板拉下来（这个面板是从顶部滑出的） */
    private static boolean openPanelBySwipe() {
        try {
            A11yService s = A11yService.get();
            if (s == null) return false;
            android.util.DisplayMetrics dm = App.get().getResources().getDisplayMetrics();
            int w = dm.widthPixels, h = dm.heightPixels;
            android.graphics.Path p = new android.graphics.Path();
            p.moveTo(w / 2f, h * 0.05f);
            p.lineTo(w / 2f, h * 0.62f);
            android.accessibilityservice.GestureDescription.Builder b =
                    new android.accessibilityservice.GestureDescription.Builder();
            b.addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(p, 0, 320));
            return s.dispatchGesture(b.build(), null, null);
        } catch (Throwable e) {
            return false;
        }
    }

    /** 桌面底部中间那个小箭头，点它弹出 Amoo 面板 */
    private static boolean tapPanelArrow() {
        try {
            AccessibilityNodeInfo rt = root();
            if (rt != null) {
                String[] keys = new String[]{"展开", "收起", "面板", "更多"};
                for (int i = 0; i < keys.length; i++) {
                    AccessibilityNodeInfo n = find(rt, keys[i], false, 0);
                    if (n != null && clickNode(n)) return true;
                }
            }
            A11yService s = A11yService.get();
            if (s == null) return false;
            android.util.DisplayMetrics dm = App.get().getResources().getDisplayMetrics();
            int w = dm.widthPixels, h = dm.heightPixels;
            // 桌面底部中间那个箭头：按几个经验高度依次试，点中哪个算哪个
            float[] ys = new float[]{0.925f, 0.90f, 0.87f, 0.94f};
            for (int i = 0; i < ys.length; i++) {
                if (tapAt(w / 2, (int) (h * ys[i]))) return true;
                sleep(350);
            }
            return false;
        } catch (Throwable e) {
            return false;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /** 打开 Amoo 面板（面板若已经开着就不动） */
    /** 面板首页的几种标记，命中一个就算面板在前台 */
    private static boolean atPanel() {
        AccessibilityNodeInfo r = root();
        if (r == null) return false;
        if (find(r, "全部任务", false, 0) != null) return true;
        if (find(r, "Amoo Store", false, 0) != null) return true;
        if (find(r, "搜索历史会话", false, 0) != null) return true;
        if (find(r, "新聊天", false, 0) != null) return true;
        if (find(r, "发消息", false, 0) != null) return true;
        return false;
    }

    public static boolean ensurePanel(Context ctx) {
        if (!A11yService.ready()) return false;
        AccessibilityNodeInfo r = root();
        if (r != null && find(r, "全部任务", true, 0) != null) return true;
        if (atPanel()) return true;
        // 面板靠桌面底部中间那个小箭头弹出：先点箭头
        for (int i = 0; i < 2; i++) {
            tapPanelArrow();
            sleep(1000);
            if (atPanel()) return true;
        }
        // 有的版本是顶部下拉
        for (int i = 0; i < 2; i++) {
            openPanelBySwipe();
            sleep(900);
            if (atPanel()) return true;
        }
        // 还不行就回桌面（面板附在桌面上），再下拉一次
        try {
            A11yService s0 = A11yService.get();
            if (s0 != null) {
                s0.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
                sleep(1200);
                if (atPanel()) return true;
                tapPanelArrow();
                sleep(1000);
                if (atPanel()) return true;
                openPanelBySwipe();
                sleep(900);
                if (atPanel()) return true;
            }
        } catch (Throwable ignored) {
        }
        // 面板可能停在某个对话里：先退回到任务列表
        for (int i = 0; i < 3; i++) {
            try {
                A11yService s = A11yService.get();
                if (s == null) break;
                s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            } catch (Throwable ignored) {
                break;
            }
            sleep(900);
            if (atPanel()) return true;
        }
        try {
            A11yService s1 = A11yService.get();
            if (s1 != null) {
                s1.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
                sleep(1200);
                if (atPanel()) return true;
            }
        } catch (Throwable ignored) {
        }
        // 面板没开：试着自己打开
        String pkg = Prefs.get(ctx, "amooPkg", "");
        if (pkg.length() > 0) {
            try {
                android.content.Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                if (i != null) {
                    i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                    sleep(1500);
                    r = root();
                    if (r != null && find(r, "全部任务", true, 0) != null) return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** 把一条消息发进指定会话 */
    public static String send(Context ctx, String title, String text) {
        if (!A11yService.ready()) return "手机上的执行能力还没打开：请在设置里打开「StepLink 执行」无障碍服务";
        if (title == null || title.trim().length() == 0) return "没有会话名";
        if (text == null || text.trim().length() == 0) return "没有内容";
        if (!ensurePanel(ctx)) return "Amoo 面板没打开，先在手机上把 Amoo 面板打开一次";

        closeSearchIfAny();

        // 1. 在会话列表里点开这条会话（列表里没有就退回上一层再找）
        boolean opened = false;
        for (int round = 0; round < 3 && !opened; round++) {
            AccessibilityNodeInfo r = root();
            if (r != null) {
                AccessibilityNodeInfo hit = find(r, title, true, 0);
                if (hit == null) hit = find(r, title, false, 0);
                if (hit != null && clickNode(hit)) {
                    sleep(1800);
                    opened = true;
                }
            }
            if (!opened) {
                globalBack();
                sleep(900);
            }
        }
        if (!opened) return "没找到会话「" + title + "」，先在手机上把 Amoo 面板打开到任务列表";
        closeSearchIfAny();

        // 2. 语音模式先切回文字输入
        if (!ensureTextInput()) return "打开了「" + title + "」但输入框还在语音模式，没切回文字输入";

        // 3. 写字（只认会话页底部那个输入框）
        if (!inputText(text)) return "打开了「" + title + "」但没找到输入框";
        sleep(400);

        // 4. 点发送
        if (!clickSend()) {
            clearInput();
            return "没能在「" + title + "」里点出发送键";
        }
        return "已发送到「" + title + "」：" + text;
    }

    private static void globalBack() {
        try {
            A11yService s = A11yService.get();
            if (s != null) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
        } catch (Throwable ignored) {
        }
    }

    /** 搜索浮层开着就关掉，不然字会打进搜索框 */
    private static void closeSearchIfAny() {
        AccessibilityNodeInfo r = root();
        if (r == null) return;
        boolean searching = find(r, "暂无搜索结果", false, 0) != null
                || find(r, "搜索历史会话", false, 0) != null;
        if (!searching) return;
        String[] closes = new String[]{"关闭", "返回"};
        for (int i = 0; i < closes.length; i++) {
            AccessibilityNodeInfo n = find(r, closes[i], false, 0);
            if (n != null && clickNode(n)) {
                sleep(800);
                AccessibilityNodeInfo r2 = root();
                if (r2 == null || find(r2, "暂无搜索结果", false, 0) == null) return;
            }
        }
    }

    /** 会话页底部的输入框（不是搜索框） */
    private static AccessibilityNodeInfo findChatInput(AccessibilityNodeInfo root) {
        if (root == null) return null;
        List<AccessibilityNodeInfo> all = new ArrayList<AccessibilityNodeInfo>();
        collectEditable(root, all, 0);
        for (int i = 0; i < all.size(); i++) {
            Rect r = new Rect();
            all.get(i).getBoundsInScreen(r);
            if (r.top > 1900) return all.get(i);   // 底部那一行
        }
        return all.isEmpty() ? null : all.get(all.size() - 1);
    }

    private static void collectEditable(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int depth) {
        if (n == null || depth > 40) return;
        if (n.isEditable()) out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collectEditable(n.getChild(i), out, depth + 1);
    }

    /** 输入框可能是「按住说话」的语音模式，得先切回文字输入     *
     *  底部那一行：最左边是「+」（附件，点了会跳文件管理器），最右边是语音/键盘切换，
     *  所以只点最右边那个，绝不碰左边。 */
    private static boolean ensureTextInput() {
        AccessibilityNodeInfo rt = root();
        if (rt == null) return false;
        if (findChatInput(rt) != null) return true;

        for (int i = 0; i < 3; i++) {
            AccessibilityNodeInfo right = bottomRightIcon();
            if (right == null) break;
            if (!clickNode(right)) break;
            sleep(800);
            rt = root();
            if (rt != null && findChatInput(rt) != null) return true;
        }
        return false;
    }

    /** 底部这一行最右边那个可点图标（语音/键盘切换、发送都在这儿） */
    private static AccessibilityNodeInfo bottomRightIcon() {
        rt_holder:
        {
            AccessibilityNodeInfo rt = root();
            if (rt == null) return null;
            List<AccessibilityNodeInfo> cands = new ArrayList<AccessibilityNodeInfo>();
            collectBottomRight(rt, cands, 0);
            AccessibilityNodeInfo best = null;
            int bestX = -1;
            for (int i = 0; i < cands.size(); i++) {
                Rect rr = new Rect();
                cands.get(i).getBoundsInScreen(rr);
                if (rr.width() <= 0) continue;
                if (rr.centerX() > bestX) {
                    bestX = rr.centerX();
                    best = cands.get(i);
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    /** 点发送键：文字/描述命中优先，其次底部这一行最右边那个可点控件 */
    private static boolean clickSend() {
        AccessibilityNodeInfo r = root();
        if (r != null) {
            String[] keys = new String[]{"发送", "send", "Send"};
            for (int i = 0; i < keys.length; i++) {
                AccessibilityNodeInfo b = find(r, keys[i], false, 0);
                if (b != null && clickNode(b)) {
                    sleep(500);
                    if (inputBecameEmpty()) return true;
                }
            }
        }
        // 底部右侧那个图标
        r = root();
        if (r != null) {
            List<AccessibilityNodeInfo> cands = new ArrayList<AccessibilityNodeInfo>();
            collectBottomRight(r, cands, 0);
            AccessibilityNodeInfo best = null;
            int bestX = -1;
            for (int i = 0; i < cands.size(); i++) {
                Rect rr = new Rect();
                cands.get(i).getBoundsInScreen(rr);
                if (rr.centerX() > bestX) {
                    bestX = rr.centerX();
                    best = cands.get(i);
                }
            }
            if (best != null && clickNode(best)) {
                sleep(500);
                if (inputBecameEmpty()) return true;
            }
        }
        return inputBecameEmpty();
    }

    private static void collectBottomRight(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int depth) {
        if (n == null || depth > 40) return;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        boolean bottom = r.centerY() > 2000 && r.centerY() < 2340;
        if (bottom && n.isClickable() && r.width() > 0 && r.height() > 0 && !n.isEditable()) {
            out.add(n);
        }
        for (int i = 0; i < n.getChildCount(); i++) collectBottomRight(n.getChild(i), out, depth + 1);
    }

    private static boolean inputBecameEmpty() {
        try {
            AccessibilityNodeInfo rt = root();
            AccessibilityNodeInfo ed = rt == null ? null : findChatInput(rt);
            if (ed == null) return false;
            CharSequence t = ed.getText();
            return t == null || t.toString().trim().length() == 0;
        } catch (Throwable e) {
            return false;
        }
    }

    private static void clearInput() {
        try {
            onMain(new Job<Boolean>() {
                public Boolean run() {
                    AccessibilityNodeInfo rt = root();
                    AccessibilityNodeInfo edit = rt == null ? null : findEditable(rt, 0);
                    if (edit == null) return false;
                    Bundle args = new Bundle();
                    args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "");
                    return edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                }
            }, Boolean.FALSE, 2000);
        } catch (Throwable ignored) {
        }
    }

    /** 兜底：直接点到输入框那一行最右侧，通常是发送键 */
    private static boolean tapSendByCoord() {
        Boolean ok = onMain(new Job<Boolean>() {
            public Boolean run() {
                AccessibilityNodeInfo rt = root();
                if (rt == null) return false;
                AccessibilityNodeInfo edit = findEditable(rt, 0);
                if (edit == null) return false;
                Rect r = new Rect();
                edit.getBoundsInScreen(r);
                if (r.height() <= 0) return false;
                android.util.DisplayMetrics dm = App.get().getResources().getDisplayMetrics();
                int w = dm.widthPixels;
                int y = r.centerY();
                int[] xs = new int[]{r.right + 40, w - 60, w - 130};
                for (int i = 0; i < xs.length; i++) {
                    int x = xs[i];
                    if (x <= 0 || x >= w) continue;
                    if (tapAt(x, y)) {
                        sleep(500);
                        AccessibilityNodeInfo rt2 = root();
                        AccessibilityNodeInfo ed2 = rt2 == null ? null : findEditable(rt2, 0);
                        if (ed2 != null) {
                            CharSequence t = ed2.getText();
                            if (t == null || t.toString().trim().length() == 0) return true;
                        }
                    }
                }
                return false;
            }
        }, Boolean.FALSE, 6000);
        return Boolean.TRUE.equals(ok);
    }

    /** 输入框同一行、右侧那个可点的按钮（一般是发送键） */
    private static AccessibilityNodeInfo findRightOfEditable(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo edit = findEditable(root, 0);
        if (edit == null) return null;
        Rect er = new Rect();
        edit.getBoundsInScreen(er);
        List<AccessibilityNodeInfo> cands = new ArrayList<AccessibilityNodeInfo>();
        collectSameRow(root, er, cands, 0);
        AccessibilityNodeInfo best = null;
        int bestX = Integer.MAX_VALUE;
        for (int i = 0; i < cands.size(); i++) {
            AccessibilityNodeInfo n = cands.get(i);
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (r.centerX() <= er.right - 8) continue;
            if (r.centerX() < bestX) {
                bestX = r.centerX();
                best = n;
            }
        }
        return best;
    }

    private static void collectSameRow(AccessibilityNodeInfo node, Rect er, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 40) return;
        if (node.isClickable()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            int cy = r.centerY();
            if (cy >= er.top - 28 && cy <= er.bottom + 28 && r.width() > 0) out.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectSameRow(node.getChild(i), er, out, depth + 1);
        }
    }

    private static boolean inputText(final String v) {
        Boolean ok = onMain(new Job<Boolean>() {
            public Boolean run() {
                AccessibilityNodeInfo rt = root();
                if (rt == null) return false;
                AccessibilityNodeInfo edit = findChatInput(rt);
                if (edit == null) return false;
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, v);
                return edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            }
        }, Boolean.FALSE, 3000);
        return Boolean.TRUE.equals(ok);
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 40) return null;
        if (node.isEditable()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) continue;
            AccessibilityNodeInfo r = findEditable(c, depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    /** 当前面板所在应用包名，方便排查 */
    public static String currentPkg() {
        AccessibilityNodeInfo r = root();
        if (r == null) return "";
        try {
            return r.getPackageName() == null ? "" : r.getPackageName().toString();
        } catch (Throwable e) {
            return "";
        }
    }
}
