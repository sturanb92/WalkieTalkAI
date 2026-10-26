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
    public static java.util.List<String> splitSentences(String text) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (text == null) return out;
        String t = text;
        java.util.List<String> raw = new java.util.ArrayList<>();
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
            if (!chunk.isEmpty()) raw.add(chunk);
            int next = end + 1;
            while (next < t.length() && t.charAt(next) == ' ') next++;
            i = next;
        }
        String tail = t.substring(Math.min(i, t.length())).trim();
        if (!tail.isEmpty()) raw.add(tail);
        StringBuilder cur = new StringBuilder();
        for (String s : raw) {
            if (cur.length() > 0) cur.append(' ');
            cur.append(s);
            if (cur.length() >= 8) {
                out.add(cur.toString());
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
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
                return "chosen voice not exposed by engine: " + chosenName;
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
