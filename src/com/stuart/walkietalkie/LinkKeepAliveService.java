package com.stuart.walkietalkie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * Foreground keep-alive for the Muse link: while this service runs, Android
 * keeps the app process unfrozen in the background, so the Noise WebSocket
 * survives the user switching to another app. It holds no link state itself —
 * LinkClient (owned by MainActivity) does the talking; this service only
 * keeps the process alive. Started on register, stopped on disconnect.
 */
public class LinkKeepAliveService extends Service {

    private static final String CHANNEL_ID = "walkie_link";
    private static final int NOTIFICATION_ID = 7;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                        "Walkie link", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Shown while the walkie-talkie link to your Muse is connected.");
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            Notification n = b
                    .setSmallIcon(android.R.drawable.presence_audio_online)
                    .setContentTitle("Alli Walkie-Talkie")
                    .setContentText("Link to your Muse is connected.")
                    .setOngoing(true)
                    .build();
            startForeground(NOTIFICATION_ID, n);
        } catch (Exception e) {
            // A rejected foreground type must never take the link down with it.
            stopSelf();
        }
        return START_STICKY;
    }
}
