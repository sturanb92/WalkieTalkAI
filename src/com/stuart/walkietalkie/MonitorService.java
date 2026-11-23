package com.stuart.walkietalkie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothLeAudio;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MonitorService extends Service {
    public static final String PREFS = "walkie";
    public static final String KEY_MONITORING = "bt_signal";
    private static final String MONITOR_CHANNEL = "monitor";
    private static final int MONITOR_ID = 1001;
    private static final long POLL_MS = 20000L;

    private final Map<String, String> connectedHeadphones = new LinkedHashMap<String, String>();
    private boolean carModeKnown = false;
    private boolean lastCarMode = false;
    private Handler handler;
    private boolean receiverRegistered = false;
    private BluetoothA2dp a2dpProxy;
    private BluetoothHeadset headsetProxy;
    private BluetoothLeAudio leAudioProxy;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (action == null) return;
            BluetoothDevice device = null;
            try {
                device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            } catch (Exception e) {
                // ignore
            }
            if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                if (device != null && SignalHelper.isHeadphoneType(device)) {
                    addHeadphone(device);
                } else {
                    refreshFromProfiles();
                }
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                if (device != null) removeHeadphone(device.getAddress());
                refreshFromProfiles();
            } else if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)
                    || BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(action)
                    || "android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED".equals(action)) {
                refreshFromProfiles();
            } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_OFF) {
                    connectedHeadphones.clear();
                    applySignal();
                } else if (state == BluetoothAdapter.STATE_ON) {
                    refreshFromProfiles();
                }
            }
        }
    };

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            refreshFromProfiles();
            refreshFromAudioDevices();
            checkCarMode();
            ensureSignal();
            if (handler != null) handler.postDelayed(this, POLL_MS);
        }
    };

    /**
     * Car-mode transitions (v1.38, Android Auto diagnostics): log when
     * the phone enters or leaves car mode, so later logs show whether
     * a car symptom happened under AA. Polling avoids relying on a
     * manifest receiver for the car-mode broadcasts.
     */
    private void checkCarMode() {
        boolean car = false;
        try {
            android.app.UiModeManager um = (android.app.UiModeManager)
                    getSystemService(Context.UI_MODE_SERVICE);
            car = um != null && um.getCurrentModeType()
                    == android.content.res.Configuration.UI_MODE_TYPE_CAR;
        } catch (Exception e) {
            // Unknown; leave the last known state alone.
            return;
        }
        if (!carModeKnown || car != lastCarMode) {
            carModeKnown = true;
            lastCarMode = car;
            LogStore.appendLine("Car mode " + (car ? "ON" : "OFF"));
        }
    }

    /**
     * Persistence watchdog (v1.12): the signal must stay a regular,
     * non-ongoing notification (Muse's feed cannot see ongoing ones),
     * which means it can be swiped away or cleared. While headphones
     * are connected, re-post it if it has gone missing; if it is still
     * showing, do nothing (no re-alerting).
     */
    private void ensureSignal() {
        if (connectedHeadphones.isEmpty()) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            android.service.notification.StatusBarNotification[] active = nm.getActiveNotifications();
            if (active != null) {
                for (android.service.notification.StatusBarNotification sbn : active) {
                    if (sbn.getId() == SignalHelper.SIGNAL_ID
                            && getPackageName().equals(sbn.getPackageName())) {
                        return;
                    }
                }
            }
            applySignal();
        } catch (Exception e) {
            // best effort; the next poll retries
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        startAsForeground();
        registerBtReceiver();
        acquireProfileProxies();
        handler.post(poll);
        // v2.03: the Pebble bridge rides this service's liveness.
        // Audit fix #4 (v1.0.3): PERSONAL builds only — a
        // tester's phone must never run the localhost listener,
        // and its token must never land in a shareable log.
        if (BuildFlag.PERSONAL) {
            PebbleBridge.start(getApplicationContext());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        sp.edit().putBoolean(KEY_MONITORING, true).apply();
        refreshFromProfiles();
        refreshFromAudioDevices();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        sp.edit().putBoolean(KEY_MONITORING, false).apply();
        if (handler != null) handler.removeCallbacks(poll);
        if (receiverRegistered) {
            try { unregisterReceiver(receiver); } catch (Exception e) { /* ignore */ }
            receiverRegistered = false;
        }
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter != null) {
            try { if (a2dpProxy != null) adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dpProxy); } catch (Exception e) { /* ignore */ }
            try { if (headsetProxy != null) adapter.closeProfileProxy(BluetoothProfile.HEADSET, headsetProxy); } catch (Exception e) { /* ignore */ }
            try { if (leAudioProxy != null && Build.VERSION.SDK_INT >= 31) adapter.closeProfileProxy(22, leAudioProxy); } catch (Exception e) { /* ignore */ }
        }
        SignalHelper.cancelSignal(this);
        PebbleBridge.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null && nm.getNotificationChannel(MONITOR_CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(MONITOR_CHANNEL, "Monitoring status", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Persistent status while BT Signal monitoring runs.");
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, MONITOR_CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(BuildFlag.APP_NAME + ": Voice Mode signal")
                .setContentText("Watching for headphone connections.")
                .setContentIntent(pi)
                .setOngoing(true);
        Notification n = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(MONITOR_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(MONITOR_ID, n);
            }
        } catch (Exception e) {
            // Field fix (2026-11-21): a typed foreground start
            // without its runtime permission (BLUETOOTH_CONNECT
            // on a fresh install) must never take the process
            // down from any entry point — stand down instead.
            // MainActivity's gate keeps this from being the
            // normal path; this is the last line of defence.
            stopSelf();
        }
    }

    private void registerBtReceiver() {
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        f.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        f.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
        f.addAction("android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED");
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(receiver, f);
            }
            receiverRegistered = true;
        } catch (Exception e) {
            // monitoring can still work via polling
        }
    }

    private void acquireProfileProxies() {
        final BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) return;
        try {
            adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (proxy instanceof BluetoothA2dp) a2dpProxy = (BluetoothA2dp) proxy;
                    refreshFromProfiles();
                }
                @Override public void onServiceDisconnected(int profile) { a2dpProxy = null; }
            }, BluetoothProfile.A2DP);
        } catch (Exception e) { /* ignore */ }
        try {
            adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (proxy instanceof BluetoothHeadset) headsetProxy = (BluetoothHeadset) proxy;
                    refreshFromProfiles();
                }
                @Override public void onServiceDisconnected(int profile) { headsetProxy = null; }
            }, BluetoothProfile.HEADSET);
        } catch (Exception e) { /* ignore */ }
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                    @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                        if (proxy instanceof BluetoothLeAudio) leAudioProxy = (BluetoothLeAudio) proxy;
                        refreshFromProfiles();
                    }
                    @Override public void onServiceDisconnected(int profile) { leAudioProxy = null; }
                }, 22 /* BluetoothProfile.LE_AUDIO */);
            } catch (Exception e) { /* ignore */ }
        }
    }

    private void refreshFromProfiles() {
        // v2.06 staleness half: merging only ADDS, so a profile
        // disconnect whose broadcast was missed would leave the
        // belief (and the notification) claiming a device that is
        // gone. Reconcile against the proxies' live lists: an
        // address no connected profile reports is evicted. Skipped
        // entirely when no proxy answered (a dead proxy stack must
        // not mass-evict). Audio-route keys ("audio:…") reconcile
        // in refreshFromAudioDevices, not here.
        java.util.Set<String> live = new java.util.HashSet<String>();
        boolean anyProxy = false;
        try {
            if (a2dpProxy != null) {
                java.util.List<BluetoothDevice> l = a2dpProxy.getConnectedDevices();
                if (l != null) { anyProxy = true; collectAddrs(l, live); mergeProfileDevices(l); }
            }
        } catch (Exception e) { /* ignore */ }
        try {
            if (headsetProxy != null) {
                java.util.List<BluetoothDevice> l = headsetProxy.getConnectedDevices();
                if (l != null) { anyProxy = true; collectAddrs(l, live); mergeProfileDevices(l); }
            }
        } catch (Exception e) { /* ignore */ }
        try {
            if (leAudioProxy != null && Build.VERSION.SDK_INT >= 31) {
                java.util.List<BluetoothDevice> l = leAudioProxy.getConnectedDevices();
                if (l != null) { anyProxy = true; collectAddrs(l, live); mergeProfileDevices(l); }
            }
        } catch (Exception e) { /* ignore */ }
        if (anyProxy) {
            boolean changed = false;
            java.util.Iterator<String> it = connectedHeadphones.keySet().iterator();
            while (it.hasNext()) {
                String k = it.next();
                if (!k.startsWith("audio:") && !live.contains(k)) {
                    it.remove();
                    changed = true;
                }
            }
            if (changed) applySignal();
        }
    }

    private void collectAddrs(java.util.List<BluetoothDevice> devices,
            java.util.Set<String> out) {
        if (devices == null) return;
        for (BluetoothDevice d : devices) {
            try { if (d != null && d.getAddress() != null) out.add(d.getAddress()); }
            catch (Exception e) { /* ignore */ }
        }
    }

    private void mergeProfileDevices(List<BluetoothDevice> devices) {
        if (devices == null) return;
        boolean changed = false;
        for (BluetoothDevice d : devices) {
            if (d != null && SignalHelper.isHeadphoneType(d)) {
                String addr = d.getAddress();
                if (!connectedHeadphones.containsKey(addr)) {
                    connectedHeadphones.put(addr, SignalHelper.safeName(d));
                    changed = true;
                }
            }
        }
        if (changed) applySignal();
    }

    /**
     * Audio-route cross-check. A Bluetooth A2DP output that belongs to a
     * headphone-class bonded device counts; a BLE headset counts directly;
     * BLE speakers are excluded. Speaker outputs never add a signal here.
     */
    private void refreshFromAudioDevices() {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            AudioDeviceInfo[] outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            boolean changed = false;
            java.util.Set<String> currentAudioKeys = new java.util.HashSet<String>();
            for (AudioDeviceInfo info : outs) {
                int t = info.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                    // v2.06 (car-classifier pack): a SCO output is
                    // CLASSIFIED, not assumed to be headphones — a car
                    // kit on SCO must not post the signal, and earbuds
                    // on SCO must not read as a car at the speech gate.
                    SignalHelper.BtVerdict v =
                            SignalHelper.classifyAudioOutput(info, adapter);
                    CharSequence n = info.getProductName();
                    SignalHelper.noteVerdict("audio:" + t + ":" + info.getId(),
                            (n != null && n.length() > 0 ? n.toString() : "SCO device")
                                    + " (" + SignalHelper.audioTypeName(t) + ")", v);
                    if (v == SignalHelper.BtVerdict.CAR_OR_SPEAKER) {
                        // Not admitted — and the key stays OUT of
                        // currentAudioKeys, so the reconciliation
                        // below evicts any earlier admission.
                        continue;
                    }
                    // HEADPHONE or UNKNOWN: admit exactly as before
                    // (the pack's asymmetry rule).
                    String key = "audio:" + t + ":" + info.getId();
                    currentAudioKeys.add(key);
                    if (!connectedHeadphones.containsKey(key)) {
                        connectedHeadphones.put(key, n != null && n.length() > 0 ? n.toString() : "Headphones");
                        changed = true;
                    }
                } else if (SignalHelper.isHeadphoneAudioType(t)) {
                    String key = "audio:" + t + ":" + info.getId();
                    currentAudioKeys.add(key);
                    if (!connectedHeadphones.containsKey(key)) {
                        CharSequence n = info.getProductName();
                        connectedHeadphones.put(key, n != null && n.length() > 0 ? n.toString() : "Headphones");
                        changed = true;
                    }
                } else if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && adapter != null) {
                    String addr = null;
                    try { addr = info.getAddress(); } catch (Exception e) { /* ignore */ }
                    if (addr != null && addr.length() > 0) {
                        try {
                            BluetoothDevice d = adapter.getRemoteDevice(addr);
                            if (d != null && SignalHelper.isHeadphoneType(d) && !connectedHeadphones.containsKey(addr)) {
                                connectedHeadphones.put(addr, SignalHelper.safeName(d));
                                changed = true;
                            }
                        } catch (Exception e) { /* ignore */ }
                    }
                }
            }
            // Reconcile stale audio-route keys (a route that vanished
            // since the last poll should drop its signal contribution).
            java.util.Iterator<String> it = connectedHeadphones.keySet().iterator();
            while (it.hasNext()) {
                String k = it.next();
                if (k.startsWith("audio:") && !currentAudioKeys.contains(k)) {
                    it.remove();
                    changed = true;
                }
            }
            if (changed) applySignal();
        } catch (Exception e) {
            // polling is best-effort
        }
    }

    private void addHeadphone(BluetoothDevice d) {
        String addr = d.getAddress();
        if (!connectedHeadphones.containsKey(addr)) {
            connectedHeadphones.put(addr, SignalHelper.safeName(d));
            applySignal();
        }
    }

    private void removeHeadphone(String addr) {
        if (addr != null && connectedHeadphones.remove(addr) != null) {
            applySignal();
        }
    }

    private void applySignal() {
        if (connectedHeadphones.isEmpty()) {
            SignalHelper.cancelSignal(this);
        } else {
            // Dedupe names: the same physical device can be tracked under
            // two keys (its ACL address and an "audio:" route key) and must
            // only appear once in the notification body.
            StringBuilder sb = new StringBuilder();
            for (String name : new java.util.LinkedHashSet<String>(connectedHeadphones.values())) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(name);
            }
            SignalHelper.postSignal(this, sb.toString());
        }
    }
}
