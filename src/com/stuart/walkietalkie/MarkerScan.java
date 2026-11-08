package com.stuart.walkietalkie;

/**
 * v2.06: the ONE walkie-marker grammar, shared by LinkClient and
 * MainActivity (they used to keep private copies "in sync" by
 * comment), plus the partial-fragment hold from the 2026-11-04
 * design note.
 *
 * Replies stream in chunks; a [[walkie:…]] marker can straddle a
 * chunk boundary (chunk N ends "…[[walkie:phr", chunk N+1 starts
 * "ase=gig]]"). A scan that runs before the closing chunk arrives
 * sees no marker at all, and the fragment's first half can be
 * spoken or stripped as prose. The hold: on any non-final scan,
 * text from a plausible unterminated marker start is held back;
 * on the next segment the reassembled text is scanned whole. A
 * fragment still unterminated at completion is logged and dropped
 * — never spoken raw, never shown raw.
 */
final class MarkerScan {

    static final java.util.regex.Pattern PATTERN =
            java.util.regex.Pattern.compile(
                    "\\[\\[walkie:(phrase|say|sfx|bank_add|bank_remove)=([^\\]]+)\\]\\]");

    private static final String HEAD = "[[walkie:";
    private static final int MAX_FRAGMENT = 160;

    /**
     * Index of the last "[[" in s whose tail is a plausible
     * unterminated marker prefix, or -1. Plausible means: no "]]"
     * follows it, the tail is short, and it is either a prefix of
     * "[[walkie:" or "[[walkie:" + a partial/whole verb ([a-z_]*)
     * with an optional "=…" argument containing no ']'.
     */
    static int fragmentStart(CharSequence s) {
        if (s == null) return -1;
        int idx = -1;
        for (int i = s.length() - 2; i >= 0; i--) {
            if (s.charAt(i) == '[' && s.charAt(i + 1) == '[') { idx = i; break; }
        }
        if (idx < 0) return -1;
        CharSequence tail = s.subSequence(idx, s.length());
        if (tail.length() > MAX_FRAGMENT) return -1;
        String t = tail.toString();
        if (t.contains("]]")) return -1;
        if (HEAD.startsWith(t)) return idx;
        if (t.startsWith(HEAD)) {
            String rest = t.substring(HEAD.length());
            return rest.matches("[a-z_]{0,12}(=[^\\]]*)?") ? idx : -1;
        }
        return -1;
    }

    /** The text with an unterminated marker tail cut, if one is
     *  present; otherwise the text unchanged. */
    static String stripUnterminated(String text) {
        if (text == null) return null;
        int fs = fragmentStart(text);
        return fs >= 0 ? text.substring(0, fs) : text;
    }
}
