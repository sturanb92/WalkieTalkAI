package com.stuart.walkietalkie;

/** Transient MAY_DUCK focus while speaking wakes the route; released 5 s after the last utterance finishes (watchdog backstop). */
public class SpeechFocus {

    private static android.media.AudioFocusRequest request;
    private static android.media.AudioFocusRequest gainRequest;
    private static boolean held = false;
    private static boolean lastGain = false;

    /** True in Android Auto car mode. */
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
                    // We only request focus to wake the route; nothing to do.
                }
            };
    private static final android.os.Handler HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static android.content.Context appCtx;
    private static final Runnable RELEASE = new Runnable() {
        @Override public void run() { releaseNow(); }
    };
    // IDs of utterances queued to the engine and not yet
    // finished (onDone/onError/onStop). Focus stays held while this
    // is non-empty; see the class comment.
    private static final java.util.HashSet<String> LIVE =
            new java.util.HashSet<String>();
    private static final long WATCHDOG_MS = 300000;
    private static final Runnable WATCHDOG = new Runnable() {
        @Override public void run() { watchdogRelease(); }
    };

    /** An open spoken set holds focus across sentence gaps with a longer tail. */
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

    /** An utterance was successfully queued to the engine. */
    public static synchronized void utteranceQueued(String id, boolean flush) {
        utteranceQueued(id, flush, false);
    }

    /** SetStart marks the first utterance of a spoken set —
     *  the set then holds focus across its sentence gaps (above). */
    public static synchronized void utteranceQueued(String id, boolean flush,
            boolean setStart) {
        if (id == null) return;
        if (flush) LIVE.clear();
        if (setStart) setOpen = true;
        LIVE.add(id);
        rearmTimers();
    }

    /** An utterance finished (done, error, or stopped). */
    public static synchronized void utteranceFinished(String id) {
        if (id != null) LIVE.remove(id);
        rearmTimers();
    }

    /** Utterances are queued to the engine and not yet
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
        // The same missing completion strands the shared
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
        // Hold/release transitions are logged (via LogStore)
        // so a future log can line focus timing up against speech
        // and settle whether a mid-reply pause straddles a release.
        boolean wasHeld = held;
        boolean released = false;
        HANDLER.removeCallbacks(RELEASE);
        if (ctx != null) appCtx = ctx.getApplicationContext();
        // Under car mode, claim full transient focus — a duck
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
