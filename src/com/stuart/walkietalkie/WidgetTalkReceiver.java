package com.stuart.walkietalkie;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Widget Talk button lands here; toggles TalkService recording. */
public class WidgetTalkReceiver extends BroadcastReceiver {
    public static final String ACTION_TALK = "com.stuart.walkietalkie.WIDGET_TALK";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_TALK.equals(intent.getAction())) return;
        Intent svc = new Intent(context, TalkService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        } catch (Exception e) {
            // If the platform blocks the start, fall back to opening
            // the app so the tap still does something sensible.
            Intent open = new Intent(context, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            try { context.startActivity(open); } catch (Exception e2) { /* ignore */ }
        }
    }
}
