package com.stuart.walkietalkie;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Widget Repeat button lands here; hands off to SpeakService. */
public class RepeatReceiver extends BroadcastReceiver {
    public static final String ACTION_REPEAT = "com.stuart.walkietalkie.REPEAT_LAST";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_REPEAT.equals(intent.getAction())) return;
        Intent svc = new Intent(context, SpeakService.class);
        svc.putExtra(SpeakService.EXTRA_SOURCE, "widget");
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        } catch (Exception e) {
            // If the platform blocks the start, the in-app Vol Up repeat
            // remains available; nothing else sensible to do here.
        }
    }
}
