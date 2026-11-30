package com.stuart.walkietalkie;

/**
 * Shared "the agent is speaking right now" state (v1.20, change-list
 * item 1). The autospeak feedback loop of 2026-10-22 happened
 * because a reply was spoken aloud while the walkie mic was live,
 * and the app recorded its own playback as a new voice note. Every
 * speech path (in-app TTS, the Repeat service, server-MP3 playback)
 * brackets playback with start()/stop(); both recorders check
 * {@link #speaking} and drop captured audio while it is true, so
 * the agent's own voice never lands in a recording. The counter (not a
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

    // v2.00: who is speaking, for the on-screen line ("the agent is
    // speaking…" / "<lane> is speaking…"). Set by the speak funnel
    // wherever the utterance's per-chat profile applies; read by the
    // presence renderer only while {@link #speaking} is true. Best
    // effort by design — TTS voice/profile state is engine-global,
    // so back-to-back sets from different chats can race the label
    // the same way they race the voice (the known class).
    public static volatile String speakerLabel = "Muse";

    public static void setSpeakerLabel(String name) {
        if (name != null && !name.isEmpty()) speakerLabel = name;
    }

    // Audit fix #7 (v1.0.3): the ONE agent-name resolution —
    // the tester's own name for their Muse (Settings,
    // "agent_name"), defaulting to "Muse". Services that have
    // no MainActivity resolve through here so no user-facing
    // string hardcodes a name.
    public static String agentName(android.content.Context ctx) {
        try {
            String n = ctx.getSharedPreferences("walkie",
                    android.content.Context.MODE_PRIVATE)
                    .getString("agent_name", "");
            return n == null || n.trim().isEmpty() ? "Muse" : n.trim();
        } catch (Exception e) {
            return "Muse";
        }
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
        // v2.09 (the Nov 9-10 feedback loop): the counter hitting
        // zero is a LOGICAL event; the sound itself tails off after
        // it (route latency, engine buffers, the gap before the next
        // queued sentence). Recorders must keep dropping through the
        // tail, so every natural end of speech arms the guard.
        if (!speaking) armGuard(GUARD_TAIL_MS);
        rearmWatchdog();
    }

    public static synchronized void reset() {
        active = 0;
        speaking = false;
        HANDLER.removeCallbacks(WATCHDOG);
    }

    /** v2.11 (the Repeat fix): a speech path is being DESTROYED
     *  mid-play. Balance the counter exactly like stop(), but do
     *  not trust the bare tail guard: the destroyed engine's sound
     *  can outlive the destruction seam, so the guard covers the
     *  play's plausible remaining life (coverMs) instead. The
     *  destruction itself is the caller's to log. */
    public static synchronized void stopAfterDestroy(long coverMs) {
        if (active > 0) active--;
        speaking = active > 0;
        if (!speaking) armGuard(Math.max(GUARD_TAIL_MS, coverMs));
        rearmWatchdog();
    }

    // ---- v2.09: acoustic guard ------------------------------------
    // The mic-drop gate used to trust the speaking counter alone.
    // Two Nov 9-10 failures share one shape: speech SOUNDED while
    // the counter read false — the record-start reset (v1.94, kept:
    // it exists so Stuart's own interrupting words are not eaten)
    // cleared the gate while engine audio was still tailing, and
    // sentence gaps inside one reply opened capture windows. The
    // guard is a time window, not a counter: while it runs, the
    // recorders drop audio no matter what the counter says.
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
