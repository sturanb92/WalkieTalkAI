package com.stuart.walkietalkie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;

/**
 * Widget Talk button (v1.10): direct start/stop recording without
 * opening the app. First tap starts recording (foreground service,
 * microphone type); second tap stops and sends the note through the
 * live link published in LinkHolder by MainActivity. If no link is
 * registered, it falls back to opening the app.
 */
public class TalkService extends Service {
    private static final String CHANNEL = "widget_talk";
    private static final int NOTIF_ID = 3002;

    // v2.03: explicit start/stop for the Pebble bridge. A dropped or
    // duplicated watch message must never TOGGLE the recorder (a lost
    // STOP against a toggle would START a recording), so the bridge
    // gets idempotent actions: START while recording and STOP while
    // idle are logged no-ops. The legacy widget path sends no action
    // and keeps its toggle behaviour.
    public static final String ACTION_TALK_START = "com.stuart.walkietalkie.TALK_START";
    public static final String ACTION_TALK_STOP = "com.stuart.walkietalkie.TALK_STOP";

    /** Audit fix #1 (v1.0.3): true when RECORD_AUDIO is granted.
     *  Every Talk START path checks this before starting the
     *  service — on Android 14+ the microphone-typed foreground
     *  start throws without it (fresh install, mic skipped or
     *  denied, then Talk from the widget or the volume keys). */
    static boolean micGranted(Context ctx) {
        return ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    public static void startTalk(Context ctx) {
        if (!micGranted(ctx)) {
            LogStore.appendLine("Talk START refused — microphone permission not granted.");
            return;
        }
        Intent i = new Intent(ctx, TalkService.class);
        i.setAction(ACTION_TALK_START);
        startSvc(ctx, i);
    }

    public static void stopTalk(Context ctx) {
        Intent i = new Intent(ctx, TalkService.class);
        i.setAction(ACTION_TALK_STOP);
        startSvc(ctx, i);
    }

    private static void startSvc(Context ctx, Intent i) {
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception e) {
            LogStore.appendLine("TalkService start failed: " + e.getMessage());
        }
    }

    private static volatile boolean recording = false;
    // v1.49 recorder instrumentation (parity with MainActivity):
    // every read() counted, and stops are logged to the shared log —
    // widget discards used to leave no trace there at all.
    private volatile long reads;
    private volatile long readBytes;
    private volatile long errReads;
    // v1.51: bytes dropped by the mic-drop gate (parity with
    // MainActivity) — a kept=0 summary now explains itself.
    private volatile long droppedBytes;

    static boolean isRecording() { return recording; }

    private AudioRecord recorder;
    private ByteArrayOutputStream pcmBuffer;
    private Handler handler;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        handler = new Handler(Looper.getMainLooper());
        // v1.51: startForeground FIRST, on every path. The widget
        // receiver always enters via startForegroundService(), which
        // obliges this service to call startForeground() within
        // ~5 s — the 2026-10-25 07:53 crash (ForegroundServiceDidNot-
        // StartInTimeException) came from paths that reached it late
        // (startRecording's AudioRecord setup) or never (the stop
        // path returned without it). The notification is replaced by
        // the recording state below where applicable.
        if (!startAsForeground()) { stopSelf(); return START_NOT_STICKY; }
        String act = intent != null ? intent.getAction() : null;
        boolean wantStart = ACTION_TALK_START.equals(act);
        boolean wantStop = ACTION_TALK_STOP.equals(act);
        if (wantStop) {
            if (recording) {
                stopRecordingAndSend();
            } else {
                LogStore.appendLine("Talk STOP ignored — not recording [bridge].");
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (recording) {
            if (wantStart) {
                // Idempotent no-op; the running instance keeps recording.
                LogStore.appendLine("Talk START ignored — already recording [bridge].");
                return START_NOT_STICKY;
            }
            // No action = the legacy widget toggle.
            stopRecordingAndSend();
            return START_NOT_STICKY;
        }
        LinkClient client = LinkHolder.client;
        if (client == null || !client.isRegistered()) {
            Toast.makeText(getApplicationContext(),
                    "Link not connected — opening the app", Toast.LENGTH_SHORT).show();
            Intent open = new Intent(getApplicationContext(), MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            try { startActivity(open); } catch (Exception e) { /* ignore */ }
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!startRecording()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        setWidgetRecording(true, "Recording… tap ⏹ Stop to send");
        handler.postDelayed(new Runnable() {
            @Override public void run() { if (recording) stopRecordingAndSend(); }
        }, 55000L);
        return START_NOT_STICKY;
    }

    private boolean startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Widget recording", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while a widget-started recording runs.");
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.presence_audio_online)
                .setContentTitle(BuildFlag.APP_NAME)
                .setContentText("Recording… tap the widget's Stop to send")
                .setOngoing(true);
        Notification n = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            // Audit fix #1 (v1.0.3), the MonitorService pattern:
            // a typed foreground start without its runtime
            // permission (RECORD_AUDIO on a fresh install) must
            // never take the process down — stand down instead.
            // The callers check first; this is the last line of
            // defence, and onStartCommand stops the service when
            // this returns false.
            LogStore.appendLine("TalkService foreground start failed, standing down: " + e.getMessage());
            return false;
        }
        return true;
    }

    private boolean startRecording() {
        try {
            // v1.72: starting a recording while the agent speaks stops
            // her FIRST (the "shut up" fix) — otherwise the mic-drop
            // gate eats the words, "shut up" included, and queued
            // speech resumes over the recording.
            if (SpeechState.speaking) {
                SpeechState.requestSilence();
                LogStore.appendLine("Widget record start silenced " + SpeechState.agentName(getApplicationContext()) + "'s speech.");
                // v1.94: same orphaned-counter heal as the in-app
                // recorder — silencing stopped the engines, so clear
                // the speaking gate immediately rather than dropping
                // this whole capture as "while speaking" (the
                // 2026-10-28 failure: two notes eaten, kept=0 B).
                SpeechState.reset();
                // v2.09: guard the tail (see MainActivity) — the
                // reset clears the counter, not the sound.
                SpeechState.noteRecordStartReset();
                LogStore.appendLine("SpeechState reset at widget record start — speaking gate cleared (guard armed).");
            }
            int rate = 16000;
            int minBuf = AudioRecord.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf, rate * 2));
            pcmBuffer = new ByteArrayOutputStream();
            reads = 0;
            readBytes = 0;
            errReads = 0;
            droppedBytes = 0;
            recorder.startRecording();
            LogStore.appendLine("Record start [widget]: "
                    + MicDiag.describe(getApplicationContext(), recorder));
            recording = true;
            AudioDuck.duck(getApplicationContext());
            new Thread(new Runnable() {
                @Override public void run() {
                    byte[] buf = new byte[4096];
                    while (recording) {
                        try {
                            int n = recorder.read(buf, 0, buf.length);
                            reads++;
                            if (n > 0) readBytes += n;
                            else if (n < 0) errReads++;
                            // Drop the agent's own playback from the capture
                            // while speech is playing (change-list item 1).
                            // v2.09: sounding() also covers the guard
                            // tail after speech ends or is reset.
                            if (n > 0 && !SpeechState.sounding()) {
                                synchronized (pcmBuffer) { pcmBuffer.write(buf, 0, n); }
                            } else if (n > 0) {
                                droppedBytes += n;
                            }
                        } catch (Exception e) {
                            break;
                        }
                    }
                }
            }, "widget-recorder").start();
            return true;
        } catch (Exception e) {
            recording = false;
            Toast.makeText(getApplicationContext(),
                    "Could not start recording: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private void stopRecordingAndSend() {
        recording = false;
        AudioDuck.release(getApplicationContext());
        // v1.49: snapshot the mic route BEFORE the recorder stops.
        final String stopDiag = MicDiag.describe(getApplicationContext(), recorder);
        if (handler != null) handler.removeCallbacksAndMessages(null);
        try {
            if (recorder != null) {
                recorder.stop();
                recorder.release();
                recorder = null;
            }
        } catch (Exception e) { /* ignore */ }
        byte[] pcm;
        synchronized (pcmBuffer) { pcm = pcmBuffer.toByteArray(); }
        setWidgetRecording(false, null);
        LogStore.appendLine("Capture summary [widget]: reads=" + reads
                + ", readBytes=" + readBytes + ", errReads=" + errReads
                + ", droppedWhileSpeaking=" + droppedBytes
                + ", kept=" + pcm.length + " B; at stop: " + stopDiag);
        if (pcm.length < 12800) { // under 0.4 s at 16 kHz/16-bit — an accidental blip, not a note
            LogStore.appendLine("Recording too short — nothing sent [widget].");
            Toast.makeText(getApplicationContext(),
                    "Recording too short — nothing sent", Toast.LENGTH_SHORT).show();
            stopSelf();
            return;
        }
        final byte[] wav = MainActivity.buildWav(pcm, 16000);
        SharedPreferences prefs = getSharedPreferences("walkie", MODE_PRIVATE);
        final String modality = prefs.getString("voice_modality", "text");
        final LinkClient client = LinkHolder.client;
        Toast.makeText(getApplicationContext(), "Sending to " + SpeechState.agentName(getApplicationContext()) + "…", Toast.LENGTH_SHORT).show();
        if (client == null) {
            stopSelf();
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                client.sendVoice(wav, modality);
            }
        }, "widget-send-voice").start();
        stopSelf();
    }

    private void setWidgetRecording(boolean on, String status) {
        try {
            SharedPreferences.Editor e = getSharedPreferences("walkie", MODE_PRIVATE).edit();
            e.putBoolean("widget_recording", on);
            if (status != null) e.putString("widget_status", status);
            if (!on) {
                LinkClient c = LinkHolder.client;
                e.putString("widget_status",
                        c != null && c.isRegistered() ? "Connected — ready" : "Not connected");
            }
            e.apply();
        } catch (Exception e) {
            // ignore
        }
        WalkieWidget.refresh(getApplicationContext());
    }

    @Override
    public void onDestroy() {
        recording = false;
        AudioDuck.release(getApplicationContext());
        try {
            if (recorder != null) {
                recorder.stop();
                recorder.release();
                recorder = null;
            }
        } catch (Exception e) { /* ignore */ }
        super.onDestroy();
    }
}
