package com.stuart.walkietalkie;

/**
 * Audio focus for autospeak playback (v1.36). The 09:00 report showed
 * a reply starting inaudible on car Bluetooth, its tail only becoming
 * audible after a dictation-mic tap switched the audio path: speech
 * was playing with no focus held, so an idle BT sink never woke for
 * the head of the utterance. Holding transient MAY_DUCK focus while
 * speaking wakes the route first; the focus is released 5 s after the
 * last speak call, so a burst of queued utterances keeps it throughout.
 * Mirrors AudioDuck's request pattern (API 26+ request object, legacy
 * fallback below that).
 *
 * v1.50: the release is anchored to playback completion, not to the
 * speak call. The 2026-10-25 06:34 log proved the old anchor loses
 * speech: focus released exactly 5 s after the speak calls while a
 * ~155-char chunk was still playing, and everything after the
 * paragraph break at that moment was inaudible (zero TTS errors —
 * the engine played it into a route the app had let go). Now the
 * speaker registers each queued utterance (utteranceQueued) and
 * reports each completion (utteranceFinished); the 5 s release
 * countdown starts only when no utterance remains in flight. A
 * watchdog force-releases if completions stop arriving, so a wedged
 * engine can never hold focus forever. Utterances are tracked by ID
 * (unique per speak call) so a stale completion for an utterance a
 * flush already discarded is a no-op, not a miscount.
 */
public class SpeechFocus {

    private static android.media.AudioFocusRequest request;
    private static android.media.AudioFocusRequest gainRequest;
    private static boolean held = false;
    private static boolean lastGain = false;

    /**
     * True when the phone is in car mode (Android Auto) — v1.38.
     * Framework-only: UiModeManager, no Car library needed. AA media
     * is not A2DP/SCO/wired-headset, which is why the route check
     * read false in the car while voice mode showed ON.
     */
    static boolean carMode(android.content.Context ctx) {
        try {
            if (ctx == null) return false;
            android.app.UiModeManager um = (android.app.UiModeManager)
                    ctx.getSystemService(android.content.Context.UI_MODE_SERVICE);
            return um != null && um.getCurrentModeType()
                    == android.content.res.Configuration.UI_MODE_TYPE_CAR;
        } catch (Exception e) {
            return false;
        }
    }
    private static final android.media.AudioManager.OnAudioFocusChangeListener LISTENER =
            new android.media.AudioManager.OnAudioFocusChangeListener() {
                @Override public void onAudioFocusChange(int focusChange) {
                    // Behaviour unchanged (focus is requested only to
                    // wake the route), but v2.27 LOGS every change:
                    // the 2026-11-24 field log could not see focus
                    // losses or ducking at all, because this listener
                    // was a deliberate no-op. LogStore stamps the time.
                    String name;
                    switch (focusChange) {
                        case android.media.AudioManager.AUDIOFOCUS_GAIN:
                            name = "GAIN"; break;
                        case android.media.AudioManager.AUDIOFOCUS_LOSS:
                            name = "LOSS"; break;
                        case android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                            name = "LOSS_TRANSIENT"; break;
                        case android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                            name = "LOSS_TRANSIENT_CAN_DUCK"; break;
                        default:
                            name = "OTHER"; break;
                    }
                    LogStore.appendLine("SpeechFocus: focus change "
                            + focusChange + " (" + name + ")");
                }
            };
    private static final android.os.Handler HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static android.content.Context appCtx;
    private static final Runnable RELEASE = new Runnable() {
        @Override public void run() { releaseNow(); }
    };
    // v1.50: IDs of utterances queued to the engine and not yet
    // finished (onDone/onError/onStop). Focus stays held while this
    // is non-empty; see the class comment.
    private static final java.util.HashSet<String> LIVE =
            new java.util.HashSet<String>();
    private static final long WATCHDOG_MS = 300000;
    private static final Runnable WATCHDOG = new Runnable() {
        @Override public void run() { watchdogRelease(); }
    };

    /**
     * (Re)arm the release timers to match the in-flight set: while
     * utterances are in flight only the watchdog runs; once none
     * remain, the normal 5 s tail release applies. Callers hold the
     * class lock.
     */
    // v1.94: a spoken SET (one reply, however many sentence
    // utterances) holds focus across its inter-sentence gaps. The
    // 5 s tail used to start whenever the in-flight set emptied —
    // which happens between sentences of a live-streamed reply —
    // so the route cooled mid-reply and the next sentence's head
    // re-paid the wake. While a set is open, emptying the queue
    // arms a longer SET_TAIL release instead; a new utterance
    // inside the tail cancels it via rearmTimers as usual.
    private static boolean setOpen = false;
    private static final long SET_TAIL_MS = 20000;

    private static void rearmTimers() {
        HANDLER.removeCallbacks(RELEASE);
        HANDLER.removeCallbacks(WATCHDOG);
        if (!LIVE.isEmpty()) {
            HANDLER.postDelayed(WATCHDOG, WATCHDOG_MS);
        } else if (setOpen) {
            setOpen = false;
            HANDLER.postDelayed(RELEASE, SET_TAIL_MS);
        } else {
            HANDLER.postDelayed(RELEASE, 5000);
        }
    }

    /** v1.50: an utterance was successfully queued to the engine. */
    public static synchronized void utteranceQueued(String id, boolean flush) {
        utteranceQueued(id, flush, false);
    }

    /** v1.94: setStart marks the first utterance of a spoken set —
     *  the set then holds focus across its sentence gaps (above). */
    public static synchronized void utteranceQueued(String id, boolean flush,
            boolean setStart) {
        if (id == null) return;
        if (flush) LIVE.clear();
        if (setStart) setOpen = true;
        LIVE.add(id);
        rearmTimers();
    }

    /** v1.50: an utterance finished (done, error, or stopped). */
    public static synchronized void utteranceFinished(String id) {
        if (id != null) LIVE.remove(id);
        rearmTimers();
    }

    /** v2.06: utterances are queued to the engine and not yet
     *  finished — the speech queue's busy test (with
     *  SpeechState.speaking for playback itself). */
    public static synchronized boolean hasLiveUtterances() {
        return !LIVE.isEmpty();
    }

    private static synchronized void watchdogRelease() {
        if (!held && LIVE.isEmpty()) return;
        LIVE.clear();
        setOpen = false;
        LogStore.appendLine("SpeechFocus: watchdog release"
                + " (utterance completion never arrived)");
        // v1.52: the same missing completion strands the shared
        // speech counter behind the mic-drop gate — heal it here
        // too, on the same proof.
        SpeechState.reset();
        releaseNow();
    }

    /** True while focus is currently held (recent speech) — v1.40. */
    static synchronized boolean isHeld() {
        return held;
    }

    public static synchronized void hold(android.content.Context ctx) {
        // v1.49: hold/release transitions are logged (via LogStore)
        // so a future log can line focus timing up against speech
        // and settle whether a mid-reply pause straddles a release.
        boolean wasHeld = held;
        boolean released = false;
        HANDLER.removeCallbacks(RELEASE);
        if (ctx != null) appCtx = ctx.getApplicationContext();
        // v1.38: under car mode, claim full transient focus — a duck
        // request may be rendered quietly under AA arbitration, while
        // transient gain matches how voice prompts claim the channel.
        boolean car = carMode(ctx);
        if (held && car == lastGain) {
            rearmTimers();
            return;
        }
        if (held) { releaseNow(); released = true; }
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    ctx.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) return;
            int focusKind = car
                    ? android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                    : android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;
            int result;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                if (car) {
                    if (gainRequest == null) {
                        gainRequest = new android.media.AudioFocusRequest.Builder(
                                android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                                .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                        .build())
                                .setOnAudioFocusChangeListener(LISTENER)
                                .build();
                    }
                    result = am.requestAudioFocus(gainRequest);
                } else {
                    if (request == null) {
                        request = new android.media.AudioFocusRequest.Builder(
                                android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                                .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                        .build())
                                .setOnAudioFocusChangeListener(LISTENER)
                                .build();
                    }
                    result = am.requestAudioFocus(request);
                }
            } else {
                result = am.requestAudioFocus(LISTENER,
                        android.media.AudioManager.STREAM_MUSIC, focusKind);
            }
            held = result == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            lastGain = car;
        } catch (Exception e) {
            // Best effort — speech still plays without focus.
        }
        if (held && (!wasHeld || released)) {
            LogStore.appendLine("SpeechFocus: hold acquired (car=" + car
                    + ", kind=" + (car ? "GAIN_TRANSIENT" : "MAY_DUCK") + ")");
        } else if (!held && !wasHeld) {
            LogStore.appendLine("SpeechFocus: hold NOT granted (car=" + car + ")");
        }
        rearmTimers();
    }

    private static synchronized void releaseNow() {
        LIVE.clear();
        HANDLER.removeCallbacks(WATCHDOG);
        if (!held) return;
        held = false;
        lastGain = false;
        LogStore.appendLine("SpeechFocus: released");
        try {
            android.media.AudioManager am = null;
            if (appCtx != null) {
                am = (android.media.AudioManager)
                        appCtx.getSystemService(android.content.Context.AUDIO_SERVICE);
            }
            if (am == null) return;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                if (request != null) am.abandonAudioFocusRequest(request);
                if (gainRequest != null) am.abandonAudioFocusRequest(gainRequest);
            } else {
                am.abandonAudioFocus(LISTENER);
            }
        } catch (Exception e) {
            // Focus release is best effort.
        }
    }
}
