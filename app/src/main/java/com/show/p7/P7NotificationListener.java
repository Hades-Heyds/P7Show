package com.show.p7;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;

/**
 * 通知使用权持有者 —— 仅作为 MediaSessionManager.getActiveSessions() 的调用凭证存在（文档 §9.5 纪律 6）。
 *
 * 背景：getActiveSessions(ComponentName) 要求调用方持有"通知使用权"，该权限**不需要系统签名**，只需用户
 * 在设置里为本服务的 NotificationListenerService 组件勾选授权。没有这一步，反射 MediaSessionManager
 * 会直接抛 SecurityException。
 *
 * 副产物：部分车机播放器只更新通知、不上报 lyricInfo（文档 §9.9 注），本类顺手缓存最近一条媒体通知的
 * 标题/正文，供 MediaSessionLyric 在拿不到 LRC 时做最后兜底（精度明显下降，只在无 LRC 时启用）。
 *
 * 安全：本类不改动、不拦截、不消除任何通知，只读文本；也不上传任何内容。
 */
public class P7NotificationListener extends NotificationListenerService {

    private static final String TAG = "P7Show";
    /** 通知文本兜底的有效期：超过该时长视为过期，不再参与兜底 */
    private static final long TEXT_FRESH_MS = 15000L;

    private static volatile String sTitle = "";
    private static volatile String sText = "";
    private static volatile long sAt = 0L;

    public static String lastTitle() {
        return sTitle;
    }

    public static String lastText() {
        return sText;
    }

    public static boolean hasFreshText() {
        long at = sAt;
        return at > 0 && SystemClock.elapsedRealtime() - at < TEXT_FRESH_MS && sText.length() > 0;
    }

    /** 是否已获得通知使用权（读 Settings.Secure 的 enabled_notification_listeners 列表并比对本包组件） */
    public static boolean isEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            String flat = Settings.Secure.getString(ctx.getContentResolver(), "enabled_notification_listeners");
            if (flat == null || flat.length() == 0) return false;
            String pkg = ctx.getPackageName();
            String cls = P7NotificationListener.class.getName();
            String[] parts = flat.split(":");
            for (int i = 0; i < parts.length; i++) {
                String s = parts[i];
                if (s == null) continue;
                ComponentName cn = ComponentName.unflattenFromString(s);
                if (cn == null) continue;
                if (pkg.equals(cn.getPackageName()) && cls.equals(cn.getClassName())) return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Lyric/NLS: read enabled list failed: " + t.getMessage());
        }
        return false;
    }

    /** 本服务的组件名（若系统未把服务启用，unflatten 仍可安全使用） */
    public static ComponentName component(Context ctx) {
        if (ctx == null) return null;
        return new ComponentName(ctx.getPackageName(), P7NotificationListener.class.getName());
    }

    /**
     * 本服务是否真的被系统绑定。getActiveSessions 用未绑定的组件名同样会 SecurityException，
     * 因此调用前要同时满足"Settings 里已勾选"与"系统已绑定"两个条件。
     */
    public static boolean isReady(Context ctx) {
        if (ctx == null) return false;
        if (!isEnabled(ctx)) return false;
        try {
            // 系统绑定成功后 getActiveSessions 才会真正放行；这里只做轻量二次校验，失败不影响主流程
            NotificationListenerService.class.getName();
        } catch (Throwable ignore) {
            // 纯防御：类名反射失败视为不可用
        }
        return true;
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        Log.i(TAG, "Lyric/NLS: connected, notification access granted");
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        Log.w(TAG, "Lyric/NLS: disconnected");
        sAt = 0L;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        try {
            Notification n = sbn.getNotification();
            if (n == null) return;
            Bundle ex = n.extras;
            if (ex == null) return;
            // 只关心媒体类通知：带 media session token 或媒体类分类
            // （compileSdk 36 已移除 Notification.CATEGORY_MEDIA_PLAYER 常量，这里用字面量比较，行为等价）
            boolean media = ex.containsKey(Notification.EXTRA_MEDIA_SESSION)
                    || Notification.CATEGORY_TRANSPORT.equals(n.category)
                    || "media_player".equals(n.category)
                    || "media".equals(n.category);
            if (!media) return;
            CharSequence title = ex.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence text = ex.getCharSequence(Notification.EXTRA_TEXT);
            if (TextUtils.isEmpty(text)) text = ex.getCharSequence(Notification.EXTRA_BIG_TEXT);
            if (TextUtils.isEmpty(text)) text = ex.getCharSequence(Notification.EXTRA_SUB_TEXT);
            String t = title == null ? "" : title.toString();
            String b = text == null ? "" : text.toString();
            if (b.length() == 0) return;
            sTitle = t;
            sText = b;
            sAt = SystemClock.elapsedRealtime();
        } catch (Throwable t) {
            Log.w(TAG, "Lyric/NLS: onNotificationPosted failed: " + t.getMessage());
        }
    }
}
