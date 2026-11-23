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
        // Audit fix #1 (v1.0.3): a Talk START without the
        // microphone permission crashes TalkService on Android
        // 14+ — refuse here instead. A toggle-to-stop always
        // goes through.
        if (!TalkService.isRecording() && !TalkService.micGranted(context)) {
            LogStore.appendLine("Widget Talk refused — microphone permission not granted.");
            android.widget.Toast.makeText(context,
                    "Microphone permission needed — open " + BuildFlag.APP_NAME
                            + " and allow the microphone",
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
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
