package com.steplink.collector;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 手机端执行器：把电脑端发来的一句话变成手机上的动作。
 *
 * 目前认这些说法（够用、可预测，不做猜）：
 *   打开微信 / 启动设置 / 进入相册        打开应用
 *   点搜索 / 点击"发送" / 按 允许          点界面上文字或描述里含这几个字的控件
 *   输入 hello / 打字 你好                往当前输入框里填字
 *   返回 / 后退                          系统返回
 *   桌面 / 主页 / 回桌面                  回桌面
 *   上滑 / 下滑 / 左滑 / 右滑              在当前页面滑动
 *   看看屏幕 / 屏幕上有什么               读当前页面的文字
 */
public final class Exec {

    private Exec() {
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    interface OnMain<T> {
        T run();
    }

    /** 无障碍的调用统一挪到主线程，避免某些机型在子线程里不生效 */
    private static <T> T onMain(final OnMain<T> job, T fallback, long ms) {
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

    /** 唯一的入口：给一句话，返回结果文字 */
    public static String run(Context ctx, String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.length() == 0) return "没说要做什么";

        String t = text.replaceAll("[，。！？,.!?]+$", "").trim();

        // 命令优先：带明确前缀，或一看就是命令行，直接交给 shell 跑（不需要无障碍）
        String cmd = commandOf(t);
        if (cmd != null) return runShell(cmd);

        if (startsWithAny(t, "看看屏幕", "屏幕上有什么", "读屏", "看看界面", "当前界面")) {
            return dumpScreen();
        }
        if (t.equals("返回") || t.equals("后退") || t.equals("回退")) {
            return back();
        }
        if (t.equals("桌面") || t.equals("主页") || t.equals("回桌面") || t.equals("回主页")) {
            return home();
        }
        if (t.equals("上滑") || t.equals("往上滑") || t.equals("下滑") || t.equals("往下滑")
                || t.equals("左滑") || t.equals("右滑")) {
            return swipe(t);
        }
        if (startsWithAny(t, "打开", "启动", "进入", "运行")) {
            String name = cut(t, "打开", "启动", "进入", "运行");
            if (name.length() == 0) return "要打开哪个？说个应用名";
            return openApp(ctx, name);
        }
        if (startsWithAny(t, "点击", "点一下", "点", "按一下", "按")) {
            String name = cut(t, "点击", "点一下", "点", "按一下", "按");
            name = stripQuotes(name);
            if (name.length() == 0) return "要点哪个？说界面上的字";
            return tap(name);
        }
        if (startsWithAny(t, "输入", "打字", "填")) {
            String s = stripQuotes(cut(t, "输入", "打字", "填"));
            if (s.length() == 0) return "要输入什么？";
            return input(s);
        }
        // 认不出来就别猜：以前这里会拿整句话去界面上找控件，容易把一句话当成点击指令乱点
        return "没认出这是什么操作。要点击就说「点 XXX」，要开应用就说「打开 XXX」";
    }

    /* ---------------- 命令 ---------------- */

    private static final String[] CMD_PREFIX = {"执行命令:", "执行命令：", "运行命令:", "运行命令：",
            "命令:", "命令：", "cmd:", "cmd：", "sh:", "sh：", "shell:", "shell：", "$ "};

    private static final String[] CMD_HEADS = {"echo", "ls", "cat", "pwd", "date", "id", "whoami",
            "ps", "df", "du", "getprop", "dumpsys", "pm", "am", "input", "curl", "ping",
            "wm", "settings", "svc", "logcat", "top", "uptime", "netstat", "ip", "mount", "uname"};

    /**
     * 判断一句话是不是命令：返回要执行的命令，不是命令返回 null。
     * 只认明确前缀首词是常见命令的写法，别把「点 发送」误判成命令。
     */
    static String commandOf(String t) {
        String s = t == null ? "" : t.trim();
        if (s.length() == 0) return null;
        for (String pre : CMD_PREFIX) {
            if (s.regionMatches(true, 0, pre, 0, pre.length())) {
                String c = s.substring(pre.length()).trim();
                return c.length() == 0 ? null : c;
            }
        }
        String head = s.split("\\s+")[0];
        for (String h : CMD_HEADS) {
            if (head.equalsIgnoreCase(h)) {
                // 「输入 xxx」这种界面动作别抢
                if (s.startsWith("输入") || s.startsWith("打开") || s.startsWith("点")) return null;
                return s;
            }
        }
        return null;
    }

    /** 跑一条 shell 命令，结果和电脑端一样是一段文字 */
    static String runShell(String cmd) {
        Process p = null;
        StringBuilder sb = new StringBuilder();
        try {
            p = new ProcessBuilder("/system/bin/sh", "-c", cmd).redirectErrorStream(true).start();
            java.io.InputStream in = p.getInputStream();
            byte[] buf = new byte[4096];
            long deadline = System.currentTimeMillis() + 15000;
            boolean finished = false;
            while (System.currentTimeMillis() < deadline) {
                if (in.available() > 0) {
                    int n = in.read(buf);
                    if (n <= 0) break;
                    sb.append(new String(buf, 0, n, "UTF-8"));
                    if (sb.length() > 8000) break;
                } else {
                    try {
                        p.exitValue();
                        finished = true;
                        // 进程刚退出，把残留输出读干净，别截断结果
                        while (in.available() > 0) {
                            int n = in.read(buf);
                            if (n <= 0) break;
                            sb.append(new String(buf, 0, n, "UTF-8"));
                            if (sb.length() > 8000) break;
                        }
                        break;
                    } catch (IllegalThreadStateException notYet) {
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException ignored) {
                        }
                    }
                }
            }
            String out = sb.toString();
            if (out.length() > 8000) out = out.substring(0, 8000) + "\n…（输出太长，已截断）";
            out = out.trim();
            if (!finished && out.length() == 0) {
                destroy(p);
                return "命令超时（15 秒）：" + cmd;
            }
            return "$ " + cmd + "\n" + (out.length() == 0 ? "（没有输出）" : out);
        } catch (Throwable e) {
            String m = e.getMessage();
            return "命令执行失败：" + (m == null ? e.getClass().getSimpleName() : m);
        } finally {
            if (p != null) destroy(p);
        }
    }

    private static void destroy(Process p) {
        try {
            p.destroy();
        } catch (Throwable ignored) {
        }
    }

    /* ---------------- 具体动作 ---------------- */

    private static String openApp(Context ctx, String name) {
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN, null);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(main, 0);
            String hitPkg = null;
            String hitLabel = null;
            for (ResolveInfo ri : list) {
                String label = ri.loadLabel(pm).toString();
                String pkg = ri.activityInfo.packageName;
                if (label.equals(name) || label.equalsIgnoreCase(name)) {
                    hitPkg = pkg;
                    hitLabel = label;
                    break;
                }
            }
            if (hitPkg == null) {
                for (ResolveInfo ri : list) {
                    String label = ri.loadLabel(pm).toString();
                    if (label.contains(name) || name.contains(label)) {
                        hitPkg = ri.activityInfo.packageName;
                        hitLabel = label;
                        break;
                    }
                }
            }
            if (hitPkg == null) return "手机里没找到「" + name + "」这个应用";

            Intent open = pm.getLaunchIntentForPackage(hitPkg);
            if (open == null) return "「" + hitLabel + "」没有可打开的界面";
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(open);
            return "已打开「" + hitLabel + "」";
        } catch (Throwable e) {
            return "打开失败：" + shortErr(e);
        }
    }

    private static String tap(String name) {
        if (!A11yService.ready()) return "手机上的执行能力还没打开：请在设置里打开「StepLink 执行」无障碍服务";
        AccessibilityNodeInfo hit = tapNode(name);
        if (hit == null) return "界面上没看到「" + name + "」";
        return "点了「" + name + "」";
    }

    private static String back() {
        if (!A11yService.ready()) return "手机上的执行能力还没打开：请在设置里打开「StepLink 执行」无障碍服务";
        final A11yService s = A11yService.get();
        Boolean ok = onMain(new OnMain<Boolean>() {
            public Boolean run() {
                return s.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
            }
        }, Boolean.FALSE, 2000);
        return Boolean.TRUE.equals(ok) ? "返回了" : "返回没成功";
    }

    private static String home() {
        if (!A11yService.ready()) return "手机上的执行能力还没打开：请在设置里打开「StepLink 执行」无障碍服务";
        final A11yService s = A11yService.get();
        Boolean ok = onMain(new OnMain<Boolean>() {
            public Boolean run() {
                return s.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME);
            }
        }, Boolean.FALSE, 2000);
        return Boolean.TRUE.equals(ok) ? "回到桌面了" : "回桌面没成功";
    }

    private static String input(String s) {
        if (!A11yService.ready()) return "手机上的执行能力还没打开：请在设置里打开「StepLink 执行」无障碍服务";
        final String val = s;
        Boolean ok = onMain(new OnMain<Boolean>() {
            public Boolean run() {
                AccessibilityNodeInfo root = A11yService.get().getRootInActiveWindow();
                if (root == null) return Boolean.FALSE;
                AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (focus == null) focus = findEditable(root, 0);
                if (focus == null) return Boolean.FALSE;
                android.os.Bundle args = new android.os.Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, val);
                return focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            }
        }, Boolean.FALSE, 3000);
        return Boolean.TRUE.equals(ok) ? "输入了「" + s + "」" : "当前页面没有可输入的框";
    }

    private static String swipe(String dir) {
        if (!A11yService.ready()) return "手机上的执行能力还没打开：请在设置里打开「StepLink 执行」无障碍服务";
        if (Build.VERSION.SDK_INT < 24) return "这台手机版本太老，滑不动";
        final String d = dir;
        Boolean ok = onMain(new OnMain<Boolean>() {
            public Boolean run() {
                return doSwipe(d);
            }
        }, Boolean.FALSE, 3000);
        return Boolean.TRUE.equals(ok) ? "滑了一下" : "滑动没成功";
    }

    private static boolean doSwipe(String dir) {
        try {
            android.util.DisplayMetrics dm = A11yService.get().getResources().getDisplayMetrics();
            float w = dm.widthPixels, h = dm.heightPixels;
            float x1 = w / 2, y1 = h / 2, x2 = w / 2, y2 = h / 2;
            if (dir.contains("上")) {
                y1 = h * 0.75f;
                y2 = h * 0.3f;
            } else if (dir.contains("下")) {
                y1 = h * 0.3f;
                y2 = h * 0.75f;
            } else if (dir.contains("左")) {
                x1 = w * 0.8f;
                x2 = w * 0.2f;
            } else {
                x1 = w * 0.2f;
                x2 = w * 0.8f;
            }
            android.graphics.Path path = new android.graphics.Path();
            path.moveTo(x1, y1);
            path.lineTo(x2, y2);
            android.accessibilityservice.GestureDescription.Builder b =
                    new android.accessibilityservice.GestureDescription.Builder();
            b.addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 260));
            final android.accessibilityservice.GestureDescription g = b.build();
            final A11yService s = A11yService.get();
            return s.dispatchGesture(g, null, null);
        } catch (Throwable e) {
            return false;
        }
    }

    private static String dumpScreen() {
        if (!A11yService.ready()) return "手机上的执行能力还没打开：请在设置里打开「StepLink 执行」无障碍服务";
        String txt = onMain(new OnMain<String>() {
            public String run() {
                AccessibilityNodeInfo root = A11yService.get().getRootInActiveWindow();
                if (root == null) return "";
                List<String> out = new ArrayList<String>();
                collect(root, out, 0);
                StringBuilder sb = new StringBuilder();
                for (String s : out) {
                    if (sb.length() > 0) sb.append(" / ");
                    sb.append(s);
                    if (sb.length() > 600) break;
                }
                return sb.toString();
            }
        }, "", 3000);
        if (txt == null || txt.length() == 0) return "当前页面没读到文字";
        return "屏幕上：" + txt;
    }

    /* ---------------- 找控件 ---------------- */

    private static AccessibilityNodeInfo tapNode(final String name) {
        return onMain(new OnMain<AccessibilityNodeInfo>() {
            public AccessibilityNodeInfo run() {
                AccessibilityNodeInfo root = A11yService.get().getRootInActiveWindow();
                if (root == null) return null;
                AccessibilityNodeInfo hit = find(root, name, 0);
                if (hit == null) return null;
                AccessibilityNodeInfo clickable = hit;
                int guard = 0;
                while (clickable != null && !clickable.isClickable() && guard++ < 8) {
                    clickable = clickable.getParent();
                }
                AccessibilityNodeInfo target = clickable != null ? clickable : hit;
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                return hit;
            }
        }, null, 4000);
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo node, String name, int depth) {
        if (node == null || depth > 26) return null;
        String txt = node.getText() == null ? "" : node.getText().toString();
        String desc = node.getContentDescription() == null ? "" : node.getContentDescription().toString();
        if (txt.contains(name) || desc.contains(name)) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) continue;
            AccessibilityNodeInfo hit = find(c, name, depth + 1);
            if (hit != null) return hit;
        }
        return null;
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 26) return null;
        if (node.isEditable() && node.isEnabled()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) continue;
            AccessibilityNodeInfo hit = findEditable(c, depth + 1);
            if (hit != null) return hit;
        }
        return null;
    }

    private static void collect(AccessibilityNodeInfo node, List<String> out, int depth) {
        if (node == null || depth > 22 || out.size() > 120) return;
        String txt = node.getText() == null ? "" : node.getText().toString().trim();
        String desc = node.getContentDescription() == null ? "" : node.getContentDescription().toString().trim();
        String best = txt.length() > 0 ? txt : desc;
        if (best.length() > 0 && !out.contains(best)) out.add(best);
        for (int i = 0; i < node.getChildCount(); i++) {
            collect(node.getChild(i), out, depth + 1);
        }
    }

    /* ---------------- 小工具 ---------------- */

    private static boolean startsWithAny(String s, String... keys) {
        for (String k : keys) {
            if (s.startsWith(k)) return true;
        }
        return false;
    }

    private static String cut(String s, String... keys) {
        for (String k : keys) {
            if (s.startsWith(k)) return s.substring(k.length()).trim();
        }
        return s;
    }

    private static String stripQuotes(String s) {
        String out = s.trim();
        String[] qs = {"\"", "'", "“", "”", "‘", "’", "「", "」", "《", "》"};
        for (String q : qs) {
            if (out.startsWith(q)) out = out.substring(q.length());
            if (out.endsWith(q)) out = out.substring(0, out.length() - q.length());
        }
        return out.trim();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    static String shortErr(Throwable e) {
        String m = e == null ? "" : e.getMessage();
        if (m == null || m.length() == 0) return e == null ? "未知错误" : e.getClass().getSimpleName();
        return m.length() > 80 ? m.substring(0, 80) : m;
    }
}
