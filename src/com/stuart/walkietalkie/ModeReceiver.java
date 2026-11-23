package com.stuart.walkietalkie;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** Widget Mode button lands here (v2.12): cycles the speech mode
 *  Firehose → Phrases → Shut up without opening the app. Mirrors
 *  MainActivity.cycleSpeechMode's semantics with the tools a
 *  receiver has: entering Shut up latches silence through
 *  SpeechState (whose interrupt hook stops the activity's live
 *  engines), entering Firehose clears the latch. */
public class ModeReceiver extends BroadcastReceiver {
    public static final String ACTION_CYCLE_MODE = "com.stuart.walkietalkie.CYCLE_MODE";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_CYCLE_MODE.equals(intent.getAction())) return;
        SharedPreferences prefs = context.getSharedPreferences("walkie", Context.MODE_PRIVATE);
        int m = prefs.getInt("speech_mode", MainActivity.MODE_PHRASES);
        if (m < MainActivity.MODE_FIREHOSE || m > MainActivity.MODE_SHUTUP) {
            m = MainActivity.MODE_PHRASES;
        }
        int next = (m + 1) % 3;
        prefs.edit().putInt("speech_mode", next).apply();
        if (next == MainActivity.MODE_SHUTUP) {
            SpeechState.requestSilence();
        }
        if (next == MainActivity.MODE_FIREHOSE) {
            SpeechState.clearSilence();
        }
        // v2.25 (delta A): old -> new, like the in-app line.
        LogStore.appendLine("Widget: speech mode cycled to "
                + MainActivity.modeName(next) + " (was "
                + MainActivity.modeName(m) + ").");
        WalkieWidget.refresh(context);
    }
}
