package com.stuart.walkietalkie;

import android.content.Context;
import android.content.Intent;
import android.provider.AlarmClock;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v1.82 (assistant capability #4): spoken commands the phone
 * handles itself, with no chat round-trip — a timer, an alarm,
 * a speech-mode switch, a phrase from the bank. Matching is
 * deliberately narrow: anything that doesn't clearly match
 * returns null and the words fall through to a normal chat
 * turn, so nothing he says ever gets swallowed by a guess.
 */
final class QuickActions {

    /** The session's voice for phrase actions. */
    interface Speaker {
        void speak(String text, String sfx);
    }

    private static final Pattern DURATION =
            Pattern.compile("(\\d+)\\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\b");
    private static final Pattern CLOCK_TIME =
            Pattern.compile("(\\d{1,2})(?::([0-5]\\d))?\\s*(am|pm)?\\b");

    /** A confirmed action, in the plate's grammar: the deed
     *  as the state word, name + state as the line beneath. */
    static final class Result {
        final String word;
        final String line;
        Result(String w, String l) { word = w; line = l; }
    }

    /** Run the command if the utterance clearly is one.
     *  Returns the confirmation, or null to fall through
     *  to chat. */
    static Result tryRun(Context ctx, String raw, Speaker speaker) {
        if (raw == null) return null;
        String text = raw.trim();
        String lower = text.toLowerCase(java.util.Locale.US);
        if (lower.isEmpty()) return null;
        try {
            if (lower.contains("timer")) return setTimer(ctx, lower);
            if (lower.contains("alarm") || lower.contains("wake me")) {
                return setAlarm(ctx, lower);
            }
            if (lower.contains("firehose")) return setMode(ctx, 0, "Firehose");
            if (lower.contains("phrase")) return setMode(ctx, 1, "Phrases");
            if (lower.contains("shut up") || lower.contains("shutup")) {
                return setMode(ctx, 2, "Shut up");
            }
            if (lower.startsWith("say ")) {
                String want = text.substring(4).trim();
                PhraseBank.Entry e = PhraseBank.find(ctx, want);
                if (e != null) {
                    if (speaker != null) speaker.speak(e.text, e.sfx);
                    return new Result("SAID",
                            e.text != null && !e.text.isEmpty() ? e.text : want);
                }
            }
        } catch (Exception ignored) {
            // A failed action must never eat the utterance —
            // falling through to chat keeps his words alive.
            return null;
        }
        return null;
    }

    private static Result setTimer(Context ctx, String lower) {
        int seconds = 0;
        Matcher m = DURATION.matcher(lower);
        while (m.find()) {
            int n = Integer.parseInt(m.group(1));
            String unit = m.group(2);
            if (unit.startsWith("h")) seconds += n * 3600;
            else if (unit.startsWith("m")) seconds += n * 60;
            else seconds += n;
        }
        if (seconds <= 0) {
            // "timer for 10" with no unit — minutes, the
            // kitchen convention.
            Matcher bare = Pattern.compile("(\\d+)").matcher(lower);
            if (bare.find()) seconds = Integer.parseInt(bare.group(1)) * 60;
        }
        if (seconds <= 0) return null;
        Intent i = new Intent(AlarmClock.ACTION_SET_TIMER);
        i.putExtra(AlarmClock.EXTRA_LENGTH, seconds);
        i.putExtra(AlarmClock.EXTRA_SKIP_UI, true);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
        return new Result("TIMER SET", humanDuration(seconds) + " · running");
    }

    private static Result setAlarm(Context ctx, String lower) {
        Matcher m = CLOCK_TIME.matcher(lower.replaceFirst(".*?(alarm|wake me)", ""));
        if (!m.find()) return null;
        int hour = Integer.parseInt(m.group(1));
        int minute = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
        String ap = m.group(3);
        if (ap != null) {
            if (ap.equals("pm") && hour < 12) hour += 12;
            if (ap.equals("am") && hour == 12) hour = 0;
        }
        if (hour > 23) return null;
        Intent i = new Intent(AlarmClock.ACTION_SET_ALARM);
        i.putExtra(AlarmClock.EXTRA_HOUR, hour);
        i.putExtra(AlarmClock.EXTRA_MINUTES, minute);
        i.putExtra(AlarmClock.EXTRA_SKIP_UI, true);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
        int h12 = hour % 12 == 0 ? 12 : hour % 12;
        return new Result("ALARM SET", h12 + ":" + (minute < 10 ? "0" : "")
                + minute + (hour < 12 ? " AM" : " PM") + " · set");
    }

    private static Result setMode(Context ctx, int mode, String name) {
        // Same prefs file + key MainActivity reads live in
        // speechMode(); its tray cell catches up on next resume.
        android.content.SharedPreferences p = ctx.getSharedPreferences(
                "walkie", Context.MODE_PRIVATE);
        int old = p.getInt("speech_mode", MainActivity.MODE_PHRASES);
        p.edit().putInt("speech_mode", mode).apply();
        // v2.22: every mode change logs with its source — this
        // path (a spoken / typed quick action) used to be silent.
        // v2.25 (delta A): old -> new, like the other writers.
        LogStore.appendLine("Quick action: speech mode set to "
                + MainActivity.modeName(mode) + " (was "
                + MainActivity.modeName(old) + ").");
        return new Result("MODE SET", name);
    }

    private static String humanDuration(int seconds) {
        if (seconds % 3600 == 0) return (seconds / 3600) + " h";
        if (seconds % 60 == 0) return (seconds / 60) + " min";
        if (seconds >= 3600) {
            return (seconds / 3600) + " h " + ((seconds % 3600) / 60) + " min";
        }
        if (seconds >= 60) {
            return (seconds / 60) + " min " + (seconds % 60) + " sec";
        }
        return seconds + " sec";
    }
}
