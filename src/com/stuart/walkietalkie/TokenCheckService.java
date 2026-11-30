package com.stuart.walkietalkie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * Widget Token check (v1.43): sends the token question over the live
 * gadget link and lets the agent's spoken reply carry the percentage.
 * Short-lived foreground service; never opens the app. If the link
 * is down it says so on the widget instead of failing silently.
 * The reply arrives on the normal turn path and speaks like any
 * other reply; no app-side answer logic is needed.
 */
public class TokenCheckService extends Service {
    private static final String CHANNEL = "token_check";
    private static final int NOTIF_ID = 3002;
    private static final String QUESTION =
            "Token check: how much of my weekly Muse limit have I used, as a percentage?";

    private Handler handler;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        handler = new Handler(Looper.getMainLooper());
        startAsForeground();
        // Safety net: never linger more than 30 seconds.
        handler.postDelayed(new Runnable() {
            @Override public void run() { stopSelf(); }
        }, 30000L);
        new Thread(new Runnable() {
            @Override public void run() {
                runCheck();
            }
        }).start();
        return START_NOT_STICKY;
    }

    private void runCheck() {
        try {
            LinkClient client = LinkHolder.client;
            if (client == null || !client.isRegistered()) {
                WalkieWidget.setStatus(this,
                        "Walkie link is down — open the app to connect.");
                stopSelf();
                return;
            }
            // Blocks on the network; this is a worker thread by design.
            String result = client.sendChat(QUESTION);
            if (result != null && result.startsWith("not registered")) {
                WalkieWidget.setStatus(this,
                        "Walkie link is down — open the app to connect.");
            } else {
                WalkieWidget.setStatus(this,
                        "Token question sent — " + SpeechState.agentName(this) + " will answer aloud…");
            }
        } catch (Exception e) {
            WalkieWidget.setStatus(this, "Token check failed — open the app.");
        }
        stopSelf();
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Token check", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown briefly while the widget checks token usage.");
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(BuildFlag.APP_NAME)
                .setContentText("Checking token usage…")
                .setOngoing(true);
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    @Override
    public void onDestroy() {
        if (handler != null) handler.removeCallbacksAndMessages(null);
    }
}
