package com.stuart.walkietalkie;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.text.method.ScrollingMovementMethod;
import android.view.ViewGroup.LayoutParams;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Alli Walkie-Talkie — pairing + Stage 3 link.
 *
 * Tests the two halves of the Muse Gadget channel from an Android app:
 *  1. Identity + SDK token + a probe of api.muse.ai/fetch_vms.
 *     (Source check: fetch_vms expects the DEVICE token provisioned during
 *     BLE pairing; the SDK token is presented by the device during pairing.
 *     This probe documents exactly what the server says to an SDK token, and
 *     will double as the pairing-verification call in Stage 2.)
 *  2. BLE discovery: advertise as "MuseGadgetXXXXXX" with the pairing GATT
 *     service (UUIDs from the open-source Linux SDK) and watch whether the
 *     Muse app finds/connects to us. No handshake answers yet — Stage 2.
 */
public class MainActivity extends Activity {

    // Pairing GATT service from muse-gadget-sdk/linux ble_server.py
    static final UUID SERVICE_UUID = UUID.fromString("7fdd3d1c-38ea-46cf-8b46-314ecf5f240c");
    static final UUID RX_UUID = UUID.fromString("4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01");
    static final UUID TX_UUID = UUID.fromString("d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c");
    static final UUID CCC_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    static final String API_BASE = "https://api.muse.ai";
    static final int ADV_TIMEOUT_MS = 180000; // 3 minutes

    SharedPreferences prefs;
    String identityMac;      // e.g. 3a:91:... (locally administered)
    String bleName;          // MuseGadgetXXXXXX
    String nodeId;           // homelink-xxxxxx

    EditText tokenField;
    TextView logView;
    BluetoothGattServer gattServer;
    boolean advertising = false;
    android.bluetooth.BluetoothAdapter btAdapter;
    android.bluetooth.le.BluetoothLeAdvertiser btAdvertiser;
    String savedAdapterName;
    android.bluetooth.le.AdvertiseCallback advCallback;
    int connectCount = 0;
    int writeCount = 0;
    int writeBytes = 0;

    Pairing pairing;
    SetupController controller;
    LinkClient linkClient;
    // v1.66 (Console refinement, Palette ruling): console controls
    // are ROWS — dark strips, label left + state right — not stock
    // buttons. See makeRow().
    static class Row {
        LinearLayout box;
        TextView label;
        TextView state;
    }
    // v1.72: speech MODES replace the overlapping autospeak /
    // Shut-Up toggles (consolidated design, 2026-10-26 00:21).
    static final int MODE_FIREHOSE = 0;
    static final int MODE_PHRASES = 1;
    static final int MODE_SHUTUP = 2;
    Row rowConnect;
    Row rowAutoConnect;
    Row rowAutospeak;
    LinearLayout phraseBox;
    TextView speakerOverrideButton;
    Row rowBtSignal;
    Row rowVoice;
    Row rowEngine;
    Row rowSend;
    Row rowPlayNote;
    Row rowHwKeys;
    Row rowShareLog;
    Row rowLog;
    Row rowSetupToggle;
    Row rowSaveToken;
    Row rowProbe;
    Row rowRepair;
    Row rowReset;
    android.view.View cardVoicesView;
    volatile boolean linkWanted = false;
    volatile boolean destroyed = false;
    volatile int reconnectAttempts = 0;
    final StringBuilder pendingSpeech = new StringBuilder();
    volatile String lastReplyText = "";
    volatile String lastReplyMp3Path = null;
    final StringBuilder currentReplyText = new StringBuilder();
    final Runnable reconnectRunnable = new Runnable() {
        @Override public void run() { attemptReconnect(); }
    };
    EditText chatField;
    // v1.56 (Amendment A): the Talk bar is a gradient container
    // with two TextViews — a Button can't hold two text sizes.
    LinearLayout talkBar;
    TextView talkMainLabel;
    TextView talkSubLabel;
    TextView talkHintView;
    // v1.58 fonts (Amendment C), loaded from assets in onCreate:
    android.graphics.Typeface fontDisplay;
    android.graphics.Typeface fontText;
    android.graphics.Typeface fontTextMedium;
    android.graphics.Typeface fontTextSemi;
    android.graphics.Typeface fontTextBold;
    android.graphics.Typeface fontMono;
    Button volumeButton;
    Button keyStateButton;
    android.database.ContentObserver settingsObserver;
    LinearLayout setupBox;
    volatile boolean setupShown = false;
    volatile boolean logShown = false;
    android.widget.ImageView settingsButton;
    LinearLayout settingsBox;
    ScrollView settingsScroll;
    TextView statusView;
    // v1.54 W3 "Presence" surface + W1 console (Palette design):
    LinearLayout stateBlock;
    TextView stateWordView;
    TextView stateSentenceView;
    LinearLayout logTickerView;
    TextView logTickerText;
    LinearLayout trayBox;
    // v1.56: the root IS the field (Amendment A catch 6), and
    // transient statuses fold into the sentence line (point b).
    LinearLayout mainRoot;
    volatile String transientStatus = "";
    volatile long transientSetMs = 0;
    // v1.57 (Amendment B4): tray cells are BOXES (TextViews in
    // bordered containers), not stock Buttons.
    TextView trayRepeatButton;
    TextView trayTokenButton;
    Runnable presenceTicker;
    volatile boolean linkConnected = false;
    // v1.55 (spec alignment): the Presence ring + working state +
    // the console's own Shut Up row.
    android.widget.FrameLayout ringBox;
    android.view.View ringOuter;
    android.view.View ringInner;
    TextView ringCore;
    Row rowShutUp;
    volatile String agentActivity = "";
    volatile boolean settingsShown = false;
    volatile int linkGeneration = 0;
    volatile boolean talkFingerDown = false;
    volatile boolean talkHoldStarted = false;
    volatile boolean talkRecordingHold = false;
    volatile boolean talkPressStop = false;
    final Runnable talkHoldRunnable = new Runnable() {
        @Override public void run() { startHoldRecordingIfNeeded(); }
    };
    volatile boolean volDownHeld = false;
    volatile boolean volDownPressStop = false;
    final Runnable volDownHoldRunnable = new Runnable() {
        @Override public void run() { if (volDownHeld && !recording) beginHoldRecording(); }
    };
    java.io.File lastVoiceFile;
    volatile int recPeak;
    volatile long recNonzero;
    volatile long recSamples;
    // v1.49 recorder instrumentation: every read() is counted, not
    // just the kept ones, so a zero-sample episode shows whether the
    // recorder returned nothing, errored, or was mic-dropped.
    volatile long recReads;
    volatile long recReadBytes;
    volatile long recErrReads;
    volatile long recDroppedBytes;
    volatile boolean recording = false;
    android.speech.tts.TextToSpeech localTts;
    // v1.50: unique utterance IDs so SpeechFocus can track which
    // queued utterances are still in flight (see SpeechFocus).
    private int utteranceSeq = 0;
    android.speech.tts.TextToSpeech voiceProbe;
    android.speech.tts.TextToSpeech engineProbe;
    volatile boolean localTtsReady = false;
    String ttsEngineUsed;
    android.media.AudioRecord recorder;
    java.io.ByteArrayOutputStream pcmBuffer;
    android.media.MediaPlayer player;
    volatile BluetoothDevice currentDevice;
    volatile BluetoothGattCharacteristic txCharacteristic;
    volatile boolean clientSubscribed = false;
    volatile int currentMtu = 23;

    final ExecutorService net = Executors.newSingleThreadExecutor();
    final Handler ui = new Handler(Looper.getMainLooper());

    // ---------- lifecycle / UI ----------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("walkie", Context.MODE_PRIVATE);
        loadFonts();
        // The text/voice modality experiment button was removed in
        // v1.22 — text mode is the only working reply path, so pin
        // the preference to it (an old install could otherwise be
        // stuck on the broken voice mode with no way back).
        if (!"text".equals(prefs.getString("voice_modality", "text"))) {
            prefs.edit().putString("voice_modality", "text").apply();
        }
        // v1.72 migration: the old autospeak toggle maps onto the
        // speech mode once — autospeak ON was Firehose; OFF (Stuart's
        // normal state) becomes Phrase bank, so triggered phrases
        // and the summons still speak while chat stays silent.
        if (!prefs.contains("speech_mode")) {
            prefs.edit().putInt("speech_mode",
                    prefs.getBoolean("autospeak_main", true)
                            ? MODE_FIREHOSE : MODE_PHRASES).apply();
        }
        // v1.72: this activity owns the live speech engines; the
        // silence latch's hook stops them for any caller.
        SpeechState.setInterruptHook(new Runnable() {
            @Override public void run() { stopSpeechEngines(); }
        });
        // Live-refresh the header indicators (media volume + whether
        // the volume rocker currently runs the walkie) whenever the
        // underlying system settings change — the v1.11-era status
        // button failed because it was only set once at startup.
        settingsObserver = new android.database.ContentObserver(ui) {
            @Override public void onChange(boolean selfChange) {
                refreshVolumeButton();
                refreshKeyStateButton();
            }
        };
        loadOrCreateIdentity();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);

        TextView title = new TextView(this);
        String appVer = "";
        try {
            appVer = " · v" + getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {}
        // v1.56 (Amendment A): single-line letter-spaced title —
        // a wrapped title is the one forbidden outcome.
        title.setText("ALLI WALKIE-TALKIE" + appVer);
        title.setTextSize(13);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setLetterSpacing(0.12f);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setTextColor(0xFFEDE7F6);
        if (fontDisplay != null) title.setTypeface(fontDisplay);
        root.addView(title);

        // v1.66: setup lives in its own SETUP card (Stuart's
        // exception: one-time needs stay) — rows, not buttons.
        rowSetupToggle = makeRow("Setup & info", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleSetup(); }
        });
        rowSetupToggle.state.setText("Hidden");
        rowSetupToggle.state.setTextColor(0xFF9AA3B5);
        root.addView(rowSetupToggle.box);

        setupBox = new LinearLayout(this);
        setupBox.setOrientation(LinearLayout.VERTICAL);
        setupBox.setVisibility(android.view.View.GONE);
        root.addView(setupBox);

        Row idBleRow = makeRow("BLE name", null);
        idBleRow.state.setText(bleName);
        idBleRow.state.setTextSize(13);
        setupBox.addView(idBleRow.box);
        Row idNodeRow = makeRow("Node ID", null);
        idNodeRow.state.setText(nodeId);
        idNodeRow.state.setTextSize(13);
        setupBox.addView(idNodeRow.box);

        TextView tokLabel = new TextView(this);
        tokLabel.setText("SDK token — from gadgets.muse.ai · stays on this phone");
        tokLabel.setTextSize(13);
        tokLabel.setTextColor(0xFF9AA3B5);
        if (fontTextMedium != null) tokLabel.setTypeface(fontTextMedium);
        LinearLayout.LayoutParams tokLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        tokLp.setMargins(dp(2), dp(14), 0, dp(6));
        tokLabel.setLayoutParams(tokLp);
        setupBox.addView(tokLabel);

        tokenField = new EditText(this);
        tokenField.setSingleLine(true);
        tokenField.setText(prefs.getString("sdk_token", ""));
        tokenField.setHint("mgst_…");
        tokenField.setTextColor(0xFFEDE7F6);
        tokenField.setHintTextColor(0xFF9AA3B5);
        tokenField.setTextSize(15);
        if (fontText != null) tokenField.setTypeface(fontText);
        tokenField.setBackground(stripBg(0x14FFFFFF, 0x26FFFFFF, 12));
        tokenField.setPadding(dp(14), dp(12), dp(14), dp(12));
        setupBox.addView(tokenField);

        rowSaveToken = makeRow("Save token", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                String t = tokenField.getText().toString().trim();
                prefs.edit().putString("sdk_token", t).apply();
                log("Token saved (" + t.length() + " chars).");
            }
        });
        setupBox.addView(rowSaveToken.box);

        rowProbe = makeRow("Probe: find my Muse", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { probeApi(); }
        });
        setupBox.addView(rowProbe.box);

        // v1.31: re-pair mode — temporarily advertises as the gadget
        // so the Muse app can provision it again (the link's device
        // pairing died in Oct 2026 with 401s on fetch + refresh).
        rowRepair = makeRow("Re-pair gadget (3-min window)", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { startRePair(); }
        });
        setupBox.addView(rowRepair.box);

        // v1.35: fresh identity — the S24 app connects but never
        // starts the handshake for the already-registered identity
        // (three silent ~11 s disconnects), so pair as a brand-new
        // gadget instead. Clears the saved identity MAC (the BLE
        // name / node ID derive from it) and the dead pairing
        // record; the next launch generates a new identity.
        rowReset = makeRow("Reset gadget identity", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle("Reset gadget identity?")
                        .setMessage("Clears the saved identity (" + bleName
                                + " / " + nodeId + ") and the dead pairing record."
                                + " Restart the app and it generates a brand-new"
                                + " identity — then Re-pair to pair as a new gadget."
                                + " The old identity can't be recovered, but its"
                                + " server record is already dead (that's why the"
                                + " link 401s).")
                        .setPositiveButton("Reset",
                                new android.content.DialogInterface.OnClickListener() {
                                    @Override public void onClick(
                                            android.content.DialogInterface d, int which) {
                                        prefs.edit().remove("mac")
                                                .remove("pairing_record").apply();
                                        log("** Gadget identity reset — restart the app"
                                                + " for a brand-new identity, then Re-pair.");
                                    }
                                })
                        .setNegativeButton("Cancel", null)
                        .show();
            }
        });
        setupBox.addView(rowReset.box);

        // v1.23: the BLE discovery test button and the advertising
        // code behind it are removed entirely — see the note at the
        // BLE pairing transport section below.

        rowConnect = makeRow("Connect link", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleLink(); }
        });
        rowConnect.state.setText("Not connected");
        rowConnect.state.setTextColor(0xFF9AA3B5);
        root.addView(rowConnect.box);

        rowAutoConnect = makeRow("Auto-connect", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleAutoConnect(); }
        });
        root.addView(rowAutoConnect.box);
        refreshAutoConnectButton();

        rowAutospeak = makeRow("Speech mode", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { cycleSpeechMode(); }
        });
        root.addView(rowAutospeak.box);
        refreshModeUi();

        speakerOverrideButton = new TextView(this);
        speakerOverrideButton.setGravity(android.view.Gravity.CENTER);
        speakerOverrideButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { cycleSpeechMode(); }
        });
        root.addView(speakerOverrideButton);

        // v1.72: the old Shut-Up row is now the plainly-named
        // route gate it always was underneath (v1.53 ruling: the
        // gate stays, the override is Stuart's manual option).
        // Name + state only, per his standing rule.
        rowShutUp = makeRow("Speaker override", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleSpeakerOverride(); }
        });
        root.addView(rowShutUp.box);
        refreshSpeakerOverrideButton();

        // v1.66: the per-chat voices explanatory paragraph is
        // deleted (over-explanation sweep); the card hides when
        // no side chats have been discovered.
        sideChatsBox = new android.widget.LinearLayout(this);
        sideChatsBox.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.addView(sideChatsBox);
        loadSideSessions();
        refreshSideChatsUi();

        rowBtSignal = makeRow("Voice Mode signal", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleBtSignal(); }
        });
        root.addView(rowBtSignal.box);
        refreshBtSignalButton();

        // (The Volume-key control settings button was removed in
        // v1.21: its ON/OFF label was set once at startup and never
        // refreshed after toggling the service in Android's settings,
        // and Stuart toggles the key service from Android's own
        // accessibility button anyway. The service itself is
        // untouched — WalkieKeyService still does Vol Down = Talk,
        // Vol Up = Repeat whenever it's enabled.)

        rowEngine = makeRow("Speech engine", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { showEnginePicker(); }
        });
        root.addView(rowEngine.box);
        refreshEngineButton();

        rowVoice = makeRow("Speech voice", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { showVoicePicker(); }
        });
        root.addView(rowVoice.box);
        refreshVoiceButton();
        // The walkie never asked for notification permission before the
        // BT Signal merge — on Android 13+ that silently suppresses the
        // "Alli Voice Mode ON" signal (and every other notification the
        // app posts). Ask once at startup when it is missing.
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 43);
            } catch (Exception e) { /* ignore */ }
        }
        if (prefs.getBoolean(MonitorService.KEY_MONITORING, true)) {
            startBtMonitor();
        }

        chatField = new EditText(this);
        chatField.setSingleLine(true);
        chatField.setHint("Message to Alli…");
        chatField.setTextColor(0xFFEDE7F6);
        chatField.setHintTextColor(0xFF9AA3B5);
        chatField.setTextSize(15);
        if (fontText != null) chatField.setTypeface(fontText);
        chatField.setBackground(stripBg(0x14FFFFFF, 0x26FFFFFF, 12));
        chatField.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams chatLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        chatLp.setMargins(0, dp(8), 0, 0);
        chatField.setLayoutParams(chatLp);
        root.addView(chatField);

        rowSend = makeRow("Send", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { sendChatViaLink(); }
        });
        root.addView(rowSend.box);
        rowEnabled(rowSend, false);

        // v1.56 Talk bar (Amendment A): bordered gradient
        // container, main label + sub-line, the existing touch
        // handling moved onto the container unchanged.
        talkBar = new LinearLayout(this);
        talkBar.setOrientation(LinearLayout.VERTICAL);
        talkBar.setGravity(android.view.Gravity.CENTER);
        talkBar.setEnabled(false);
        talkMainLabel = new TextView(this);
        talkMainLabel.setText("HOLD TO TALK");
        talkMainLabel.setTextSize(20);
        talkMainLabel.setTypeface(null, android.graphics.Typeface.BOLD);
        talkMainLabel.setLetterSpacing(0.04f);
        talkMainLabel.setTextColor(0xFFFFFFFF);
        if (fontDisplay != null) talkMainLabel.setTypeface(fontDisplay);
        talkMainLabel.setGravity(android.view.Gravity.CENTER);
        talkBar.addView(talkMainLabel);
        talkSubLabel = new TextView(this);
        talkSubLabel.setText("release to send · or tap to start / stop");
        talkSubLabel.setTextSize(11.5f);
        talkSubLabel.setTextColor(0xFFEDE7F6);
        if (fontText != null) talkSubLabel.setTypeface(fontText);
        talkSubLabel.setGravity(android.view.Gravity.CENTER);
        talkBar.addView(talkSubLabel);
        talkBar.setOnTouchListener(new android.view.View.OnTouchListener() {
            @Override public boolean onTouch(android.view.View v, android.view.MotionEvent event) {
                return handleTalkTouch(event);
            }
        });
        root.addView(talkBar);

        rowPlayNote = makeRow("Play my last note", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { playLastRecording(); }
        });
        root.addView(rowPlayNote.box);
        rowEnabled(rowPlayNote, false);

        // v1.66: the hardware-keys paragraph is now ONE row —
        // its only real fact (the key mapping) as label + state.
        rowHwKeys = makeRow("Hardware keys", null);
        rowHwKeys.state.setText("Vol ↓ talk · Vol ↑ repeat");
        rowHwKeys.state.setTextSize(13);
        root.addView(rowHwKeys.box);

        rowShareLog = makeRow("Share log as file", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { shareLogFile(); }
        });
        root.addView(rowShareLog.box);

        // v1.66: "Share redacted report" REMOVED — dead since
        // share-as-file became the standing rule (Palette agreed).

        rowLog = makeRow("Log", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleLog(); }
        });
        rowLog.state.setText("Hidden");
        rowLog.state.setTextColor(0xFF9AA3B5);
        root.addView(rowLog.box);

        logView = new TextView(this);
        logView.setTextSize(12);
        logView.setTextIsSelectable(true);
        logView.setMovementMethod(new ScrollingMovementMethod());
        int logH = (int) (420 * getResources().getDisplayMetrics().density);
        logView.setLayoutParams(new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, logH));
        logView.setVisibility(android.view.View.GONE);
        root.addView(logView);

        // v1.6 main screen: status + one big Talk button + a settings cog.
        // Everything else built above is reparented into the cog panel.
        mainRoot = new LinearLayout(this);
        mainRoot.setOrientation(LinearLayout.VERTICAL);
        mainRoot.setPadding(dp(16), dp(14), dp(16), dp(15));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        mainRoot.addView(header);

        // v1.56 surface (Amendment A; the HTML mockup is the
        // reference): the ROOT is the field — mainRoot's background
        // is the state gradient, set by refreshPresence(). The
        // presence block is transparent and is the ONE flexing
        // zone; everything else is fixed-height.
        stateBlock = new LinearLayout(this);
        stateBlock.setOrientation(LinearLayout.VERTICAL);
        stateBlock.setGravity(android.view.Gravity.CENTER);
        stateBlock.setLayoutParams(new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f));
        mainRoot.addView(stateBlock);

        // The Presence ring (Amendment B2): diameter 50% of
        // screen width, capped at 40% of the flex-zone height.
        android.util.DisplayMetrics dm0 = getResources().getDisplayMetrics();
        int flexPx = dm0.heightPixels - dp(347);
        int ringSize = Math.min((int) (dm0.widthPixels * 0.50f),
                (int) (Math.max(flexPx, dp(200)) * 0.40f));
        ringBox = new android.widget.FrameLayout(this);
        ringBox.setLayoutParams(new LinearLayout.LayoutParams(ringSize, ringSize));
        stateBlock.addView(ringBox);
        ringOuter = new android.view.View(this);
        ringOuter.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                ringSize, ringSize));
        ringBox.addView(ringOuter);
        ringInner = new android.view.View(this);
        int innerSize = (int) (ringSize * 0.75f);
        android.widget.FrameLayout.LayoutParams innerLp =
                new android.widget.FrameLayout.LayoutParams(innerSize, innerSize);
        innerLp.gravity = android.view.Gravity.CENTER;
        ringInner.setLayoutParams(innerLp);
        ringBox.addView(ringInner);
        ringCore = new TextView(this);
        ringCore.setText("🎤");
        ringCore.setTextSize(30);
        ringCore.setGravity(android.view.Gravity.CENTER);
        int coreSize = (int) (ringSize * 0.5f);
        android.widget.FrameLayout.LayoutParams coreLp =
                new android.widget.FrameLayout.LayoutParams(coreSize, coreSize);
        coreLp.gravity = android.view.Gravity.CENTER;
        ringCore.setLayoutParams(coreLp);
        ringBox.addView(ringCore);

        stateWordView = new TextView(this);
        stateWordView.setText("OFFLINE");
        stateWordView.setTextSize(34);
        stateWordView.setTypeface(null, android.graphics.Typeface.BOLD);
        stateWordView.setLetterSpacing(0.06f);
        stateWordView.setGravity(android.view.Gravity.CENTER);
        stateWordView.setTextColor(0xFFF4F0FF);
        if (fontDisplay != null) stateWordView.setTypeface(fontDisplay);
        LinearLayout.LayoutParams wordLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        wordLp.setMargins(0, dp(18), 0, 0);
        stateWordView.setLayoutParams(wordLp);
        stateBlock.addView(stateWordView);

        stateSentenceView = new TextView(this);
        stateSentenceView.setTextSize(13.5f);
        stateSentenceView.setGravity(android.view.Gravity.CENTER);
        stateSentenceView.setTextColor(0xFFEDE7F6);
        if (fontText != null) stateSentenceView.setTypeface(fontText);
        stateSentenceView.setMinLines(2);
        stateSentenceView.setMaxLines(3);
        stateSentenceView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        stateSentenceView.setLineSpacing(0, 1.25f);
        stateSentenceView.setPadding(dp(24), 0, dp(24), 0);
        // v1.62 (Stuart): FIXED height — the mic/ring is the heart
        // of the screen and must never be pushed by text. The box
        // reserves line 1 + up to two line-2 lines; wording fills
        // or wraps inside it, nothing above it ever moves.
        LinearLayout.LayoutParams sentLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(64));
        sentLp.setMargins(0, dp(8), 0, 0);
        stateSentenceView.setLayoutParams(sentLp);
        stateBlock.addView(stateSentenceView);

        // v1.59 (Stuart): the whole presence area is a Talk surface
        // too — the bar alone was too small a target. Same handler
        // and press/release/tap semantics; inert while the Console
        // is open (the block shrinks but stays visible there).
        stateBlock.setOnTouchListener(new android.view.View.OnTouchListener() {
            @Override public boolean onTouch(android.view.View v, android.view.MotionEvent event) {
                if (settingsShown) return false;
                return handleTalkTouch(event);
            }
        });

        // v1.56: no separate status line (Amendment A point b) —
        // setStatus() text folds into the sentence line via
        // refreshPresence(). statusView exists only as a legacy
        // sink for existing writers; it is never attached.
        statusView = new TextView(this);
        statusView.setText("Not connected");

        // v1.61 (Stuart): the log ticker strip is GONE from the
        // surface ("pointless"). The log itself still lives in the
        // Console's Diagnostics card. Fields stay declared (null)
        // for the guarded writers in appendLogUi/toggleSettings.

        // Quick tray: three translucent cells at a FIXED 64dp,
        // text only (Amendment A catch 7). The Shut-Up cell joins
        // in the reparent pass below at flex 1.4.
        trayBox = new LinearLayout(this);
        trayBox.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams trayLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(64));
        trayLp.setMargins(0, dp(10), 0, 0);
        trayBox.setLayoutParams(trayLp);
        mainRoot.addView(trayBox);

        trayRepeatButton = new TextView(this);
        trayRepeatButton.setText("▶ Repeat");
        trayRepeatButton.setGravity(android.view.Gravity.CENTER);
        trayRepeatButton.setSingleLine(true);
        trayRepeatButton.setTextSize(13.5f);
        trayRepeatButton.setTextColor(0xFFEDE7F6);
        if (fontTextSemi != null) trayRepeatButton.setTypeface(fontTextSemi);
        trayRepeatButton.setBackground(stripBg(0x17FFFFFF, 0x66B9A9E8, 12));
        LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(
                0, dp(64), 1f);
        cellLp.setMargins(0, 0, dp(7), 0);
        trayRepeatButton.setLayoutParams(cellLp);
        trayRepeatButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { repeatLastReply(); }
        });
        trayBox.addView(trayRepeatButton);

        trayTokenButton = new TextView(this);
        trayTokenButton.setText("Tokens");
        trayTokenButton.setGravity(android.view.Gravity.CENTER);
        trayTokenButton.setSingleLine(true);
        trayTokenButton.setTextSize(13.5f);
        trayTokenButton.setTextColor(0xFFEDE7F6);
        if (fontTextSemi != null) trayTokenButton.setTypeface(fontTextSemi);
        trayTokenButton.setBackground(stripBg(0x17FFFFFF, 0x66B9A9E8, 12));
        trayTokenButton.setLayoutParams(new LinearLayout.LayoutParams(
                0, dp(64), 1f));
        ((LinearLayout.LayoutParams) trayTokenButton.getLayoutParams())
                .setMargins(0, 0, dp(7), 0);
        trayTokenButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                try {
                    sendBroadcast(new Intent(MainActivity.this,
                            TokenCheckReceiver.class)
                            .setAction(TokenCheckReceiver.ACTION_TOKEN));
                } catch (Exception e) {
                    log("Token check could not start: " + e.getMessage());
                }
            }
        });
        trayBox.addView(trayTokenButton);

        settingsBox = new LinearLayout(this);
        settingsBox.setOrientation(LinearLayout.VERTICAL);
        settingsScroll = new ScrollView(this);
        settingsScroll.addView(settingsBox);
        settingsScroll.setVisibility(android.view.View.GONE);
        settingsScroll.setLayoutParams(new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 3f));

        // v1.64: an ImageView — the cog/✕ glyphs are rendered to
        // ink-sized bitmaps (see refreshCogIcon); as text they
        // kept clipping in the chip on the Flip's font stack.
        settingsButton = new android.widget.ImageView(this);
        settingsButton.setContentDescription("Settings");
        settingsButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleSettings(); }
        });

        volumeButton = new Button(this);
        volumeButton.setTextSize(20);
        volumeButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { showVolumeDialog(); }
        });
        refreshVolumeButton();

        keyStateButton = new Button(this);
        keyStateButton.setTextSize(12);
        keyStateButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    log("Opening Accessibility settings — \"Alli Walkie-Talkie keys\""
                            + " under Installed apps decides whether the volume"
                            + " rocker runs the walkie or the volume.");
                } catch (Exception e) {
                    log("Could not open Accessibility settings: " + e.getMessage());
                }
            }
        });
        refreshKeyStateButton();

        // v1.54 W1 console: the settings panel groups into four
        // cards instead of one flat column. Cards are created in
        // settingsBox first; the reparent pass routes each control
        // to its card (order within a card follows build order).
        LinearLayout cardConn = makeCard("CONNECTION");
        LinearLayout cardSpeech = makeCard("SPEECH");
        LinearLayout cardVoices = makeCard("PER-CHAT VOICES");
        cardVoicesView = cardVoices;
        LinearLayout cardTalk = makeCard("TALK & SEND");
        LinearLayout cardDiag = makeCard("DIAGNOSTICS");
        LinearLayout cardSetup = makeCard("SETUP");
        // v1.72: PHRASE BANK card — the bank is data (PhraseBank);
        // rows test-speak entries, and Add phrase writes a new
        // entry to the runtime store without a rebuild.
        LinearLayout cardPhrases = makeCard("PHRASE BANK");
        phraseBox = new LinearLayout(this);
        phraseBox.setOrientation(LinearLayout.VERTICAL);
        cardPhrases.addView(phraseBox);
        settingsBox.addView(cardConn);
        settingsBox.addView(cardSpeech);
        settingsBox.addView(cardPhrases);
        settingsBox.addView(cardVoices);
        settingsBox.addView(cardTalk);
        settingsBox.addView(cardDiag);
        settingsBox.addView(cardSetup);

        while (root.getChildCount() > 0) {
            android.view.View child = root.getChildAt(0);
            root.removeView(child);
            if (child == title) {
                child.setLayoutParams(new LinearLayout.LayoutParams(
                        0, LayoutParams.WRAP_CONTENT, 1f));
                header.addView(child);
            } else if (child == talkBar) {
                // Added after the header/status below, so it owns the middle.
            } else if (child == speakerOverrideButton) {
                // The Shut-Up state cell: tray's third cell, flex
                // 1.4 like the mockup, fixed 64dp (Amendment A).
                child.setLayoutParams(new LinearLayout.LayoutParams(
                        0, dp(64), 1.4f));
                trayBox.addView(child);
            } else if (child == rowConnect.box || child == rowAutoConnect.box
                    || child == rowBtSignal.box) {
                cardConn.addView(child);
            } else if (child == rowAutospeak.box || child == rowEngine.box
                    || child == rowVoice.box || child == rowShutUp.box) {
                cardSpeech.addView(child);
            } else if (child == chatField || child == rowSend.box
                    || child == rowPlayNote.box || child == rowHwKeys.box) {
                cardTalk.addView(child);
            } else if (child == sideChatsBox) {
                cardVoices.addView(child);
            } else if (child == rowSetupToggle.box || child == setupBox) {
                cardSetup.addView(child);
            } else {
                cardDiag.addView(child);
            }
        }
        // v1.57 (Amendment B1): the title owns row 1 alone; the
        // chips drop to their own right-aligned row at a uniform
        // 28dp. Settings is the COG — Stuart's standing rule
        // ("anytime we have settings it's a standard"), overriding
        // the CONSOLE › text chip.
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setGravity(android.view.Gravity.RIGHT | android.view.Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams chipRowLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(28));
        chipRowLp.setMargins(0, dp(8), 0, 0);
        chipRow.setLayoutParams(chipRowLp);
        // Insert directly under the title row — the presence
        // block and strips were added to mainRoot earlier.
        mainRoot.addView(chipRow, 1);
        styleChip(keyStateButton);
        styleChip(volumeButton);
        // Cog chip: the same pill the text chips wear, with the
        // glyph as a centred image (v1.64).
        android.graphics.drawable.GradientDrawable cogBg =
                new android.graphics.drawable.GradientDrawable();
        cogBg.setColor(0x1AFFFFFF);
        cogBg.setStroke(dp(1), 0x66B9A9E8);
        cogBg.setCornerRadius(dp(99));
        settingsButton.setBackground(cogBg);
        settingsButton.setPadding(dp(7), dp(4), dp(7), dp(4));
        settingsButton.setScaleType(
                android.widget.ImageView.ScaleType.CENTER_INSIDE);
        refreshCogIcon();
        // v1.65: chip heights WRAP (28dp floor via minimum height
        // in styleChip / below) instead of fixed 28dp — on the
        // Flip the chip WORDS clipped slightly (system font scale
        // inflates sp text; a fixed dp box can't follow). Chips
        // now breathe with the text; identical at 1.0 scale.
        LinearLayout.LayoutParams chipLp1 = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        keyStateButton.setLayoutParams(chipLp1);
        chipRow.addView(keyStateButton);
        LinearLayout.LayoutParams chipLp2 = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        chipLp2.setMargins(dp(6), 0, 0, 0);
        volumeButton.setLayoutParams(chipLp2);
        chipRow.addView(volumeButton);
        LinearLayout.LayoutParams chipLp3 = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        chipLp3.setMargins(dp(6), 0, 0, 0);
        settingsButton.setLayoutParams(chipLp3);
        settingsButton.setMinimumHeight(dp(28));
        chipRow.addView(settingsButton);

        setTalkStyle(0);
        // v1.62 (Stuart): the Talk bar is GONE — press-anywhere
        // won, a button no longer makes sense. In its place, one
        // quiet caption line so the gesture stays discoverable.
        // talkBar itself is still built (unattached); setTalkStyle
        // writes to it harmlessly, and the ring/word carry the
        // recording feedback now.
        talkHintView = new TextView(this);
        TextView talkHint = talkHintView;
        talkHint.setText("Hold anywhere to talk · release to send"
                + " · tap to start / stop");
        talkHint.setTextSize(11.5f);
        talkHint.setTextColor(0xFFB9A9E8);
        if (fontText != null) talkHint.setTypeface(fontText);
        talkHint.setGravity(android.view.Gravity.CENTER);
        talkHint.setPadding(0, dp(12), 0, dp(12));
        talkHint.setLayoutParams(new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        mainRoot.addView(talkHint);
        mainRoot.addView(settingsScroll);

        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int wDp = (int) (dm.widthPixels / dm.density);
        int hDp = (int) (dm.heightPixels / dm.density);
        if (Math.min(wDp, hDp) <= 430 && Math.max(wDp, hDp) <= 520) {
            mainRoot.setPadding(12, 12, 12, 12);
            title.setTextSize(12);
            if (stateWordView != null) stateWordView.setTextSize(26);
            // v1.56: the ring self-scales (47% of width); the Talk
            // bar drops to the small-display height (spec §6 ~80dp).
            if (talkBar != null && talkBar.getLayoutParams() != null) {
                talkBar.getLayoutParams().height = dp(84);
            }
            log("Small/cover display layout active (" + wDp + "x" + hDp + " dp).");
        }
        // v1.59: one code path for tray cell heights — all three
        // cells share edges exactly, and font padding (Inter's is
        // generous, worse across two mixed-size lines) is excluded
        // so the two-line Shut-Up cell can't ride short.
        for (int i = 0; i < trayBox.getChildCount(); i++) {
            android.view.View cell = trayBox.getChildAt(i);
            LinearLayout.LayoutParams lp =
                    (LinearLayout.LayoutParams) cell.getLayoutParams();
            lp.height = dp(64);
            cell.setLayoutParams(lp);
            if (cell instanceof TextView) {
                ((TextView) cell).setIncludeFontPadding(false);
            }
        }

        refreshPhraseUi();
        refreshModeUi();
        setContentView(mainRoot);

        // v1.54: 1 Hz presence refresh — the state field follows
        // recording / speaking / link / route without every producer
        // having to know about it.
        presenceTicker = new Runnable() {
            @Override public void run() {
                refreshPresence();
                ui.postDelayed(presenceTicker, 1000);
            }
        };
        ui.post(presenceTicker);

        // v1.58: Inter across the whole Console (Amendment C).
        applyFontsToTree(settingsScroll);

        pairing = new Pairing(nodeId, identityMac, "1.0", new java.util.function.Supplier<String>() {
            @Override public String get() { return prefs.getString("sdk_token", ""); }
        });
        controller = new SetupController(pairing, setupHost, "1.0");
        controller.setNodeId(nodeId);
        lastVoiceFile = new java.io.File(getFilesDir(), "last_voice.wav");
        if (lastVoiceFile.exists()) rowEnabled(rowPlayNote, true);
        log("Identity ready: " + bleName + " / " + nodeId);
        if (LogStore.readCrash() != null) {
            log("⚠ A crash was recorded on an earlier run — its stack trace"
                    + " tops the Share log file.");
        }
        if (prefs.getBoolean("auto_connect", false)) {
            log("Auto-connect is ON — connecting the link…");
            connectLink();
        }
    }

    @Override
    protected void onDestroy() {
        SpeechState.setInterruptHook(null);
        destroyed = true;
        linkWanted = false;
        linkGeneration++;
        ui.removeCallbacks(reconnectRunnable);
        ui.removeCallbacks(talkHoldRunnable);
        ui.removeCallbacks(volDownHoldRunnable);
        stopKeepAlive();
        recording = false;
        if (recorder != null) { try { recorder.release(); } catch (Exception ignored) {} recorder = null; }
        if (player != null) { player.release(); player = null; }
        if (localTts != null) {
            try { localTts.stop(); localTts.shutdown(); } catch (Exception ignored) {}
            localTts = null;
        }
        if (presenceTicker != null) ui.removeCallbacks(presenceTicker);
        if (linkClient != null) { linkClient.disconnect(); linkClient = null; }
        if (advertising) stopAdvertising();
        super.onDestroy();
    }

    void log(final String msg) {
        LogStore.appendLine(msg);
        ui.post(new Runnable() {
            @Override public void run() {
                // The surface log ticker always shows the latest
                // line (W3 heartbeat; mono text per the mockup).
                // (v1.61: ticker removed; the log view is the log's home.)
                if (logView == null) return;
                String prev = logView.getText().toString();
                logView.setText(prev + (prev.isEmpty() ? "" : "\n") + msg);
            }
        });
    }

    /**
     * Share the session log as a .txt file (v1.26; Stuart's request —
     * send the whole log as an attachment instead of copy/paste,
     * which truncates). The file leads with the last recorded crash
     * trace, if any, then the persisted log, which survives restarts
     * and so includes the run-up to any crash.
     */
    void shareLogFile() {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("Alli Walkie-Talkie log — shared ").append(LogStore.stamp()).append("\n");
            sb.append("App: ").append(LogStore.version(this)).append("\n\n");
            String crash = LogStore.readCrash();
            if (crash != null) {
                sb.append("----- LAST RECORDED CRASH -----\n").append(crash).append("\n");
            }
            sb.append("----- SESSION LOG (persisted across restarts, newest last) -----\n");
            String persisted = LogStore.readAll();
            if (persisted != null && !persisted.isEmpty()) sb.append(persisted);
            else sb.append(logView.getText().toString());
            java.io.File dir = new java.io.File(getCacheDir(), "shared");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "walkie-log.txt");
            java.io.FileWriter w = new java.io.FileWriter(f);
            w.write(sb.toString());
            w.close();
            String content = sb.toString();
            saveLogToDownloads(content);
            android.net.Uri uri = android.net.Uri.parse(
                    "content://" + LogProvider.AUTHORITY + "/walkie-log.txt");
            android.content.Intent send = new android.content.Intent(
                    android.content.Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(android.content.Intent.EXTRA_STREAM, uri);
            send.putExtra(android.content.Intent.EXTRA_SUBJECT, "Alli Walkie-Talkie log");
            send.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            // Without the URI in ClipData, the read grant often does
            // not reach the receiving app (v1.26 shares arrived at
            // Muse with no attachment).
            send.setClipData(android.content.ClipData.newRawUri("walkie log", uri));
            startActivity(android.content.Intent.createChooser(send, "Share walkie log"));
            log("Log shared as a file (" + content.length() + " chars).");
        } catch (Exception e) {
            log("Share log failed: " + e.getMessage());
        }
    }

    /**
     * Also drop the shared log into the phone's Downloads folder
     * (v1.27), where any attachment picker can reach it — the app's
     * own copies live in private storage no picker can browse.
     * Replaces any previous walkie-log.txt there. MediaStore needs
     * no permission on Android 10+.
     */
    void saveLogToDownloads(String content) {
        if (android.os.Build.VERSION.SDK_INT < 29) return;
        try {
            android.content.ContentResolver cr = getContentResolver();
            android.net.Uri collection = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            cr.delete(collection,
                    android.provider.MediaStore.Downloads.DISPLAY_NAME + "=?",
                    new String[] { "walkie-log.txt" });
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, "walkie-log.txt");
            cv.put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain");
            android.net.Uri uri = cr.insert(collection, cv);
            if (uri == null) { log("Downloads save failed: insert returned null."); return; }
            java.io.OutputStream out = cr.openOutputStream(uri);
            out.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.close();
            log("Log also saved to Downloads/walkie-log.txt — attachable from any file picker.");
        } catch (Exception e) {
            log("Downloads save failed: " + e.getMessage());
        }
    }

    // ---------- Stage 3 link ----------

    void toggleLink() {
        if (linkClient != null) disconnectLink();
        else connectLink();
    }

    void disconnectLink() {
        linkWanted = false;
        linkGeneration++;
        LinkHolder.client = null;
        ui.removeCallbacks(reconnectRunnable);
        stopKeepAlive();
        if (linkClient != null) {
            linkClient.disconnect();
            linkClient = null;
        }
        rowEnabled(rowSend, false);
        talkBar.setEnabled(false);
        setConnectState(false);
        linkConnected = false;
        agentActivity = "";
        setStatus("Not connected");
        WalkieWidget.setStatus(this, "Not connected");
        WalkieWidget.setRouteLine(this, "");
        log("Link disconnected by user");
    }

    void connectLink() {
        if (linkClient != null) return;
        if (prefs.getString("pairing_record", "").isEmpty()) {
            log("No pairing record saved — run the Stage 2 pairing first.");
            return;
        }
        linkWanted = true;
        final int gen = ++linkGeneration;
        setStatus("Connecting…");
        WalkieWidget.setStatus(this, "Connecting…");
        linkClient = new LinkClient(new LinkClient.Store() {
            @Override public String getPairingJson() { return prefs.getString("pairing_record", ""); }
            @Override public void savePairingJson(String json) {
                prefs.edit().putString("pairing_record", json).apply();
            }
            @Override public String getSdkToken() { return prefs.getString("sdk_token", ""); }
        }, new LinkClient.Events() {
            @Override public void log(String line) {
                if (gen == linkGeneration) MainActivity.this.log(line);
            }
            @Override public void onRegistered() {
                if (gen != linkGeneration || destroyed) return;
                reconnectAttempts = 0;
                startKeepAlive();
                LinkHolder.client = linkClient;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (gen != linkGeneration || destroyed) return;
                        rowEnabled(rowSend, true);
                        talkBar.setEnabled(true);
                        setConnectState(true);
                        linkConnected = true;
                        if (statusView != null) statusView.setText("Connected — ready");
                        WalkieWidget.setStatus(MainActivity.this, "● Connected — ready");
                        WalkieWidget.setRouteLine(MainActivity.this, widgetRouteLine());
                    }
                });
            }
            @Override public void onDisconnected(String reason) {
                if (gen != linkGeneration) return;
                LinkHolder.client = null;
                stopKeepAlive();
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (gen != linkGeneration) return;
                        linkClient = null;
                        rowEnabled(rowSend, false);
                        talkBar.setEnabled(false);
                        setConnectState(false);
                        linkConnected = false;
                        agentActivity = "";
                        if (statusView != null) statusView.setText("Not connected");
                        WalkieWidget.setStatus(MainActivity.this, "Not connected");
                        WalkieWidget.setRouteLine(MainActivity.this, "");
                        maybeScheduleReconnect(reason);
                    }
                });
            }
            @Override public void onTtsReady(String mp3Path) {
                if (gen == linkGeneration) {
                    lastReplyMp3Path = mp3Path;
                    persistLastReply();
                    // v1.72: server TTS is chat speech — modes +
                    // the silence latch govern it like any reply.
                    if (chatSpeechAllowed()) playMp3(mp3Path);
                    else log("Server reply audio held — speech mode is "
                            + modeName(speechMode()) + ".");
                }
            }
            @Override public void onTtsUnavailable(String messageId, String replyText) {
                if (gen == linkGeneration && chatSpeechAllowed()) speakLocal(replyText);
            }
            @Override public void onSpeak(String chunk, boolean flush) {
                if (gen == linkGeneration) speakChunk(chunk, flush);
            }
            @Override public void onExternalReply(String messageId, String replyText) {
                if (gen == linkGeneration) handleExternalReply(messageId, replyText);
            }
            @Override public void onLiveReplyPartial(String messageId, int spokenChars) {
                if (gen == linkGeneration) noteLivePartial(messageId, spokenChars);
            }
            @Override public void onSideReply(String sessionId, String messageId, String replyText) {
                if (gen == linkGeneration) handleSideReply(sessionId, messageId, replyText);
            }
            @Override public void onSessionSeen(String sessionId, String title) {
                if (gen == linkGeneration) noteSideSession(sessionId, title);
            }
            @Override public void onAgentStatus(String activity) {
                // v1.46 widget thinking status: mirror agent activity on
                // the widget; "online" means idle, so revert to ready.
                // v1.47: bare activity only, no "Alli: " prefix (Stuart
                // 11:19, live feedback on v1.46).
                if (gen == linkGeneration) {
                    // v1.55: the activity feeds the Presence WORKING
                    // state word as well as the widget status line.
                    if ("online".equals(activity)) {
                        agentActivity = "";
                        WalkieWidget.setStatus(getApplicationContext(), "● Connected — ready");
                        WalkieWidget.setRouteLine(getApplicationContext(), widgetRouteLine());
                    } else {
                        agentActivity = activity;
                        WalkieWidget.setStatus(getApplicationContext(), activity);
                    }
                }
            }
            @Override public void onTurnOver() {
                // Queued behind already-posted chunk speaks (ui FIFO),
                // so "over" always lands after the turn's last words.
                // Deliberately NOT via speakChunk/speakLocal: "over"
                // must not become the repeatable last reply.
                if (gen == linkGeneration) ui.post(new Runnable() {
                    @Override public void run() {
                        // v1.72: "over" is chat speech — Firehose only.
                        if (gen == linkGeneration && chatSpeechAllowed()) {
                            speakWithMode("over", false);
                        }
                    }
                });
            }
        }, nodeId, "1.0", getCacheDir());
        log("Connecting link…");
        linkClient.connectAsync();
    }

    // ---------- auto-connect / keep-alive / reconnect ----------

    void refreshAutoConnectButton() {
        boolean on = prefs.getBoolean("auto_connect", false);
        rowToggle(rowAutoConnect, on);
    }

    void toggleAutoConnect() {
        boolean on = !prefs.getBoolean("auto_connect", false);
        prefs.edit().putBoolean("auto_connect", on).apply();
        refreshAutoConnectButton();
        if (on) {
            log("Auto-connect ON — the link connects at launch, stays up in the"
                    + " background, and retries a few times if it drops.");
            if (linkClient == null) connectLink();
        } else {
            log("Auto-connect OFF.");
            ui.removeCallbacks(reconnectRunnable);
        }
    }

    // ---------- autospeak: replies to main-app messages ----------

    // ---------- v1.72 speech modes ----------

    int speechMode() {
        int m = prefs.getInt("speech_mode", MODE_PHRASES);
        return (m >= MODE_FIREHOSE && m <= MODE_SHUTUP) ? m : MODE_PHRASES;
    }

    static String modeName(int m) {
        return m == MODE_FIREHOSE ? "Firehose"
                : m == MODE_SHUTUP ? "Shut up" : "Phrases";
    }

    /** Mode state visible as name + state only (Stuart's rule):
     *  the tray cell and the Console row both show just the mode. */
    void refreshModeUi() {
        int m = speechMode();
        if (rowAutospeak != null) {
            rowAutospeak.state.setText(modeName(m) + " ›");
            rowAutospeak.state.setTextColor(0xFFCBBDEE);
            rowAutospeak.label.setTextColor(0xFFEDE7F6);
        }
        if (speakerOverrideButton != null) {
            speakerOverrideButton.setTextSize(13.5f);
            speakerOverrideButton.setSingleLine(true);
            if (fontTextSemi != null) {
                speakerOverrideButton.setTypeface(fontTextSemi);
            }
            speakerOverrideButton.setText("Mode: " + modeName(m));
            // Amber marks the loudest state (Firehose), as it
            // marked the loud Shut-Up state before.
            boolean loud = m == MODE_FIREHOSE;
            speakerOverrideButton.setTextColor(
                    loud ? 0xFF211709 : 0xFFF4F0FF);
            speakerOverrideButton.setBackground(loud
                    ? stripBg(0xFFFFB340, 0xFFFFB340, 12)
                    : stripBg(0x4D000000, 0xFF6B573F, 12));
        }
        refreshPresence();
    }

    void cycleSpeechMode() {
        int m = (speechMode() + 1) % 3;
        prefs.edit().putInt("speech_mode", m).apply();
        if (m == MODE_SHUTUP) {
            // Nothing speaks: switching to Shut up stops current
            // speech too (v1.69 interrupt behaviour, kept).
            interruptSpeech();
        }
        if (m == MODE_FIREHOSE) {
            SpeechState.clearSilence();
        }
        log("Speech mode: " + modeName(m) + (m == MODE_FIREHOSE
                ? " — chat replies read aloud (route gate applies)."
                : m == MODE_PHRASES
                    ? " — chat silent; Alli's triggered phrases speak."
                    : " — nothing speaks, except the summons knocks."));
        refreshModeUi();
        WalkieWidget.setRouteLine(this, widgetRouteLine());
    }

    /** Chat speech (bound turns, external + side replies, "over",
     *  server TTS) happens only in Firehose and never through the
     *  silence latch. Phrase speech has its own gate (firePhrase). */
    boolean chatSpeechAllowed() {
        return speechMode() == MODE_FIREHOSE && !SpeechState.isMuted();
    }

    // ---------- speaker override: read aloud without a BT/wired route (v1.53) ----------

    void refreshSpeakerOverrideButton() {
        // v1.72: this refreshes only the Console's Speaker
        // override row (the Firehose route gate). The tray cell
        // shows the speech MODE now (refreshModeUi). Name + state
        // only; amber marks the loud state (override on).
        boolean override = prefs.getBoolean("speaker_override", false);
        if (rowShutUp != null) {
            rowShutUp.state.setText(override ? "ON" : "OFF");
            if (override) {
                rowShutUp.box.setBackground(stripBg(0xFFFFB340, 0xFFFFB340, 12));
                rowShutUp.label.setTextColor(0xFF1A1526);
                rowShutUp.state.setTextColor(0xFF1A1526);
            } else {
                rowShutUp.box.setBackground(stripBg(0x14FFFFFF, 0x26FFFFFF, 12));
                rowShutUp.label.setTextColor(0xFFEDE7F6);
                rowShutUp.state.setTextColor(0xFFCBBDEE);
            }
        }
        refreshPresence();
    }

    // ---------- v1.54 W3/W1 surface helpers (Palette design) ----------

    /** v1.66 console row: dark strip, label LEFT (Manrope 500,
     *  15sp), state/value RIGHT (Manrope 600) — Palette's row
     *  ruling. Brightness carries toggle state (rowToggle). The
     *  "keep" tag exempts both texts from applyFontsToTree so the
     *  500/600 weights survive console opens. */
    Row makeRow(String label, android.view.View.OnClickListener click) {
        Row r = new Row();
        r.box = new LinearLayout(this);
        r.box.setOrientation(LinearLayout.HORIZONTAL);
        r.box.setGravity(android.view.Gravity.CENTER_VERTICAL);
        r.box.setBackground(stripBg(0x14FFFFFF, 0x26FFFFFF, 12));
        r.box.setMinimumHeight(dp(52));
        r.box.setPadding(dp(14), dp(6), dp(14), dp(6));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        blp.setMargins(0, dp(8), 0, 0);
        r.box.setLayoutParams(blp);
        r.label = new TextView(this);
        r.label.setText(label);
        r.label.setTextSize(15);
        r.label.setTextColor(0xFFEDE7F6);
        if (fontTextMedium != null) r.label.setTypeface(fontTextMedium);
        r.label.setSingleLine(true);
        r.label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        r.label.setTag("keep");
        r.label.setLayoutParams(new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f));
        r.box.addView(r.label);
        r.state = new TextView(this);
        r.state.setTextSize(15);
        r.state.setTextColor(0xFFCBBDEE);
        if (fontTextSemi != null) r.state.setTypeface(fontTextSemi);
        r.state.setSingleLine(true);
        r.state.setTag("keep");
        r.box.addView(r.state);
        if (click != null) r.box.setOnClickListener(click);
        return r;
    }

    /** Toggle row state: ON bright, OFF dimmed — no words spent. */
    void rowToggle(Row r, boolean on) {
        if (r == null) return;
        r.state.setText(on ? "ON" : "OFF");
        r.state.setTextColor(on ? 0xFFCBBDEE : 0xFF9AA3B5);
        r.label.setTextColor(on ? 0xFFEDE7F6 : 0xFF9AA3B5);
    }

    void rowEnabled(Row r, boolean en) {
        if (r == null) return;
        r.box.setClickable(en);
        r.box.setAlpha(en ? 1f : 0.45f);
    }

    /** Connect row state: word + brightness, per the row ruling. */
    void setConnectState(boolean connected) {
        if (rowConnect == null) return;
        rowConnect.state.setText(connected ? "Connected" : "Not connected");
        rowConnect.state.setTextColor(connected ? 0xFFCBBDEE : 0xFF9AA3B5);
    }

    /** A console card: tinted rounded panel with a bold header. */
    LinearLayout makeCard(String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(12));
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xFF2A2438);
        bg.setCornerRadius(dp(14));
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, dp(6));
        card.setLayoutParams(lp);
        TextView h = new TextView(this);
        h.setText(title);
        h.setTextSize(12);
        h.setLetterSpacing(0.14f);
        h.setTypeface(null, android.graphics.Typeface.BOLD);
        h.setTextColor(0xFFD1C4E9);
        card.addView(h);
        return card;
    }

    /** Short label for the current output route (spec §2 words). */
    String routeLabel(boolean routed) {
        if (!routed) return "Speaker";
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    getSystemService(Context.AUDIO_SERVICE);
            if (am != null && SpeechFocus.carMode(this)) return "Car";
            if (am != null && (am.isBluetoothA2dpOn() || am.isBluetoothScoOn()
                    || am.isWiredHeadsetOn())) return "Earbuds";
        } catch (Exception ignored) {}
        return "Earbuds";
    }

    /** Spec §4: the widget's route/shut-up line. */
    String widgetRouteLine() {
        if (!linkConnected) return "";
        boolean routed = audioRouteOut();
        boolean override = prefs.getBoolean("speaker_override", false);
        int m = speechMode();
        if (m == MODE_PHRASES) return "Mode: Phrases · chat silent";
        if (m == MODE_SHUTUP) return "Mode: Shut up · summons only";
        if (override && !routed) return "Speaker override · replies will speak";
        boolean willSpeak = routed || override;
        return "Route: " + routeLabel(routed)
                + (willSpeak ? " · replies will speak" : " · replies stay silent");
    }

    /** v1.58 (Amendment C): bundle-loaded typefaces. */
    void loadFonts() {
        try {
            android.content.res.AssetManager am = getAssets();
            fontDisplay = android.graphics.Typeface.createFromAsset(
                    am, "fonts/space_grotesk_bold.ttf");
            fontText = android.graphics.Typeface.createFromAsset(
                    am, "fonts/manrope_regular.ttf");
            fontTextMedium = android.graphics.Typeface.createFromAsset(
                    am, "fonts/manrope_medium.ttf");
            fontTextSemi = android.graphics.Typeface.createFromAsset(
                    am, "fonts/manrope_semibold.ttf");
            fontTextBold = android.graphics.Typeface.createFromAsset(
                    am, "fonts/manrope_bold.ttf");
            fontMono = android.graphics.Typeface.createFromAsset(
                    am, "fonts/jetbrains_mono.ttf");
        } catch (Exception e) {
            // Presentation only — stock typefaces remain the fallback.
        }
    }

    /** Inter app-wide (Amendment C): bold views map to Inter Bold,
     *  the log view to JetBrains Mono, everything else Inter. */
    void applyFontsToTree(android.view.View v) {
        if (v == null) return;
        if (v instanceof TextView) {
            TextView t = (TextView) v;
            if ("keep".equals(t.getTag())) {
                // v1.66: console row texts keep their 500/600 weights.
            } else if (t == logView) {
                if (fontMono != null) t.setTypeface(fontMono);
            } else if (fontText != null) {
                android.graphics.Typeface cur = t.getTypeface();
                boolean bold = cur != null && cur.isBold();
                t.setTypeface(bold && fontTextBold != null ? fontTextBold : fontText);
            }
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                applyFontsToTree(g.getChildAt(i));
            }
        }
    }

    /** Rounded-rect strip/cell background in the mockup's language. */
    android.graphics.drawable.GradientDrawable stripBg(int fill, int stroke, int radiusDp) {
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setColor(fill);
        if (stroke != fill) g.setStroke(dp(1), stroke);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    /** Slim text chip styling for the header controls (point a). */
    /** v1.64: render a glyph to a bitmap sized by its TRUE ink
     *  bounds (plus padding). A text glyph inside the 28dp chip
     *  clipped on the Flip's font stack across three attempts —
     *  an image sized to the ink cannot clip, on any device. */
    android.graphics.Bitmap renderGlyph(String glyph, float sp, int color) {
        android.graphics.Paint p = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        p.setTextSize(sp * getResources().getDisplayMetrics().scaledDensity);
        p.setColor(color);
        android.graphics.Rect b = new android.graphics.Rect();
        p.getTextBounds(glyph, 0, glyph.length(), b);
        int pad = dp(2);
        android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(
                Math.max(1, b.width() + pad * 2),
                Math.max(1, b.height() + pad * 2),
                android.graphics.Bitmap.Config.ARGB_8888);
        new android.graphics.Canvas(bm).drawText(
                glyph, pad - b.left, pad - b.top, p);
        return bm;
    }

    void refreshCogIcon() {
        if (settingsButton == null) return;
        settingsButton.setImageBitmap(settingsShown
                ? renderGlyph("✕", 12, 0xFFCBBDEE)
                : renderGlyph("⚙", 15, 0xFFCBBDEE));
    }

    void styleChip(TextView b) {
        if (b == null) return;
        // Amendment B3: 11sp regular, #CBBDEE, letterSpacing 0.08 —
        // chips are deliberately the quietest text on screen.
        b.setAllCaps(false);
        b.setTextSize(11);
        if (fontText != null) b.setTypeface(fontText);
        b.setTextColor(0xFFCBBDEE);
        b.setLetterSpacing(0.08f);
        b.setIncludeFontPadding(false);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(28));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(9), dp(5), dp(9), dp(5));
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setColor(0x1AFFFFFF);
        g.setStroke(dp(1), 0x66B9A9E8);
        g.setCornerRadius(dp(99));
        b.setBackground(g);
    }

    /** An oval shape drawable for the Presence ring. */
    android.graphics.drawable.GradientDrawable ringDrawable(
            int fill, int stroke, int strokeDp, int[] gradient) {
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        if (gradient != null) {
            g.setOrientation(
                    android.graphics.drawable.GradientDrawable.Orientation.TL_BR);
            g.setColors(gradient);
        } else {
            g.setColor(fill);
        }
        if (stroke != 0) g.setStroke(dp(strokeDp), stroke);
        return g;
    }

    /**
     * W3 state field (spec §2 + Amendment A): the ROOT background
     * is the state field (radial gradient), the word + sentence
     * centre under the ring, and a fresh transient status replaces
     * the sentence while active (point b). Priority: Recording >
     * Speaking > Working > Ready/Offline. Presentation only.
     */
    void refreshPresence() {
        if (stateWordView == null || stateBlock == null) return;
        String word;
        String sentence;
        int[] field;      // radial stops: centre, mid, edge
        int ringStroke;
        int ringStrokeIn;
        android.graphics.drawable.GradientDrawable core;
        boolean routed = audioRouteOut();
        boolean override = prefs.getBoolean("speaker_override", false);
        int speechModeNow = speechMode();
        String transientNow = "";
        if (!transientStatus.isEmpty()
                && System.currentTimeMillis() - transientSetMs < 8000) {
            transientNow = transientStatus;
        }
        // Amendment B3: the sentence is ALWAYS two styled lines —
        // line 1 where/what (13.5sp, #EDE7F6), line 2 consequence
        // (12.5sp, #B9A9E8). A transient takes line 1 and leaves
        // line 2 reserved-but-empty.
        String line1;
        String line2 = "";
        if (speechModeNow == MODE_PHRASES) {
            line1 = "Connected · " + routeLabel(routed) + " route";
            line2 = "Chat silent — phrases will speak";
        } else if (speechModeNow == MODE_SHUTUP) {
            line1 = "Connected · " + routeLabel(routed) + " route";
            line2 = "Silent — only a summons knocks";
        } else if (routed || override) {
            line1 = "Connected · " + routeLabel(routed) + " route";
            line2 = override && !routed
                    ? "Alli will speak on speaker"
                    : "Alli will speak her replies";
        } else {
            line1 = "Connected · " + routeLabel(routed) + " route";
            line2 = "Replies stay silent on this route";
        }
        if (recording) {
            word = "RECORDING";
            line1 = "Listening — release to send";
            line2 = "";
            field = new int[]{0xFF5A130D, 0xFF2A0805, 0xFF140302};
            ringStroke = 0xFFE53935;
            ringStrokeIn = 0x88E53935;
            core = ringDrawable(0xFFB71C1C, 0, 0, null);
        } else if (SpeechState.speaking) {
            word = "SPEAKING";
            line1 = "Alli is speaking…";
            line2 = "";
            field = new int[]{0xFF5B34A0, 0xFF2A1450, 0xFF150A28};
            ringStroke = 0xFFB9A9E8;
            ringStrokeIn = 0x88B9A9E8;
            core = ringDrawable(0xFF7B4BD6, 0, 0, null);
        } else if (!linkConnected) {
            word = "OFFLINE";
            line1 = transientNow.isEmpty()
                    ? "Not connected — open Console to connect" : transientNow;
            line2 = "";
            field = new int[]{0xFF26262C, 0xFF17171B, 0xFF101014};
            ringStroke = 0xFF4A4A52;
            ringStrokeIn = 0xFF4A4A52;
            core = ringDrawable(0xFF2A2A32, 0, 0, null);
        } else if (!agentActivity.isEmpty()) {
            // Working: bare activity, first letter capitalised,
            // centred (Amendment A); sentence as Ready unless a
            // transient is fresher.
            String a = agentActivity;
            word = a.isEmpty() ? a
                    : Character.toUpperCase(a.charAt(0)) + a.substring(1);
            if (!transientNow.isEmpty()) { line1 = transientNow; line2 = ""; }
            field = new int[]{0xFF3B2470, 0xFF1B1136, 0xFF0D0820};
            ringStroke = 0xFFB9A9E8;
            ringStrokeIn = 0x88B9A9E8;
            core = ringDrawable(0, 0, 0, new int[]{0xFF9B5DE5, 0xFF5E2B97});
        } else {
            word = "READY";
            if (!transientNow.isEmpty()) { line1 = transientNow; line2 = ""; }
            field = new int[]{0xFF3B2470, 0xFF1B1136, 0xFF0D0820};
            ringStroke = 0xFFB9A9E8;
            ringStrokeIn = 0x88B9A9E8;
            core = ringDrawable(0, 0, 0, new int[]{0xFF9B5DE5, 0xFF5E2B97});
        }
        stateWordView.setText(word);
        android.text.SpannableStringBuilder sb =
                new android.text.SpannableStringBuilder(line1);
        if (fontTextMedium != null && line1.length() > 0) {
            sb.setSpan(new android.text.style.TypefaceSpan(fontTextMedium),
                    0, line1.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (!line2.isEmpty()) {
            sb.append("\n");
            int start = sb.length();
            sb.append(line2);
            sb.setSpan(new android.text.style.ForegroundColorSpan(0xFFB9A9E8),
                    start, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new android.text.style.RelativeSizeSpan(12.5f / 13.5f),
                    start, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        stateSentenceView.setText(sb);
        if (mainRoot != null) {
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setGradientType(
                    android.graphics.drawable.GradientDrawable.RADIAL_GRADIENT);
            bg.setColors(field);
            bg.setGradientCenter(0.5f, 0.38f);
            bg.setGradientRadius(dp(430));
            mainRoot.setBackground(bg);
        }
        if (ringOuter != null) {
            ringOuter.setBackground(ringDrawable(0x00000000, ringStroke, 3, null));
            ringInner.setBackground(ringDrawable(0x00000000, ringStrokeIn, 2, null));
            ringCore.setBackground(core);
        }
    }

    void toggleSpeakerOverride() {
        boolean on = !prefs.getBoolean("speaker_override", false);
        prefs.edit().putBoolean("speaker_override", on).apply();
        refreshSpeakerOverrideButton();
        // v1.69 (Stuart), kept: turning the override OFF stops
        // speaker playback mid-queue instead of letting it run
        // out. Routed playback (earbuds/car) isn't governed by
        // the speaker gate and is left alone. Engine stop only —
        // the silence latch belongs to "shut up" proper.
        if (!on && !audioRouteOut()) stopSpeechEngines();
        log("Speaker override " + (on
                ? "ON — in Firehose, replies read aloud on the phone speaker"
                    + " even with no headphones/car route (e.g. home alone)."
                : "OFF — in Firehose, replies need a Bluetooth/wired route again."));
        // Spec §6 retest hook: the widget must reflect the toggle.
        WalkieWidget.setRouteLine(this, widgetRouteLine());
    }

    /** Stop all live speech engines (local TTS, server-MP3 player,
     *  the widget Repeat service) and drop queued sentences.
     *  SpeechState/SpeechFocus settle through the interrupted
     *  utterance's onStop callback (watchdogs backstop). */
    void stopSpeechEngines() {
        try { if (localTts != null) localTts.stop(); } catch (Exception ignored) {}
        try {
            if (player != null) { player.stop(); player.release(); player = null; SpeechState.stop(); }
        } catch (Exception ignored) {}
        try { stopService(new Intent(this, SpeakService.class)); } catch (Exception ignored) {}
        pendingSpeech.setLength(0);
    }

    /** "Shut up" proper (v1.72 fix): stop current speech AND latch
     *  silence, so queued sentences and still-streaming chunks of
     *  the current reply cannot start her talking again — the old
     *  stop only killed the utterance playing at that instant.
     *  The latch clears when Stuart sends a new note/message or
     *  switches the mode to Firehose. */
    void interruptSpeech() {
        SpeechState.setMuted(true);
        stopSpeechEngines();
        log("Shut up — speech stopped and latched silent until your next note.");
    }

    // ---------- v1.72 phrase bank: triggers, markers, UI ----------

    private static final java.util.regex.Pattern WALKIE_MARKER =
            java.util.regex.Pattern.compile(
                    "\\[\\[walkie:(phrase|say|sfx|bank_add|bank_remove)=([^\\]]+)\\]\\]");

    /** A phrase/say marker makes the whole reply a control
     *  message: fire the phrase, never read the reply out.
     *  Returns true when a marker was present (reply consumed). */
    boolean handlePhraseMarker(String text) {
        if (text == null) return false;
        java.util.regex.Matcher m = WALKIE_MARKER.matcher(text);
        boolean consumed = false;
        while (m.find()) {
            String kind = m.group(1);
            String arg = m.group(2) == null ? "" : m.group(2).trim();
            if ("phrase".equals(kind)) {
                consumed = true;
                String trigger = arg;
                String subject = "";
                int bar = arg.indexOf('|');
                if (bar >= 0) {
                    trigger = arg.substring(0, bar).trim();
                    subject = arg.substring(bar + 1).trim();
                }
                firePhrase(trigger, subject, false);
            } else if ("say".equals(kind)) {
                consumed = true;
                speakPhraseText(arg, false, "say");
            }
        }
        return consumed;
    }

    /** Strip Habitica sfx markers from chat text, playing their
     *  sounds as they go (the XP line itself stays TEXT — in
     *  Firehose it may still be read as a normal reply; the chime
     *  rides along, per the consolidated design). */
    String stripSfxMarkers(String text) {
        if (text == null || !text.contains("[[walkie:sfx=")) return text;
        java.util.regex.Matcher m = WALKIE_MARKER.matcher(text);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            if ("sfx".equals(m.group(1))) {
                String trig = PhraseBank.normalize(m.group(2));
                PhraseBank.Entry e = PhraseBank.find(this, trig);
                if (e != null && !e.sfx.isEmpty()) {
                    if (speechMode() != MODE_SHUTUP) {
                        PhraseSounds.play(this, e.sfx);
                        log("Habitica sound: " + e.sfx + " (" + trig + ").");
                    } else {
                        log("Habitica sound held — Shut up mode.");
                    }
                } else {
                    log("Unknown sfx trigger: " + trig);
                }
                m.appendReplacement(out, "");
            }
        }
        m.appendTail(out);
        return out.toString().replaceAll("\\s+", " ").trim();
    }

    /** Bank-write markers (v1.73): Alli edits the phrase bank
     *  over the link, no rebuild —
     *  [[walkie:bank_add=<trigger>|<text>]] upserts an entry,
     *  [[walkie:bank_remove=<trigger>]] deletes one. Unlike
     *  phrase/say these do NOT consume the reply: the marker is
     *  stripped and the rest of the reply stays normal chat (an
     *  edit usually rides along with telling Stuart about it).
     *  Adds go through PhraseBank.put — never pierce entries;
     *  pierce stays Stuart's design call. */
    String applyBankMarkers(String text) {
        if (text == null || !text.contains("[[walkie:bank_")) return text;
        java.util.regex.Matcher m = WALKIE_MARKER.matcher(text);
        StringBuffer out = new StringBuffer();
        boolean changed = false;
        while (m.find()) {
            String kind = m.group(1);
            if (!"bank_add".equals(kind) && !"bank_remove".equals(kind)) continue;
            String arg = m.group(2) == null ? "" : m.group(2).trim();
            if ("bank_add".equals(kind)) {
                int bar = arg.indexOf('|');
                String trig = bar >= 0 ? arg.substring(0, bar) : arg;
                String body = bar >= 0 ? arg.substring(bar + 1).trim() : "";
                String norm = PhraseBank.normalize(trig);
                if (norm.isEmpty() || body.isEmpty()) {
                    log("Bank add ignored — needs trigger|text.");
                } else {
                    PhraseBank.put(this, norm, body);
                    changed = true;
                    log("Phrase bank: '" + norm
                            + "' saved via link marker — no rebuild needed.");
                }
            } else {
                String norm = PhraseBank.normalize(arg);
                int r = PhraseBank.remove(this, arg);
                if (r > 0) {
                    changed = true;
                    log("Phrase bank: '" + norm
                            + "' removed via link marker.");
                } else if (r < 0) {
                    log("Phrase bank: '" + norm
                            + "' is a system entry — removal refused.");
                } else {
                    log("Phrase bank: no entry '" + norm + "' to remove.");
                }
            }
            m.appendReplacement(out, "");
        }
        m.appendTail(out);
        if (changed) {
            ui.post(new Runnable() {
                @Override public void run() { refreshPhraseUi(); }
            });
        }
        return out.toString().replaceAll("\\s+", " ").trim();
    }

    /** Fire a bank phrase by trigger. Mode rules: Firehose and
     *  Phrases speak all phrases; Shut up speaks ONLY pierce
     *  entries (the summons). The silence latch blocks non-pierce
     *  phrases. Phrases speak on any route — they are deliberate
     *  attention calls for the phone-set-down scenario. */
    void firePhrase(String trigger, String subject, boolean testTap) {
        PhraseBank.Entry e = PhraseBank.find(this, trigger);
        if (e == null) {
            log("Phrase trigger not in the bank: " + trigger);
            return;
        }
        if (!e.sfx.isEmpty()) PhraseSounds.play(this, e.sfx);
        if (e.text == null || e.text.isEmpty()) {
            log("Phrase '" + e.trigger + "' is sound-only — played.");
            return;
        }
        String speak = PhraseBank.compose(e, subject);
        speakPhraseText(speak, e.pierce || testTap,
                "phrase '" + e.trigger + "'");
    }

    void speakPhraseText(final String speak, boolean pierce, String what) {
        if (speak == null || speak.trim().isEmpty()) return;
        if (!pierce) {
            if (speechMode() == MODE_SHUTUP) {
                log("Phrase held — Shut up mode (" + what + ").");
                return;
            }
            if (SpeechState.isMuted()) {
                log("Phrase held — silenced (" + what + ").");
                return;
            }
        }
        log("Speaking " + what + ": \"" + speak + "\"");
        ui.post(new Runnable() {
            @Override public void run() {
                speakWithMode(speak, true, mainProfile(), true, true);
            }
        });
    }

    /** Console PHRASE BANK card: one row per entry (tap = test-
     *  speak it, a deliberate local tap) + Add phrase, which
     *  writes to the runtime store — no rebuild (Stuart 00:19). */
    void refreshPhraseUi() {
        if (phraseBox == null) return;
        phraseBox.removeAllViews();
        Row addRow = makeRow("Add phrase", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { showAddPhraseDialog(); }
        });
        addRow.state.setText("+ ›");
        phraseBox.addView(addRow.box);
        for (final PhraseBank.Entry e : PhraseBank.load(this)) {
            String label = e.trigger.replace('_', ' ');
            Row r = makeRow(label, new android.view.View.OnClickListener() {
                @Override public void onClick(android.view.View v) {
                    log("Phrase test: " + e.trigger);
                    if (!e.sfx.isEmpty()) PhraseSounds.play(MainActivity.this, e.sfx);
                    if (e.text != null && !e.text.isEmpty()) {
                        speakPhraseText(e.text, true, "phrase test '" + e.trigger + "'");
                    }
                }
            });
            String state = e.text != null && !e.text.isEmpty()
                    ? e.text : "(" + e.sfx + ")";
            if (state.length() > 22) state = state.substring(0, 22) + "…";
            r.state.setText(state);
            r.state.setTextSize(13);
            phraseBox.addView(r.box);
        }
    }

    void showAddPhraseDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        final EditText trig = new EditText(this);
        trig.setHint("trigger (e.g. heads_up)");
        trig.setSingleLine(true);
        box.addView(trig);
        final EditText txt = new EditText(this);
        txt.setHint("spoken text (e.g. Heads up.)");
        txt.setSingleLine(true);
        box.addView(txt);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Add phrase")
                .setView(box)
                .setPositiveButton("Add", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String t = trig.getText().toString().trim();
                        String x = txt.getText().toString().trim();
                        if (t.isEmpty() || x.isEmpty()) {
                            log("Add phrase cancelled — trigger and text are both needed.");
                            return;
                        }
                        PhraseBank.put(MainActivity.this, t, x);
                        refreshPhraseUi();
                        log("Phrase bank: '" + PhraseBank.normalize(t)
                                + "' saved — no rebuild needed.");
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------- BT Signal merge: Voice Mode notification ----------

    String effectiveEngine() {
        String chosen = prefs.getString("tts_engine", "");
        if (chosen != null && !chosen.isEmpty()) return chosen;
        try {
            String sec = android.provider.Settings.Secure.getString(
                    getContentResolver(), "tts_default_synth");
            return sec != null ? sec : "";
        } catch (Exception e) {
            return "";
        }
    }

    void refreshEngineButton() {
        String chosen = prefs.getString("tts_engine", "");
        if (rowEngine != null) rowEngine.state.setText(
                (chosen == null || chosen.isEmpty()
                        ? "System default" : chosen) + " ›");
    }

    void showEnginePicker() {
        log("Loading installed speech engines…");
        engineProbe = new android.speech.tts.TextToSpeech(MainActivity.this,
                new android.speech.tts.TextToSpeech.OnInitListener() {
                    @Override public void onInit(int status) {
                        if (status != android.speech.tts.TextToSpeech.SUCCESS) {
                            log("Could not load the engine list.");
                            try { engineProbe.shutdown(); } catch (Exception e) { /* ignore */ }
                            engineProbe = null;
                            return;
                        }
                        final java.util.List<String[]> engines =
                                SpeechText.engineList(engineProbe);
                        try { engineProbe.shutdown(); } catch (Exception e) { /* ignore */ }
                        engineProbe = null;
                        if (engines.isEmpty()) {
                            log("No speech engines reported.");
                            return;
                        }
                        final String[] labels = new String[engines.size() + 1];
                        labels[0] = "System default";
                        for (int i = 0; i < engines.size(); i++) {
                            labels[i + 1] = engines.get(i)[1]
                                    + "  (" + engines.get(i)[0] + ")";
                        }
                        new android.app.AlertDialog.Builder(MainActivity.this)
                                .setTitle("Speech engine")
                                .setItems(labels,
                                        new android.content.DialogInterface.OnClickListener() {
                                            @Override public void onClick(
                                                    android.content.DialogInterface d, int which) {
                                                String pkg = which == 0
                                                        ? ""
                                                        : engines.get(which - 1)[0];
                                                prefs.edit()
                                                        .putString("tts_engine", pkg)
                                                        .putString("voice_name", "")
                                                        .apply();
                                                refreshEngineButton();
                                                refreshVoiceButton();
                                                log("Speech engine set to: "
                                                        + (pkg.isEmpty()
                                                                ? "System default" : pkg)
                                                        + " (saved voice choice cleared —"
                                                        + " voices differ per engine).");
                                                if (localTts != null) {
                                                    try { localTts.stop(); } catch (Exception e) { /* ignore */ }
                                                    try { localTts.shutdown(); } catch (Exception e) { /* ignore */ }
                                                    localTts = null;
                                                    localTtsReady = false;
                                                    ttsEngineUsed = null;
                                                    pendingSpeech.setLength(0);
                                                    log("Phone voice will rebuild on the new"
                                                            + " engine at the next reply.");
                                                }
                                            }
                                        })
                                .show();
                    }
                });
    }

    void refreshVoiceButton() {
        String chosen = prefs.getString("voice_name", "");
        if (rowVoice != null) rowVoice.state.setText(
                (chosen == null || chosen.isEmpty()
                        ? "Auto (engine default)" : chosen) + " ›");
    }

    void showVoicePicker() {
        log("Loading the speech engine's voices…");
        voiceProbe = SpeechText.create(MainActivity.this,
                new android.speech.tts.TextToSpeech.OnInitListener() {
                    @Override public void onInit(int status) {
                        if (status != android.speech.tts.TextToSpeech.SUCCESS) {
                            log("Could not load voices (engine init failed).");
                            try { voiceProbe.shutdown(); } catch (Exception e) { /* ignore */ }
                            voiceProbe = null;
                            return;
                        }
                        java.util.List<String[]> allVoices =
                                SpeechText.voiceList(voiceProbe);
                        String defName = "";
                        try {
                            android.speech.tts.Voice def = voiceProbe.getDefaultVoice();
                            if (def != null) defName = def.getName();
                        } catch (Exception e) { /* ignore */ }
                        try { voiceProbe.shutdown(); } catch (Exception e) { /* ignore */ }
                        voiceProbe = null;
                        // English only, sorted — the full catalog is
                        // hundreds of voices across every language.
                        final java.util.List<String[]> voices =
                                new java.util.ArrayList<String[]>();
                        for (String[] row : allVoices) {
                            String loc = row[1] == null
                                    ? "" : row[1].toLowerCase();
                            if (loc.startsWith("en")) voices.add(row);
                        }
                        java.util.Collections.sort(voices,
                                new java.util.Comparator<String[]>() {
                                    @Override public int compare(String[] a, String[] b) {
                                        return a[0].compareToIgnoreCase(b[0]);
                                    }
                                });
                        if (voices.isEmpty()) {
                            log("This engine exposes no English voices.");
                            return;
                        }
                        final String[] labels = new String[voices.size() + 1];
                        labels[0] = "Auto (engine default)";
                        for (int i = 0; i < voices.size(); i++) {
                            labels[i + 1] = voices.get(i)[0]
                                    + "  (" + voices.get(i)[1] + ")"
                                    + (voices.get(i)[0].equals(defName)
                                            ? "  ★ engine default" : "");
                        }
                        new android.app.AlertDialog.Builder(MainActivity.this)
                                .setTitle("Speech voice")
                                .setItems(labels,
                                        new android.content.DialogInterface.OnClickListener() {
                                            @Override public void onClick(
                                                    android.content.DialogInterface d, int which) {
                                                String name = which == 0
                                                        ? ""
                                                        : voices.get(which - 1)[0];
                                                prefs.edit().putString("voice_name", name).apply();
                                                refreshVoiceButton();
                                                log("Speech voice set to: "
                                                        + (name.isEmpty()
                                                                ? "Auto (engine default)"
                                                                : name));
                                                if (localTts != null && localTtsReady) {
                                                    log("Phone voice: " + SpeechText.applyVoice(
                                                            MainActivity.this, localTts, name));
                                                }
                                            }
                                        })
                                .show();
                    }
                }, prefs.getString("tts_engine", ""));
    }

    void refreshBtSignalButton() {
        boolean on = prefs.getBoolean(MonitorService.KEY_MONITORING, true);
        rowToggle(rowBtSignal, on);
    }

    void toggleBtSignal() {
        boolean on = prefs.getBoolean(MonitorService.KEY_MONITORING, true);
        if (on) {
            // The service's onDestroy also records off + cancels; the
            // explicit writes cover the service-not-running case.
            try { stopService(new Intent(this, MonitorService.class)); }
            catch (Exception e) { /* ignore */ }
            SignalHelper.cancelSignal(this);
            prefs.edit().putBoolean(MonitorService.KEY_MONITORING, false).apply();
            log("Voice Mode signal OFF — no \"Alli Voice Mode ON\" notification"
                    + " will be posted when headphones connect.");
        } else {
            prefs.edit().putBoolean(MonitorService.KEY_MONITORING, true).apply();
            startBtMonitor();
            log("Voice Mode signal ON — \"Alli Voice Mode ON\" is posted while"
                    + " headphones are connected.");
        }
        refreshBtSignalButton();
    }

    void startBtMonitor() {
        try {
            Intent svc = new Intent(this, MonitorService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (Exception e) {
            log("BT monitor start failed: " + e.getMessage());
        }
    }

    // ---------- widget + repeat persistence ----------

    void persistLastReply() {
        try {
            prefs.edit()
                    .putString("last_reply_text", lastReplyText == null ? "" : lastReplyText)
                    .putString("last_reply_mp3", lastReplyMp3Path == null ? "" : lastReplyMp3Path)
                    .putString("last_reply_kind", lastReplyMp3Path != null ? "mp3" : "text")
                    .apply();
        } catch (Exception e) {
            // ignore
        }
        WalkieWidget.refresh(this);
    }

    /** True when audio is routed off the phone's speaker (Bluetooth or wired). */
    boolean audioRouteOut() {
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    getSystemService(Context.AUDIO_SERVICE);
            if (am != null && (am.isBluetoothA2dpOn() || am.isBluetoothScoOn()
                    || am.isWiredHeadsetOn())) return true;
            // v1.38: Android Auto media is none of those, yet it is a
            // valid off-speaker route — car mode covers it. Without
            // this, voice mode showed ON in the car while external
            // replies gated off on "no route".
            return SpeechFocus.carMode(this);
        } catch (Exception e) {
            return false;
        }
    }

    // Fullest text already handed to speech, per external message id.
    // A multi-segment reply re-fires on each segment completion with
    // the cumulative text; only the part beyond this record is spoken.
    private final java.util.Map<String, String> externalSpokenById =
            new java.util.HashMap<>();

    // v1.52: leading chars already spoken LIVE per reply id, reported
    // by LinkClient when a reply started speaking live but its tail is
    // handed to autospeak. A reply that has started speaking is
    // completed regardless of the audio route (see handleExternalReply).
    private final java.util.Map<String, Integer> livePartialById =
            new java.util.HashMap<>();

    /** v1.52: record how far live speech got on a reply. */
    void noteLivePartial(String messageId, int spokenChars) {
        synchronized (livePartialById) {
            if (livePartialById.size() > 16) livePartialById.clear();
            Integer prev = livePartialById.get(messageId);
            if (prev == null || spokenChars > prev.intValue()) {
                livePartialById.put(messageId, Integer.valueOf(spokenChars));
            }
        }
    }

    /** v1.52: chars of this reply already spoken live (0 if none). */
    int livePartialChars(String messageId) {
        synchronized (livePartialById) {
            Integer v = livePartialById.get(messageId);
            return v == null ? 0 : v.intValue();
        }
    }

    // ---------- per-chat voices for side chats (v1.30) ----------

    /** A voice profile for one chat: which voice, pitch, and rate. */
    static final class ChatProfile {
        final String key; // changes whenever any value changes
        final String voiceName;
        final float pitch;
        final float rate;
        ChatProfile(String key, String voiceName, float pitch, float rate) {
            this.key = key;
            this.voiceName = voiceName;
            this.pitch = pitch;
            this.rate = rate;
        }
    }

    // Discovered side sessions: session id -> display name, in the
    // order first seen. Persisted in prefs so the settings list and
    // per-chat profiles survive restarts.
    private final java.util.Map<String, String> sideSessions =
            new java.util.LinkedHashMap<>();
    /** Last-seen millis per side session, for title-dedupe recency (v1.46). */
    long lastRegistrySaveMs = 0;
    private final java.util.Map<String, Long> sideSessionSeen =
            new java.util.HashMap<>();
    private android.widget.LinearLayout sideChatsBox;
    private String appliedProfileKey = "main";

    ChatProfile mainProfile() {
        String v = prefs.getString("voice_name", "");
        return new ChatProfile("main", v == null ? "" : v, 1.0f, 1.0f);
    }

    ChatProfile profileFor(String sessionId) {
        String v = chatVoice(sessionId);
        if (v == null || v.isEmpty()) v = prefs.getString("voice_name", "");
        float p = chatPitch(sessionId);
        float r = chatRate(sessionId);
        return new ChatProfile("side:" + sessionId + "|" + v + "|" + p + "|" + r,
                v == null ? "" : v, p, r);
    }

    boolean chatEnabled(String id) {
        return prefs.getBoolean("chatprof." + id + ".enabled", true);
    }

    String chatVoice(String id) {
        return prefs.getString("chatprof." + id + ".voice", "");
    }

    float chatPitch(String id) {
        return prefs.getFloat("chatprof." + id + ".pitch", 1.0f);
    }

    float chatRate(String id) {
        return prefs.getFloat("chatprof." + id + ".rate", 1.0f);
    }

    String sideName(String sessionId) {
        synchronized (sideSessions) {
            String n = sideSessions.get(sessionId);
            return n != null ? n : "Side chat " + LinkClient.shortId(sessionId);
        }
    }

    /** Record a side session (from the link's session-seen events). */
    void noteSideSession(final String sessionId, final String title) {
        if (sessionId == null || sessionId.isEmpty()) return;
        synchronized (sideSessionSeen) { sideSessionSeen.put(sessionId, System.currentTimeMillis()); }
        boolean changed = false;
        synchronized (sideSessions) {
            String existing = sideSessions.get(sessionId);
            if (existing == null) {
                sideSessions.put(sessionId, title != null && !title.isEmpty()
                        ? title : "Side chat " + LinkClient.shortId(sessionId));
                changed = true;
            } else if (title != null && !title.isEmpty() && !title.equals(existing)) {
                // v1.69: the latest title ALWAYS wins — a rename
                // updates the entry in place (same id = same chat,
                // profile prefs keyed by id survive). The old
                // placeholder-only rule froze stale titles forever.
                sideSessions.put(sessionId, title);
                changed = true;
            }
        }
        // v1.69: persist fresh sightings too (throttled) — the
        // retirement clock reads the saved seen, so an active
        // chat must not look stale just because its title never
        // changed.
        long nowMs = System.currentTimeMillis();
        if (changed || nowMs - lastRegistrySaveMs > 6L * 3600 * 1000) {
            lastRegistrySaveMs = nowMs;
            saveSideSessions();
        }
        if (changed) {
            ui.post(new Runnable() {
                @Override public void run() { refreshSideChatsUi(); }
            });
        }
    }

    void loadSideSessions() {
        try {
            String json = prefs.getString("side_sessions_json", "");
            if (json == null || json.isEmpty()) return;
            org.json.JSONArray arr = new org.json.JSONArray(json);
            long now = System.currentTimeMillis();
            // v1.69: registry entries retire after 30 days unseen
            // (a renamed/recreated chat's dead id stops haunting
            // the list). Only the LISTING retires — the chatprof.*
            // prefs stay, so a chat that speaks again returns
            // with its settings. Legacy entries (no seen) are
            // treated as seen now: nothing vanishes on upgrade.
            long retireBefore = now - 30L * 24 * 3600 * 1000;
            boolean pruned = false;
            synchronized (sideSessions) {
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = o.optString("id");
                    if (id.isEmpty()) continue;
                    long seen = o.optLong("seen", 0);
                    if (seen == 0) seen = now;
                    if (seen < retireBefore) { pruned = true; continue; }
                    sideSessions.put(id, o.optString("name"));
                    synchronized (sideSessionSeen) { sideSessionSeen.put(id, seen); }
                }
            }
            if (pruned) saveSideSessions();
        } catch (Exception ignored) {}
    }

    void saveSideSessions() {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            synchronized (sideSessions) {
                for (java.util.Map.Entry<String, String> e : sideSessions.entrySet()) {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("id", e.getKey());
                    o.put("name", e.getValue());
                    Long seen;
                    synchronized (sideSessionSeen) { seen = sideSessionSeen.get(e.getKey()); }
                    o.put("seen", seen == null ? System.currentTimeMillis() : seen.longValue());
                    arr.put(o);
                }
            }
            prefs.edit().putString("side_sessions_json", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** Apply a chat's voice profile to the live TTS instance. */
    void applyProfile(ChatProfile p) {
        if (localTts == null || p == null) return;
        if (p.key.equals(appliedProfileKey)) return;
        appliedProfileKey = p.key;
        try {
            SpeechText.applyVoice(this, localTts, p.voiceName);
            localTts.setPitch(p.pitch);
            localTts.setSpeechRate(p.rate);
        } catch (Exception ignored) {}
    }

    /** The not-yet-spoken suffix of a cumulative reply text. */
    String spokenSuffix(String messageId, String text) {
        synchronized (externalSpokenById) {
            String prev = externalSpokenById.get(messageId);
            if (prev != null && text.startsWith(prev)) {
                return text.substring(prev.length());
            }
            // First sight of this reply — or its text was replaced
            // rather than extended (per-segment display text): speak
            // what arrived; the diff fallback keeps it correct.
            return text;
        }
    }

    void markSpoken(String messageId, String text) {
        synchronized (externalSpokenById) {
            if (externalSpokenById.size() > 16) externalSpokenById.clear();
            externalSpokenById.put(messageId, text);
        }
    }

    void handleExternalReply(final String messageId, String text) {
        // v1.72: walkie markers are control messages, handled in
        // EVERY mode before any chat-speech gate. A phrase/say
        // marker consumes the reply; an sfx marker is stripped
        // (its sound plays) and the rest continues as chat text.
        // v1.73: bank-write markers apply + strip first of all.
        text = applyBankMarkers(text);
        if (handlePhraseMarker(text)) return;
        text = stripSfxMarkers(text);
        if (text.trim().isEmpty()) return;
        final String toSpeak = spokenSuffix(messageId, text);
        if (toSpeak.trim().isEmpty()) return; // duplicate completion, nothing new
        if (speechMode() != MODE_FIREHOSE) {
            log("Main-chat reply received — speech mode is " + modeName(speechMode())
                    + ", not speaking it.");
            return;
        }
        if (SpeechState.isMuted()) {
            log("Main-chat reply received — silenced (shut up), not speaking it.");
            return;
        }
        // v1.52/v1.53: compute what is still owed past the live
        // boundary — a reply that started speaking live and is
        // allowed to speak (route or override, gate below) reads
        // only its tail, never its head twice. (Its tail was
        // stranded on the phone speaker on 2026-10-25 12:40.)
        String speakText = toSpeak;
        boolean startedLive = false;
        int liveChars = livePartialChars(messageId);
        if (liveChars > 0 && liveChars > text.length() - toSpeak.length()) {
            startedLive = true;
            speakText = liveChars >= text.length()
                    ? "" : text.substring(liveChars).trim();
        }
        // v1.53: the gate is strict again — a qualifying route OR
        // Stuart's speaker override. (v1.52 completed started
        // replies regardless of route; Stuart corrected the scope
        // the same day: the gate stays, the override is his manual
        // option for when he does want to hear replies on speaker.)
        boolean routed = audioRouteOut();
        boolean override = prefs.getBoolean("speaker_override", false);
        if (!routed && !override) {
            log("Main-chat reply received (" + text.length() + " chars) — not spoken:"
                    + " no Bluetooth/wired audio route right now.");
            return;
        }
        markSpoken(messageId, text);
        lastReplyText = text;
        persistLastReply();
        if (speakText.trim().isEmpty()) return; // live path already said it all
        if (!routed) {
            log(startedLive
                    ? "Main-chat reply already started live — completing it ("
                        + speakText.length() + " chars) via speaker override."
                    : "Main-chat reply — speaking on speaker via override"
                        + " (no BT/wired route).");
        }
        log("Speaking main-chat reply (" + speakText.length() + " new chars of "
                + text.length() + ")…");
        speakQueued(speakText);
    }

    /** A reply from a side chat: same gates, that chat's own voice. */
    void handleSideReply(final String sessionId, final String messageId, String text) {
        noteSideSession(sessionId, "");
        // v1.72: markers first, in every mode (see handleExternalReply).
        // v1.73: bank-write markers apply + strip first of all.
        text = applyBankMarkers(text);
        if (handlePhraseMarker(text)) return;
        text = stripSfxMarkers(text);
        if (text.trim().isEmpty()) return;
        final String toSpeak = spokenSuffix(messageId, text);
        if (toSpeak.trim().isEmpty()) return;
        if (speechMode() != MODE_FIREHOSE) {
            log("Side reply received — speech mode is " + modeName(speechMode())
                    + ", not speaking it.");
            return;
        }
        if (SpeechState.isMuted()) {
            log("Side reply received — silenced (shut up), not speaking it.");
            return;
        }
        if (!chatEnabled(sessionId)) {
            log("Side reply from " + sideName(sessionId)
                    + " — that chat's voice is OFF, not speaking it.");
            return;
        }
        // v1.52/v1.53: same tail computation as the main handler —
        // only the part past the live boundary is still owed; the
        // strict gate (route or speaker override) is applied below.
        String speakText = toSpeak;
        boolean startedLive = false;
        int liveChars = livePartialChars(messageId);
        if (liveChars > 0 && liveChars > text.length() - toSpeak.length()) {
            startedLive = true;
            speakText = liveChars >= text.length()
                    ? "" : text.substring(liveChars).trim();
        }
        boolean routed = audioRouteOut();
        boolean override = prefs.getBoolean("speaker_override", false);
        if (!routed && !override) {
            log("Side reply from " + sideName(sessionId) + " (" + text.length()
                    + " chars) — not spoken: no Bluetooth/wired audio route right now.");
            return;
        }
        markSpoken(messageId, text);
        lastReplyText = text;
        persistLastReply();
        if (speakText.trim().isEmpty()) return; // live path already said it all
        if (!routed) {
            log(startedLive
                    ? "Side reply from " + sideName(sessionId)
                        + " already started live — completing it ("
                        + speakText.length() + " chars) via speaker override."
                    : "Side reply from " + sideName(sessionId)
                        + " — speaking on speaker via override (no BT/wired route).");
        }
        log("Speaking side reply from " + sideName(sessionId) + " (" + speakText.length()
                + " new chars of " + text.length() + ")…");
        speakQueued(speakText, profileFor(sessionId));
    }

    private static final float[] PROFILE_STEPS = { 0.7f, 0.85f, 1.0f, 1.15f, 1.3f };

    static float nextProfileStep(float v) {
        for (int i = 0; i < PROFILE_STEPS.length; i++) {
            if (v < PROFILE_STEPS[i] - 0.001f) return PROFILE_STEPS[i];
        }
        return PROFILE_STEPS[0];
    }

    static String fmtStep(float v) {
        return new java.text.DecimalFormat("0.00").format(v);
    }

    /** Rebuild the per-chat rows in the settings panel. */
    void refreshSideChatsUi() {
        if (sideChatsBox == null) return;
        sideChatsBox.removeAllViews();
        java.util.List<String> ids;
        synchronized (sideSessions) {
            ids = new java.util.ArrayList<>(sideSessions.keySet());
        }
        // Dedupe by title (v1.46): one chat can surface under several
        // session IDs; show one row per resolved title, bound to the
        // most recently seen session for that title. Placeholder
        // titles ("Side chat <id8>") are unique per session, so they
        // pass through untouched. Other sessions' profiles stay in
        // prefs underneath.
        {
            java.util.Map<String, String> byTitle = new java.util.LinkedHashMap<>();
            java.util.Map<String, Long> bestSeen = new java.util.HashMap<>();
            for (String id : ids) {
                String title = sideName(id);
                long seen;
                synchronized (sideSessionSeen) {
                    Long s = sideSessionSeen.get(id);
                    seen = s == null ? 0L : s;
                }
                Long prev = bestSeen.get(title);
                if (prev == null || seen >= prev) {
                    byTitle.put(title, id);
                    bestSeen.put(title, seen);
                }
            }
            ids = new java.util.ArrayList<>(byTitle.values());
        }
        if (ids.isEmpty()) {
            // v1.66: the voices card HIDES when empty (Palette).
            if (cardVoicesView != null) cardVoicesView.setVisibility(android.view.View.GONE);
            return;
        }
        if (cardVoicesView != null) cardVoicesView.setVisibility(android.view.View.VISIBLE);
        boolean firstGroup = true;
        for (final String id : ids) {
            // v1.68 (Palette addendum): each chat is a GROUP —
            // name as the label (the hex id NEVER displays), then
            // four strip rows in the Console's grammar. Same
            // handlers/prefs as the old button grid.
            TextView name = new TextView(this);
            name.setText(sideName(id));
            name.setTextSize(13.5f);
            name.setTextColor(0xFFEDE7F6);
            if (fontTextSemi != null) name.setTypeface(fontTextSemi);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            nameLp.setMargins(dp(2), firstGroup ? dp(4) : dp(16), 0, 0);
            name.setLayoutParams(nameLp);
            firstGroup = false;
            sideChatsBox.addView(name);

            Row speakRow = makeRow("Speak", new android.view.View.OnClickListener() {
                @Override public void onClick(android.view.View v) {
                    prefs.edit().putBoolean("chatprof." + id + ".enabled",
                            !chatEnabled(id)).apply();
                    refreshSideChatsUi();
                }
            });
            rowToggle(speakRow, chatEnabled(id));
            sideChatsBox.addView(speakRow.box);

            String cv = chatVoice(id);
            Row voiceRow = makeRow("Voice", new android.view.View.OnClickListener() {
                @Override public void onClick(android.view.View v) {
                    showChatVoicePicker(id);
                }
            });
            voiceRow.state.setText((cv == null || cv.isEmpty()
                    ? "Main voice" : cv) + " ›");
            sideChatsBox.addView(voiceRow.box);

            Row pitchRow = makeRow("Pitch", new android.view.View.OnClickListener() {
                @Override public void onClick(android.view.View v) {
                    prefs.edit().putFloat("chatprof." + id + ".pitch",
                            nextProfileStep(chatPitch(id))).apply();
                    refreshSideChatsUi();
                }
            });
            pitchRow.state.setText(fmtStep(chatPitch(id)));
            sideChatsBox.addView(pitchRow.box);

            Row rateRow = makeRow("Rate", new android.view.View.OnClickListener() {
                @Override public void onClick(android.view.View v) {
                    prefs.edit().putFloat("chatprof." + id + ".rate",
                            nextProfileStep(chatRate(id))).apply();
                    refreshSideChatsUi();
                }
            });
            rateRow.state.setText(fmtStep(chatRate(id)));
            sideChatsBox.addView(rateRow.box);
        }
    }

    /** Voice picker for one side chat (same catalog as the main picker). */
    void showChatVoicePicker(final String sessionId) {
        log("Loading voices for " + sideName(sessionId) + "…");
        voiceProbe = SpeechText.create(MainActivity.this,
                new android.speech.tts.TextToSpeech.OnInitListener() {
                    @Override public void onInit(int status) {
                        if (status != android.speech.tts.TextToSpeech.SUCCESS) {
                            log("Could not load voices (engine init failed).");
                            try { voiceProbe.shutdown(); } catch (Exception e) { /* ignore */ }
                            voiceProbe = null;
                            return;
                        }
                        java.util.List<String[]> allVoices =
                                SpeechText.voiceList(voiceProbe);
                        String defName = "";
                        try {
                            android.speech.tts.Voice def = voiceProbe.getDefaultVoice();
                            if (def != null) defName = def.getName();
                        } catch (Exception e) { /* ignore */ }
                        try { voiceProbe.shutdown(); } catch (Exception e) { /* ignore */ }
                        voiceProbe = null;
                        final java.util.List<String[]> voices =
                                new java.util.ArrayList<String[]>();
                        for (String[] row : allVoices) {
                            String loc = row[1] == null
                                    ? "" : row[1].toLowerCase();
                            if (loc.startsWith("en")) voices.add(row);
                        }
                        java.util.Collections.sort(voices,
                                new java.util.Comparator<String[]>() {
                                    @Override public int compare(String[] a, String[] b) {
                                        return a[0].compareToIgnoreCase(b[0]);
                                    }
                                });
                        if (voices.isEmpty()) {
                            log("This engine exposes no English voices.");
                            return;
                        }
                        final String[] labels = new String[voices.size() + 1];
                        labels[0] = "Main voice (follow the global choice)";
                        for (int i = 0; i < voices.size(); i++) {
                            labels[i + 1] = voices.get(i)[0]
                                    + "  (" + voices.get(i)[1] + ")"
                                    + (voices.get(i)[0].equals(defName)
                                            ? "  ★ engine default" : "");
                        }
                        new android.app.AlertDialog.Builder(MainActivity.this)
                                .setTitle("Voice for " + sideName(sessionId))
                                .setItems(labels,
                                        new android.content.DialogInterface.OnClickListener() {
                                            @Override public void onClick(
                                                    android.content.DialogInterface d, int which) {
                                                String name = which == 0
                                                        ? ""
                                                        : voices.get(which - 1)[0];
                                                prefs.edit().putString(
                                                        "chatprof." + sessionId + ".voice",
                                                        name).apply();
                                                refreshSideChatsUi();
                                                log("Voice for " + sideName(sessionId)
                                                        + " set to: " + (name.isEmpty()
                                                                ? "Main voice" : name));
                                            }
                                        })
                                .show();
                    }
                }, prefs.getString("tts_engine", ""));
    }

    /**
     * Speak an autospeak (main-chat) reply WITHOUT flushing what's
     * already queued (change-list item 3): when a reply arrives as
     * several message bubbles, each one used to flush the previous,
     * so only the last snippet was heard. Queued utterances now play
     * in arrival order, start to finish.
     */
    void speakQueued(final String text) {
        speakQueued(text, mainProfile());
    }

    void speakQueued(final String text, final ChatProfile profile) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (text == null || text.trim().isEmpty()) return;
                // v1.72 safety gate: chat speech is Firehose-only
                // and never speaks through the silence latch.
                if (!chatSpeechAllowed()) return;
                String toSpeak = text.length() > 3000
                        ? text.substring(0, 3000) + " …the rest is in main chat." : text;
                // v1.48: speak sentence by sentence, not one utterance:
                // the engine's own pauses at sentence ends could stretch
                // long, and a mid-utterance pause can re-cold the route
                // and eat the next sentence's head. Separate utterances
                // queue back-to-back with short gaps, and each sentence
                // gets its own warmth/sacrifice check. The first
                // sentence starts the set (AA sacrifice on car mode,
                // as in v1.45); the rest ride the warm route.
                java.util.List<String> sentences = SpeechText.splitSentences(toSpeak);
                boolean first = true;
                for (String sentence : sentences) {
                    speakWithMode(sentence, false, profile, first);
                    first = false;
                }
            }
        });
    }

    void maybeScheduleReconnect(String reason) {
        if (!linkWanted || destroyed) return;
        if (!prefs.getBoolean("auto_connect", false)) return;
        if (reconnectAttempts >= 3) {
            log("Link lost (" + reason + ") — gave up after 3 reconnect attempts."
                    + " Tap Connect to retry.");
            return;
        }
        reconnectAttempts++;
        long delay = reconnectAttempts == 1 ? 5000 : reconnectAttempts == 2 ? 15000 : 30000;
        log("Link lost (" + reason + ") — auto-reconnect attempt " + reconnectAttempts
                + " of 3 in " + (delay / 1000) + "s…");
        ui.removeCallbacks(reconnectRunnable);
        ui.postDelayed(reconnectRunnable, delay);
    }

    void attemptReconnect() {
        if (destroyed || !linkWanted || linkClient != null) return;
        log("Auto-reconnect attempt " + reconnectAttempts + "…");
        connectLink();
    }

    void startKeepAlive() {
        try {
            Intent i = new Intent(this, LinkKeepAliveService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception e) {
            log("Keep-alive service failed to start: " + e.getMessage());
        }
    }

    void stopKeepAlive() {
        try { stopService(new Intent(this, LinkKeepAliveService.class)); }
        catch (Exception ignored) {}
    }

    void sendChatViaLink() {
        final String text = chatField.getText().toString().trim();
        if (text.isEmpty() || linkClient == null) return;
        chatField.setText("");
        log("Chat → Muse: " + text);
        new Thread(new Runnable() {
            @Override public void run() {
                SpeechState.clearSilence();
                String result = linkClient.sendChat(text);
                log("Chat POST result: " + result);
            }
        }, "send-chat").start();
    }

    // ---------- Stage 4: push-to-talk ----------

    void toggleTalk() { talkTap(); }

    /** Quick tap: toggle recording on, or stop + send if already recording. */
    void talkTap() {
        if (recording) {
            stopRecordingAndSend();
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, 41);
            log("Microphone permission requested — grant it, then tap Talk again.");
            setTalkStyle(0);
            return;
        }
        startRecording(false);
    }

    /** Fires ~300 ms into a press: a press that is still down becomes walkie mode. */
    void startHoldRecordingIfNeeded() {
        if (!talkFingerDown || recording) return;
        beginHoldRecording();
    }

    /** Start walkie (hold) recording — shared by the touch and Vol Down paths. */
    void beginHoldRecording() {
        if (recording) return;
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            talkFingerDown = false;
            volDownHeld = false;
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, 41);
            log("Microphone permission requested — grant it, then hold again.");
            setTalkStyle(0);
            return;
        }
        talkHoldStarted = true;
        startRecording(true);
    }

    /**
     * One button, two gestures (Stuart's spec, 2026-10-22):
     *  tap  = toggle (tap to start, tap again to send)
     *  hold = walkie (recording starts once the press proves to be a hold,
     *         and releasing the button sends)
     * A press that begins while tap-recording is on stops + sends on release,
     * whether it ends up a tap or a hold.
     */
    boolean handleTalkTouch(android.view.MotionEvent event) {
        int action = event.getActionMasked();
        if (action == android.view.MotionEvent.ACTION_DOWN) {
            talkBar.setPressed(true);
            if (!recording) setTalkStyle(1);
            talkFingerDown = true;
            talkHoldStarted = false;
            talkPressStop = recording;
            ui.removeCallbacks(talkHoldRunnable);
            if (!recording) ui.postDelayed(talkHoldRunnable, 300);
            return true;
        }
        if (action == android.view.MotionEvent.ACTION_UP) {
            talkBar.setPressed(false);
            talkFingerDown = false;
            ui.removeCallbacks(talkHoldRunnable);
            if (recording && (talkRecordingHold || talkPressStop)) {
                stopRecordingAndSend();
            } else if (!recording) {
                talkTap();
            }
            if (!recording) setTalkStyle(0);
            talkPressStop = false;
            talkHoldStarted = false;
            return true;
        }
        if (action == android.view.MotionEvent.ACTION_CANCEL) {
            talkBar.setPressed(false);
            talkFingerDown = false;
            ui.removeCallbacks(talkHoldRunnable);
            if (recording && talkRecordingHold) stopRecordingAndSend();
            if (!recording) setTalkStyle(0);
            talkPressStop = false;
            talkHoldStarted = false;
            return true;
        }
        return true;
    }

    /**
     * Hardware keys while the walkie is the foreground app on its main screen
     * (Stuart's mapping, 2026-10-22; aligned with the header chip in
     * v1.24): the in-app walkie mapping applies ONLY while WALKIE KEYS
     * mode is on (the accessibility key service enabled) — Vol Down is
     * the walkie button (same tap/hold gestures as the on-screen Talk
     * button) and Vol Up repeats Alli's last spoken reply, both
     * swallowed so they don't change the volume. In VOLUME KEYS mode
     * the keys fall through to the system untouched, so the rocker
     * controls volume in the app exactly like the chip says. With
     * the settings panel open, the keys also behave normally.
     */
    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        int kc = event.getKeyCode();
        if ((kc == android.view.KeyEvent.KEYCODE_VOLUME_DOWN
                || kc == android.view.KeyEvent.KEYCODE_VOLUME_UP)
                && talkBar != null && talkBar.isEnabled() && !settingsShown
                && keyServiceEnabled()) {
            if (kc == android.view.KeyEvent.KEYCODE_VOLUME_UP) {
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN
                        && event.getRepeatCount() == 0) {
                    repeatLastReply();
                }
                return true;
            }
            return handleVolumeDownPtt(event);
        }
        return super.dispatchKeyEvent(event);
    }

    boolean handleVolumeDownPtt(android.view.KeyEvent event) {
        int action = event.getAction();
        if (action == android.view.KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() > 0) return true;
            volDownHeld = true;
            volDownPressStop = recording;
            if (!recording) setTalkStyle(1);
            ui.removeCallbacks(volDownHoldRunnable);
            if (!recording) ui.postDelayed(volDownHoldRunnable, 300);
            return true;
        }
        if (action == android.view.KeyEvent.ACTION_UP) {
            volDownHeld = false;
            ui.removeCallbacks(volDownHoldRunnable);
            if (recording && (talkRecordingHold || volDownPressStop)) {
                stopRecordingAndSend();
            } else if (!recording) {
                talkTap();
            }
            if (!recording) setTalkStyle(0);
            volDownPressStop = false;
            return true;
        }
        return true;
    }

    void startRecording(boolean holdMode) {
        // v1.72 (the "shut up" fix): pressing to talk while Alli
        // is speaking stops her FIRST and latches silence — before,
        // the mic-drop gate ate the words spoken over her (a spoken
        // "shut up" never arrived anywhere) and queued/streaming
        // speech resumed over the recording.
        if (SpeechState.speaking) {
            interruptSpeech();
            log("Recording start — Alli's speech stopped so you can talk over her.");
        }
        try {
            int rate = 16000;
            int minBuf = android.media.AudioRecord.getMinBufferSize(rate,
                    android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT);
            recorder = new android.media.AudioRecord(
                    android.media.MediaRecorder.AudioSource.MIC, rate,
                    android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf, rate * 2));
            pcmBuffer = new java.io.ByteArrayOutputStream();
            recPeak = 0;
            recNonzero = 0;
            recSamples = 0;
            recReads = 0;
            recReadBytes = 0;
            recErrReads = 0;
            recDroppedBytes = 0;
            recorder.startRecording();
            log("Record start [" + (holdMode ? "hold" : "toggle") + "]: "
                    + MicDiag.describe(this, recorder));
            recording = true;
            AudioDuck.duck(this);
            talkRecordingHold = holdMode;
            setTalkStyle(2);
            talkMainLabel.setText(holdMode
                    ? "Recording… release to send" : "Recording… tap to send");
            setStatus("Recording…");
            log(holdMode ? "Recording — walkie mode, release to send."
                    : "Recording — speak, then tap again to send.");
            new Thread(new Runnable() {
                @Override public void run() {
                    byte[] buf = new byte[4096];
                    long startedAt = System.currentTimeMillis();
                    while (recording) {
                        int n = recorder.read(buf, 0, buf.length);
                        recReads++;
                        if (n > 0) {
                            recReadBytes += n;
                            if (SpeechState.speaking) recDroppedBytes += n;
                        } else if (n < 0) {
                            recErrReads++;
                        }
                        if (n > 0 && !SpeechState.speaking) {
                            synchronized (pcmBuffer) { pcmBuffer.write(buf, 0, n); }
                            for (int i = 0; i + 1 < n; i += 2) {
                                int s = (buf[i] & 0xff) | (buf[i + 1] << 8);
                                if (s >= 32768) s -= 65536;
                                int a = s < 0 ? -s : s;
                                if (a > recPeak) recPeak = a;
                                recSamples++;
                                if (s != 0) recNonzero++;
                            }
                        }
                        if (System.currentTimeMillis() - startedAt > 55000) {
                            ui.post(new Runnable() {
                                @Override public void run() { if (recording) stopRecordingAndSend(); }
                            });
                            break;
                        }
                    }
                }
            }, "recorder").start();
        } catch (Exception e) {
            log("Recording failed to start: " + e.getMessage());
            AudioDuck.release(this);
            recording = false;
            talkRecordingHold = false;
            setTalkStyle(0);
            setStatus(linkClient != null ? "Connected — ready" : "Not connected");
        }
    }

    void stopRecordingAndSend() {
        recording = false;
        AudioDuck.release(this);
        talkRecordingHold = false;
        talkHoldStarted = false;
        talkPressStop = false;
        talkMainLabel.setText("HOLD TO TALK");
        setTalkStyle(0);
        setStatus(linkClient != null ? "Sending…" : "Not connected");
        // v1.49: snapshot the mic route BEFORE the recorder is
        // stopped/released — after release it reports nothing useful.
        final String stopDiag = MicDiag.describe(this, recorder);
        try {
            if (recorder != null) {
                recorder.stop();
                recorder.release();
                recorder = null;
            }
        } catch (Exception ignored) {}
        byte[] pcm;
        synchronized (pcmBuffer) { pcm = pcmBuffer.toByteArray(); }
        if (recSamples > 0) {
            log("Capture stats: peak=" + recPeak + "/32767 (" + (recPeak * 100 / 32767)
                    + "%), nonzero=" + (recNonzero * 100 / recSamples) + "% of "
                    + recSamples + " samples");
            if (recPeak < 200) {
                log("⚠ Capture looks SILENT — peak near zero. The mic path is the problem,"
                        + " not the upload.");
            }
        }
        // v1.49: always logged, even when nothing was captured —
        // the zero-sample case is exactly the one that needs it.
        log("Capture summary: reads=" + recReads + ", readBytes=" + recReadBytes
                + ", errReads=" + recErrReads + ", droppedWhileSpeaking="
                + recDroppedBytes + ", kept=" + pcm.length + " B; at stop: "
                + stopDiag);
        if (pcm.length < 12800) { // under 0.4 s at 16 kHz/16-bit — an accidental blip, not a note
            log("Recording too short — nothing sent.");
            setStatus(linkClient != null ? "Connected — ready" : "Not connected");
            return;
        }
        final byte[] wav = buildWav(pcm, 16000);
        log("Voice note recorded: " + (wav.length / 1024) + " KiB WAV — sending…");
        try {
            if (lastVoiceFile == null) {
                lastVoiceFile = new java.io.File(getFilesDir(), "last_voice.wav");
            }
            java.io.FileOutputStream fos = new java.io.FileOutputStream(lastVoiceFile);
            fos.write(wav);
            fos.close();
            rowEnabled(rowPlayNote, true);
        } catch (Exception e) {
            log("Could not keep last voice note: " + e.getMessage());
        }
        if (linkClient == null) {
            log("Link is down — voice note not sent.");
            setStatus("Not connected");
            return;
        }
        setStatus("Sent — waiting for Alli…");
        SpeechState.clearSilence();
        final String modality = prefs.getString("voice_modality", "text");
        log("Posting this note with output_modality=" + modality
                + ("text".equals(modality) ? " (experiment)" : " (original)"));
        new Thread(new Runnable() {
            @Override public void run() {
                String result = linkClient.sendVoice(wav, modality);
                log("Voice POST result: " + result);
            }
        }, "send-voice").start();
    }

    static byte[] buildWav(byte[] pcm, int rate) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try {
            int channels = 1, bits = 16;
            int byteRate = rate * channels * bits / 8;
            int blockAlign = channels * bits / 8;
            out.write("RIFF".getBytes("ASCII"));
            writeLe32(out, 36 + pcm.length);
            out.write("WAVE".getBytes("ASCII"));
            out.write("fmt ".getBytes("ASCII"));
            writeLe32(out, 16);
            writeLe16(out, 1); // PCM
            writeLe16(out, channels);
            writeLe32(out, rate);
            writeLe32(out, byteRate);
            writeLe16(out, blockAlign);
            writeLe16(out, bits);
            out.write("data".getBytes("ASCII"));
            writeLe32(out, pcm.length);
            out.write(pcm);
        } catch (Exception ignored) {}
        return out.toByteArray();
    }

    static void writeLe32(java.io.ByteArrayOutputStream out, int v) {
        out.write(v & 0xff); out.write((v >>> 8) & 0xff);
        out.write((v >>> 16) & 0xff); out.write((v >>> 24) & 0xff);
    }

    static void writeLe16(java.io.ByteArrayOutputStream out, int v) {
        out.write(v & 0xff); out.write((v >>> 8) & 0xff);
    }

    int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** Alli styling for the big Talk button: 0 idle, 1 pressed, 2 recording. */
    void setTalkStyle(int mode) {
        if (talkBar == null) return;
        // v1.56: styles the Talk BAR container (Amendment A);
        // recording/pressed recolour it as the button did before.
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                        mode == 2 ? new int[]{0xFFE53935, 0xFF8E244D}
                                : mode == 1 ? new int[]{0xFF7E57C2, 0xFF4527A0}
                                : new int[]{0xFF9B5DE5, 0xFF5E2B97});
        g.setCornerRadius(dp(18));
        g.setStroke(dp(2), mode == 2 ? 0xFFFFCDD2 : 0xFFD1C4E9);
        talkBar.setBackground(g);
        if (talkMainLabel != null) {
            talkMainLabel.setTextColor(0xFFFFFFFF);
            talkMainLabel.setTypeface(fontDisplay != null ? fontDisplay
                    : android.graphics.Typeface.DEFAULT_BOLD);
        }
    }

    void toggleSettings() {
        settingsShown = !settingsShown;
        if (settingsShown) {
            refreshSideChatsUi();
            applyFontsToTree(sideChatsBox);
        }
        if (settingsScroll != null) {
            settingsScroll.setVisibility(settingsShown
                    ? android.view.View.VISIBLE : android.view.View.GONE);
        }
        // v1.54: while the console is open it takes the room — the
        // surface tray/ticker yield (Talk stays). The Shut-Up cell
        // rides inside the tray, so it yields with it.
        if (trayBox != null) trayBox.setVisibility(settingsShown
                ? android.view.View.GONE : android.view.View.VISIBLE);
        // v1.69 (Palette): the talk hint never shows while the
        // Console is open — the surface is inert then; an
        // instruction appears only where it's true.
        if (talkHintView != null) talkHintView.setVisibility(settingsShown
                ? android.view.View.GONE : android.view.View.VISIBLE);
        if (logTickerView != null) logTickerView.setVisibility(settingsShown
                ? android.view.View.GONE : android.view.View.VISIBLE);
        if (settingsButton != null) refreshCogIcon();
    }

    void setStatus(final String text) {
        // v1.56 (Amendment A point b): transient statuses fold
        // into the Presence sentence line — they replace the route
        // sentence while fresh, then revert. The two resting
        // anchors clear the transient immediately.
        if ("Connected — ready".equals(text) || "Not connected".equals(text)) {
            transientStatus = "";
        } else {
            transientStatus = text;
            transientSetMs = System.currentTimeMillis();
        }
        ui.post(new Runnable() {
            @Override public void run() {
                if (statusView != null) statusView.setText(text);
                refreshPresence();
            }
        });
    }

    void toggleSetup() {
        setupShown = !setupShown;
        setupBox.setVisibility(setupShown ? android.view.View.VISIBLE : android.view.View.GONE);
        if (rowSetupToggle != null) {
            rowSetupToggle.state.setText(setupShown ? "Shown" : "Hidden");
            rowSetupToggle.state.setTextColor(setupShown ? 0xFFCBBDEE : 0xFF9AA3B5);
        }
    }

    /**
     * The header volume icon mirrors the MEDIA stream (the one
     * Alli's voice plays on): 🔇 at zero, 🔉 low, 🔊 otherwise —
     * so Stuart can tell at a glance when it's off, which matters
     * because the accessibility key service consumes the rocker.
     */
    boolean keyServiceEnabled() {
        try {
            String enabled = android.provider.Settings.Secure.getString(
                    getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return enabled != null && enabled.contains("com.stuart.walkietalkie");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * The header chip answers Stuart's standing question at a
     * glance: are the volume buttons controlling the WALKIE right
     * now (accessibility key service on) or the VOLUME (off)?
     * Refreshed live by the settings observer, not just at startup.
     */
    void refreshKeyStateButton() {
        if (keyStateButton == null) return;
        // v1.56: text-only chip (Amendment A catch 7).
        keyStateButton.setText(keyServiceEnabled() ? "WALKIE KEYS" : "VOLUME KEYS");
    }

    void refreshVolumeButton() {
        if (volumeButton == null) return;
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    getSystemService(Context.AUDIO_SERVICE);
            int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
            int vol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            // v1.56: text chip — "VOL n/max" (Amendment A point a).
            volumeButton.setText("VOL " + vol + "/" + max);
        } catch (Exception e) {
            volumeButton.setText("VOL");
        }
    }

    void showVolumeDialog() {
        try {
            final android.media.AudioManager am = (android.media.AudioManager)
                    getSystemService(Context.AUDIO_SERVICE);
            final int stream = android.media.AudioManager.STREAM_MUSIC;
            android.widget.SeekBar bar = new android.widget.SeekBar(this);
            bar.setMax(am.getStreamMaxVolume(stream));
            bar.setProgress(am.getStreamVolume(stream));
            bar.setPadding(48, 32, 48, 16);
            bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(android.widget.SeekBar sb,
                        int progress, boolean fromUser) {
                    if (fromUser) {
                        try { am.setStreamVolume(stream, progress, 0); }
                        catch (Exception e) { /* ignore */ }
                        refreshVolumeButton();
                    }
                }
                @Override public void onStartTrackingTouch(android.widget.SeekBar sb) { }
                @Override public void onStopTrackingTouch(android.widget.SeekBar sb) { }
            });
            new android.app.AlertDialog.Builder(this)
                    .setTitle("Media volume — Alli's voice plays on this stream")
                    .setView(bar)
                    .setPositiveButton("Done", null)
                    .show();
        } catch (Exception e) {
            log("Could not open volume control: " + e.getMessage());
        }
    }

    void toggleLog() {
        logShown = !logShown;
        logView.setVisibility(logShown ? android.view.View.VISIBLE : android.view.View.GONE);
        if (rowLog != null) {
            rowLog.state.setText(logShown ? "Shown" : "Hidden");
            rowLog.state.setTextColor(logShown ? 0xFFCBBDEE : 0xFF9AA3B5);
        }
    }

    void playLastRecording() {
        if (lastVoiceFile == null || !lastVoiceFile.exists()) {
            log("No voice note has been recorded yet.");
            return;
        }
        log("▶ Playing your last recorded voice note — this is exactly what the mic captured:");
        playMp3(lastVoiceFile.getAbsolutePath());
    }

    /** Vol Up: replay Alli's last spoken reply (server MP3 if there was one, else its text). */
    void repeatLastReply() {
        final String mp3 = lastReplyMp3Path;
        if (mp3 != null && new java.io.File(mp3).exists()) {
            log("🔁 Repeating Alli's last reply (audio)…");
            playMp3(mp3);
            return;
        }
        final String text = lastReplyText;
        if (text != null && !text.trim().isEmpty()) {
            log("🔁 Repeating Alli's last reply…");
            speakLocal(text);
            return;
        }
        log("Nothing to repeat yet — no reply has been spoken.");
    }

    /** Speak a full reply with the phone's own TTS — the fallback when server TTS refuses. */
    void speakLocal(final String text) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (text == null || text.trim().isEmpty()) {
                    log("No reply text to speak.");
                    return;
                }
                lastReplyText = text;
                lastReplyMp3Path = null;
                currentReplyText.setLength(0);
                currentReplyText.append(text);
                persistLastReply();
                String toSpeak = text.length() > 3000
                        ? text.substring(0, 3000) + " …the rest is in main chat." : text;
                speakWithMode(toSpeak, true);
            }
        });
    }

    /** Speak one streamed sentence chunk of a reply (text-mode turns). */
    void speakChunk(final String chunk, final boolean flush) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (flush) {
                    currentReplyText.setLength(0);
                    lastReplyMp3Path = null;
                }
                if (chunk != null) currentReplyText.append(chunk).append(' ');
                lastReplyText = currentReplyText.toString().trim();
                persistLastReply();
                // v1.72: bound-turn chunks are chat speech too —
                // outside Firehose (or while silenced) the reply
                // is kept as text/Repeat material, not spoken.
                if (!chatSpeechAllowed()) return;
                speakWithMode(chunk, flush);
            }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (settingsObserver != null) {
            try { getContentResolver().unregisterContentObserver(settingsObserver); }
            catch (Exception e) { /* ignore */ }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshVolumeButton();
        refreshKeyStateButton();
        if (settingsObserver != null) {
            try {
                getContentResolver().registerContentObserver(
                        android.provider.Settings.System.CONTENT_URI, true, settingsObserver);
                getContentResolver().registerContentObserver(
                        android.provider.Settings.Secure.CONTENT_URI, true, settingsObserver);
            } catch (Exception e) { /* ignore */ }
        }
        // A TextToSpeech instance stays bound to the engine that was
        // the system default when it was created, for the life of this
        // process. If Stuart switched engines in Settings, rebuild our
        // instance so the new engine takes over without an app restart.
        try {
            String current = effectiveEngine();
            if (localTts != null && current != null && ttsEngineUsed != null
                    && !current.equals(ttsEngineUsed)) {
                log("TTS engine changed (" + ttsEngineUsed + " -> " + current
                        + ") — rebuilding the phone voice.");
                try { localTts.stop(); } catch (Exception e) { /* ignore */ }
                try { localTts.shutdown(); } catch (Exception e) { /* ignore */ }
                localTts = null;
                localTtsReady = false;
                ttsEngineUsed = null;
                pendingSpeech.setLength(0);
            }
        } catch (Exception e) {
            // Best effort; speech keeps the previous engine this session.
        }
    }

    /** Sacrificial word spoken before cold-route speech (v1.42) —
     * tunable: if "start" proves too short a sacrifice, lengthen it
     * to a phrase here. Replaces the silent warm-up (v1.40–v1.41):
     * silence never triggered the route, so 500→1500→2500 ms of it
     * still lost heads; real speech both triggers and absorbs. */
    private static final String COLD_ROUTE_SACRIFICE = "start";

    void speakWithMode(String text, boolean flush) {
        speakWithMode(text, flush, mainProfile());
    }

    void speakWithMode(String text, boolean flush, ChatProfile profile) {
        speakWithMode(text, flush, profile, flush);
    }

    void speakWithMode(String text, boolean flush, ChatProfile profile, boolean firstOfSet) {
        speakWithMode(text, flush, profile, firstOfSet, false);
    }

    /** force=true is the PHRASE path only (firePhrase has already
     *  applied the mode + latch rules for this utterance). Every
     *  other caller is chat speech and stops at the silence latch. */
    void speakWithMode(String text, boolean flush, ChatProfile profile, boolean firstOfSet,
            boolean force) {
        if (text == null || text.trim().isEmpty()) return;
        if (!force && SpeechState.isMuted()) return;
        // Speak-time only: strip markdown so TTS engines get clean
        // prose. Stored/displayed reply text keeps its formatting.
        text = SpeechText.clean(text);
        if (text == null || text.trim().isEmpty()) return;
        if (localTts == null) {
            pendingSpeech.append(text).append(' ');
            appliedProfileKey = "main";
            log("Starting the phone's voice…");
            ttsEngineUsed = effectiveEngine();
            localTts = SpeechText.create(MainActivity.this,
                    new android.speech.tts.TextToSpeech.OnInitListener() {
                        @Override public void onInit(int status) {
                            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                                localTtsReady = true;
                                log("Phone voice language: " + SpeechText.applySystemLanguage(
                                        MainActivity.this, localTts));
                                log("Phone voice: " + SpeechText.applyVoice(
                                        MainActivity.this, localTts,
                                        prefs.getString("voice_name", "")));
                                // Track playback so the mic drops Alli's own
                                // voice from any live recording (item 1).
                                localTts.setOnUtteranceProgressListener(
                                        new android.speech.tts.UtteranceProgressListener() {
                                            @Override public void onStart(String utteranceId) {
                                                SpeechState.start();
                                            }
                                            @Override public void onDone(String utteranceId) {
                                                // v1.52: per-utterance completion
                                                // logging — a swallowed callback
                                                // becomes attributable to its
                                                // utterance in the log.
                                                log("Utterance done: " + utteranceId);
                                                SpeechState.stop();
                                                // v1.50: focus release is
                                                // anchored to completions.
                                                SpeechFocus.utteranceFinished(utteranceId);
                                            }
                                            @Override public void onError(String utteranceId) {
                                                // v1.37: synthesis failures were
                                                // invisible in the log; record them.
                                                log("Phone TTS playback error (utterance "
                                                        + utteranceId + ").");
                                                SpeechState.stop();
                                                SpeechFocus.utteranceFinished(utteranceId);
                                            }
                                            @Override public void onStop(String utteranceId,
                                                    boolean interrupted) {
                                                // v1.52: completion logging (see onDone).
                                                log("Utterance stopped: " + utteranceId
                                                        + (interrupted ? " (interrupted)" : ""));
                                                SpeechState.stop();
                                                SpeechFocus.utteranceFinished(utteranceId);
                                            }
                                        });
                                // Route speech explicitly to media (car BT
                                // included) instead of the engine default
                                // (v1.36, inaudible-start fix).
                                try {
                                    localTts.setAudioAttributes(
                                            new android.media.AudioAttributes.Builder()
                                                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                                    .build());
                                } catch (Exception e) {
                                    // Default attributes stand.
                                }
                                String p = pendingSpeech.toString().trim();
                                pendingSpeech.setLength(0);
                                if (!p.isEmpty()) speakWithMode(p, true);
                            } else {
                                log("Phone TTS failed to start (status " + status + ").");
                            }
                        }
                    }, prefs.getString("tts_engine", ""));
            return;
        }
        if (!localTtsReady) {
            pendingSpeech.append(text).append(' ');
            return;
        }
        try {
            if (flush) log("🔊 Speaking reply with the phone's voice…");
            // v1.40: capture warmth BEFORE hold() refreshes the timer —
            // warm means speech recently played, so the route is open.
            boolean wasWarm = SpeechFocus.isHeld();
            // v1.36: hold audio focus so an idle BT sink wakes for the
            // head of the utterance instead of only its tail.
            SpeechFocus.hold(MainActivity.this);
            boolean btRoute = false;
            try {
                android.media.AudioManager am = (android.media.AudioManager)
                        getSystemService(Context.AUDIO_SERVICE);
                btRoute = am != null && (am.isBluetoothA2dpOn() || am.isBluetoothScoOn());
            } catch (Exception e) {
                // Assume a wired/phone route; speak immediately.
            }
            // v1.38: car-mode source switching is at least as slow as
            // a BT sink wake, so the lead-in applies there too.
            // v1.44 (AA-start): on car mode the first chunk of a reply
            // set always gets the sacrifice, warm or cold — the AA
            // route can still clip a warm head. Later chunks keep
            // cold-only behavior, so "start" doesn't repeat before
            // every sentence.
            // v1.45: "first" now means first utterance of ANY spoken
            // response on AA — walkie turns (flush), external and
            // side-chat replies (speakQueued passes firstOfSet), and
            // Repeat. "over" is a trailer, not a set start, so it
            // never takes the sacrifice.
            boolean carMode = SpeechFocus.carMode(MainActivity.this);
            boolean slowRoute = btRoute || carMode;
            if (slowRoute && (!wasWarm || (carMode && firstOfSet))) {
                // v1.42: spoken sacrifice. Silence never triggered
                // the route at all (v1.41 retest: still cut at 2500
                // ms of silence), so the wait is gone entirely.
                // Instead, speak the sacrifice word first: it both
                // triggers the route open and absorbs the head loss,
                // and the real text queues right behind it on the
                // open route. The sacrifice mirrors the caller's
                // flush flag so queue semantics don't change.
                log("Speaking sacrifice word before content (" + (!wasWarm ? "cold route" : "car mode") + ")…");
                applyProfile(profile);
                // v1.50: unique utterance IDs + in-flight tracking,
                // so SpeechFocus holds until playback completes.
                String sacrificeId = "walkie-sacrifice-" + (++utteranceSeq);
                if (localTts.speak(COLD_ROUTE_SACRIFICE, flush
                        ? android.speech.tts.TextToSpeech.QUEUE_FLUSH
                        : android.speech.tts.TextToSpeech.QUEUE_ADD,
                        null, sacrificeId)
                        == android.speech.tts.TextToSpeech.SUCCESS) {
                    SpeechFocus.utteranceQueued(sacrificeId, flush);
                }
                String replyId = "walkie-reply-" + (++utteranceSeq);
                if (localTts.speak(text,
                        android.speech.tts.TextToSpeech.QUEUE_ADD, null, replyId)
                        == android.speech.tts.TextToSpeech.SUCCESS) {
                    SpeechFocus.utteranceQueued(replyId, false);
                }
            } else {
                // Warm route, or a fast route: speak immediately. The
                // per-utterance delay only ever helped the cold case.
                applyProfile(profile);
                String replyId = "walkie-reply-" + (++utteranceSeq);
                if (localTts.speak(text, flush
                        ? android.speech.tts.TextToSpeech.QUEUE_FLUSH
                        : android.speech.tts.TextToSpeech.QUEUE_ADD, null, replyId)
                        == android.speech.tts.TextToSpeech.SUCCESS) {
                    SpeechFocus.utteranceQueued(replyId, flush);
                }
            }
        } catch (Exception e) {
            log("Phone TTS speak failed: " + e.getMessage());
        }
    }

    void playMp3(final String path) {
        ui.post(new Runnable() {
            @Override public void run() {
                try {
                    if (player != null) { SpeechState.stop(); player.release(); player = null; }
                    player = new android.media.MediaPlayer();
                    player.setDataSource(path);
                    player.setOnCompletionListener(new android.media.MediaPlayer.OnCompletionListener() {
                        @Override public void onCompletion(android.media.MediaPlayer mp) {
                            SpeechState.stop();
                            log("Reply playback finished.");
                            mp.release();
                            if (player == mp) player = null;
                        }
                    });
                    player.prepare();
                    SpeechState.start();
                    player.start();
                    log("🔊 Playing audio…");
                } catch (Exception e) {
                    SpeechState.stop();
                    log("Playback failed: " + e.getMessage());
                }
            }
        });
    }

    // ---------- identity (mirrors identity.py) ----------

    void loadOrCreateIdentity() {
        identityMac = prefs.getString("mac", null);
        if (identityMac == null) {
            byte[] b = new byte[6];
            new SecureRandom().nextBytes(b);
            b[0] = (byte) ((b[0] & 0xFC) | 0x02); // unicast, locally administered
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format("%02x", b[i] & 0xff));
            }
            identityMac = sb.toString();
            prefs.edit().putString("mac", identityMac).apply();
        }
        String suffix = identityMac.replace(":", "").substring(6);
        nodeId = "homelink-" + suffix;
        bleName = "MuseGadget" + suffix.toUpperCase();
    }

    // ---------- API probe ----------

    void probeApi() {
        final String token = tokenField.getText().toString().trim();
        if (token.isEmpty()) {
            log("No token entered yet — get one at gadgets.muse.ai (Account > SDK tokens), paste it above, Save, then Probe.");
            return;
        }
        log("Probing " + API_BASE + "/fetch_vms …");
        net.execute(new Runnable() {
            @Override public void run() {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(API_BASE + "/fetch_vms").openConnection();
                c.setRequestMethod("GET");
                c.setConnectTimeout(15000);
                c.setReadTimeout(15000);
                c.setRequestProperty("Authorization", "Bearer " + token);
                c.setRequestProperty("X-API-Version", "1.0.0");
                c.setRequestProperty("User-Agent", "walkie-spike/0.1 (Android)");
                int status = c.getResponseCode();
                InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                String body = readAll(in);
                log("HTTP " + status);
                log(summarize(body));
                prefs.edit().putString("last_report", "HTTP " + status + "\n" + summarize(body)).apply();
            } catch (Exception e) {
                log("Probe failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            }
        });
    }

    static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line);
        return sb.toString();
    }

    /** Human summary with anything token-shaped redacted. */
    static String summarize(String body) {
        if (body == null || body.isEmpty()) return "(empty response body)";
        try {
            JSONObject o = new JSONObject(body);
            StringBuilder sb = new StringBuilder();
            sb.append("Top-level keys: ").append(o.names() == null ? "(none)" : o.names().toString()).append("\n");
            if (o.has("vm_list")) {
                JSONArray vms = o.getJSONArray("vm_list");
                sb.append("VMs returned: ").append(vms.length()).append("\n");
                if (vms.length() > 0) {
                    JSONObject vm = vms.getJSONObject(0);
                    sb.append("First VM keys: ").append(vm.names() == null ? "" : vm.names().toString()).append("\n");
                    JSONArray names = vm.names();
                    if (names != null) {
                        for (int i = 0; i < names.length(); i++) {
                            String k = names.getString(i);
                            Object v = vm.get(k);
                            sb.append("  ").append(k).append(": ").append(redact(k, v)).append("\n");
                        }
                    }
                }
            } else {
                sb.append(redactRaw(body));
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return redactRaw(body.length() > 600 ? body.substring(0, 600) + "…" : body);
        }
    }

    static String redact(String key, Object v) {
        String lk = key.toLowerCase();
        if (lk.contains("token") || lk.contains("auth") || lk.contains("secret") || lk.contains("key")) {
            return "[redacted, " + String.valueOf(v).length() + " chars]";
        }
        String s = String.valueOf(v);
        return s.length() > 80 ? s.substring(0, 80) + "…" : s;
    }

    static String redactRaw(String s) {
        return s.replaceAll("mgst_[A-Za-z0-9_\\-]+", "[redacted-token]")
                .replaceAll("(?i)\"(access_token|refresh_token|vm_auth_token|token)\"\\s*:\\s*\"[^\"]*\"",
                        "\"$1\":\"[redacted]\"")
                .replaceAll("(?i)Bearer\\s+\\S+", "Bearer [redacted]");
    }

    // ---------- BLE pairing transport (re-pair mode only) ----------
    // v1.23 removed always-on BLE advertising after the Samsung
    // pairing popups; v1.31 restores it ONLY behind the Re-pair
    // button in Setup & info (3-minute window, then it stops and
    // the adapter name is restored). The GATT callback below is
    // SetupController's provisioning host: the Muse app connects
    // to it and runs the pairing protocol over these
    // characteristics.

    final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override
        public void onServiceAdded(int status,
                android.bluetooth.BluetoothGattService service) {
            log("GATT service added callback: status=" + status
                    + " service=" + service.getUuid());
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice device,
                int requestId, int offset,
                android.bluetooth.BluetoothGattCharacteristic characteristic) {
            // v1.33 diagnostic: the S24's Muse app connected, did MTU,
            // then disconnected ~11 s later with zero writes — an
            // unanswered read is a prime suspect, so log and answer
            // every read instead of leaving it hanging.
            log("** Read request on " + characteristic.getUuid()
                    + " (offset " + offset + ") — answering empty.");
            if (gattServer != null) {
                gattServer.sendResponse(device, requestId,
                        android.bluetooth.BluetoothGatt.GATT_SUCCESS, offset, new byte[0]);
            }
        }

        @Override
        public void onDescriptorReadRequest(BluetoothDevice device,
                int requestId, int offset,
                android.bluetooth.BluetoothGattDescriptor descriptor) {
            log("** Descriptor read on " + descriptor.getUuid() + " — answering 0x0000.");
            if (gattServer != null) {
                gattServer.sendResponse(device, requestId,
                        android.bluetooth.BluetoothGatt.GATT_SUCCESS, offset,
                        new byte[]{0x00, 0x00});
            }
        }

        @Override
        public void onMtuChanged(BluetoothDevice device, int mtu) {
            currentMtu = mtu;
            log("MTU negotiated: " + mtu);
        }

        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            if (newState == BluetoothProfile_STATE_CONNECTED) {
                currentDevice = device;
                connectCount++;
                log("** A device CONNECTED to our GATT server: " + device.getName()
                        + " (" + device.getAddress() + ") — connection #" + connectCount);
            } else if (newState == BluetoothProfile_STATE_DISCONNECTED) {
                log("Device disconnected: " + device.getAddress()
                        + (device.equals(currentDevice) ? " (was the current client)" : " (not the current client)"));
                if (device.equals(currentDevice)) {
                    currentDevice = null;
                    clientSubscribed = false;
                    controller.onDisconnect();
                }
            }
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device,
                                                 int requestId,
                                                 BluetoothGattCharacteristic characteristic,
                                                 boolean preparedWrite, boolean responseNeeded,
                                                 int offset, byte[] value) {
            writeCount++;
            writeBytes += value == null ? 0 : value.length;
            log("** Write #" + writeCount + " on " + characteristic.getUuid()
                    + ": " + (value == null ? 0 : value.length) + " bytes (total "
                    + writeBytes + " bytes)");
            if (value != null && value.length > 0) {
                log("   hex: " + hexDump(value));
                controller.onWrite(value);
            }
            if (responseNeeded && gattServer != null) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
            }
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                                             BluetoothGattDescriptor descriptor,
                                             boolean preparedWrite, boolean responseNeeded,
                                             int offset, byte[] value) {
            clientSubscribed = true;
            log("** Phone subscribed to notifications on " + descriptor.getCharacteristic().getUuid()
                    + " — it wants to hear pairing replies.");
            if (responseNeeded && gattServer != null) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
            }
        }
    };

    static final int BluetoothProfile_STATE_CONNECTED = 2;
    static final int BluetoothProfile_STATE_DISCONNECTED = 0;

    static String hexDump(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02x", b[i] & 0xff));
        }
        return sb.toString();
    }

    void stopAdvertising() {
        // Ends a re-pair window: stop advertising, close the GATT
        // server, and restore the phone's Bluetooth name. Also used
        // by the onDestroy/setup-complete guards.
        advertising = false;
        try {
            if (btAdvertiser != null && advCallback != null) {
                btAdvertiser.stopAdvertising(advCallback);
            }
        } catch (Exception ignored) {}
        btAdvertiser = null;
        advCallback = null;
        try {
            if (gattServer != null) gattServer.close();
        } catch (Exception ignored) {}
        gattServer = null;
        try {
            if (btAdapter != null && savedAdapterName != null) {
                btAdapter.setName(savedAdapterName);
                savedAdapterName = null;
            }
        } catch (Exception ignored) {}
        currentDevice = null;
        txCharacteristic = null;
        clientSubscribed = false;
    }

    /** Re-pair mode: advertise as the gadget for 3 minutes so the
     *  Muse app can discover us and run provisioning again. The
     *  setup-complete guard stops advertising when pairing lands;
     *  the timeout below stops it if nothing connects. */
    void startRePair() {
        if (advertising) {
            log("Re-pair mode is already on — the phone is advertising as "
                    + bleName + ".");
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            boolean ok = checkSelfPermission(
                    android.Manifest.permission.BLUETOOTH_CONNECT)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(
                    android.Manifest.permission.BLUETOOTH_ADVERTISE)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!ok) {
                requestPermissions(new String[]{
                        android.Manifest.permission.BLUETOOTH_CONNECT,
                        android.Manifest.permission.BLUETOOTH_ADVERTISE}, 44);
                log("Bluetooth permissions needed for re-pair — grant them,"
                        + " then tap Re-pair again.");
                return;
            }
        }
        android.bluetooth.BluetoothManager bm = (android.bluetooth.BluetoothManager)
                getSystemService(Context.BLUETOOTH_SERVICE);
        btAdapter = bm != null ? bm.getAdapter() : null;
        if (btAdapter == null || !btAdapter.isEnabled()) {
            log("Re-pair needs Bluetooth ON — turn it on and tap Re-pair again.");
            return;
        }
        try {
            savedAdapterName = btAdapter.getName();
            btAdapter.setName(bleName);
        } catch (Exception e) {
            log("Could not rename the Bluetooth adapter (" + e.getMessage()
                    + ") — continuing anyway.");
        }
        try {
            gattServer = bm.openGattServer(this, gattCallback);
            android.bluetooth.BluetoothGattService svc =
                    new android.bluetooth.BluetoothGattService(SERVICE_UUID,
                            android.bluetooth.BluetoothGattService.SERVICE_TYPE_PRIMARY);
            android.bluetooth.BluetoothGattCharacteristic rx =
                    new android.bluetooth.BluetoothGattCharacteristic(RX_UUID,
                            android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE
                                    | android.bluetooth.BluetoothGattCharacteristic
                                            .PROPERTY_WRITE_NO_RESPONSE,
                            android.bluetooth.BluetoothGattCharacteristic.PERMISSION_WRITE);
            // v1.34: the official gadget server declares TX as
            // ["read", "notify"]. My NOTIFY-only TX meant a TX read
            // was rejected by the Android stack itself
            // (GATT_READ_NOT_PERMITTED) before my callback ever saw
            // it — invisible in the log, and a perfect fit for the
            // S24 app connecting, waiting ~11 s, and giving up.
            android.bluetooth.BluetoothGattCharacteristic tx =
                    new android.bluetooth.BluetoothGattCharacteristic(TX_UUID,
                            android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ
                                    | android.bluetooth.BluetoothGattCharacteristic
                                            .PROPERTY_NOTIFY,
                            android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ);
            tx.addDescriptor(new android.bluetooth.BluetoothGattDescriptor(CCC_UUID,
                    android.bluetooth.BluetoothGattDescriptor.PERMISSION_READ
                            | android.bluetooth.BluetoothGattDescriptor.PERMISSION_WRITE));
            svc.addCharacteristic(rx);
            svc.addCharacteristic(tx);
            txCharacteristic = tx;
            boolean svcOk = gattServer.addService(svc);
            log("Pairing GATT service added: " + svcOk
                    + " (service " + SERVICE_UUID + ").");
        } catch (Exception e) {
            log("Re-pair: could not open the pairing GATT server: " + e.getMessage());
            stopAdvertising();
            return;
        }
        btAdvertiser = btAdapter.getBluetoothLeAdvertiser();
        if (btAdvertiser == null) {
            log("Re-pair: this phone cannot advertise over Bluetooth.");
            stopAdvertising();
            return;
        }
        advCallback = new android.bluetooth.le.AdvertiseCallback() {
            @Override public void onStartSuccess(
                    android.bluetooth.le.AdvertiseSettings settingsInEffect) {
                advertising = true;
                log("** Re-pair mode ON — advertising as " + bleName
                        + " for 3 minutes. In the Muse app, pair a gadget now;"
                        + " pairing popups during this window are expected.");
                ui.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (advertising) {
                            log("Re-pair window closed (3 minutes, nothing paired).");
                            stopAdvertising();
                        }
                    }
                }, ADV_TIMEOUT_MS);
            }
            @Override public void onStartFailure(int errorCode) {
                log("Re-pair: advertising failed (code " + errorCode + ").");
                stopAdvertising();
            }
        };
        try {
            android.bluetooth.le.AdvertiseSettings settings =
                    new android.bluetooth.le.AdvertiseSettings.Builder()
                            .setAdvertiseMode(android.bluetooth.le.AdvertiseSettings
                                    .ADVERTISE_MODE_LOW_LATENCY)
                            .setTxPowerLevel(android.bluetooth.le.AdvertiseSettings
                                    .ADVERTISE_TX_POWER_HIGH)
                            .setConnectable(true)
                            .setTimeout(ADV_TIMEOUT_MS)
                            .build();
            // v1.32: the advertising packet is capped at 31 bytes.
            // Service UUID (18) + full gadget name (18) + flags (3)
            // = 39, which failed with code 1 (DATA_TOO_LARGE) and
            // the phone never broadcast at all. Split it: the
            // service UUID rides the advertising packet, the name
            // rides the scan response, so both discovery filters
            // (by service, by name) still see the gadget.
            // v1.34: match the official advertisement exactly — it
            // also carries manufacturer data (company 0xFFFF, one
            // zero byte: the "not paired" flag). Packet budget:
            // flags 3 + service UUID 18 + manufacturer 5 = 26 bytes,
            // inside the 31-byte limit.
            android.bluetooth.le.AdvertiseData data =
                    new android.bluetooth.le.AdvertiseData.Builder()
                            .addServiceUuid(new android.os.ParcelUuid(SERVICE_UUID))
                            .addManufacturerData(0xFFFF, new byte[]{0x00})
                            .build();
            android.bluetooth.le.AdvertiseData scanResponse =
                    new android.bluetooth.le.AdvertiseData.Builder()
                            .setIncludeDeviceName(true)
                            .build();
            btAdvertiser.startAdvertising(settings, data, scanResponse, advCallback);
        } catch (Exception e) {
            log("Re-pair: advertising failed to start: " + e.getMessage());
            stopAdvertising();
        }
    }


    // ---------- SetupController.Host ----------
    final SetupController.Host setupHost = new SetupController.Host() {
        @Override public void log(String msg) { MainActivity.this.log(msg); }

        @Override public void sendPackets(java.util.List<byte[]> packets) {
            if (gattServer == null || currentDevice == null || txCharacteristic == null) {
                MainActivity.this.log("sendPackets: no connected client");
                return;
            }
            for (byte[] packet : packets) {
                txCharacteristic.setValue(packet);
                gattServer.notifyCharacteristicChanged(currentDevice, txCharacteristic, false);
                try { Thread.sleep(20); } catch (InterruptedException ignored) {}
            }
        }

        @Override public void disconnectClient(long delayMs) {
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (gattServer != null && currentDevice != null) {
                        gattServer.cancelConnection(currentDevice);
                    }
                }
            }, delayMs);
        }

        @Override public int mtu() { return currentMtu; }

        @Override public boolean isOnline() {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                Network n = cm.getActiveNetwork();
                if (n == null) return false;
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            } catch (Exception e) { return false; }
        }

        @Override public String wifiSsid() {
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                WifiInfo info = wm.getConnectionInfo();
                if (info == null) return null;
                String ssid = info.getSSID();
                if (ssid == null || ssid.equals("<unknown ssid>") || ssid.length() < 2) return null;
                return ssid.replace("\"", "");
            } catch (Exception e) { return null; }
        }

        @Override public void provision(SetupController.Credentials credentials, int generation)
                throws SetupController.ProvisionFailed {
            String root = credentials.apiUrlV2 != null && credentials.apiUrlV2.startsWith("https://")
                    ? credentials.apiUrlV2.replaceAll("/+$", "") : API_BASE;
            int status;
            int vmCount = -1;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(root + "/fetch_vms").openConnection();
                c.setRequestMethod("GET");
                c.setConnectTimeout(15000);
                c.setReadTimeout(15000);
                c.setRequestProperty("Authorization", "Bearer " + credentials.accessToken);
                c.setRequestProperty("X-API-Version", "1.0.0");
                c.setRequestProperty("User-Agent", "walkie/0.8 (Android)");
                status = c.getResponseCode();
                String body = readAll(status >= 400 ? c.getErrorStream() : c.getInputStream());
                try {
                    JSONObject o = new JSONObject(body);
                    // Real shape (muse_api.fetch_vms_with_status): a dict with
                    // "vm_list"; an entry counts only with vm_ws_url/vm_url AND
                    // vm_auth_token. v0.7 wrongly looked for "vms" and failed a
                    // GOOD token (HTTP 200, VMs=-1). Keys/counts only logged.
                    log("fetch_vms keys: " + (o.names() == null ? "(none)" : o.names().toString()));
                    if (!o.optString("error_title").isEmpty() || !o.optString("backend_error_code").isEmpty()) {
                        log("fetch_vms returned an API error body");
                    } else if (o.optJSONArray("vm_list") != null) {
                        JSONArray list = o.getJSONArray("vm_list");
                        int usable = 0;
                        for (int i = 0; i < list.length(); i++) {
                            JSONObject e = list.optJSONObject(i);
                            if (e == null) continue;
                            String url = e.optString("vm_ws_url");
                            if (url.isEmpty()) url = e.optString("vm_url");
                            String auth = e.optString("vm_auth" + "_token");
                            boolean okEntry = url.length() > 0 && auth.length() > 0;
                            if (okEntry) usable++;
                        }
                        vmCount = usable;
                        log("fetch_vms: vm_list=" + list.length() + ", usable=" + usable);
                    }
                } catch (Exception parseErr) {
                    log("fetch_vms body parse failed: " + parseErr.getClass().getSimpleName());
                }
            } catch (Exception e) {
                throw new SetupController.ProvisionFailed("auth_failed");
            }
            if (status != 200 || vmCount <= 0) {
                log("Provision verify FAILED: HTTP " + status + ", VMs=" + vmCount);
                throw new SetupController.ProvisionFailed("auth_failed");
            }
            final SetupController.Credentials creds = credentials;
            boolean committed = pairing.commitProvisioning(generation, new Pairing.SaveFn() {
                @Override public boolean run() {
                    try {
                        JSONObject record = new JSONObject();
                        record.put("access_token", creds.accessToken);
                        record.put("refresh_token", creds.refreshToken);
                        record.put("token_type", "device");
                        record.put("username", creds.username);
                        record.put("api_url", creds.apiUrl);
                        record.put("api_url_v2", creds.apiUrlV2);
                        record.put("noise_host", creds.noiseHost);
                        record.put("access_token_saved_at", System.currentTimeMillis() / 1000);
                        String tok = prefs.getString("sdk_token", "");
                        record.put("sdk_token_hint", tok.length() > 8 ? tok.substring(0, 5) + "...(" + tok.length() + ")" : "set");
                        prefs.edit().putString("pairing_record", record.toString()).apply();
                        return true;
                    } catch (Exception e) { return false; }
                }
            });
            if (!committed) throw new SetupController.ProvisionFailed("auth_failed");
            log("Device token VERIFIED against the API: HTTP " + status + ", " + vmCount + " VM(s). Pairing record saved.");
        }

        @Override public void onSetupComplete() {
            ui.postDelayed(new Runnable() {
                @Override public void run() { if (advertising) stopAdvertising(); }
            }, 2000);
        }
    };

    // ---------- share ----------

    // v1.66: shareReport() deleted with its button — the redacted
    // text report was dead weight once share-as-file took over.
}
