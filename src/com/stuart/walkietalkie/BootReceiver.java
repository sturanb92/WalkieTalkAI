package com.stuart.walkietalkie;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        SharedPreferences sp = context.getSharedPreferences(MonitorService.PREFS, Context.MODE_PRIVATE);
        boolean on = sp.getBoolean(MonitorService.KEY_MONITORING, true);
        // Field fix (2026-11-21): same gate as MainActivity —
        // the monitor's foreground start needs BLUETOOTH_CONNECT
        // held on Android 12+; a boot start without it can kill
        // the process on Android 14+. The app retries on open.
        if (on && Build.VERSION.SDK_INT >= 31
                && context.checkSelfPermission(
                        android.Manifest.permission.BLUETOOTH_CONNECT)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            on = false;
        }
        if (on) {
            Intent svc = new Intent(context, MonitorService.class);
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(svc);
                } else {
                    context.startService(svc);
                }
            } catch (Exception e) {
                // Android may block background FGS start in some states;
                // the user can restart monitoring by opening the app.
            }
        }
    }
}
