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

    // v2.11 (the Repeat fix): every starter names itself in this
    // extra, and onStartCommand logs the trigger before any play
    // starts — a play with no trigger line before it is a defect
    // by definition (the Nov 9 incident shape).
    public static final String EXTRA_SOURCE = "repeat_source";

    private TextToSpeech tts;
    private MediaPlayer player;
    private Handler handler;
    // v1.51: true while this service's utterance has started and
    // not yet finished — guards the SpeechState counter so this
    // service only ever stops what it started (see the listener).
    private boolean utteranceActive = false;
    // v2.11: true while this service's stored-MP3 play is sounding.
    // Before v2.11 the MP3 path never bracketed SpeechState at
    // all, so an MP3 repeat was invisible to the capture-drop
    // accounting for its whole life.
    private boolean playerActive = false;
    // v2.11: set synchronously the moment a play is committed to,
    // before any async engine init — a second trigger arriving
    // while a play is starting or sounding is logged and ignored,
    // never stacked into a second play.
    private boolean playActive = false;
    // v2.11: the current TTS play's character count, for the
    // destruction cover estimate in onDestroy.
    private int utteranceChars = 0;

    /** Balance this service's SpeechState start, exactly once. */
    private void balanceUtterance(String how) {
        if (!utteranceActive) return;
        utteranceActive = false;
        SpeechState.stop();
        LogStore.appendLine("SpeakService utterance " + how
                + " — speech state balanced.");
    }

    /** Balance this service's MP3 SpeechState start, exactly once. */
    private void balancePlayer(String how) {
        if (!playerActive) return;
        playerActive = false;
        SpeechState.stop();
        LogStore.appendLine("SpeakService audio " + how
                + " — speech state balanced.");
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

        // v2.11: one play per trigger. A trigger that arrives
        // while a play is starting or sounding is logged and
        // ignored — before v2.11 it stacked a second engine on
        // top of the first, which is the re-fired-reply shape the
        // Nov 9 log showed with no accountable trigger.
        if (playActive) {
            LogStore.appendLine("SpeakService: Repeat trigger from "
                    + source + " ignored — a Repeat play is already"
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

        // v2.11: the trigger line lands BEFORE the play starts,
        // naming its source and the utterance's size, so a play
        // with silence before it is visible in the log at once.
        if ("mp3".equals(kind) && mp3 != null && mp3.length() > 0 && new File(mp3).exists()) {
            LogStore.appendLine("SpeakService: Repeat play triggered by "
                    + source + " — stored audio, " + chars + " chars of text.");
            playMp3(mp3);
        } else if (text != null && text.length() > 0) {
            LogStore.appendLine("SpeakService: Repeat play triggered by "
                    + source + " — " + chars + " chars.");
            speakText(text);
        } else {
            LogStore.appendLine("SpeakService: Repeat play triggered by "
                    + source + " — nothing stored yet.");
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
                .setContentTitle(BuildFlag.APP_NAME)
                .setContentText("Repeating " + SpeechState.agentName(this) + "'s last reply…")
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
            // v2.11: the MP3 repeat now registers in the same
            // capture-drop accounting as every other speech path,
            // from play start until completion / error / stop —
            // before v2.11 it played entirely outside the gate.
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
        // v1.51: if the engine swallows every callback during
        // shutdown, balance the counter here so a destroyed service
        // can never leave SpeechState.speaking stuck on.
        // v2.11: the balance no longer declares silence at the
        // destruction seam. A destroyed engine's sound can outlive
        // the service, so the guard is armed for the play's
        // plausible remaining life instead of the bare tail —
        // destruction never balances the accounting early.
        if (utteranceActive) {
            utteranceActive = false;
            long coverMs = Math.max(1200L,
                    Math.min(120000L, utteranceChars * 70L));
            SpeechState.stopAfterDestroy(coverMs);
            LogStore.appendLine("SpeakService destroyed mid-utterance"
                    + " — destruction during play; guard armed for "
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
                    + " — destruction during play; guard armed for "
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
