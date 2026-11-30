package com.stuart.walkietalkie;

/** The one walkie-marker grammar plus the fragment hold for markers split across stream chunks. */
final class MarkerScan {

    static final java.util.regex.Pattern PATTERN =
            java.util.regex.Pattern.compile(
                    "\\[\\[walkie:(phrase|say|sfx|bank_add|bank_remove)=([^\\]]+)\\]\\]");

    private static final String HEAD = "[[walkie:";
    private static final int MAX_FRAGMENT = 160;

    /** Index of the last plausible unterminated marker start, or -1. */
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
