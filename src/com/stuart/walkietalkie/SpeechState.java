package com.stuart.walkietalkie;

/** "Speaking now" counter; recorders drop audio while it's up. A 5-minute watchdog resets an orphaned count. */
public class SpeechState {

    public static volatile boolean speaking = false;
    private static int active = 0;

    // Speaker label for the on-screen line; best effort, engine state is global.
    public static volatile String speakerLabel = "Muse";

    public static void setSpeakerLabel(String name) {
        if (name != null && !name.isEmpty()) speakerLabel = name;
    }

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
        // Arm the tail guard at the logical end of speech; the sound outlasts it.
        if (!speaking) armGuard(GUARD_TAIL_MS);
        rearmWatchdog();
    }

    public static synchronized void reset() {
        active = 0;
        speaking = false;
        HANDLER.removeCallbacks(WATCHDOG);
    }

    /** Destroyed mid-play: balance like stop() but guard for coverMs. */
    public static synchronized void stopAfterDestroy(long coverMs) {
        if (active > 0) active--;
        speaking = active > 0;
        if (!speaking) armGuard(Math.max(GUARD_TAIL_MS, coverMs));
        rearmWatchdog();
    }

    // Acoustic guard: a time window during which recorders drop audio regardless of the counter.
    private static final long GUARD_TAIL_MS = 1200;
    private static final long GUARD_RESET_MS = 900;
    private static volatile long guardUntilMs = 0;

    private static void armGuard(long ms) {
        long until = android.os.SystemClock.elapsedRealtime() + ms;
        if (until > guardUntilMs) guardUntilMs = until;
    }

    /** Arm the guard after a record-start reset: engines were just
     *  stopped by Stuart's interrupt, but their tail is real sound. */
    public static void noteRecordStartReset() {
        armGuard(GUARD_RESET_MS);
    }

    /** True while speech is playing OR inside its guard tail.
     *  Recorders drop audio while this reads true. */
    public static boolean sounding() {
        return speaking
                || android.os.SystemClock.elapsedRealtime() < guardUntilMs;
    }

    // Silence latch: stays down until a new message or Firehose; every non-phrase speech path checks it.
    private static volatile boolean muted = false;
    private static volatile Runnable interruptHook;

    public static void setInterruptHook(Runnable hook) {
        interruptHook = hook;
    }

    public static boolean isMuted() {
        return muted;
    }

    public static void setMuted(boolean m) {
        muted = m;
    }

    /** Latch silence and stop whatever is playing, everywhere. */
    public static void requestSilence() {
        muted = true;
        Runnable hook = interruptHook;
        if (hook != null) {
            try { hook.run(); } catch (Exception ignored) {}
        }
        LogStore.appendLine("SpeechState: silence requested (latch down).");
    }

    public static void clearSilence() {
        muted = false;
    }
}
