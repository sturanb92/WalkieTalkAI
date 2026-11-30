package com.stuart.walkietalkie;

/** Mic diagnostics at record start/stop (recorder state, routed input, mode, mute); fully guarded. */
public class MicDiag {

    public static String describe(android.content.Context ctx,
            android.media.AudioRecord rec) {
        StringBuilder sb = new StringBuilder();
        try {
            if (rec != null) {
                sb.append("state=").append(rec.getState()
                        == android.media.AudioRecord.STATE_INITIALIZED
                        ? "INITIALIZED" : "UNINITIALIZED");
                sb.append(", recState=").append(rec.getRecordingState()
                        == android.media.AudioRecord.RECORDSTATE_RECORDING
                        ? "RECORDING" : "STOPPED");
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    try {
                        android.media.AudioDeviceInfo d = rec.getRoutedDevice();
                        sb.append(", routed=").append(d == null
                                ? "none" : deviceName(d));
                    } catch (Exception e) {
                        sb.append(", routed=?");
                    }
                }
            }
            if (ctx != null) {
                android.media.AudioManager am = (android.media.AudioManager)
                        ctx.getSystemService(android.content.Context.AUDIO_SERVICE);
                if (am != null) {
                    sb.append(", mode=").append(modeName(am.getMode()));
                    sb.append(", micMute=").append(am.isMicrophoneMute());
                }
            }
        } catch (Exception e) {
            sb.append("diag error: ").append(e.getMessage());
        }
        return sb.toString();
    }

    private static String deviceName(android.media.AudioDeviceInfo d) {
        String t;
        switch (d.getType()) {
            case android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC:
                t = "BUILTIN_MIC"; break;
            case android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                t = "BT_SCO"; break;
            case android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                t = "BT_A2DP"; break;
            case android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET:
                t = "WIRED_HEADSET"; break;
            case android.media.AudioDeviceInfo.TYPE_USB_HEADSET:
                t = "USB_HEADSET"; break;
            case android.media.AudioDeviceInfo.TYPE_BLE_HEADSET:
                t = "BLE_HEADSET"; break;
            case android.media.AudioDeviceInfo.TYPE_HEARING_AID:
                t = "HEARING_AID"; break;
            default:
                t = "type" + d.getType();
        }
        CharSequence name = d.getProductName();
        return t + (name != null && name.length() > 0 ? "(" + name + ")" : "");
    }

    private static String modeName(int m) {
        switch (m) {
            case android.media.AudioManager.MODE_NORMAL:
                return "NORMAL";
            case android.media.AudioManager.MODE_RINGTONE:
                return "RINGTONE";
            case android.media.AudioManager.MODE_IN_CALL:
                return "IN_CALL";
            case android.media.AudioManager.MODE_IN_COMMUNICATION:
                return "IN_COMMUNICATION";
            default:
                return "mode" + m;
        }
    }
}
