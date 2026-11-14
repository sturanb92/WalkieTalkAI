package com.stuart.walkietalkie;

/**
 * Cleans a chat reply for text-to-speech (v1.13). My replies contain
 * markdown — emphasis asterisks, bullet markers, links — which TTS
 * engines stumble over, flattening the prosody. This strips the
 * markup while keeping the words, so any engine sounds more natural.
 * Applied ONLY at speak time: the stored/displayed reply text is
 * untouched. Pure local string work on sentence-sized chunks; it
 * adds no buffering and does not change speech rate or pitch.
 */
public class SpeechText {

    public static String clean(String text) {
        if (text == null) return null;
        String s = text;
        // v2.09 (Stuart, 2026-11-10): machine tokens are never
        // speech. Replies can carry bracketed control spans — the
        // options-widget token [[hatch_widget:widget-<uuid>]] was
        // read aloud as random-sounding values because cleanup had
        // no rule for it. Strip every [[...]] span, an unterminated
        // trailing span (a token straddling a stream chunk), and an
        // orphan "]]" left when a chunk split a token in two.
        s = s.replaceAll("\\[\\[[^\\]]*\\]\\]", " ");
        s = s.replaceAll("\\[\\[[^\\]]*$", " ");
        s = s.replace("]]", " ");
        // Markdown links: [label](url) -> label
        s = s.replaceAll("\\[([^\\]]+)\\]\\([^)]*\\)", "$1");
        // Bare URLs are unpronounceable; drop them.
        s = s.replaceAll("https?://\\S+", "");
        // Emphasis / code markers: **bold**, *italic*, `code`
        s = s.replace("**", "");
        s = s.replace("*", "");
        s = s.replace("`", "");
        // Line-leading structure: headings, blockquotes, bullets
        s = s.replaceAll("(?m)^\\s*#{1,6}\\s+", "");
        s = s.replaceAll("(?m)^\\s*>\\s?", "");
        s = s.replaceAll("(?m)^\\s*[\\-•]\\s+", "");
        // Emoji and pictographs (engines spell them out or choke)
        s = stripEmoji(s);
        // Newlines become spaces; collapse runs of whitespace.
        s = s.replaceAll("\\s+", " ").trim();
        // v1.96 (Stuart): the bound engine parks on a colon — a
        // clause-break pause far longer than a comma's. Soften
        // ": " to ", " in SPEECH text only (display text never
        // passes through here); colons with no following space
        // ("17:45") are untouched.
        s = s.replace(": ", ", ");
        return s;
    }

    /**
     * Split complete text into sentence-sized chunks for speaking (v1.48).
     * Same boundary rule as LinkClient's live drain: a sentence ends at
     * . ! ? or a newline followed by whitespace/end. Fragments under 8
     * chars merge with what follows, so abbreviations and one-word
     * sentences don't become staccato single-word utterances; the
     * unterminated tail is always emitted. External/side replies used
     * to speak as one utterance, so the engine's own pauses at
     * sentence ends could stretch long, and a mid-utterance pause
     * could re-cold the route and eat the next sentence's head.
     * Separate utterances queue back-to-back with short gaps instead,
     * and each sentence gets its own warmth/sacrifice check.
     */
    /** v1.97: an utterance that ends a paragraph absorbs the next
     *  one while it stays under this cap, so a paragraph break
     *  doesn't pay a fresh synthesis startup when the text either
     *  side of the break is short. LinkClient's live drain mirrors
     *  the same cap — keep the two in sync. */
    static final int PARAGRAPH_MERGE_CAP = 160;

    public static java.util.List<String> splitSentences(String text) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (text == null) return out;
        String t = text;
        java.util.List<String> raw = new java.util.ArrayList<>();
        java.util.List<Boolean> rawPara = new java.util.ArrayList<>();
        int i = 0;
        while (true) {
            int end = -1;
            for (int j = i; j < t.length(); j++) {
                char c = t.charAt(j);
                if (c == '.' || c == '!' || c == '?' || c == '\n') {
                    if (j + 1 >= t.length() || t.charAt(j + 1) == ' ' || t.charAt(j + 1) == '\n') {
                        end = j;
                        break;
                    }
                }
            }
            if (end < 0) break;
            String chunk = t.substring(i, end + 1).trim();
            if (!chunk.isEmpty()) {
                raw.add(chunk);
                // Paragraph-final: the break itself was a newline,
                // or a newline follows in the gap before more text.
                boolean para = t.charAt(end) == '\n';
                if (!para) {
                    int g = end + 1;
                    while (g < t.length() && t.charAt(g) == ' ') g++;
                    para = g < t.length() && t.charAt(g) == '\n';
                }
                rawPara.add(para);
            }
            int next = end + 1;
            while (next < t.length() && t.charAt(next) == ' ') next++;
            i = next;
        }
        String tail = t.substring(Math.min(i, t.length())).trim();
        if (!tail.isEmpty()) { raw.add(tail); rawPara.add(false); }
        // Merge pass 1 (v1.48): fragments under 8 chars join
        // forward; an emitted utterance keeps the paragraph flag
        // of its LAST fragment.
        java.util.List<Boolean> outPara = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean curPara = false;
        for (int k = 0; k < raw.size(); k++) {
            if (cur.length() > 0) cur.append(' ');
            cur.append(raw.get(k));
            curPara = rawPara.get(k);
            if (cur.length() >= 8) {
                out.add(cur.toString());
                outPara.add(curPara);
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) { out.add(cur.toString()); outPara.add(curPara); }
        // Merge pass 2 (v1.97): a paragraph-final utterance
        // absorbs the next utterance while under the cap — the
        // paragraph join then happens inside one synthesis
        // instead of paying a fresh startup at the break.
        return absorbParagraphs(out, outPara);
    }

    /** The paragraph absorb pass, shared by splitSentences and
     *  LinkClient's drain (v1.98: the drain's FINAL pass needs it
     *  too — short replies are held whole under the 350-char
     *  marker rule and cut entirely in the final drain, where the
     *  v1.97 hold could never join them). An utterance flagged
     *  paragraph-final absorbs the next while under the cap. */
    public static java.util.List<String> absorbParagraphs(
            java.util.List<String> chunks, java.util.List<Boolean> paraFlags) {
        java.util.List<String> merged = new java.util.ArrayList<>();
        for (int k = 0; k < chunks.size(); k++) {
            String u = chunks.get(k);
            boolean para = paraFlags.get(k);
            while (para && u.length() < PARAGRAPH_MERGE_CAP && k + 1 < chunks.size()) {
                k++;
                u = u + " " + chunks.get(k);
                para = paraFlags.get(k);
            }
            merged.add(u);
        }
        return merged;
    }

    /**
     * Sets the engine's language to the one chosen on Android's
     * Text-to-speech settings screen (secure key tts_default_locale),
     * falling back to plain English. Without an explicit language,
     * requests carry the device locale (en-CA / en-US) and SherpaTTS
     * answers with a different voice model than the one configured
     * in its app — the settings screen's Play button uses the
     * configured language, which is why it can sound like a
     * completely different voice. Returns a note for logging.
     */
    public static String applySystemLanguage(android.content.Context ctx,
            android.speech.tts.TextToSpeech engine) {
        try {
            String sec = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), "tts_default_locale");
            java.util.Locale loc = null;
            if (sec != null && !sec.trim().isEmpty()) {
                String[] parts = sec.trim().split("[-_]");
                loc = parts.length > 1
                        ? new java.util.Locale(parts[0], parts[1])
                        : new java.util.Locale(parts[0]);
            }
            if (loc == null) loc = java.util.Locale.ENGLISH;
            int res = engine.setLanguage(loc);
            return loc + " (result " + res + ")";
        } catch (Exception e) {
            return "unavailable: " + e.getMessage();
        }
    }

    /**
     * Pins the engine's voice: the voice explicitly chosen in the
     * walkie's settings if one is saved, otherwise the engine's own
     * default voice. The system TTS screen's Play button speaks with
     * the engine's default voice, while bare language matching made
     * SherpaTTS serve a different model — so pin the voice itself.
     * Returns a note for logging.
     */
    public static String applyVoice(android.content.Context ctx,
            android.speech.tts.TextToSpeech engine, String chosenName) {
        try {
            if (chosenName != null && !chosenName.isEmpty()
                    && engine.getVoices() != null) {
                for (android.speech.tts.Voice v : engine.getVoices()) {
                    if (chosenName.equals(v.getName())) {
                        // Pin the voice AND its exact language: some
                        // engines key the model off the request locale.
                        try { engine.setLanguage(v.getLocale()); }
                        catch (Exception e) { /* voice pin still applies */ }
                        int r = engine.setVoice(v);
                        return "voice=" + v.getName() + " (set " + r + ")";
                    }
                }
                // v1.99: a pinned voice the bound engine doesn't
                // expose (engine changed, voice pack removed) must
                // fall back to the engine's default OUT LOUD in the
                // log — never silently keep whatever voice a previous
                // chat left on the shared instance.
                android.speech.tts.Voice fb = engine.getDefaultVoice();
                if (fb != null) {
                    try { engine.setLanguage(fb.getLocale()); }
                    catch (Exception e) { /* fallback still applies */ }
                    int r = engine.setVoice(fb);
                    return "chosen voice not exposed by engine: " + chosenName
                            + " — fell back to default voice=" + fb.getName()
                            + " (set " + r + ")";
                }
                return "chosen voice not exposed by engine: " + chosenName
                        + " — and the engine reports no default voice";
            }
            android.speech.tts.Voice def = engine.getDefaultVoice();
            if (def != null) {
                int r = engine.setVoice(def);
                return "default voice=" + def.getName() + " (set " + r + ")";
            }
            return "engine reports no default voice";
        } catch (Exception e) {
            return "voice unavailable: " + e.getMessage();
        }
    }

    /**
     * v1.99: display family for a voice name, or "" when the name
     * carries no known family. Marmalade names its voices
     * "<family>-direct-<ver>:<speaker>" (kokoro-direct-v1_0:af_sarah);
     * other engines' names pass through unfamilied.
     */
    public static String voiceFamily(String name) {
        if (name == null) return "";
        int colon = name.indexOf(':');
        if (colon <= 0) return "";
        String head = name.substring(0, colon);
        if (head.startsWith("kokoro")) return "Kokoro";
        if (head.startsWith("pocket")) return "Pocket";
        if (head.startsWith("kitten")) return "Kitten";
        return "";
    }

    /**
     * v1.99: the human label for a voice name — "af_sarah" becomes
     * "Sarah", "am_echo" becomes "Echo", Kitten's plain "Bella" stays
     * "Bella". Names outside the Marmalade pattern are returned
     * unchanged, so Google/Samsung catalogs are never mangled.
     */
    public static String prettyVoice(String name) {
        if (name == null) return "";
        if (voiceFamily(name).isEmpty()) return name;
        String tail = name.substring(name.indexOf(':') + 1);
        // Strip the two-letter speaker code (af_/am_/bf_/bm_/…).
        if (tail.length() > 3 && tail.charAt(2) == '_'
                && Character.isLetter(tail.charAt(0))
                && Character.isLetter(tail.charAt(1))) {
            tail = tail.substring(3);
        }
        if (tail.isEmpty()) return name;
        return Character.toUpperCase(tail.charAt(0)) + tail.substring(1);
    }

    /** v1.99: sort key that groups a picker list by family, then name. */
    public static String voiceSortKey(String name) {
        String fam = voiceFamily(name);
        return (fam.isEmpty() ? "zzz" : fam) + "|" + prettyVoice(name);
    }

    /** Name + locale of every voice the engine exposes. */
    public static java.util.List<String[]> voiceList(
            android.speech.tts.TextToSpeech engine) {
        java.util.List<String[]> out = new java.util.ArrayList<String[]>();
        try {
            if (engine.getVoices() != null) {
                for (android.speech.tts.Voice v : engine.getVoices()) {
                    out.add(new String[]{ v.getName(),
                            String.valueOf(v.getLocale()) });
                }
            }
        } catch (Exception e) { /* return what we have */ }
        return out;
    }

    /**
     * Creates a TextToSpeech bound to an explicit engine package
     * (null/empty = let Android resolve the default). Default
     * resolution proved unreliable on Stuart's phone: plain clients
     * landed on Google's engine while the system TTS screen showed
     * SherpaTTS as preferred — so the walkie binds its chosen
     * engine by package name.
     */
    public static android.speech.tts.TextToSpeech create(
            android.content.Context ctx,
            android.speech.tts.TextToSpeech.OnInitListener listener,
            String enginePkg) {
        if (enginePkg != null && !enginePkg.isEmpty()) {
            return new android.speech.tts.TextToSpeech(ctx, listener, enginePkg);
        }
        return new android.speech.tts.TextToSpeech(ctx, listener);
    }

    /** Package name + display label of every installed TTS engine. */
    public static java.util.List<String[]> engineList(
            android.speech.tts.TextToSpeech engine) {
        java.util.List<String[]> out = new java.util.ArrayList<String[]>();
        try {
            if (engine.getEngines() != null) {
                for (android.speech.tts.TextToSpeech.EngineInfo e
                        : engine.getEngines()) {
                    out.add(new String[]{ e.name, e.label });
                }
            }
        } catch (Exception e) { /* return what we have */ }
        return out;
    }

    private static String stripEmoji(String s) {
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            if (!isEmoji(cp)) {
                out.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        return out.toString();
    }

    private static boolean isEmoji(int cp) {
        return (cp >= 0x1F300 && cp <= 0x1FAFF)   // pictographs, emoticons, symbols
                || (cp >= 0x2600 && cp <= 0x27BF) // misc symbols + dingbats
                || cp == 0xFE0F                   // variation selector
                || cp == 0x200D;                 // zero-width joiner
    }
}
