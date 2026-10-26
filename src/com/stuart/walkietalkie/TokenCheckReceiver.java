package com.stuart.walkietalkie;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Widget Token-check button lands here; hands off to TokenCheckService. */
public class TokenCheckReceiver extends BroadcastReceiver {
    public static final String ACTION_TOKEN = "com.stuart.walkietalkie.TOKEN_CHECK";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_TOKEN.equals(intent.getAction())) return;
        // Immediate feedback while the service checks the link.
        WalkieWidget.setStatus(context, "Checking token…");
        Intent svc = new Intent(context, TokenCheckService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        } catch (Exception e) {
            WalkieWidget.setStatus(context, "Could not start token check — open the app.");
        }
    }
}
