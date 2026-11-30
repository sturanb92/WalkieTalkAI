package com.stuart.walkietalkie;

import android.accessibilityservice.AccessibilityService;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Optional global volume-key control (v1.11), enabled by Stuart in
 * Settings -> Accessibility -> Installed apps. While enabled:
 *   Vol Down = talk (tap toggles recording, hold is walkie mode,
 *              press while recording stops and sends on release)
 *   Vol Up   = repeat the agent's last reply
 * Both keys are consumed, so they do not change the volume while the
 * service is on — except during phone calls, where the keys pass
 * through untouched for in-call volume. Disabling the service in
 * Accessibility settings restores normal volume keys instantly.
 */
public class WalkieKeyService extends AccessibilityService {
    private static final long HOLD_MS = 300L;

    private Handler handler;
    private boolean volDownHeld = false;
    private boolean stopOnUp = false;
    private boolean startedByHold = false;

    private final Runnable holdCheck = new Runnable() {
        @Override public void run() {
            if (volDownHeld && !TalkService.isRecording()) {
                startedByHold = true;
                toggleTalk();
            }
        }
    };

    // v2.14 (Stuart): while the keys are live, a persistent
    // status notification says so — outside the app there was no
    // way to tell whether the volume keys were walkie keys or
    // volume. The shade entry is the reliable surface (One UI
    // may hide persistent status-bar icons).
    private static final String KEYS_CHANNEL = "keys_status";
    private static final int KEYS_NOTIF_ID = 7304;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        handler = new Handler(Looper.getMainLooper());
        postKeysStatus();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        cancelKeysStatus();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        cancelKeysStatus();
        super.onDestroy();
    }

    private void postKeysStatus() {
        // v2.21 (Stuart: "too many ongoing notifications"): the
        // keys status row is gone — the state lives on the
        // app’s KEYS chip. This call now only clears a row an
        // older build may have left behind.
        cancelKeysStatus();
    }

    private void cancelKeysStatus() {
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(KEYS_NOTIF_ID);
        } catch (Exception e) { /* nothing to clean */ }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Key filtering only; window events are not used.
    }

    @Override
    public void onInterrupt() {
        // Nothing to interrupt.
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP) {
            return false;
        }
        if (inCall()) {
            return false;
        }
        int action = event.getAction();
        if (code == KeyEvent.KEYCODE_VOLUME_UP) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                startSpeakService();
            }
            return true;
        }
        // Volume Down: mirror the in-app Talk gestures.
        if (action == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                volDownHeld = true;
                if (TalkService.isRecording()) {
                    stopOnUp = true;
                } else if (handler != null) {
                    handler.postDelayed(holdCheck, HOLD_MS);
                }
            }
            return true;
        }
        if (action == KeyEvent.ACTION_UP) {
            volDownHeld = false;
            if (handler != null) handler.removeCallbacks(holdCheck);
            if (stopOnUp) {
                stopOnUp = false;
                toggleTalk();
            } else if (startedByHold) {
                startedByHold = false;
                toggleTalk();
            } else if (!TalkService.isRecording()) {
                // Quick tap from idle: toggle recording on.
                toggleTalk();
            }
            return true;
        }
        return true;
    }

    private boolean inCall() {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            int mode = am.getMode();
            return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
        } catch (Exception e) {
            return false;
        }
    }

    private void toggleTalk() {
        // Audit fix #1 (v1.0.3): same guard as the widget — a
        // Talk START without the microphone permission crashes
        // TalkService on Android 14+; a toggle-to-stop always
        // goes through.
        if (!TalkService.isRecording() && !TalkService.micGranted(this)) {
            LogStore.appendLine("Volume-key Talk refused — microphone permission not granted.");
            return;
        }
        Intent svc = new Intent(this, TalkService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (Exception e) {
            // If the platform blocks the start, the widget and the
            // in-app button remain available.
        }
    }

    private void startSpeakService() {
        Intent svc = new Intent(this, SpeakService.class);
        svc.putExtra(SpeakService.EXTRA_SOURCE, "vol-up");
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (Exception e) {
            // Same fallback reasoning as toggleTalk.
        }
    }
}
