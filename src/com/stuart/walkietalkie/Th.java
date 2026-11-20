package com.stuart.walkietalkie;

import android.content.SharedPreferences;

/**
 * v2.14: the theme table — Palette's ruling of 2026-11-17
 * (walkie-mockups/WALKIE-V214-THEME-GLYPH-CONSOLE-RULING).
 * Six themes, five roles each: background, card, text, accent,
 * hero (the Talk/widget primary fill). Blue is the DEFAULT
 * (Stuart's ruling: the more casual colour; it applies wherever
 * the theme was never chosen). The loud highlight #FFB340 is a
 * state, not a theme value, and never changes per theme.
 * Dim = text at 55%; accent40 = accent at 40% (Palette: dim
 * states need no new token).
 */
final class Th {
    static final String[] NAMES = {
            "Blue", "Purple", "Teal", "Green", "Red", "Graphite" };
    // { background, card, text, accent, hero } per theme.
    private static final int[][] V = {
            { 0xFF0D1622, 0xFF1C2A3E, 0xFFE9F0F8, 0xFF93C5FD, 0xFF2563EB }, // Blue
            { 0xFF17122B, 0xFF2A2438, 0xFFEDE7F6, 0xFFCBBDEE, 0xFF7C3AED }, // Purple
            { 0xFF0B1B1E, 0xFF14313A, 0xFFE6F4F2, 0xFF7FE7D2, 0xFF0E7C86 }, // Teal
            { 0xFF0F1A12, 0xFF1E2E23, 0xFFEAF4EA, 0xFFA3E5B8, 0xFF2E7D46 }, // Green
            { 0xFF1A0F14, 0xFF2C1822, 0xFFF9EDEF, 0xFFF5A3B0, 0xFFB23A48 }, // Red
            { 0xFF101215, 0xFF23262B, 0xFFECEFF3, 0xFFB9C4D0, 0xFF5B6470 }, // Graphite
    };
    static final int LOUD = 0xFFFFB340;
    static final int LOUD_INK = 0xFF2A1E05;

    static int idx = 0;
    static int bg, card, text, accent, hero, dim, accent40, accent53;

    static void load(SharedPreferences prefs) {
        String name = prefs != null
                ? prefs.getString("app_theme", "Blue") : "Blue";
        idx = 0;
        for (int i = 0; i < NAMES.length; i++) {
            if (NAMES[i].equals(name)) { idx = i; break; }
        }
        bg = V[idx][0];
        card = V[idx][1];
        text = V[idx][2];
        accent = V[idx][3];
        hero = V[idx][4];
        dim = (text & 0x00FFFFFF) | 0x8C000000;
        accent40 = (accent & 0x00FFFFFF) | 0x66000000;
        accent53 = (accent & 0x00FFFFFF) | 0x88000000;
    }

    static String name() { return NAMES[idx]; }

    /** Blend two colours: t is the share of b. */
    static int mix(int a, int b, float t) {
        int r = (int) (((a >> 16) & 0xFF) * (1 - t) + ((b >> 16) & 0xFF) * t);
        int g = (int) (((a >> 8) & 0xFF) * (1 - t) + ((b >> 8) & 0xFF) * t);
        int bl = (int) ((a & 0xFF) * (1 - t) + (b & 0xFF) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    /** Presence-field gradient, READY/WORKING state. Purple keeps
     *  its original art exactly; other themes derive from their
     *  roles by the same relationships. */
    static int[] fieldReady() {
        if (idx == 1) return new int[]{0xFF3B2470, 0xFF1B1136, 0xFF0D0820};
        return new int[]{ mix(hero, bg, 0.45f), mix(bg, card, 0.35f),
                mix(bg, 0xFF000000, 0.35f) };
    }

    /** Presence-field gradient, SPEAKING state (brighter). */
    static int[] fieldSpeaking() {
        if (idx == 1) return new int[]{0xFF5B34A0, 0xFF2A1450, 0xFF150A28};
        return new int[]{ mix(hero, bg, 0.25f), mix(bg, card, 0.55f),
                mix(bg, 0xFF000000, 0.35f) };
    }

    /** The mic core / Talk-bar gradient pair. Purple keeps its
     *  original art exactly; other themes derive from the hero. */
    static int[] corePair() {
        if (idx == 1) return new int[]{0xFF9B5DE5, 0xFF5E2B97};
        return new int[]{ mix(hero, 0xFFFFFFFF, 0.18f), hero };
    }

    /** The same pair, pressed. */
    static int[] corePairPressed() {
        if (idx == 1) return new int[]{0xFF7E57C2, 0xFF4527A0};
        return new int[]{ mix(hero, 0xFFFFFFFF, 0.28f),
                mix(hero, 0xFF000000, 0.18f) };
    }

    /** The mic core while speaking. */
    static int speakCore() {
        if (idx == 1) return 0xFF7B4BD6;
        return mix(hero, 0xFFFFFFFF, 0.10f);
    }

    /** The Talk bar's light stroke. */
    static int softStroke() {
        if (idx == 1) return 0xFFD1C4E9;
        return accent;
    }

    /** Resource suffix for per-theme drawable variants ("blue"). */
    static String suffix() { return NAMES[idx].toLowerCase(java.util.Locale.US); }
}
