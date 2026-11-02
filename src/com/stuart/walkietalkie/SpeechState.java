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

    // v2.00: who is speaking, for the on-screen line ("Alli is
    // speaking…" / "<lane> is speaking…"). Set by the speak funnel
    // wherever the utterance's per-chat profile applies; read by the
    // presence renderer only while {@link #speaking} is true. Best
    // effort by design — TTS voice/profile state is engine-global,
    // so back-to-back sets from different chats can race the label
    // the same way they race the voice (the known class).
    public static volatile String speakerLabel = "Alli";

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
        rearmWatchdog();
    }

    public static synchronized void reset() {
        active = 0;
        speaking = false;
        HANDLER.removeCallbacks(WATCHDOG);
    }

    // v1.72: the silence latch (the "shut up" fix). Interrupting
    // speech used to stop only the utterance playing at that
    // instant — queued sentences and the reply's still-streaming
    // chunks started her talking again, and a spoken "shut up"
    // was itself mic-dropped because capture drops audio while
    // she speaks. The latch stays down until Stuart sends a new
    // note/message (he is engaging again) or switches the speech
    // mode to Firehose; every non-phrase speech path checks it.
    // The interrupt hook lets any process-local caller (the widget
    // recorder in TalkService included) stop the activity's live
    // TTS/MediaPlayer engines, which only MainActivity owns.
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
