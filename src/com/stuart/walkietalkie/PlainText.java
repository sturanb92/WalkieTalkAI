package com.stuart.walkietalkie;

/** Display text as plaintext; storage keeps the raw text. */
final class PlainText {

    static String strip(String s) {
        if (s == null) return "";
        String out = s;
        // [label](url) → label
        out = out.replaceAll("\\[([^\\]]+)\\]\\([^)]*\\)", "$1");
        // ATX headers at line starts
        out = out.replaceAll("(?m)^#{1,6}\\s+", "");
        // **bold** and __bold__
        out = out.replaceAll("\\*\\*(.+?)\\*\\*", "$1");
        out = out.replaceAll("__(.+?)__", "$1");
        // *italic* (not word-internal, so 2*3 survives)
        out = out.replaceAll("(?<![\\w])\\*([^*]+?)\\*(?![\\w])", "$1");
        // `code`
        out = out.replaceAll("`([^`]*)`", "$1");
        // Strays from unbalanced pairs
        out = out.replace("**", "").replace("`", "");
        return out;
    }
}
