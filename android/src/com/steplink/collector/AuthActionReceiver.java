package com.steplink.collector;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 通知上的「允许一次 / 始终允许 / 拒绝」按钮落到这里。
 *
 * 用户可能正在桌面、正在别的 App 里，所以这里不碰界面：
 * 直接记一笔、把答复发进对应会话，然后把通知收掉。
 */
public final class AuthActionReceiver extends BroadcastReceiver {

    public static final String ACTION_AUTH = "com.steplink.collector.AUTH_ACTION";

    @Override
    public void onReceive(Context c, Intent i) {
        if (c == null || i == null) return;
        String id = i.getStringExtra("id");
        String session = i.getStringExtra("session");
        String choice = i.getStringExtra("choice");
        if (id == null || id.length() == 0) return;
        if (choice == null || choice.length() == 0) choice = "允许一次";

        AuthStore.markHandled(c, id, choice);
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
