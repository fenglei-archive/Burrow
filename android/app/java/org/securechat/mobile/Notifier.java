package org.securechat.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 系统通知：固定渠道、每会话独立通知、点击跳转到对应会话。 */
public final class Notifier {
    public static final String CHANNEL_ID = "securechat_messages_v10";

    private Notifier() {}

    public static void ensureChannel(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm =
                        (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm == null) return;
                if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "消息通知",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("群聊与私聊消息通知");
                ch.enableVibration(true);
                ch.setShowBadge(true);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable ignored) {}
    }

    public static void show(Context c, String chatKey, String title, String text) {
        show(c, chatKey, title, text, System.currentTimeMillis());
    }

    public static void show(Context c, String chatKey, String title, String text, long when) {
        try {
            if (chatKey == null || chatKey.isEmpty()) return;
            if (Prefs.isMuted(c, chatKey)) return;
            ensureChannel(c);
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 33) {
                if (c.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
            }
            if (!nm.areNotificationsEnabled()) return;

            boolean hide = Prefs.hideContent(c);
            String body = hide ? "你收到一条新消息" : (text == null ? "" : text);
            String safeTitle = title == null ? "Burrow" : title;

            Intent intent = new Intent(c, MainActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.putExtra(MainActivity.EXTRA_OPEN_CHAT, chatKey);
            PendingIntent pi = PendingIntent.getActivity(c, chatKey.hashCode(), intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification.Builder b = new Notification.Builder(c, CHANNEL_ID);
            long shownAt = when > 0 ? when : System.currentTimeMillis();
            b.setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(safeTitle)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setShowWhen(true)
                    .setWhen(shownAt)
                    .setContentIntent(pi)
                    .setCategory(Notification.CATEGORY_MESSAGE);
            nm.notify(chatKey.hashCode(), b.build());
        } catch (Throwable ignored) {}
    }

    public static void clearAll(Context c) {
        try {
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancelAll();
        } catch (Throwable ignored) {}
    }
}
