package com.steplink.collector;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 悬浮在屏幕上的授权卡片。
 *
 * 通知容易被忽略，用户又可能正在别的 App 或桌面上，
 * 所以这里用系统悬浮窗，直接在屏幕中间弹，任何界面都盖得住。
 * 需要「显示在其他应用上层」权限，没有就自动退回通知。
 */
public final class AuthPopup {

    private static View card;
    private static WindowManager wm;
    private static String shownId;

    private AuthPopup() {
    }

    public static boolean canDraw(Context c) {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            return Settings.canDrawOverlays(c);
        } catch (Throwable e) {
            return false;
        }
    }

    public static void hide() {
        if (card == null || wm == null) {
            card = null;
            return;
        }
        try {
            wm.removeView(card);
        } catch (Throwable ignored) {
        }
        card = null;
        shownId = null;
    }

    private static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    /** 弹出（或更新）一张悬浮授权卡 */
    public static void show(final Context ctx, final String id, final String session,
                            String title, String detail) {
        if (ctx == null || id == null || id.length() == 0) return;
        if (!canDraw(ctx)) return;
        if (card != null && id.equals(shownId)) return;   // 同一条不重复弹
        hide();

        final Context c = ctx.getApplicationContext();
        wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;

        LinearLayout wrap = new LinearLayout(c);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(c, 18), dp(c, 0), dp(c, 18), dp(c, 0));

        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF2B2F36);
        bg.setCornerRadius(dp(c, 14));
        bg.setStroke(dp(c, 1), 0xFF4A5058);
        box.setBackground(bg);
        box.setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14));

        TextView h = new TextView(c);
        h.setText("需要你确认");
        h.setTextColor(0xFFE6E8EB);
        h.setTextSize(15);
        h.setTypeface(null, Typeface.BOLD);
        box.addView(h);

        TextView t1 = new TextView(c);
        t1.setText(title == null || title.length() == 0 ? "任务在等你授权" : title);
        t1.setTextColor(Color.WHITE);
        t1.setTextSize(14);
        t1.setPadding(0, dp(c, 8), 0, 0);
        box.addView(t1);

        if (detail != null && detail.length() > 0) {
            TextView t2 = new TextView(c);
            t2.setText(detail);
            t2.setTextColor(0xFF9AA4B2);
            t2.setTextSize(12);
            t2.setPadding(0, dp(c, 6), 0, 0);
            box.addView(t2);
        }

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(c, 14), 0, 0);
        row.addView(btn(c, "允许一次", 0xFF2E7D32, session, id, "允许一次"));
        row.addView(btn(c, "始终允许", 0xFF1565C0, session, id, "始终允许"));
        row.addView(btn(c, "拒绝", 0xFF7A2E2E, session, id, "拒绝"));
        box.addView(row);

        wrap.addView(box);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.width = WindowManager.LayoutParams.MATCH_PARENT;
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        lp.gravity = Gravity.CENTER;
        lp.type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        lp.format = android.graphics.PixelFormat.TRANSLUCENT;

        try {
            wm.addView(wrap, lp);
            card = wrap;
            shownId = id;
        } catch (Throwable ignored) {
        }
    }

    private static Button btn(final Context c, String label, int color,
                              final String session, final String id, final String choice) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(Color.WHITE);
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, 10));
        b.setBackground(d);
        b.setPadding(dp(c, 12), 0, dp(c, 12), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(c, 40));
        lp.rightMargin = dp(c, 8);
        b.setLayoutParams(lp);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                answer(c, session, id, choice);
            }
        });
        return b;
    }

    /** 点按钮：记一笔、收掉悬浮卡和通知、把答复发进对应会话 */
    private static void answer(Context c, String session, String id, String choice) {
        AuthStore.markHandled(c, id, choice);
        hide();
        AuthNotify.clear(c, id);
        if (session != null && session.length() > 0) {
            try {
                AmooQueue.fastSend(c, session, "授权｜" + choice + "｜" + id, "phone");
                WsServer.notifyChanged(session);
            } catch (Throwable ignored) {
            }
        }
    }
}
