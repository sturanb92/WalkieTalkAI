package com.stuart.walkietalkie;

/**
 * Shared "Alli is speaking right now" state (v1.20, change-list
 * item 1). The autospeak feedback loop of 2026-10-22 happened
 * because a reply was spoken aloud while the walkie mic was live,
 * and the app recorded its own playback as a new voice note. Every
 * speech path (in-app TTS, the Repeat service, server-MP3 playback)
 * brackets playback with start()/stop(); both recorders check
 * {@link #speaking} and drop captured audio while it is true, so
 * Alli's own voice never lands in a recording. The counter (not a
 * bare flag) keeps overlapping/queued utterances correct: speech
 * counts as playing until the LAST queued utterance finishes.
 *
 * v1.52: the counter also heals itself. The speech engine
 * intermittently swallows an utterance's terminal callback entirely
 * (2026-10-25 13:36: a reply and its "over" trailer played, one
 * completion never arrived, and the mic-drop gate stayed on until
 * the app was restarted — every recording in between was eaten).
 * Listener discipline cannot fix a callback the engine never sends,
 * so every start()/stop() re-arms a 5-minute inactivity watchdog
 * (parity with SpeechFocus); if it fires with the counter still up,
 * the count was provably orphaned and is reset, with a log line.
 */
public class SpeechState {

    public static volatile boolean speaking = false;
    private static int active = 0;

    private static final long WATCHDOG_MS = 300000;
    private static final android.os.Handler HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static final Runnable WATCHDOG = new Runnable() {
        @Override public void run() { watchdogReset(); }
    };

    /** Callers hold the class lock. */
    private static void rearmWatchdog() {
        HANDLER.removeCallbacks(WATCHDOG);
        if (active > 0) HANDLER.postDelayed(WATCHDOG, WATCHDOG_MS);
    }

    private static synchronized void watchdogReset() {
        if (active <= 0) return;
        reset();
        LogStore.appendLine("SpeechState: watchdog reset"
                + " (speech completion never arrived)");
    }

    public static synchronized void start() {
        active++;
        speaking = true;
        rearmWatchdog();
    }

    public static synchronized void stop() {
        if (active > 0) active--;
        speaking = active > 0;
        rearmWatchdog();
    }

    public static synchronized void reset() {
        active = 0;
        speaking = false;
        HANDLER.removeCallbacks(WATCHDOG);
    }
}
