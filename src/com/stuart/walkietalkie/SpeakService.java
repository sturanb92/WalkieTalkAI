package com.stuart.walkietalkie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.io.File;
import java.util.Locale;

/**
 * Speaks the last reply without the app being open (widget Repeat, v1.9).
 * Prefers the stored server-TTS MP3 when the last reply came that way;
 * otherwise speaks the stored text with local TTS. Runs as a short-lived
 * foreground service (mediaPlayback) so a widget tap can start it from
 * the background; it removes itself when speech finishes.
 */
public class SpeakService extends Service {
    private static final String CHANNEL = "repeat_speak";
    private static final int NOTIF_ID = 3001;

    private TextToSpeech tts;
    private MediaPlayer player;
    private Handler handler;
    // v1.51: true while this service's utterance has started and
    // not yet finished — guards the SpeechState counter so this
    // service only ever stops what it started (see the listener).
    private boolean utteranceActive = false;

    /** Balance this service's SpeechState start, exactly once. */
    private void balanceUtterance(String how) {
        if (!utteranceActive) return;
        utteranceActive = false;
        SpeechState.stop();
        LogStore.appendLine("SpeakService utterance " + how
                + " — speech state balanced.");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        handler = new Handler(Looper.getMainLooper());
        startAsForeground();
        // Safety net: never linger more than 3 minutes.
        handler.postDelayed(new Runnable() {
            @Override public void run() { stopSelf(); }
        }, 180000L);

        SharedPreferences prefs = getSharedPreferences("walkie", MODE_PRIVATE);
        String kind = prefs.getString("last_reply_kind", "text");
        String mp3 = prefs.getString("last_reply_mp3", "");
        String text = prefs.getString("last_reply_text", "");

        if ("mp3".equals(kind) && mp3 != null && mp3.length() > 0 && new File(mp3).exists()) {
            playMp3(mp3);
        } else if (text != null && text.length() > 0) {
            speakText(text);
        } else {
            speakText("Nothing to repeat yet.");
        }
        return START_NOT_STICKY;
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Reply repeat", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown briefly while the widget Repeat speaks.");
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Alli Walkie-Talkie")
                .setContentText("Repeating Alli's last reply…")
                .setOngoing(true);
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void playMp3(String path) {
        try {
            player = new MediaPlayer();
            player.setDataSource(path);
            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer mp) { stopSelf(); }
            });
            player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                    stopSelf();
                    return true;
                }
            });
            player.prepare();
            player.start();
        } catch (Exception e) {
            stopSelf();
        }
    }

    private void speakText(final String rawText) {
        String cleaned = SpeechText.clean(rawText);
        if (cleaned == null) cleaned = "";
        final String capped = cleaned.length() > 3000
                ? cleaned.substring(0, 3000) + " …the rest is in main chat."
                : cleaned;
        tts = SpeechText.create(getApplicationContext(), new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(int status) {
                if (status != TextToSpeech.SUCCESS) {
                    LogStore.appendLine("SpeakService: TTS init failed (status "
                            + status + ").");
                    stopSelf();
                    return;
                }
                try {
                    // Pin the language to the one configured on the
                    // system TTS screen — Locale.getDefault() (device
                    // locale) made SherpaTTS serve a different model.
                    SpeechText.applySystemLanguage(getApplicationContext(), tts);
                    String chosen = getSharedPreferences("walkie", MODE_PRIVATE)
                            .getString("voice_name", "");
                    SpeechText.applyVoice(getApplicationContext(), tts, chosen);
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String utteranceId) {
                            utteranceActive = true;
                            SpeechState.start();
                            LogStore.appendLine("SpeakService utterance started.");
                        }
                        @Override public void onDone(String utteranceId) {
                            balanceUtterance("done");
                            stopSelf();
                        }
                        @Override public void onError(String utteranceId) {
                            balanceUtterance("error");
                            stopSelf();
                        }
                        // v1.51: the missing callback. An interrupted
                        // utterance (service destroyed, safety-net
                        // stop, engine stop) reports onStop, not
                        // onDone/onError — without this, its
                        // SpeechState start leaked permanently and
                        // every later recording was mic-dropped to
                        // zero (the 2026-10-25 10:48 failures).
                        @Override public void onStop(String utteranceId,
                                boolean interrupted) {
                            balanceUtterance("stopped");
                            stopSelf();
                        }
                    });
                    LogStore.appendLine("SpeakService: repeating "
                            + capped.length() + " chars.");
                    tts.speak(capped, TextToSpeech.QUEUE_FLUSH, null, "widget-repeat");
                } catch (Exception e) {
                    stopSelf();
                }
            }
        }, getSharedPreferences("walkie", MODE_PRIVATE).getString("tts_engine", ""));
    }

    @Override
    public void onDestroy() {
        // v1.51: if the engine swallows every callback during
        // shutdown, balance the counter here so a destroyed service
        // can never leave SpeechState.speaking stuck on.
        if (utteranceActive) {
            utteranceActive = false;
            SpeechState.stop();
            LogStore.appendLine("SpeakService destroyed mid-utterance"
                    + " — speech state balanced.");
        }
        if (handler != null) handler.removeCallbacksAndMessages(null);
        if (player != null) {
            try { player.stop(); } catch (Exception e) { /* ignore */ }
            try { player.release(); } catch (Exception e) { /* ignore */ }
            player = null;
        }
        if (tts != null) {
            try { tts.stop(); } catch (Exception e) { /* ignore */ }
            try { tts.shutdown(); } catch (Exception e) { /* ignore */ }
            tts = null;
        }
        super.onDestroy();
    }
}
