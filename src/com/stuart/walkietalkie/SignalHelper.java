package com.stuart.walkietalkie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.media.AudioDeviceInfo;
import android.os.Build;

public class SignalHelper {
    public static final String SIGNAL_CHANNEL = "alli_signal";
    public static final int SIGNAL_ID = 2001;
    public static final String SIGNAL_TITLE = "Alli Voice Mode ON";

    public static void ensureSignalChannel(Context ctx) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(SIGNAL_CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(SIGNAL_CHANNEL, "Alli voice signal", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Regular (non-ongoing) notification posted while headphones are connected, so Alli can see it.");
                ch.enableVibration(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
        }
    }

    public static void postSignal(Context ctx, String deviceNames) {
        ensureSignalChannel(ctx);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(ctx, SIGNAL_CHANNEL);
        } else {
            b = new Notification.Builder(ctx);
        }
        b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(SIGNAL_TITLE)
                .setContentText("Headphones connected: " + deviceNames)
                .setContentIntent(pi)
                .setOngoing(false)
                .setAutoCancel(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        if (Build.VERSION.SDK_INT < 26) {
            b.setPriority(Notification.PRIORITY_HIGH);
        }
        nm.notify(SIGNAL_ID, b.build());
    }

    public static void cancelSignal(Context ctx) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(SIGNAL_ID);
    }

    /**
     * Headphones / earbuds / wearable headsets count. Speakers, car audio,
     * hands-free car kits and HiFi gear do not, per Stuart's rule:
     * any headphone counts, speakers do not.
     */
    public static boolean isHeadphoneType(BluetoothDevice device) {
        if (device == null) return false;
        try {
            BluetoothClass bc = device.getBluetoothClass();
            if (bc != null) {
                int dc = bc.getDeviceClass();
                if (dc == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES
                        || dc == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET) {
                    return true;
                }
                if (dc == BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER
                        || dc == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO
                        || dc == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE
                        || dc == BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO
                        || dc == BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO
                        || dc == BluetoothClass.Device.AUDIO_VIDEO_SET_TOP_BOX) {
                    return false;
                }
            }
        } catch (SecurityException e) {
            // fall through to name-independent checks below
        } catch (Exception e) {
            // ignore
        }
        return false;
    }

    /** BLE headsets (LE Audio earbuds) count; BLE speakers do not. */
    public static boolean isHeadphoneAudioType(int audioDeviceType) {
        return audioDeviceType == AudioDeviceInfo.TYPE_BLE_HEADSET
                || audioDeviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                || audioDeviceType == AudioDeviceInfo.TYPE_HEARING_AID;
    }

    public static String safeName(BluetoothDevice device) {
        try {
            String n = device.getName();
            if (n != null && n.length() > 0) return n;
        } catch (SecurityException e) {
            // ignore
        } catch (Exception e) {
            // ignore
        }
        try {
            return device.getAddress();
        } catch (Exception e) {
            return "Bluetooth headphones";
        }
    }
}
