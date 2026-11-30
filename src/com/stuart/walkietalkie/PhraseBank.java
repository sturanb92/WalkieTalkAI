package com.stuart.walkietalkie;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/**
 * v1.72: the phrase bank AS DATA (Stuart, 2026-10-26 00:19 —
 * "the bank is data, not code"). Entries live in SharedPreferences
 * as JSON ({trigger, text, sfx, pierce}) and are read at runtime,
 * so new phrases are added from the Console's PHRASE BANK card
 * without rebuilding the app. On-device TTS renders the text.
 *
 * Trigger protocol (documented in the goal file): the agent ends a
 * chat reply with a marker instead of prose —
 *   [[walkie:phrase=<trigger>]]            speak the entry
 *   [[walkie:phrase=<trigger>|<subject>]]  speak it with a subject
 *   [[walkie:say=<text>]]                  speak arbitrary text
 *   [[walkie:bank_add=<trigger>|<text>]]  add/replace an entry (v1.73)
 *   [[walkie:bank_remove=<trigger>]]      remove an entry (v1.73)
 * A reply carrying a phrase/say marker is a control message: the
 * app speaks the phrase and does NOT read the reply out. Bank
 * markers are different: they edit the bank silently, are stripped,
 * and the rest of the reply stays normal chat. Bank adds are never
 * pierce entries — pierce stays Stuart's design call.
 *
 * sfx is Habitica-bound ONLY (Stuart: exactly two sounds, never
 * reused elsewhere): "chime" rides a Habitica score, "flourish"
 * rides a Habitica level-up. XP score lines themselves stay text.
 * pierce = the entry may speak in Shut up mode and through the
 * silence latch. Only the summons pierces — it is a knock, not
 * conversation (settled 2026-10-26 00:21).
 */
final class PhraseBank {
    static final String PREF_KEY = "phrase_bank_json";
    static final String SFX_NONE = "";
    static final String SFX_CHIME = "chime";
    static final String SFX_FLOURISH = "flourish";

    static final class Entry {
        String trigger;
        String text;
        String sfx;
        boolean pierce;
        Entry(String t, String x, String s, boolean p) {
            trigger = t; text = x; sfx = s; pierce = p;
        }
    }

    static String normalize(String trigger) {
        if (trigger == null) return "";
        return trigger.trim().toLowerCase()
                .replace(' ', '_').replace('-', '_')
                .replaceAll("[^a-z0-9_]", "");
    }

    private static List<Entry> seeds() {
        List<Entry> s = new ArrayList<>();
        // v2.14: universal seed \u2014 no entry names a person;
        // existing installs keep their stored bank untouched.
        s.add(new Entry("summons", "Hey \u2014 are you there?", SFX_NONE, true));
        s.add(new Entry("ready", "Ready.", SFX_NONE, false));
        s.add(new Entry("im_done", "I'm done.", SFX_NONE, false));
        s.add(new Entry("need_you", "Need you.", SFX_NONE, false));
        s.add(new Entry("need_go", "Need your go.", SFX_NONE, false));
        s.add(new Entry("done", "Done!", SFX_NONE, false));
        // Public flavour: the flourish is a Habitica sound
        // binding — absent there; the entry speaks as text only.
        s.add(new Entry("level_up", "Level up!",
                BuildFlag.PERSONAL ? SFX_FLOURISH : SFX_NONE, false));
        s.add(new Entry("new_lead", "New lead.", SFX_NONE, false));
        s.add(new Entry("on_it", "On it.", SFX_NONE, false));
        s.add(new Entry("all_set", "All set.", SFX_NONE, false));
        s.add(new Entry("your_turn", "Your turn.", SFX_NONE, false));
        s.add(new Entry("its_here", "It's here.", SFX_NONE, false));
        return s;
    }

    static synchronized List<Entry> load(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences("walkie", Context.MODE_PRIVATE);
        String json = prefs.getString(PREF_KEY, "");
        List<Entry> out = new ArrayList<>();
        if (json != null && !json.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String t = normalize(o.optString("trigger"));
                    if (t.isEmpty()) continue;
                    out.add(new Entry(t, o.optString("text"),
                            o.optString("sfx"), o.optBoolean("pierce")));
                }
            } catch (Exception ignored) {}
        }
        if (out.isEmpty() && !prefs.contains(PREF_KEY)) {
            out = seeds();
            save(ctx, out);
        }
        return out;
    }

    static synchronized void save(Context ctx, List<Entry> entries) {
        try {
            JSONArray arr = new JSONArray();
            for (Entry e : entries) {
                JSONObject o = new JSONObject();
                o.put("trigger", e.trigger);
                o.put("text", e.text);
                o.put("sfx", e.sfx);
                o.put("pierce", e.pierce);
                arr.put(o);
            }
            ctx.getSharedPreferences("walkie", Context.MODE_PRIVATE)
                    .edit().putString(PREF_KEY, arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    static Entry find(Context ctx, String trigger) {
        String want = normalize(trigger);
        for (Entry e : load(ctx)) {
            if (e.trigger.equals(want)) return e;
        }
        return null;
    }

    /** Add or replace an entry at runtime — no rebuild needed. */
    static synchronized void put(Context ctx, String trigger, String text) {
        String t = normalize(trigger);
        if (t.isEmpty() || text == null || text.trim().isEmpty()) return;
        List<Entry> all = load(ctx);
        for (Entry e : all) {
            if (e.trigger.equals(t)) {
                e.text = text.trim();
                save(ctx, all);
                return;
            }
        }
        all.add(new Entry(t, text.trim(), SFX_NONE, false));
        save(ctx, all);
    }

    /**
     * Remove an entry at runtime (v1.73, for the bank_remove link
     * marker). Returns 1 when an entry was removed, 0 when no such
     * entry exists, -1 when removal was REFUSED: the summons and
     * the two Habitica sound bindings are system entries — deleting
     * them would break settled design, not just edit data.
     */
    static synchronized int remove(Context ctx, String trigger) {
        String t = normalize(trigger);
        if (t.isEmpty()) return 0;
        if (t.equals("hey_stuart") || t.equals("summons")
                || t.equals("habitica_score")
                || t.equals("habitica_level_up")) return -1;
        List<Entry> all = load(ctx);
        boolean changed = false;
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).trigger.equals(t)) {
                all.remove(i);
                changed = true;
            }
        }
        if (!changed) return 0;
        save(ctx, all);
        return 1;
    }

    /**
     * Speakable text for an entry, with an optional subject for
     * the hands-free case (phone set down, hands busy — the phrase
     * carries WHAT is done, not just "Done"): the subject slots
     * before the entry's closing punctuation, e.g. "I'm done." +
     * "with the Linktree" -> "I'm done with the Linktree."
     */
    static String compose(Entry e, String subject) {
        String base = e.text == null ? "" : e.text.trim();
        if (subject == null || subject.trim().isEmpty()) return base;
        String subj = subject.trim();
        if (base.contains("{subject}")) {
            return base.replace("{subject}", subj);
        }
        if (base.isEmpty()) return subj;
        char last = base.charAt(base.length() - 1);
        if (last == '.' || last == '!' || last == '?') {
            return base.substring(0, base.length() - 1) + " " + subj + last;
        }
        return base + " " + subj + ".";
    }
}
