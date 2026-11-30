package com.stuart.walkietalkie;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** Widget Speaker button: flips speaker_override (a route gate, not a mute) without opening the app. */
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
