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

/** Repeat the last reply without the app (stored MP3 or local TTS) as a short foreground service. */
public class SpeakService extends Service {
    private static final String CHANNEL = "repeat_speak";
    private static final int NOTIF_ID = 3001;

    // Every starter names itself; a play with no logged trigger is a defect.
    public static final String EXTRA_SOURCE = "repeat_source";

    private TextToSpeech tts;
    private MediaPlayer player;
    private Handler handler;
    // True while this service's utterance has started and
    // not yet finished — guards the SpeechState counter so this
    // service only ever stops what it started (see the listener).
    private boolean utteranceActive = false;
    // True while the stored-MP3 play is sounding.
    private boolean playerActive = false;
    // Set when a play is committed to, so a second trigger is ignored, not stacked.
    private boolean playActive = false;
    // The current TTS play's character count, for the
    // destruction cover estimate in onDestroy.
    private int utteranceChars = 0;

    /** Balance this service's SpeechState start, exactly once. */
    private void balanceUtterance(String how) {
        if (!utteranceActive) return;
        utteranceActive = false;
        SpeechState.stop();
        LogStore.appendLine("SpeakService utterance " + how
                + ": speech state balanced.");
    }

    /** Balance this service's MP3 SpeechState start, exactly once. */
    private void balancePlayer(String how) {
        if (!playerActive) return;
        playerActive = false;
        SpeechState.stop();
        LogStore.appendLine("SpeakService audio " + how
                + ": speech state balanced.");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String source = intent != null
                ? intent.getStringExtra(EXTRA_SOURCE) : null;
        if (source == null || source.length() == 0) source = "unknown";
        handler = new Handler(Looper.getMainLooper());
        startAsForeground();

        // One play per trigger.
        if (playActive) {
            LogStore.appendLine("SpeakService: Repeat trigger from "
                    + source + " ignored: a Repeat play is already"
                    + " sounding (one play per trigger).");
            return START_NOT_STICKY;
        }
        playActive = true;

        // Safety net: never linger more than 3 minutes.
        handler.postDelayed(new Runnable() {
            @Override public void run() { stopSelf(); }
        }, 180000L);

        SharedPreferences prefs = getSharedPreferences("walkie", MODE_PRIVATE);
        String kind = prefs.getString("last_reply_kind", "text");
        String mp3 = prefs.getString("last_reply_mp3", "");
        String text = prefs.getString("last_reply_text", "");
        int chars = text != null ? text.length() : 0;

        // The trigger line lands BEFORE the play starts,
        // naming its source and the utterance's size, so a play
        // with silence before it is visible in the log at once.
        if ("mp3".equals(kind) && mp3 != null && mp3.length() > 0 && new File(mp3).exists()) {
            LogStore.appendLine("SpeakService: Repeat play triggered by "
                    + source + ": stored audio, " + chars + " chars of text.");
            playMp3(mp3);
        } else if (text != null && text.length() > 0) {
            LogStore.appendLine("SpeakService: Repeat play triggered by "
                    + source + ": " + chars + " chars.");
            speakText(text);
        } else {
            LogStore.appendLine("SpeakService: Repeat play triggered by "
                    + source + ": nothing stored yet.");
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
                @Override public void onCompletion(MediaPlayer mp) {
                    balancePlayer("done");
                    stopSelf();
                }
            });
            player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                    balancePlayer("error");
                    stopSelf();
                    return true;
                }
            });
            player.prepare();
            // MP3 repeat registers in the capture-drop accounting until it ends.
            playerActive = true;
            SpeechState.start();
            LogStore.appendLine("SpeakService audio started.");
            player.start();
        } catch (Exception e) {
            balancePlayer("failed to start");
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
                        // An interrupted utterance reports onStop; balance SpeechState here or the mic gate leaks.
                        @Override public void onStop(String utteranceId,
                                boolean interrupted) {
                            balanceUtterance("stopped");
                            stopSelf();
                        }
                    });
                    LogStore.appendLine("SpeakService: repeating "
                            + capped.length() + " chars.");
                    utteranceChars = capped.length();
                    tts.speak(capped, TextToSpeech.QUEUE_FLUSH, null, "widget-repeat");
                } catch (Exception e) {
                    stopSelf();
                }
            }
        }, getSharedPreferences("walkie", MODE_PRIVATE).getString("tts_engine", ""));
    }

    @Override
    public void onDestroy() {
        // Balance the counter if the engine swallowed callbacks; the guard covers the play's remaining life.
        if (utteranceActive) {
            utteranceActive = false;
            long coverMs = Math.max(1200L,
                    Math.min(120000L, utteranceChars * 70L));
            SpeechState.stopAfterDestroy(coverMs);
            LogStore.appendLine("SpeakService destroyed mid-utterance"
                    + ": destruction during play; guard armed for "
                    + coverMs + " ms to cover the play's remaining"
                    + " life (no early balance).");
        }
        if (playerActive) {
            long coverMs = 6200L;
            try {
                if (player != null) {
                    long remaining = (long) player.getDuration()
                            - (long) player.getCurrentPosition();
                    if (remaining > 0) coverMs = remaining + 1200L;
                }
            } catch (Exception e) { /* keep the fallback cover */ }
            playerActive = false;
            SpeechState.stopAfterDestroy(coverMs);
            LogStore.appendLine("SpeakService destroyed mid-audio"
                    + ": destruction during play; guard armed for "
                    + coverMs + " ms to cover the play's remaining"
                    + " life (no early balance).");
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
