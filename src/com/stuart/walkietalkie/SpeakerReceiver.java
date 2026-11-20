package com.stuart.walkietalkie;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** Widget Speaker button lands here (v2.20, Stuart's swap):
 *  flips the speaker_override pref without opening the app —
 *  the same pref the tray cell and the Console's SPEECH row
 *  carry, so all three surfaces agree. Speaker-off is a route
 *  gate, not a mute: routed speech (earbuds/car) is untouched,
 *  and the app's per-reply gate reads the pref live, so the
 *  next reply honours the flip immediately. Mirrors
 *  ModeReceiver's shape. */
public class SpeakerReceiver extends BroadcastReceiver {
    public static final String ACTION_TOGGLE_SPEAKER = "com.stuart.walkietalkie.TOGGLE_SPEAKER";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_TOGGLE_SPEAKER.equals(intent.getAction())) return;
        SharedPreferences prefs = context.getSharedPreferences("walkie", Context.MODE_PRIVATE);
        boolean on = !prefs.getBoolean("speaker_override", false);
        prefs.edit().putBoolean("speaker_override", on).apply();
        LogStore.appendLine("Widget: speaker override " + (on ? "ON." : "OFF."));
        WalkieWidget.refresh(context);
    }
}
