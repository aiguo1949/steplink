package com.steplink.collector;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * 手机端执行面：电脑端在任务详情里说的话，最终落到这个服务上执行。
 * 需要在系统设置里把「StepLink 执行」这个无障碍服务打开，否则只能登记任务、不能操作界面。
 */
public class A11yService extends AccessibilityService {

    private static volatile A11yService inst;
    private static volatile long lastCapture = 0;

    public static A11yService get() {
        return inst;
    }

    public static boolean ready() {
        return inst != null;
    }

    /** 把服务生命周期写到 /sdcard/StepLink/a11y.log，方便排查为什么没连上 */
    static void log(String msg) {
        try {
            java.io.File dir = new java.io.File("/storage/emulated/0/StepLink");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "a11y.log");
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("MM-dd HH:mm:ss");
            String line = sdf.format(new java.util.Date()) + " " + msg + "\n";
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f, true);
            fo.write(line.getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        log("service onCreate");
    }

    @Override
    public void onDestroy() {
        log("service onDestroy");
        inst = null;
        super.onDestroy();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        log("service onUnbind");
        inst = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onInterrupt() {
        log("service onInterrupt");
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        inst = this;
        log("service onServiceConnected");
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
                info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
                info.notificationTimeout = 100;
                setServiceInfo(info);
            }
        } catch (Exception ignored) {
        }
    }

    /** 往当前焦点输入框打字：t=字符，delCount=退格字符数，enter=回车 */
    public boolean typeText(String t, int delCount, boolean enter) {
        AccessibilityNodeInfo f = focusEditable();
        if (f == null) return false;
        try {
            if (enter) {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.os.Bundle b = new android.os.Bundle();
                    int imeEnter = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId();
                    if (f.performAction(imeEnter, b)) return true;
                }
                // 老系统没有 ACTION_IME_ENTER，找可点的「发送/搜索/完成」按钮
                return clickImeAction(f);
            }
            String cur = realText(f);
            if (cur == null) {
                // 读不到已有内容（微信、部分 WebView 输入框会这样）：
                // 直接设文本会把用户已经打的字冲掉，改成追加式粘贴
                if (delCount > 0) return cutTail(f, delCount);
                if (t == null || t.length() == 0) return true;
                return pasteText(t, f);
            }
            String next;
            boolean appendOnly = delCount <= 0;
            if (delCount > 0) {
                if (cur.length() == 0) return true;
                int cut = Math.min(delCount, cur.length());
                next = cur.substring(0, cur.length() - cut);
            } else {
                if (t == null || t.length() == 0) return true;
                next = cur + t;
            }
            // 一、先直接设文本
            if (setNodeText(f, next) && verifyText(f, next, appendOnly)) return true;
            // 二、写不进去多半是把占位提示词当成了已有内容：干脆只打这一段
            if (delCount <= 0 && setNodeText(f, t) && verifyText(f, t, false)) return true;
            // 三、微信这类控件会收下 ACTION_SET_TEXT 却什么也不改，退到剪贴板粘贴
            if (delCount > 0) return cutTail(f, delCount);
            if (pasteText(t, f) && verifyText(f, t, false)) return true;
            return false;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 诊断：看清当前到底抓到了哪个输入框，打字不生效时用 */
    public String probeFocus() {
        AccessibilityNodeInfo f = focusEditable();
        if (f == null) {
            return "{\"ok\":false,\"error\":\"没找到输入框，先在手机上点一下输入框\"}";
        }
        try {
            CharSequence cs = f.getText();
            boolean canSet = false;
            try {
                for (AccessibilityNodeInfo.AccessibilityAction a : f.getActionList()) {
                    if (a.getId() == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                        canSet = true;
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
            return "{\"ok\":true,\"cls\":\"" + f.getClassName() + "\",\"pkg\":\"" + f.getPackageName()
                    + "\",\"editable\":" + f.isEditable() + ",\"setText\":" + canSet
                    + ",\"textLen\":" + (cs == null ? -1 : cs.length()) + "}";
        } catch (Throwable e) {
            return "{\"ok\":false,\"error\":\"读取焦点失败\"}";
        }
    }

    /**
     * 输入框的「真实内容」。
     * 很多输入框空格子时会把占位提示词当文本报上来（搜索框的「搜索小程序」之类），
     * 直接当已有内容读会把提示词一起写进去，用户打两个字就变成「提示词+打的字」。
     */
    private String realText(AccessibilityNodeInfo f) {
        try {
            CharSequence cs = f.getText();
            if (cs == null) return null;
            String txt = cs.toString();
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                try {
                    if (f.isShowingHintText()) return "";
                    CharSequence hint = f.getHintText();
                    if (hint != null && hint.length() > 0 && hint.toString().equals(txt)) return "";
                } catch (Throwable ignored) {
                }
            }
            return txt;
        } catch (Throwable e) {
            return null;
        }
    }

    private boolean setNodeText(AccessibilityNodeInfo f, String next) {
        try {
            android.os.Bundle b = new android.os.Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next);
            boolean ok = f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
            if (ok) moveCaretEnd(f);
            return ok;
        } catch (Throwable e) {
            return false;
        }
    }

    private void moveCaretEnd(AccessibilityNodeInfo f) {
        try {
            String txt = realText(f);
            int n = txt == null ? 0 : txt.length();
            moveCaret(f, n);
        } catch (Throwable ignored) {
        }
    }

    private boolean moveCaret(AccessibilityNodeInfo f, int pos) {
        try {
            android.os.Bundle sel = new android.os.Bundle();
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos);
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, pos);
            return f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
        } catch (Throwable e) {
            return false;
        }
    }

    /** 读回来核对：控件说成功但其实没变，这是微信最常见的情况 */
    private boolean verifyText(AccessibilityNodeInfo f, String expect, boolean appendOnly) {
        try {
            Thread.sleep(40);
            String got = realText(f);
            if (got == null) return true;   // 读不到就别重复粘一遍，免得内容翻倍
            if (got.equals(expect)) return true;
            return appendOnly && got.endsWith(expect);
        } catch (Throwable e) {
            return true;
        }
    }

    /** 剪贴板粘贴：微信、QQ 这类自己管输入框的控件，只有粘贴可靠 */
    private boolean pasteText(String t, AccessibilityNodeInfo f) {
        android.content.ClipboardManager cm = clipboard();
        if (cm == null) return false;
        android.content.ClipData old = null;
        try {
            old = cm.getPrimaryClip();
        } catch (Throwable ignored) {
        }
        try {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("StepLink", t));
            f.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            moveCaretEnd(f);
            boolean ok = f.performAction(AccessibilityNodeInfo.ACTION_PASTE);
            try {
                Thread.sleep(60);   // 等应用把剪贴板读走再还原
            } catch (InterruptedException ignored) {
            }
            return ok;
        } catch (Throwable e) {
            return false;
        } finally {
            try {
                if (old != null) cm.setPrimaryClip(old);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 删末尾几个字：先选中再剪切，剪完把剪贴板还原 */
    private boolean cutTail(AccessibilityNodeInfo f, int n) {
        android.content.ClipboardManager cm = clipboard();
        android.content.ClipData old = null;
        try {
            if (cm != null) old = cm.getPrimaryClip();
        } catch (Throwable ignored) {
        }
        try {
            String txt = realText(f);
            int len = txt == null ? 0 : txt.length();
            if (len <= 0) return true;
            int cut = Math.min(n, len);
            android.os.Bundle sel = new android.os.Bundle();
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, len - cut);
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len);
            if (!f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)) return false;
            return f.performAction(AccessibilityNodeInfo.ACTION_CUT);
        } catch (Throwable e) {
            return false;
        } finally {
            try {
                if (cm != null && old != null) cm.setPrimaryClip(old);
            } catch (Throwable ignored) {
            }
        }
    }

    private android.content.ClipboardManager clipboard() {
        try {
            return (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        } catch (Throwable e) {
            return null;
        }
    }

    private AccessibilityNodeInfo focusEditable() {
        for (int i = 0; i < 2; i++) {
            try {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root == null) {
                    Thread.sleep(60);
                    continue;
                }
                AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f != null && f.isEditable()) return f;
                // 微信等控件 isEditable() 可能报 false，但光标确实在里面，先认它
                if (f != null && f.isFocusable() && f.getText() != null) return f;
                if (f != null && f.isFocusable()) return f;
                AccessibilityNodeInfo e = findEditable(root, 0);
                if (e != null) return e;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 12) return null;
        try {
            if (n.isEditable() && n.isVisibleToUser()) return n;
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = findEditable(n.getChild(i), depth + 1);
                if (c != null) return c;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private boolean clickImeAction(AccessibilityNodeInfo f) {
        try {
            AccessibilityNodeInfo n = f;
            for (int i = 0; i < 6 && n != null; i++) {
                n = n.getParent();
                if (n == null) break;
                AccessibilityNodeInfo btn = findByDesc(n, 0);
                if (btn != null && btn.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private AccessibilityNodeInfo findByDesc(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 6) return null;
        try {
            CharSequence d = n.getContentDescription();
            String ds = d == null ? "" : d.toString();
            if (ds.contains("发送") || ds.contains("搜索") || ds.contains("完成")
                    || "Send".equalsIgnoreCase(ds) || "Search".equalsIgnoreCase(ds) || "Done".equalsIgnoreCase(ds)) {
                return n;
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = findByDesc(n.getChild(i), depth + 1);
                if (c != null) return c;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        // 面板一露头就抓一次 Amoo 的任务清单，3 秒内不重复抓
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastCapture < 3000) return;
        lastCapture = now;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) AmooSessions.capture(this, root);
        } catch (Throwable ignored) {
        }
    }

}
