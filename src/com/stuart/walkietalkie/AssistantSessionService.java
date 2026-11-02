package com.stuart.walkietalkie;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;

/**
 * Assistant invocation. v1.81 landed the invocation in the app
 * already recording; v1.82 gives the session its own surface
 * when the link is already warm (#2 the plate, #3 screen text,
 * #4 quick actions):
 *
 *  - The plate floats over the foreground app, already
 *    listening (on-device recognition — the words show live).
 *  - A clear quick action (timer / alarm / mode / phrase) runs
 *    locally with no chat round-trip; anything else falls
 *    through as a normal chat text turn.
 *  - If the ask points at the screen, the visible text the
 *    system handed this session rides along with the words.
 *  - The reply text lands on the plate as it arrives (the
 *    app's own machinery still does the speaking); Done — or
 *    standing idle — dismisses back to his app.
 *
 * When the link is cold or recognition is unavailable, the
 * session keeps the v1.81 behaviour: open the app already
 * recording. He is never stranded on a dead plate.
 */
public class AssistantSessionService extends VoiceInteractionSessionService {

    @Override
    public VoiceInteractionSession onNewSession(Bundle args) {
        return new AssistantSession(this);
    }

    static class AssistantSession extends VoiceInteractionSession
            implements RecognitionListener, QuickActions.Speaker {

        // Screen text for THIS invocation (#3), handed over by
        // onHandleAssist; a short freshness window stops one
        // invocation's screen leaking into the next.
        private volatile String screenText = "";
        private volatile long screenTextAt = 0;

        private final Handler ui = new Handler(Looper.getMainLooper());
        private RingView ringView;
        private TextView wordView;
        private TextView bodyView;
        private SpeechRecognizer recognizer;
        private android.speech.tts.TextToSpeech plateTts;
        private boolean plateMode = false;
        private boolean handled = false;
        private boolean listening = false;
        private String lastPartial = "";
        private String replyBaseline = "";
        private int pollTries = 0;
        private Typeface fontWord;
        private Typeface fontText;

        // Amendment G state colours.
        private static final int RING_LISTEN = 0xFFE5484D;
        private static final int RING_THINK = 0xFF7E57C2;
        private static final int RING_SPEAK = 0xFFA78BFA;
        private static final int RING_DONE = 0xFF8FE3B0;
        private static final int RING_ERROR = 0xFFFFB74D;

        AssistantSession(Context context) {
            super(context);
        }

        private int dp(int n) {
            return (int) (n * getContext().getResources()
                    .getDisplayMetrics().density + 0.5f);
        }

        // ---------- the plate (#2, design: Palette Amendment G) ----------
        //
        // A floating chip of the field, bottom-anchored — not a
        // sheet, not a dialog. Three elements only: the 60dp
        // presence ring (state-coloured), the state word in
        // Space Grotesk, and the text beneath capped at 3 lines.
        // One wordless affordance: the drag-handle pill. Tap the
        // plate → the full app; no buttons, no instructions.

        /** The presence ring, shrunk: two state-coloured circles
         *  around the mic glyph. */
        static class RingView extends View {
            private final android.graphics.Paint ringPaint =
                    new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Paint glyphPaint =
                    new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            private int color = RING_LISTEN;

            RingView(Context ctx) {
                super(ctx);
                ringPaint.setStyle(android.graphics.Paint.Style.STROKE);
                glyphPaint.setTextAlign(android.graphics.Paint.Align.CENTER);
            }

            void setColor(int c) {
                color = c;
                invalidate();
            }

            @Override
            protected void onDraw(android.graphics.Canvas canvas) {
                super.onDraw(canvas);
                float w = getWidth(), h = getHeight();
                float cx = w / 2f, cy = h / 2f;
                float r = Math.min(w, h) / 2f - dp(3);
                ringPaint.setColor(color);
                ringPaint.setStrokeWidth(dp(3));
                canvas.drawCircle(cx, cy, r, ringPaint);
                ringPaint.setAlpha(120);
                ringPaint.setStrokeWidth(dp(2));
                canvas.drawCircle(cx, cy, r * 0.76f, ringPaint);
                glyphPaint.setTextSize(dp(20));
                float gy = cy - (glyphPaint.descent() + glyphPaint.ascent()) / 2f;
                canvas.drawText("\uD83C\uDFA4", cx, gy, glyphPaint);
            }

            private float dp(float n) {
                return n * getResources().getDisplayMetrics().density;
            }
        }

        @Override
        public View onCreateContentView() {
            Context ctx = getContext();
            try {
                fontWord = Typeface.createFromAsset(ctx.getAssets(),
                        "fonts/space_grotesk_bold.ttf");
                fontText = Typeface.createFromAsset(ctx.getAssets(),
                        "fonts/manrope_medium.ttf");
            } catch (Exception ignored) {}

            android.widget.FrameLayout wrap = new android.widget.FrameLayout(ctx);
            wrap.setPadding(dp(16), 0, dp(16), dp(24));

            LinearLayout chip = new LinearLayout(ctx);
            chip.setOrientation(LinearLayout.VERTICAL);
            chip.setPadding(dp(16), dp(8), dp(16), dp(14));
            chip.setMinimumHeight(dp(136));
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable(
                            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                            new int[]{0xFF2A2140, 0xFF171126});
            bg.setGradientType(android.graphics.drawable.GradientDrawable.RADIAL_GRADIENT);
            bg.setGradientRadius(dp(220));
            bg.setCornerRadius(dp(24));
            bg.setStroke(dp(1), 0xFF6E5CA8);
            chip.setBackground(bg);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { onChipTap(); }
            });

            View handle = new View(ctx);
            android.graphics.drawable.GradientDrawable handleBg =
                    new android.graphics.drawable.GradientDrawable();
            handleBg.setColor(0x996E5CA8);
            handleBg.setCornerRadius(dp(99));
            handle.setBackground(handleBg);
            LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(
                    dp(36), dp(4));
            handleLp.gravity = Gravity.CENTER_HORIZONTAL;
            handleLp.setMargins(0, dp(2), 0, dp(10));
            handle.setLayoutParams(handleLp);
            chip.addView(handle);

            LinearLayout topRow = new LinearLayout(ctx);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            ringView = new RingView(ctx);
            ringView.setLayoutParams(new LinearLayout.LayoutParams(dp(60), dp(60)));
            topRow.addView(ringView);
            wordView = new TextView(ctx);
            wordView.setText("LISTENING");
            wordView.setTextSize(19);
            wordView.setTextColor(0xFFEDE7F6);
            if (fontWord != null) wordView.setTypeface(fontWord);
            LinearLayout.LayoutParams wordLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            wordLp.setMargins(dp(12), 0, 0, 0);
            wordView.setLayoutParams(wordLp);
            topRow.addView(wordView);
            chip.addView(topRow);

            bodyView = new TextView(ctx);
            bodyView.setTextSize(15);
            bodyView.setTextColor(0xFFF4F0FF);
            if (fontText != null) bodyView.setTypeface(fontText);
            bodyView.setLineSpacing(0, 1.3f);
            bodyView.setMaxLines(3);
            bodyView.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            bodyLp.setMargins(0, dp(8), 0, 0);
            bodyView.setLayoutParams(bodyLp);
            chip.addView(bodyView);

            android.widget.FrameLayout.LayoutParams chipLp =
                    new android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            chipLp.gravity = Gravity.BOTTOM;
            chip.setLayoutParams(chipLp);
            wrap.addView(chip);
            return wrap;
        }

        /** v1.83: the session window took the full screen on
         *  Stuart's Flip, stretching the chip's field over the
         *  app he invoked from ("opaque — not useful"). Pin the
         *  session dialog to the bottom at wrap height, clear
         *  its background and the dim, so the chip floats at
         *  its specced size and his app stays visible above. */
        private void sizeSessionWindow() {
            try {
                android.app.Dialog dlg = getWindow();
                if (dlg == null) return;
                android.view.Window w = dlg.getWindow();
                if (w == null) return;
                w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                        android.graphics.Color.TRANSPARENT));
                w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                android.view.WindowManager.LayoutParams lp = w.getAttributes();
                lp.width = android.view.WindowManager.LayoutParams.MATCH_PARENT;
                lp.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
                lp.gravity = Gravity.BOTTOM;
                w.setAttributes(lp);
                w.setLayout(android.view.WindowManager.LayoutParams.MATCH_PARENT,
                        android.view.WindowManager.LayoutParams.WRAP_CONTENT);
            } catch (Exception ignored) {}
        }

        private void setPlate(String word, int ringColor, String body) {
            if (wordView != null) wordView.setText(word);
            if (ringView != null) ringView.setColor(ringColor);
            if (body != null && bodyView != null) bodyView.setText(body);
        }

        private void setBody(String s) {
            if (bodyView != null) bodyView.setText(s);
        }

        // THINKING breathes (indigo); everything else holds.
        private boolean breathing = false;
        private final Runnable breathTick = new Runnable() {
            private boolean dim = false;
            @Override public void run() {
                if (!breathing || ringView == null) return;
                dim = !dim;
                ringView.setAlpha(dim ? 0.45f : 1f);
                ui.postDelayed(this, 650);
            }
        };

        private void setBreathing(boolean on) {
            breathing = on;
            if (ringView != null) ringView.setAlpha(1f);
            if (on) ui.postDelayed(breathTick, 650);
        }

        // ---------- session lifecycle ----------

        @Override
        public void onShow(Bundle args, int showFlags) {
            super.onShow(args, showFlags);
            sizeSessionWindow();
            handled = false;
            lastPartial = "";
            Context ctx = getContext();
            LinkClient client = LinkHolder.client;
            plateMode = client != null && client.isRegistered()
                    && SpeechRecognizer.isRecognitionAvailable(ctx);
            if (!plateMode) {
                // Cold link / no recognizer: the v1.81 landing.
                openApp(true);
                finish();
                return;
            }
            setBreathing(false);
            setPlate("LISTENING", RING_LISTEN, "");
            ui.postDelayed(new Runnable() {
                @Override public void run() { startListening(); }
            }, 250);
        }

        @Override
        public void onHide() {
            super.onHide();
            ui.removeCallbacksAndMessages(null);
            stopRecognizer();
            screenText = "";
            screenTextAt = 0;
            if (plateTts != null) {
                try { plateTts.stop(); } catch (Exception ignored) {}
            }
        }

        private void openApp(boolean record) {
            try {
                Intent i = new Intent(getContext(), MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                if (record) i.putExtra("assist_record", true);
                getContext().startActivity(i);
            } catch (Exception ignored) {}
        }

        // ---------- screen text (#3) ----------

        @Override
        public void onHandleAssist(AssistState state) {
            super.onHandleAssist(state);
            try {
                if (state != null && state.getAssistStructure() != null) {
                    stashStructure(state.getAssistStructure());
                }
            } catch (Exception ignored) {}
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onHandleAssist(Bundle data,
                android.app.assist.AssistStructure structure,
                android.app.assist.AssistContent content) {
            super.onHandleAssist(data, structure, content);
            try {
                if (structure != null) stashStructure(structure);
            } catch (Exception ignored) {}
        }

        private void stashStructure(android.app.assist.AssistStructure s) {
            StringBuilder sb = new StringBuilder();
            int[] budget = {4800};
            for (int w = 0; w < s.getWindowNodeCount() && budget[0] > 0; w++) {
                walkNode(s.getWindowNodeAt(w).getRootViewNode(), sb, budget, 0);
            }
            String text = sb.toString().trim();
            if (!text.isEmpty()) {
                screenText = text;
                screenTextAt = System.currentTimeMillis();
            }
        }

        private void walkNode(android.app.assist.AssistStructure.ViewNode n,
                StringBuilder sb, int[] budget, int depth) {
            if (n == null || budget[0] <= 0 || depth > 14) return;
            CharSequence t = n.getText() != null
                    ? n.getText() : n.getContentDescription();
            if (t != null) {
                String line = t.toString().trim();
                if (!line.isEmpty()) {
                    if (sb.length() > 0) sb.append('\n');
                    int take = Math.min(line.length(), budget[0]);
                    sb.append(line, 0, take);
                    budget[0] -= take;
                }
            }
            for (int i = 0; i < n.getChildCount() && budget[0] > 0; i++) {
                walkNode(n.getChildAt(i), sb, budget, depth + 1);
            }
        }

        private boolean screenCued(String lower) {
            String[] cues = {"this", "screen", "summarize", "summarise",
                    "page", "article", "error", "look at", "read it",
                    "what's on", "what is on"};
            for (String c : cues) {
                if (lower.contains(c)) return true;
            }
            return false;
        }

        // ---------- recognition (#2/#4 ears) ----------

        private void startListening() {
            if (handled) return;
            try {
                stopRecognizer();
                recognizer = SpeechRecognizer.createSpeechRecognizer(getContext());
                recognizer.setRecognitionListener(this);
                Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
                i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
                recognizer.startListening(i);
                listening = true;
            } catch (Exception e) {
                openApp(true);
                finish();
            }
        }

        /** v1.84 (Stuart): while the plate is listening, a tap
         *  means "I'm done" — stopListening finalizes what it
         *  has and onResults drives the turn from there. At any
         *  other time a tap keeps its meaning: the full app. */
        private void onChipTap() {
            if (listening && recognizer != null) {
                try { recognizer.stopListening(); } catch (Exception ignored) {}
            } else {
                openApp(false);
                finish();
            }
        }

        private void stopRecognizer() {
            if (recognizer != null) {
                try { recognizer.destroy(); } catch (Exception ignored) {}
                recognizer = null;
            }
        }

        @Override public void onReadyForSpeech(Bundle params) {}
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float rmsdB) {}
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onEvent(int eventType, Bundle params) {}

        @Override
        public void onPartialResults(Bundle partialResults) {
            ArrayList<String> r = partialResults != null
                    ? partialResults.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION) : null;
            if (r != null && !r.isEmpty()) {
                lastPartial = r.get(0);
                setBody(lastPartial);
            }
        }

        @Override
        public void onResults(Bundle results) {
            ArrayList<String> r = results != null
                    ? results.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION) : null;
            String said = (r != null && !r.isEmpty())
                    ? r.get(0) : lastPartial;
            if (said == null || said.trim().isEmpty()) {
                openApp(true);
                finish();
                return;
            }
            handleUtterance(said.trim());
        }

        @Override
        public void onError(int error) {
            if (handled) return;
            // Heard something but couldn't finish it: his best
            // words still count. Heard nothing: land in the app
            // recording, the v1.81 way — never stranded.
            if (lastPartial != null && !lastPartial.trim().isEmpty()) {
                handleUtterance(lastPartial.trim());
            } else {
                openApp(true);
                finish();
            }
        }

        // ---------- the turn ----------

        private void handleUtterance(final String said) {
            if (handled) return;
            handled = true;
            listening = false;
            stopRecognizer();
            setBody(said);
            Context ctx = getContext();

            QuickActions.Result confirm = QuickActions.tryRun(ctx, said, this);
            if (confirm != null) {
                setPlate(confirm.word, RING_DONE, confirm.line);
                ui.postDelayed(new Runnable() {
                    @Override public void run() { finish(); }
                }, 2000);
                return;
            }

            String lower = said.toLowerCase(java.util.Locale.US);
            String outgoing = said;
            if (screenCued(lower)
                    && System.currentTimeMillis() - screenTextAt < 180000
                    && screenText != null && !screenText.isEmpty()) {
                outgoing = said + "\n\n[Text from the screen in front of me"
                        + " right now:\n" + screenText + "]";
            }

            SharedPreferences prefs = ctx.getSharedPreferences(
                    "walkie", Context.MODE_PRIVATE);
            replyBaseline = prefs.getString("last_reply_text", "");
            setPlate("THINKING", RING_THINK, said);
            setBreathing(true);
            final String toSend = outgoing;
            new Thread(new Runnable() {
                @Override public void run() {
                    LinkClient client = LinkHolder.client;
                    final String result = client != null
                            ? client.sendChat(toSend) : "link gone";
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (result != null && result.startsWith("HTTP 2")) {
                                pollTries = 0;
                                ui.postDelayed(replyPoll, 900);
                            } else {
                                setBreathing(false);
                                setPlate("NOT DONE", RING_ERROR,
                                        "Not sent — tap the plate for the app");
                            }
                        }
                    });
                }
            }, "plate-send").start();
        }

        /** The reply text lands in prefs (MainActivity saves it
         *  for the widget on every reply) — watch it change. The
         *  SPEAKING is still the app's own machinery's job; the
         *  plate dismisses ~2.5 s after speech ends (Amendment
         *  G), or 2.5 s after landing when the mode stays silent. */
        private final Runnable replyPoll = new Runnable() {
            @Override public void run() {
                SharedPreferences prefs = getContext().getSharedPreferences(
                        "walkie", Context.MODE_PRIVATE);
                String now = prefs.getString("last_reply_text", "");
                if (now != null && !now.isEmpty() && !now.equals(replyBaseline)) {
                    setBreathing(false);
                    boolean speakingNow = SpeechState.speaking;
                    setPlate(speakingNow ? "SPEAKING" : "DONE", RING_SPEAK,
                            PlainText.strip(now));
                    speechEndWatch(System.currentTimeMillis(), speakingNow);
                    return;
                }
                if (++pollTries < 75) {
                    ui.postDelayed(this, 900);
                } else {
                    setBreathing(false);
                    setPlate("THINKING", RING_THINK,
                            "Still going — tap the plate for the app");
                }
            }
        };

        private void speechEndWatch(final long landedAt, final boolean sawSpeech) {
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (SpeechState.speaking) {
                        // Still talking: word follows the voice,
                        // dismiss counts from the end of speech.
                        if (wordView != null) wordView.setText("SPEAKING");
                        speechEndWatch(landedAt, true);
                    } else if (sawSpeech
                            || System.currentTimeMillis() - landedAt > 2500) {
                        ui.postDelayed(new Runnable() {
                            @Override public void run() { finish(); }
                        }, 2500);
                    } else {
                        speechEndWatch(landedAt, false);
                    }
                }
            }, 400);
        }

        // ---------- phrase speech (#4) ----------

        @Override
        public void speak(final String text, final String sfx) {
            if (sfx != null && !sfx.isEmpty()) {
                try { PhraseSounds.play(getContext(), sfx); }
                catch (Exception ignored) {}
            }
            if (text == null || text.isEmpty()) return;
            if (plateTts == null) {
                String engine = getContext().getSharedPreferences(
                        "walkie", Context.MODE_PRIVATE)
                        .getString("tts_engine", "");
                plateTts = new android.speech.tts.TextToSpeech(getContext(),
                        new android.speech.tts.TextToSpeech.OnInitListener() {
                            @Override public void onInit(int status) {
                                if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                                    doSpeak(text);
                                }
                            }
                        }, engine != null && !engine.isEmpty() ? engine : null);
            } else {
                doSpeak(text);
            }
        }

        private void doSpeak(String text) {
            try {
                SpeechState.start();
                plateTts.setOnUtteranceProgressListener(
                        new android.speech.tts.UtteranceProgressListener() {
                            @Override public void onStart(String id) {}
                            @Override public void onDone(String id) {
                                SpeechState.stop();
                            }
                            @Override public void onError(String id) {
                                SpeechState.stop();
                            }
                        });
                plateTts.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH,
                        null, "plate_phrase");
            } catch (Exception ignored) {}
        }
    }
}
