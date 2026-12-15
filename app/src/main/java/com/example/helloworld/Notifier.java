package com.example.helloworld;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 系统通知：盯盘提醒。 */
public class Notifier {

    private static final String CHANNEL = "invest_alerts";
    private static final int ID = 4101;

    public static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "投资提醒",
                NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("盯盘规则与策略提醒");
        nm.createNotificationChannel(ch);
    }

    /** 发一条提醒通知；点开进入首页看板。 */
    public static void invest(Context c, String text) {
        if (text == null || text.trim().isEmpty()) return;
        try {
            ensureChannel(c);
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Intent i = new Intent(c, HomeActivity.class)
                    .putExtra("view", MarketView.VIEW_ID)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(c, 0, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(c, CHANNEL)
                    : new Notification.Builder(c);
            b.setSmallIcon(R.drawable.ic_stat_invest)
                    .setColor(0xFF5FD08A)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setPriority(Notification.PRIORITY_DEFAULT)
                    .setContentTitle("盯盘提醒")
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            nm.notify(ID, b.build());
        } catch (Exception ignored) {
        }
    }
}
