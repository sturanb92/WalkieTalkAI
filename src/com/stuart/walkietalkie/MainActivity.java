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
 * the agent Walkie-Talkie — pairing + Stage 3 link.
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
    Row rowProbeThread;
    Row rowPebbleBridge;
    Row rowRemoteBridge;
    // v2.12: SETUP CHECKLIST rows (live state + deep links).
    Row rowAgentName;
    LinearLayout cardDeepView;
    LinearLayout provBox;
    LinearLayout diagBox;
    Row rowTheme;
    Row rowCheckSpeaker;
    Row rowCheckHeadphones;
    Row rowCheckDismiss;
    TextView checkStepLabel;
    int lastCheckStep = -2;
    boolean checklistSurfaced = false;
    int ringSizePx = 0;
    android.widget.FrameLayout wizardRoot;
    LinearLayout wizContent;
    TextView wizTitle;
    TextView wizBody;
    TextView wizState;
    TextView wizBackBtn;
    TextView wizNextBtn;
    LinearLayout wizCol;
    TextView wizLaterBtn;
    int wizardStep = 0;
    boolean wizardShown = false;
    String appTitleVer = "";
    Row rowCheckPair;
    Row rowCheckConn;
    Row rowCheckMic;
    Row rowCheckKeys;
    Row rowCheckBattery;
    Row rowCheckNotif;
    Row rowCheckWidget;
    Row rowCheckEngine;
    Row rowCheckTest;
    // v1.77 chat section: threads panel, per-thread transcripts,
    // session-targeted sends, per-thread speech mode.
    static final String HOME_THREAD = "__home__";
    android.widget.Button threadsButton;
    /** v1.86: threadsShown now means a thread DETAIL is open on
     *  the surface (the list lives in the drawer). */
    boolean threadsShown = false;
    // v1.86 (Palette, Stuart-approved): the thread list is a
    // left SIDE DRAWER over the intact presence surface.
    android.widget.FrameLayout windowRoot;
    android.view.View drawerRoot;
    android.view.View drawerScrim;
    LinearLayout drawerPanel;
    android.view.View threadDot;
    // v1.88 (Palette): the drawer's Home strip mirrors the live
    // presence word + its state colour (captured in
    // refreshPresence); updated in place while the drawer is up.
    TextView homeStateView;
    String presenceWord = "OFFLINE";
    int presenceWordColor = 0xFF9AA3B5;
    boolean drawerOpen = false;
    int drawerWidthPx = 0;
    LinearLayout threadsCard;
    android.view.View appTitleView;
    android.view.View appChipRow;
    TextView threadsCardHeader;
    TextView threadFootHint;
    // v1.90: the thread Talk button as a field — refreshPresence
    // dresses it for the recording state.
    android.widget.Button threadTalkBtn;
    android.graphics.drawable.Drawable talkBtnIdleBg;
    android.graphics.drawable.Drawable talkBtnRecBg;
    boolean threadTalkRecShown = false;
    // v1.90: jump-to-new — the transcript scroll as a field, the
    // oldest fresh block of the current render, and its pill.
    android.widget.ScrollView transcriptScroll;
    android.view.View firstNewBlock;
    TextView jumpNewPill;
    // v1.91: short-screen compaction state (Palette's cover
    // ruling) + the state word's resting size, in px.
    boolean shortScreen = false;
    /** v1.93: the WINDOW is short (a cover screen), as opposed
     * to shortScreen's flex-zone measure — the zone test misfires
     * with a thread open because the flexing threads card gets
     * subtracted as if it were fixed, so the thread-detail
     * survival rules key on this instead. */
    boolean shortWindow = false;
    float wordPxDefault = 0f;
    static final String THREAD_FOOTER = "On-device transcript — what this app sent"
            + " and heard, not a synced history.";
    /** v1.80: tap-a-message timestamps — since v1.89 each
     *  transcript entry is its own view carrying its ts, so no
     *  offset map is needed. */
    LinearLayout transcriptBox;
    /** The seen-watermark captured when a thread was opened;
     *  the agent entries newer than it render with a NEW tag until
     *  the on-screen timeout advances the stored watermark. */
    long threadRenderSeenTs;
    Runnable threadSeenTimer;
    LinearLayout threadsListBox;
    LinearLayout threadDetailBox;
    TextView threadTitleView;
    // (v1.89: the transcript's single TextView became
    // transcriptBox, one view per entry — see the fields above.)
    android.widget.EditText threadInput;
    LinearLayout threadHeadRow;
    TextView threadModeText;
    String currentThread = null;
    String recordTargetSession = null;
    final java.util.Map<String, org.json.JSONArray> transcripts =
            new java.util.HashMap<>();
    boolean transcriptsLoaded = false;
    Row rowLog;
    Row rowSetupToggle;
    Row rowSaveToken;
    Row rowRepair;
    Row rowReset;
    android.view.View cardVoicesView;
    // v1.95: console group registry — collapsible card bodies,
    // their header state views, and the card→body map.
    final java.util.ArrayList<LinearLayout> groupBodies = new java.util.ArrayList<>();
    final java.util.ArrayList<TextView> groupStates = new java.util.ArrayList<>();
    final java.util.IdentityHashMap<LinearLayout, LinearLayout> groupBodyOf =
            new java.util.IdentityHashMap<>();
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
    TextView traySpeakerButton;
    Runnable presenceTicker;
    volatile boolean linkConnected = false;
    // Audit fix #2 (v1.0.3): true while a launch-time reconnect
    // attempt has not yet registered — its failure is reported
    // as "Reconnect failed", not a plain "Not connected".
    volatile boolean launchConnectPending = false;
    // v1.55 (spec alignment): the Presence ring + working state +
    // the console's own Shut Up row.
    android.widget.FrameLayout ringBox;
    android.view.View ringOuter;
    android.view.View ringInner;
    TextView ringCore;
    Row rowShutUp;
    Row rowTokens;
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
    // v2.00: spoken self-introduction tracking (Echo's assessed
    // design, Stuart's go 2026-11-01). An intro ("the agent here",
    // "Echo here") fires at a reply read-out's set start when the
    // speaking session differs from the last spoken one, or after
    // >= 5 min with no speech; the same chat continuing back-to-
    // back stays silent. Phrase/SFX speech never reaches the
    // decision (the phrase path is force=true and exempt).
    private final Object introLock = new Object();
    private String lastSpokenSession = null;
    private volatile long lastSpeechEndMs = 0;
    private static final long INTRO_SILENCE_MS = 5 * 60 * 1000L;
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
        Th.load(prefs);
        // v2.16: an install that already holds a token is an
        // established setup — the first-run wizard is not for
        // it, however many checklist rows read open (Stuart:
        // the checklist shouldn't come up if already set up).
        // Latched once, the first time this version runs.
        if (!prefs.contains("setup_established")) {
            String tok0 = prefs.getString("sdk_token", "");
            prefs.edit().putBoolean("setup_established",
                    tok0 != null && !tok0.trim().isEmpty()).apply();
        }
        SpeechState.setSpeakerLabel(agentName());
        loadFonts();
        // The text/voice modality experiment button was removed in
        // v1.22 — text mode is the only working reply path, so pin
        // the preference to it (an old install could otherwise be
        // stuck on the broken voice mode with no way back).
        if (!"text".equals(prefs.getString("voice_modality", "text"))) {
            prefs.edit().putString("voice_modality", "text").apply();
        }
        // v1.99 seed (Echo-confirmed, seed-IF-UNSET only): Stuart's
        // standing casting is main/the agent = Sarah on Marmalade/Kokoro.
        // Fill the main engine+voice ONLY when neither key exists —
        // an explicit choice (including an explicit "System default")
        // always wins, and the flag makes the seed one-time.
        if (!prefs.getBoolean("v199_seed_done", false)) {
            android.content.SharedPreferences.Editor seedEd =
                    prefs.edit().putBoolean("v199_seed_done", true);
            if (!prefs.contains("tts_engine") && !prefs.contains("voice_name")) {
                try {
                    getPackageManager().getPackageInfo("app.marmalade.tts", 0);
                    seedEd.putString("tts_engine", "app.marmalade.tts");
                    seedEd.putString("voice_name", "kokoro-direct-v1_0:af_sarah");
                } catch (Exception notInstalled) { /* no seed without the engine */ }
            }
            seedEd.apply();
        }
        // v1.72 migration: the old autospeak toggle maps onto the
        // speech mode once — autospeak ON was Firehose; OFF (Stuart's
        // normal state) becomes Phrase bank, so triggered phrases
        // and the summons still speak while chat stays silent.
        if (!prefs.contains("speech_mode")) {
            int seedMode = prefs.getBoolean("autospeak_main", true)
                    ? MODE_FIREHOSE : MODE_PHRASES;
            prefs.edit().putInt("speech_mode", seedMode).apply();
            // v2.22: every mode change logs with its source — the
            // migration seed included, so the log holds the mode's
            // full history from first run.
            LogStore.appendLine("Migration: speech mode set to "
                    + modeName(seedMode) + " (from the old autospeak toggle).");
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
        appTitleVer = appVer;
        title.setText(BuildFlag.PERSONAL
                ? agentName().toUpperCase(java.util.Locale.US)
                        + " WALKIE-TALKIE" + appVer
                : BuildFlag.APP_NAME + appVer);
        title.setTextSize(13);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setLetterSpacing(0.12f);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setTextColor(Th.text);
        if (fontDisplay != null) title.setTypeface(fontDisplay);
        root.addView(title);
        appTitleView = title;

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
        tokenField.setTextColor(Th.text);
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
                // v1.0.2 (field finding #5): the result shows at
                // the point of action, in the row itself — not
                // only in the log.
                rowSaveToken.state.setText(t.isEmpty() ? "Cleared" : "Saved");
            }
        });
        setupBox.addView(rowSaveToken.box);
        tokenField.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                // An edited field is an unsaved token again.
                if (rowSaveToken != null) rowSaveToken.state.setText("");
            }
        });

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
        // v2.14: whose Muse this is — the name the app uses for
        // the user's own Muse (default "Muse").
        rowAgentName = makeRow("Muse's name", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { showAgentNameDialog(); }
        });
        setupBox.addView(rowAgentName.box);
        refreshAgentNameRow();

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
        pressFeedback(speakerOverrideButton);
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
        refreshTraySpeaker();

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
        // "the agent Voice Mode ON" signal (and every other notification the
        // app posts). Ask once at startup when it is missing.
        // v2.22: not on a fresh launch, though — while the first-run
        // wizard is still pending, the wizard's Permissions step owns
        // this ask (one screen, in order); a startup dialog landing on
        // top of the wizard was the wrong surface. Established installs
        // (and installs that dismissed the checklist) keep this ask.
        if (android.os.Build.VERSION.SDK_INT >= 33
                && (prefs.getBoolean("setup_established", false)
                        || prefs.getBoolean("setup_checklist_dismissed", false))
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
        chatField.setHint("Message to " + agentName() + "…");
        chatField.setTextColor(Th.text);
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
        talkSubLabel.setTextColor(Th.text);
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

        // v2.04: the Pebble bridge token must be readable by the
        // owner at setup time (it goes into the watchapp's settings
        // once). The row shows it; tapping copies it.
        rowPebbleBridge = makeRow("Pebble bridge token", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                String t = PebbleBridge.token(MainActivity.this);
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("pebble-bridge-token", t));
                }
                android.widget.Toast.makeText(MainActivity.this,
                        "Bridge token copied", android.widget.Toast.LENGTH_SHORT).show();
            }
        });
        rowPebbleBridge.state.setText(PebbleBridge.token(this));
        rowPebbleBridge.state.setTextSize(10);
        // Public flavour: Stuart's watch-hardware rows are
        // hidden (delta spec §1) — the rows exist, unattached.
        if (BuildFlag.PERSONAL) root.addView(rowPebbleBridge.box);

        // v2.08: the OTHER direction's token — the Remote Bridge
        // companion's token, pasted here once, gates the walkie's
        // state emit to the companion (47811/bridge/walkie-status).
        // Tap pastes from the clipboard; the row shows set/unset,
        // never the token itself.
        rowRemoteBridge = makeRow("Remote Bridge token", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                CharSequence clip = null;
                try {
                    if (cm != null && cm.getPrimaryClip() != null
                            && cm.getPrimaryClip().getItemCount() > 0) {
                        clip = cm.getPrimaryClip().getItemAt(0).getText();
                    }
                } catch (Exception ignored) {}
                String v2 = clip == null ? "" : clip.toString().trim();
                if (v2.isEmpty()) {
                    android.widget.Toast.makeText(MainActivity.this,
                            "Copy the Remote Bridge token first, then tap",
                            android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                prefs.edit().putString(WatchStatusEmit.PREF_RB_TOKEN, v2).apply();
                rowRemoteBridge.state.setText("set — tap to replace");
                android.widget.Toast.makeText(MainActivity.this,
                        "Remote Bridge token saved — watch face will mirror the walkie",
                        android.widget.Toast.LENGTH_SHORT).show();
                log("Remote Bridge token pasted (watch status emit on).");
            }
        });
        rowRemoteBridge.state.setText(WatchStatusEmit.token(this).isEmpty()
                ? "not set — tap to paste" : "set — tap to replace");
        if (BuildFlag.PERSONAL) root.addView(rowRemoteBridge.box);

        // v1.76: thread-send probe (chat-section Phase 0). Lands
        // in DIAGNOSTICS via the reparent pass's else branch.
        rowProbeThread = makeRow("Probe: send to a thread", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { showThreadProbePicker(); }
        });
        rowProbeThread.state.setText("Test");
        root.addView(rowProbeThread.box);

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
        ringSizePx = ringSize;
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
        stateSentenceView.setTextColor(Th.text);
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
        trayRepeatButton.setTextColor(Th.text);
        if (fontTextSemi != null) trayRepeatButton.setTypeface(fontTextSemi);
        trayRepeatButton.setBackground(stripBg(0x17FFFFFF, Th.accent40, 12));
        LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(
                0, dp(64), 1f);
        cellLp.setMargins(0, 0, dp(7), 0);
        trayRepeatButton.setLayoutParams(cellLp);
        trayRepeatButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { repeatLastReply(); }
        });
        pressFeedback(trayRepeatButton);
        trayBox.addView(trayRepeatButton);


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
        pressFeedback(settingsButton);

        volumeButton = new Button(this);
        volumeButton.setTextSize(20);
        volumeButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { showVolumeDialog(); }
        });
        pressFeedback(volumeButton);
        refreshVolumeButton();

        keyStateButton = new Button(this);
        keyStateButton.setTextSize(12);
        pressFeedback(keyStateButton);
        keyStateButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    log("Opening Accessibility settings — \"" + BuildFlag.APP_NAME + " keys\""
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
        LinearLayout cardConn = makeGroupCard("CONNECTION");
        LinearLayout cardSpeech = makeGroupCard("SPEECH");
        LinearLayout cardVoices = makeGroupCard("PER-CHAT VOICES");
        cardVoicesView = cardVoices;
        LinearLayout cardTalk = makeGroupCard("TALK & SEND");
        // v2.14 (Stuart's layering + Palette's one-door ruling):
        // SETUP & SYSTEM is ONE door at the deep end of the
        // Console. Inside it, sub-headers — never sibling cards:
        // the setup checklist, then PROVISIONING (identity,
        // token, pairing), then DIAGNOSTICS (log, share, probes).
        // While setup is incomplete the door moves to the top,
        // open, one step at a time (placeChecklist does the move).
        cardDeepView = makeGroupCard("SETUP & SYSTEM");
        LinearLayout cardDeep = cardDeepView;
        groupAdd(cardDeep, makeSubHeader("SETUP CHECKLIST"));
        provBox = new LinearLayout(this);
        provBox.setOrientation(LinearLayout.VERTICAL);
        diagBox = new LinearLayout(this);
        diagBox.setOrientation(LinearLayout.VERTICAL);
        // v1.72: PHRASE BANK card — the bank is data (PhraseBank);
        // rows test-speak entries, and Add phrase writes a new
        // entry to the runtime store without a rebuild.
        LinearLayout cardPhrases = makeGroupCard("PHRASE BANK");
        phraseBox = new LinearLayout(this);
        phraseBox.setOrientation(LinearLayout.VERTICAL);
        groupAdd(cardPhrases, phraseBox);
        settingsBox.addView(cardConn);
        settingsBox.addView(cardSpeech);
        settingsBox.addView(cardTalk);
        settingsBox.addView(cardVoices);
        settingsBox.addView(cardPhrases);
        settingsBox.addView(cardDeep);
        // Palette: the theme choice is a ROW pinned at the top of
        // the Console, not a seventh group. During first run it
        // rides inside the door as the opening offer instead
        // (placeChecklist moves it).
        rowTheme = makeRow("Theme", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { showThemePicker(); }
        });
        rowTheme.state.setText(Th.name() + " \u203a");
        settingsBox.addView(rowTheme.box, 0);

        // v2.12: SETUP CHECKLIST — the first card a new user (or a
        // phone change) meets. Every row carries live state, and a
        // tap deep-links to the exact system page that step needs,
        // so setup is a run of taps instead of a settings hunt.
        // (v2.14: the checklist rows live inside the SETUP &
        // SYSTEM door, under its SETUP CHECKLIST sub-header.)
        checkStepLabel = new TextView(this);
        checkStepLabel.setTextSize(12.5f);
        checkStepLabel.setTextColor(Th.accent);
        LinearLayout.LayoutParams cslLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        cslLp.setMargins(dp(2), dp(2), 0, dp(6));
        checkStepLabel.setLayoutParams(cslLp);
        groupAdd(cardDeep, checkStepLabel);
        // Audit fix #6 (v1.0.3): pairing gets its own checklist
        // row, routing straight to the wizard's Pair step — a
        // first pairing after "Set up later" no longer hides
        // under Provisioning > "Re-pair gadget".
        rowCheckPair = makeRow("Pair with your Muse", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { openWizard(WIZ_PAIR); }
        });
        groupAdd(cardDeep, rowCheckPair.box);
        // Audit fix #6 (v1.0.3): the Connected row is tappable —
        // the same connect/reconnect action as the console's
        // "Connect link" row.
        rowCheckConn = makeRow("Your Muse link", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleLink(); }
        });
        groupAdd(cardDeep, rowCheckConn.box);
        rowCheckMic = makeRow("Microphone", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                try {
                    requestPermissions(new String[]{
                            android.Manifest.permission.RECORD_AUDIO}, 41);
                } catch (Exception e) {
                    log("Microphone request failed: " + e.getMessage());
                }
            }
        });
        groupAdd(cardDeep, rowCheckMic.box);
        rowCheckKeys = makeRow("Volume keys", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                try {
                    startActivity(new Intent(
                            android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    log("Opening Accessibility settings — turn ON \""
                            + BuildFlag.APP_NAME
                            + " keys\" under Installed apps:"
                            + " Volume Down talks, Volume Up repeats.");
                } catch (Exception e) {
                    log("Could not open Accessibility settings: " + e.getMessage());
                }
            }
        });
        groupAdd(cardDeep, rowCheckKeys.box);
        rowCheckBattery = makeRow("Battery — keep it alive",
                new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                try {
                    Intent bi = new Intent(android.provider.Settings
                            .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    bi.setData(android.net.Uri.parse(
                            "package:" + getPackageName()));
                    startActivity(bi);
                    log("Battery exemption: choose Allow so the battery"
                            + " manager leaves the walkie running. On"
                            + " Samsung, also add it under Battery →"
                            + " Background usage limits → Never sleeping"
                            + " apps, and pin it with Keep open in Recents.");
                } catch (Exception e) {
                    try {
                        startActivity(new Intent(android.provider.Settings
                                .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    } catch (Exception e2) {
                        log("Could not open battery settings: " + e2.getMessage());
                    }
                }
            }
        });
        groupAdd(cardDeep, rowCheckBattery.box);
        rowCheckNotif = makeRow("Notifications", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                try {
                    Intent ni = new Intent(android.provider.Settings
                            .ACTION_APP_NOTIFICATION_SETTINGS);
                    ni.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,
                            getPackageName());
                    startActivity(ni);
                } catch (Exception e) {
                    log("Could not open notification settings: " + e.getMessage());
                }
            }
        });
        groupAdd(cardDeep, rowCheckNotif.box);
        rowCheckWidget = makeRow("Home-screen widget",
                new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                try {
                    android.appwidget.AppWidgetManager mgr =
                            android.appwidget.AppWidgetManager.getInstance(
                                    MainActivity.this);
                    if (android.os.Build.VERSION.SDK_INT >= 26
                            && mgr.isRequestPinAppWidgetSupported()) {
                        mgr.requestPinAppWidget(new android.content.ComponentName(
                                MainActivity.this, WalkieWidget.class), null, null);
                        log("Widget pin requested — confirm on the"
                                + " launcher prompt to place it.");
                    } else {
                        log("This launcher cannot take a pin request:"
                                + " long-press the home screen, choose"
                                + " Widgets, and add " + BuildFlag.APP_NAME + ".");
                    }
                } catch (Exception e) {
                    log("Widget pin failed: " + e.getMessage());
                }
            }
        });
        groupAdd(cardDeep, rowCheckWidget.box);
        rowCheckEngine = makeRow("Speech engine", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { showEnginePicker(); }
        });
        groupAdd(cardDeep, rowCheckEngine.box);
        rowCheckTest = makeRow("Test the volume keys",
                new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                if (!keyServiceEnabled()) {
                    try {
                        startActivity(new Intent(android.provider.Settings
                                .ACTION_ACCESSIBILITY_SETTINGS));
                        log("Volume keys are OFF — turn ON \""
                                + BuildFlag.APP_NAME
                                + " keys\" under Installed"
                                + " apps first, then test.");
                    } catch (Exception e) {
                        log("Could not open Accessibility settings: "
                                + e.getMessage());
                    }
                } else {
                    log("Keys are ON — press Volume Up now: the last"
                            + " reply should repeat. Hold Volume Down"
                            + " to talk.");
                }
            }
        });
        groupAdd(cardDeep, rowCheckTest.box);
        // v2.14 (Stuart): the route questions — two choices about
        // hearing replies, asked once during setup, living here.
        rowCheckSpeaker = makeRow("Speaker read-out", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                prefs.edit().putBoolean("route_q_speaker_seen", true).apply();
                toggleSpeakerOverride();
                refreshChecklist();
            }
        });
        groupAdd(cardDeep, rowCheckSpeaker.box);
        rowCheckHeadphones = makeRow("Headphones read-out", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                boolean on = prefs.getBoolean("route_headphones_speak", true);
                prefs.edit().putBoolean("route_headphones_speak", !on)
                        .putBoolean("route_q_headphones_seen", true).apply();
                log("Headphones read-out " + (!on ? "ON" : "OFF")
                        + " — with it OFF, plugging in headphones no"
                        + " longer makes replies speak by itself; the"
                        + " car still counts, and speaker read-out"
                        + " still works.");
                refreshChecklist();
                refreshPresence();
            }
        });
        groupAdd(cardDeep, rowCheckHeadphones.box);
        rowCheckDismiss = makeRow("Set up later", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                prefs.edit().putBoolean("setup_checklist_dismissed", true).apply();
                log("Setup put away — it lives under Settings,"
                        + " SETUP & SYSTEM, whenever you want it.");
                refreshChecklist();
            }
        });
        groupAdd(cardDeep, rowCheckDismiss.box);
        // The door's remaining sections, in Palette's order.
        groupAdd(cardDeep, makeSubHeader("PROVISIONING"));
        groupAdd(cardDeep, provBox);
        groupAdd(cardDeep, makeSubHeader("DIAGNOSTICS"));
        groupAdd(cardDeep, diagBox);
        refreshChecklist();

        // v2.19: Tokens leaves the tray (Amendment F); its check
        // lives here in the Console instead — unlisted in the
        // pass below, so it lands in DIAGNOSTICS by the else
        // branch, beside the log rows.
        rowTokens = makeRow("Check tokens", new android.view.View.OnClickListener() {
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
        rowTokens.state.setText("Muse plan balance");
        root.addView(rowTokens.box);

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
                LinearLayout.LayoutParams modeLp =
                        new LinearLayout.LayoutParams(
                                0, dp(64), 1.4f);
                modeLp.setMargins(0, 0, dp(7), 0);
                child.setLayoutParams(modeLp);
                trayBox.addView(child);
            } else if (child == rowConnect.box || child == rowAutoConnect.box
                    || child == rowBtSignal.box) {
                groupAdd(cardConn, child);
            } else if (child == rowAutospeak.box || child == rowEngine.box
                    || child == rowVoice.box || child == rowShutUp.box) {
                groupAdd(cardSpeech, child);
            } else if (child == chatField || child == rowSend.box
                    || child == rowPlayNote.box || child == rowHwKeys.box) {
                groupAdd(cardTalk, child);
            } else if (child == sideChatsBox) {
                groupAdd(cardVoices, child);
            } else if (child == rowSetupToggle.box) {
                // v1.95: the SETUP group's header is the toggle
                // now — the old Setup & info row is not attached.
            } else if (child == setupBox) {
                // The group body gates it now, not the old toggle.
                setupBox.setVisibility(android.view.View.VISIBLE);
                provBox.addView(child);
            } else {
                diagBox.addView(child);
            }
        }
        // v2.19 (Stuart’s swap, Palette Amendment F): the
        // speaker override takes the tray’s third seat as a
        // sibling cell — nothing floats, nothing sticks out.
        traySpeakerButton = new TextView(this);
        traySpeakerButton.setGravity(android.view.Gravity.CENTER);
        traySpeakerButton.setSingleLine(true);
        traySpeakerButton.setTextSize(13.5f);
        if (fontTextSemi != null) traySpeakerButton.setTypeface(fontTextSemi);
        traySpeakerButton.setBackground(stripBg(0x17FFFFFF, Th.accent40, 12));
        traySpeakerButton.setLayoutParams(new LinearLayout.LayoutParams(
                0, dp(64), 1f));
        traySpeakerButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                toggleSpeakerOverride();
            }
        });
        pressFeedback(traySpeakerButton);
        trayBox.addView(traySpeakerButton);
        refreshTraySpeaker();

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
        appChipRow = chipRow;
        styleChip(keyStateButton);
        styleChip(volumeButton);
        // Cog chip: the same pill the text chips wear, with the
        // glyph as a centred image (v1.64).
        android.graphics.drawable.GradientDrawable cogBg =
                new android.graphics.drawable.GradientDrawable();
        cogBg.setColor(0x1AFFFFFF);
        cogBg.setStroke(dp(1), Th.accent40);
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
        // v1.77: THREADS chip — same quiet pill as the others,
        // immediately left of the cog.
        threadsButton = new android.widget.Button(this);
        // Palette (v1.78): the chip row speaks caps — THREADS.
        threadsButton.setText("THREADS");
        styleChip(threadsButton);
        threadsButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleThreads(); }
        });
        pressFeedback(threadsButton);
        LinearLayout.LayoutParams chipLpT = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        chipLpT.setMargins(dp(6), 0, 0, 0);
        threadsButton.setMinimumHeight(dp(28));
        // v1.86 (Palette): unseen replies while the drawer is
        // closed = one violet dot on the chip. A dot, not a
        // count — glanceable, no arithmetic.
        android.widget.FrameLayout threadsChipWrap =
                new android.widget.FrameLayout(this);
        threadsButton.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        threadsChipWrap.addView(threadsButton);
        threadDot = new android.view.View(this);
        android.graphics.drawable.GradientDrawable dotBg =
                new android.graphics.drawable.GradientDrawable();
        dotBg.setColor(Th.accent);
        dotBg.setCornerRadius(dp(99));
        threadDot.setBackground(dotBg);
        android.widget.FrameLayout.LayoutParams dotLp =
                new android.widget.FrameLayout.LayoutParams(dp(8), dp(8));
        dotLp.gravity = android.view.Gravity.TOP | android.view.Gravity.RIGHT;
        dotLp.setMargins(0, dp(3), dp(5), 0);
        threadDot.setLayoutParams(dotLp);
        threadDot.setVisibility(android.view.View.GONE);
        threadsChipWrap.addView(threadDot);
        threadsChipWrap.setLayoutParams(chipLpT);
        chipRow.addView(threadsChipWrap);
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
        talkHint.setTextColor(Th.accent);
        if (fontText != null) talkHint.setTypeface(fontText);
        talkHint.setGravity(android.view.Gravity.CENTER);
        talkHint.setPadding(0, dp(12), 0, dp(12));
        talkHint.setLayoutParams(new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        mainRoot.addView(talkHint);
        mainRoot.addView(settingsScroll);

        // v1.77: the THREADS card — thread list + thread view,
        // built once, toggled by the Threads chip. The list and
        // detail swap inside the one card.
        threadsCard = makeCard("THREADS");
        threadsCard.setVisibility(android.view.View.GONE);
        threadsCardHeader = (TextView) threadsCard.getChildAt(0);
        // v1.86: the card is the DETAIL container only now — the
        // list (and its header) lives in the drawer.
        threadsCardHeader.setVisibility(android.view.View.GONE);
        // Palette (v1.80): the thread view is reading matter — its
        // card ground steps DOWN toward the field (~#1D1433) so
        // contrast comes from both directions.
        android.graphics.drawable.GradientDrawable threadCardBg =
                new android.graphics.drawable.GradientDrawable();
        threadCardBg.setColor(0xFF1D1433);
        threadCardBg.setCornerRadius(dp(14));
        threadsCard.setBackground(threadCardBg);
        threadsListBox = new LinearLayout(this);
        threadsListBox.setOrientation(LinearLayout.VERTICAL);
        // v1.86: parented into the drawer's scroll area below,
        // not the surface card.
        threadDetailBox = new LinearLayout(this);
        threadDetailBox.setOrientation(LinearLayout.VERTICAL);
        threadDetailBox.setVisibility(android.view.View.GONE);
        // v1.88: the detail fills the card (its transcript is
        // the flexing zone inside it).
        threadDetailBox.setLayoutParams(new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f));
        threadsCard.addView(threadDetailBox);
        // v1.86 (Palette): the slim row's back affordance OPENS
        // the drawer — switching threads from inside one is one
        // gesture, never back-out-then-in.
        Row backRow = makeRow("‹ Threads", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { openDrawer(); }
        });
        // v1.80 (Palette): in a thread, this slim row is the WHOLE
        // chrome — back on the left, the cog on the right; the app
        // title, chips and card header hide (applyThreadChrome).
        LinearLayout slimRow = new LinearLayout(this);
        slimRow.setOrientation(LinearLayout.HORIZONTAL);
        slimRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        backRow.box.setLayoutParams(new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f));
        slimRow.addView(backRow.box);
        // v1.88 (Palette): the Home pill — a named one-tap exit
        // from inside any thread, between the Threads strip and
        // the cog, same height and dress as the cog pill.
        TextView homePill = new TextView(this);
        homePill.setText("Home");
        homePill.setTextSize(13);
        homePill.setTextColor(Th.accent);
        if (fontTextSemi != null) homePill.setTypeface(fontTextSemi);
        android.graphics.drawable.GradientDrawable homePillBg =
                new android.graphics.drawable.GradientDrawable();
        homePillBg.setColor(0x1AFFFFFF);
        homePillBg.setStroke(dp(1), Th.accent40);
        homePillBg.setCornerRadius(dp(99));
        homePill.setBackground(homePillBg);
        homePill.setPadding(dp(12), dp(4), dp(12), dp(4));
        homePill.setMinimumHeight(dp(28));
        homePill.setGravity(android.view.Gravity.CENTER);
        homePill.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                closeThreadDetail();
            }
        });
        LinearLayout.LayoutParams homePillLp = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        homePillLp.setMargins(dp(6), 0, 0, 0);
        homePill.setLayoutParams(homePillLp);
        slimRow.addView(homePill);
        android.widget.ImageView slimCog = new android.widget.ImageView(this);
        slimCog.setContentDescription("Settings");
        android.graphics.drawable.GradientDrawable slimCogBg =
                new android.graphics.drawable.GradientDrawable();
        slimCogBg.setColor(0x1AFFFFFF);
        slimCogBg.setStroke(dp(1), Th.accent40);
        slimCogBg.setCornerRadius(dp(99));
        slimCog.setBackground(slimCogBg);
        slimCog.setPadding(dp(7), dp(4), dp(7), dp(4));
        slimCog.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        slimCog.setImageBitmap(renderGlyph("⚙", 15, Th.accent));
        slimCog.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { toggleSettings(); }
        });
        LinearLayout.LayoutParams slimCogLp = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        slimCogLp.setMargins(dp(6), 0, 0, 0);
        slimCog.setLayoutParams(slimCogLp);
        slimCog.setMinimumHeight(dp(28));
        slimRow.addView(slimCog);
        threadDetailBox.addView(slimRow);
        // v1.93 (Stuart, thread focus): the title and the speech
        // mode share ONE slim line — name left, mode right, and
        // tapping the mode cycles it as the old full row did.
        // Two stacked blocks were chrome the transcript needed.
        threadHeadRow = new LinearLayout(this);
        threadHeadRow.setOrientation(LinearLayout.HORIZONTAL);
        threadHeadRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        threadTitleView = new TextView(this);
        threadTitleView.setTextSize(15);
        threadTitleView.setTextColor(Th.text);
        if (fontTextSemi != null) threadTitleView.setTypeface(fontTextSemi);
        threadTitleView.setPadding(dp(2), dp(8), dp(2), dp(8));
        threadTitleView.setLayoutParams(new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f));
        threadHeadRow.addView(threadTitleView);
        threadModeText = new TextView(this);
        threadModeText.setTextSize(13);
        threadModeText.setTextColor(Th.accent);
        if (fontText != null) threadModeText.setTypeface(fontText);
        threadModeText.setPadding(dp(8), dp(8), dp(2), dp(8));
        threadModeText.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { cycleThreadMode(); }
        });
        threadHeadRow.addView(threadModeText);
        threadDetailBox.addView(threadHeadRow);
        // v1.89 (Stuart): the transcript is a column of ENTRY
        // BLOCKS, one view per message — a fresh (unseen) entry
        // wears a bright frame around its whole block, not just
        // the NEW label, and tapping any block still shows its
        // timestamp in the footer (v1.80). Palette's reading
        // register (Manrope 500, 16sp, 1.3) lives on each block.
        transcriptBox = new LinearLayout(this);
        transcriptBox.setOrientation(LinearLayout.VERTICAL);
        transcriptBox.setLayoutParams(new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        transcriptScroll = new android.widget.ScrollView(this);
        transcriptScroll.setClipChildren(true);
        transcriptScroll.setClipToPadding(true);
        transcriptScroll.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        transcriptScroll.addView(transcriptBox);
        transcriptScroll.setOnScrollChangeListener(
                new android.view.View.OnScrollChangeListener() {
                    @Override public void onScrollChange(android.view.View v,
                            int sx, int sy, int osx, int osy) {
                        updateJumpPill();
                    }
                });
        // v1.90 (Stuart): the transcript wraps in a frame so the
        // Jump-to-new pill can float over its bottom-right. The
        // wrap carries the v1.88 flex (the transcript IS the
        // flexing zone — with adjustResize it takes the space
        // the keyboard frees when it drops).
        android.widget.FrameLayout transcriptWrap =
                new android.widget.FrameLayout(this);
        transcriptWrap.setLayoutParams(new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f));
        transcriptWrap.addView(transcriptScroll);
        jumpNewPill = new TextView(this);
        jumpNewPill.setText("Jump to new");
        jumpNewPill.setTextSize(12);
        jumpNewPill.setTextColor(0xFFF4F0FF);
        if (fontTextSemi != null) jumpNewPill.setTypeface(fontTextSemi);
        android.graphics.drawable.GradientDrawable jumpBg =
                new android.graphics.drawable.GradientDrawable();
        jumpBg.setColor(0xFF6D28D9);
        jumpBg.setStroke(dp(1), Th.accent);
        jumpBg.setCornerRadius(dp(99));
        jumpNewPill.setBackground(jumpBg);
        jumpNewPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        jumpNewPill.setElevation(dp(3));
        jumpNewPill.setVisibility(android.view.View.GONE);
        android.widget.FrameLayout.LayoutParams jumpLp =
                new android.widget.FrameLayout.LayoutParams(
                        LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        jumpLp.gravity = android.view.Gravity.BOTTOM
                | android.view.Gravity.RIGHT;
        jumpLp.setMargins(0, 0, dp(10), dp(10));
        jumpNewPill.setLayoutParams(jumpLp);
        jumpNewPill.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                if (firstNewBlock != null && transcriptScroll != null) {
                    transcriptScroll.smoothScrollTo(0, firstNewBlock.getTop());
                }
            }
        });
        transcriptWrap.addView(jumpNewPill);
        threadDetailBox.addView(transcriptWrap);
        threadInput = new android.widget.EditText(this);
        threadInput.setHint("Message this thread…");
        threadInput.setTextSize(14);
        threadInput.setTextColor(Th.text);
        threadInput.setHintTextColor(0xFF9AA3B5);
        if (fontText != null) threadInput.setTypeface(fontText);
        threadInput.setSingleLine(false);
        threadInput.setMaxLines(3);
        // v1.79 (Stuart): Enter SENDS; Alt/Shift+Enter is the
        // line break (chat convention, not the reverse).
        threadInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
        threadInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId,
                    android.view.KeyEvent event) {
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                    sendThreadText();
                    return true;
                }
                return false;
            }
        });
        threadInput.setOnKeyListener(new android.view.View.OnKeyListener() {
            @Override public boolean onKey(android.view.View v, int keyCode,
                    android.view.KeyEvent event) {
                if (keyCode == android.view.KeyEvent.KEYCODE_ENTER
                        && event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    if (event.isAltPressed() || event.isShiftPressed()) {
                        return false; // line break
                    }
                    sendThreadText();
                    return true;
                }
                return false;
            }
        });
        threadInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        android.graphics.drawable.GradientDrawable inputBg =
                new android.graphics.drawable.GradientDrawable();
        inputBg.setColor(0xFF241D38);
        inputBg.setStroke(dp(1), Th.accent);
        inputBg.setCornerRadius(dp(10));
        threadInput.setBackground(inputBg);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        inputLp.setMargins(0, dp(8), 0, dp(4));
        threadInput.setLayoutParams(inputLp);
        threadDetailBox.addView(threadInput);
        // v1.93: no Send row — Enter has sent since v1.79; the
        // row was chrome standing between the transcript and
        // the Talk button.
        threadTalkBtn = new android.widget.Button(this);
        threadTalkBtn.setText("HOLD TO TALK");
        threadTalkBtn.setTextSize(14);
        threadTalkBtn.setTextColor(0xFFFFFFFF);
        if (fontTextSemi != null) threadTalkBtn.setTypeface(fontTextSemi);
        // Palette (v1.78): every Talk surface is the same object —
        // the widget hero's gradient + hairline, not a flat fill.
        android.graphics.drawable.GradientDrawable talkBg =
                new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                        new int[]{0xFF8B5CF6, 0xFF6D28D9});
        talkBg.setStroke(dp(1), Th.accent);
        talkBg.setCornerRadius(dp(12));
        // v1.85 (Palette, rendering hygiene): a faint cog ghosted
        // onto the bar's left edge in Stuart's Flip shots — the
        // bar now stands on a solid underlay and draws ELEVATED
        // above the card's other content, and the card chain
        // clips explicitly, so nothing can bleed onto it.
        android.graphics.drawable.GradientDrawable talkUnder =
                new android.graphics.drawable.GradientDrawable();
        talkUnder.setColor(0xFF171126);
        talkUnder.setCornerRadius(dp(12));
        talkBtnIdleBg = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{talkUnder, talkBg});
        threadTalkBtn.setBackground(talkBtnIdleBg);
        threadTalkBtn.setElevation(dp(2));
        // v1.90 (Stuart): the RECORDING dress — the presence
        // reds, swapped in by refreshPresence while recording,
        // so the thing under his thumb says what it is doing.
        android.graphics.drawable.GradientDrawable recUnder =
                new android.graphics.drawable.GradientDrawable();
        recUnder.setColor(0xFF2A0805);
        recUnder.setCornerRadius(dp(12));
        android.graphics.drawable.GradientDrawable recBg =
                new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                        new int[]{0xFFE5484D, 0xFFB71C1C});
        recBg.setStroke(dp(1), 0xFFF0A3A3);
        recBg.setCornerRadius(dp(12));
        talkBtnRecBg = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{recUnder, recBg});
        if (threadsCard != null) threadsCard.setClipChildren(true);
        threadDetailBox.setClipChildren(true);
        LinearLayout.LayoutParams talkLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(52));
        talkLp.setMargins(0, dp(6), 0, dp(2));
        threadTalkBtn.setLayoutParams(talkLp);
        threadTalkBtn.setOnTouchListener(new android.view.View.OnTouchListener() {
            @Override public boolean onTouch(android.view.View v, android.view.MotionEvent e) {
                if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                    if (!recording) {
                        startRecording(true);
                        // v1.90: a tick he can feel — the press
                        // registers even with his thumb over the
                        // button and his eyes elsewhere.
                        buzz(25);
                    }
                    return true;
                }
                if (e.getAction() == android.view.MotionEvent.ACTION_UP
                        || e.getAction() == android.view.MotionEvent.ACTION_CANCEL) {
                    if (recording) {
                        stopRecordingAndSend();
                        buzz(15);
                    }
                    return true;
                }
                return false;
            }
        });
        threadDetailBox.addView(threadTalkBtn);
        threadFootHint = new TextView(this);
        threadFootHint.setText(THREAD_FOOTER);
        threadFootHint.setTextSize(11);
        threadFootHint.setTextColor(0xFF9AA3B5);
        if (fontText != null) threadFootHint.setTypeface(fontText);
        threadFootHint.setPadding(dp(2), dp(6), 0, 0);
        threadDetailBox.addView(threadFootHint);
        mainRoot.addView(threadsCard);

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

        // v1.86 (Palette, Stuart-approved): the SIDE DRAWER.
        // windowRoot layers over mainRoot: a left-edge swipe
        // strip, then the drawer (scrim + panel) above all. The
        // presence surface stays intact underneath — the list
        // never shares the screen with it again.
        windowRoot = new android.widget.FrameLayout(this);
        mainRoot.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        windowRoot.addView(mainRoot);
        android.util.DisplayMetrics dmW = getResources().getDisplayMetrics();
        drawerWidthPx = Math.min((int) (dmW.widthPixels * 0.84f), dp(320));
        android.view.View edgeStrip = new android.view.View(this);
        android.widget.FrameLayout.LayoutParams edgeLp =
                new android.widget.FrameLayout.LayoutParams(
                        dp(16), LayoutParams.MATCH_PARENT);
        edgeLp.gravity = android.view.Gravity.LEFT;
        edgeStrip.setLayoutParams(edgeLp);
        edgeStrip.setOnTouchListener(new android.view.View.OnTouchListener() {
            private float downX;
            @Override public boolean onTouch(android.view.View v,
                    android.view.MotionEvent e) {
                if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                    downX = e.getX();
                } else if (e.getAction() == android.view.MotionEvent.ACTION_MOVE
                        && e.getX() - downX > dp(48)) {
                    openDrawer();
                }
                return true;
            }
        });
        windowRoot.addView(edgeStrip);
        // v2.18 (Stuart’s ruling, Palette Amendment E): the
        // speaker float is gone entirely — he rejected every
        // seat. The SPEECH row in the Console carries the
        // speaker_override pref alone.
        drawerRoot = new android.widget.FrameLayout(this);
        drawerRoot.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        drawerRoot.setVisibility(android.view.View.GONE);
        drawerScrim = new android.view.View(this);
        drawerScrim.setBackgroundColor(0x99100918);
        drawerScrim.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        drawerScrim.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { closeDrawer(); }
        });
        ((android.widget.FrameLayout) drawerRoot).addView(drawerScrim);
        // Panel: content column + the hairline right border.
        LinearLayout panelRow = new LinearLayout(this);
        panelRow.setOrientation(LinearLayout.HORIZONTAL);
        android.graphics.drawable.GradientDrawable panelBg =
                new android.graphics.drawable.GradientDrawable();
        panelBg.setColor(0xFF1D1433);
        panelRow.setBackground(panelBg);
        android.widget.FrameLayout.LayoutParams panelLp =
                new android.widget.FrameLayout.LayoutParams(
                        drawerWidthPx, LayoutParams.MATCH_PARENT);
        panelLp.gravity = android.view.Gravity.LEFT;
        panelRow.setLayoutParams(panelLp);
        LinearLayout panelCol = new LinearLayout(this);
        panelCol.setOrientation(LinearLayout.VERTICAL);
        panelCol.setLayoutParams(new LinearLayout.LayoutParams(
                0, LayoutParams.MATCH_PARENT, 1f));
        panelCol.setPadding(dp(14), dp(14), dp(10), dp(10));
        LinearLayout drawerHead = new LinearLayout(this);
        drawerHead.setOrientation(LinearLayout.HORIZONTAL);
        drawerHead.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView drawerTitle = new TextView(this);
        drawerTitle.setText("THREADS");
        drawerTitle.setTextSize(12);
        drawerTitle.setLetterSpacing(0.14f);
        drawerTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        drawerTitle.setTextColor(0xFFD1C4E9);
        drawerTitle.setLayoutParams(new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f));
        drawerHead.addView(drawerTitle);
        // v1.88 (Palette): the header is THREADS alone again —
        // the v1.87 "Close thread" words are RETIRED. Exits are
        // the Home strip (drawer) and the Home pill (detail);
        // a third wording in the header competed with them.
        panelCol.addView(drawerHead);
        android.widget.ScrollView drawerScroll =
                new android.widget.ScrollView(this);
        drawerScroll.setLayoutParams(new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f));
        drawerScroll.addView(threadsListBox);
        panelCol.addView(drawerScroll);
        panelRow.addView(panelCol);
        android.view.View panelEdge = new android.view.View(this);
        panelEdge.setBackgroundColor(Th.accent);
        panelEdge.setLayoutParams(new LinearLayout.LayoutParams(
                Math.max(1, dp(1)), LayoutParams.MATCH_PARENT));
        panelRow.addView(panelEdge);
        drawerPanel = panelRow;
        drawerPanel.setOnTouchListener(new android.view.View.OnTouchListener() {
            private float downX;
            @Override public boolean onTouch(android.view.View v,
                    android.view.MotionEvent e) {
                if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                    downX = e.getRawX();
                } else if (e.getAction() == android.view.MotionEvent.ACTION_MOVE
                        && downX - e.getRawX() > dp(48)) {
                    closeDrawer();
                }
                return false;
            }
        });
        ((android.widget.FrameLayout) drawerRoot).addView(drawerPanel);
        windowRoot.addView(drawerRoot);
        setContentView(windowRoot);
        // v1.0.2: nav-bar clearances re-apply on every layout
        // pass until the decor's insets settle (lifecycle sampling
        // raced the first traversal and read 0 — the setter is
        // idempotent, so the hook is near-free, and it also
        // catches nav-mode switches live).
        getWindow().getDecorView().getViewTreeObserver()
                .addOnGlobalLayoutListener(
                        new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                            @Override public void onGlobalLayout() {
                                applyAllNavBarPaddings();
                            }
                        });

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
        // v2.16 (Stuart): first run is a full-screen wizard —
        // one step on screen at a time, Next for the next —
        // and only for an install that is not already set up.
        buildWizard();
        if (!prefs.getBoolean("setup_established", false)
                && !prefs.getBoolean("setup_checklist_dismissed", false)
                && lastCheckStep >= 0) {
            openWizard(prefs.getInt("wizard_resume_step", 0));
        }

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
            launchConnectPending = true;
            connectLink();
        } else if (!prefs.getString("pairing_record", "").isEmpty()) {
            // Audit fix #2 (v1.0.3): a saved pairing record IS
            // the setup — reconnect on launch instead of landing
            // a finished install on "Not connected". (The
            // auto-connect toggle still governs the retry chain
            // after a drop.)
            log("Pairing record found — reconnecting the link…");
            launchConnectPending = true;
            connectLink();
        }
        maybeAssistRecord(getIntent());
        // v1.91 (Palette's cover-screen ruling): the compaction
        // threshold measures the FLEX ZONE, not the device — the
        // height left for the presence block once the visible
        // fixed siblings (title, chips, tray, talk bar, hint)
        // take theirs. Under ~268dp there, a meaningful ring
        // (~120dp minimum + the word + a two-line sentence +
        // honest gaps) cannot fit, so the surface compacts.
        if (stateWordView != null) {
            wordPxDefault = stateWordView.getTextSize();
        }
        mainRoot.addOnLayoutChangeListener(
                new android.view.View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(android.view.View v,
                    int l, int t, int r, int b,
                    int ol, int ot, int orr, int ob) {
                if (mainRoot == null || stateBlock == null) return;
                int zone = b - t;
                for (int i = 0; i < mainRoot.getChildCount(); i++) {
                    android.view.View c = mainRoot.getChildAt(i);
                    if (c == stateBlock
                            || c.getVisibility() != android.view.View.VISIBLE) {
                        continue;
                    }
                    android.view.ViewGroup.LayoutParams lp =
                            c.getLayoutParams();
                    int mh = c.getHeight();
                    if (lp instanceof LinearLayout.LayoutParams) {
                        mh += ((LinearLayout.LayoutParams) lp).topMargin
                                + ((LinearLayout.LayoutParams) lp).bottomMargin;
                    }
                    zone -= mh;
                }
                boolean ns = zone < dp(268);
                if (ns != shortScreen) {
                    shortScreen = ns;
                    applyPresenceLayout();
                }
                // v1.93: window-height signal for the thread
                // rules (see the shortWindow field note). A risen
                // keyboard shrinks the window too, but stays above
                // this line on the inner screen — and the input
                // additionally never hides while focused.
                boolean nw = (b - t) < dp(400);
                if (nw != shortWindow) {
                    shortWindow = nw;
                    applyThreadDetailLayout();
                }
            }
        });
    }

    /** v1.81 (assistant capability #1, Stuart's pick): an
     *  assistant invocation carries assist_record — land already
     *  talking, in toggle mode (tap to send). The extra is
     *  consumed so a recreate never re-fires it. Lock-screen
     *  invocations get show-when-locked + turn-screen-on for
     *  this launch only; ordinary launches are untouched. */
    void maybeAssistRecord(android.content.Intent intent) {
        if (intent == null) return;
        if (!intent.getBooleanExtra("assist_record", false)) return;
        intent.removeExtra("assist_record");
        try {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } catch (Exception ignored) {}
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!recording) {
                    log("Assistant invocation — recording.");
                    startRecording(false);
                }
            }
        }, 350);
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        maybeAssistRecord(intent);
    }

    /** Skill XP announcements (v2.02): the AnnounceProvider queues
     *  them (package-checked there); this receiver + onResume drain
     *  the queue through the governed phrase path. */
    private final android.content.BroadcastReceiver announceReceiver =
            new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context c,
                                                android.content.Intent i) {
                    drainAnnouncements();
                }
            };
    private boolean announceRegistered = false;

    private void registerAnnounceReceiver() {
        if (announceRegistered) return;
        android.content.IntentFilter f =
                new android.content.IntentFilter(AnnounceProvider.ACTION);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(announceReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(announceReceiver, f);
        }
        announceRegistered = true;
    }

    /** Drain queued Skill XP announcements: the family's bank
     *  entry supplies the flourish (the level_up entry — decision
     *  3's re-home: the flourish now rides Skill XP level-ups);
     *  the speech itself goes through speakPhraseText unpierced,
     *  so Firehose speaks, Phrases holds per its rules, and Shut
     *  Up holds everything, exactly like a phrase. The sfx gate
     *  mirrors the sfx-marker path (plays unless Shut Up). */
    void drainAnnouncements() {
        android.content.SharedPreferences sp = getSharedPreferences(
                AnnounceProvider.PREFS, Context.MODE_PRIVATE);
        String raw = sp.getString("queue", "[]");
        org.json.JSONArray q;
        try {
            q = new org.json.JSONArray(raw == null ? "[]" : raw);
        } catch (Exception e) {
            return;
        }
        if (q.length() == 0) return;
        sp.edit().putString("queue", "[]").apply();
        for (int i = 0; i < q.length(); i++) {
            org.json.JSONObject item = q.optJSONObject(i);
            if (item == null) continue;
            String text = item.optString("text", "");
            String family = item.optString("family", "level_up");
            if (text.isEmpty()) continue;
            PhraseBank.Entry e = PhraseBank.find(this, family);
            if (e != null && !e.sfx.isEmpty()) {
                if (speechMode() != MODE_SHUTUP) {
                    PhraseSounds.play(this, e.sfx);
                    log("Skill XP sound: " + e.sfx + " (" + family + ").");
                } else {
                    log("Skill XP sound held — Shut up mode.");
                }
            }
            speakPhraseText(text, false, "Skill XP announcement");
        }
    }

    @Override
    protected void onDestroy() {
        if (announceRegistered) {
            try { unregisterReceiver(announceReceiver); } catch (Exception ignored) {}
            announceRegistered = false;
        }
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
    /** v1.76 probe: pick a known side session and post a labelled
     *  test message addressed to it. Everything observable (HTTP,
     *  ack session, where the reply binds) lands in the log. */
    void showThreadProbePicker() {
        final java.util.List<String> ids = new java.util.ArrayList<>();
        final java.util.List<String> names = new java.util.ArrayList<>();
        synchronized (sideSessions) {
            for (java.util.Map.Entry<String, String> e : sideSessions.entrySet()) {
                ids.add(e.getKey());
                String n = e.getValue();
                names.add(n == null || n.isEmpty() ? "(untitled)" : n);
            }
        }
        if (ids.isEmpty()) {
            log("PROBE: no side chats in the registry yet — nothing to target.");
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Send probe to which thread?")
                .setItems(names.toArray(new String[0]),
                        new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int which) {
                                runThreadProbe(ids.get(which), names.get(which));
                            }
                        })
                .show();
    }

    void runThreadProbe(final String sessionId, final String title) {
        if (linkClient == null) {
            log("PROBE: not connected — connect the link first.");
            return;
        }
        log("PROBE: sending a labelled test message addressed to thread '"
                + title + "'…");
        new Thread(new Runnable() {
            @Override public void run() {
                String r = linkClient.probeSendToSession(sessionId,
                        "Walkie probe (v1.76): this message was sent by the"
                        + " walkie app addressed specifically to this thread"
                        + " ('" + title + "'). If it arrived HERE, thread-send"
                        + " works. Please reply with just the word: probe");
                log("PROBE result: " + r);
            }
        }, "thread-probe").start();
    }

    void shareLogFile() {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append(BuildFlag.APP_NAME + " log — shared ").append(LogStore.stamp()).append("\n");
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
            send.putExtra(android.content.Intent.EXTRA_SUBJECT, BuildFlag.APP_NAME + " log");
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
                launchConnectPending = false;
                reconnectAttempts = 0;
                startKeepAlive();
                LinkHolder.client = linkClient;
                // v2.06 pickup: subscribe to the known lane chats
                // deterministically from the persisted list, not
                // on stream announcements.
                linkClient.seedSideSessions(sideSessionsByRecency());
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
                        if (launchConnectPending) {
                            // Audit fix #2 (v1.0.3): a launch
                            // reconnect that never registered says
                            // so in place — the resting "Not
                            // connected" would read as if setup
                            // had never happened.
                            launchConnectPending = false;
                            log("Launch reconnect failed (" + reason + ").");
                            setStatus("Reconnect failed — open Console to connect");
                            WalkieWidget.setStatus(MainActivity.this,
                                    "Reconnect failed — open the app to connect");
                        } else {
                            if (statusView != null) statusView.setText("Not connected");
                            WalkieWidget.setStatus(MainActivity.this, "Not connected");
                        }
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
            @Override public String onBoundReply(String messageId, String replyText) {
                if (gen != linkGeneration) return replyText;
                // v1.75: the marker pass on the conversational path
                // — same order as the external/side handlers (bank
                // writes apply + strip, a phrase/say marker consumes
                // the reply, sfx markers strip + play). Main-chat
                // replies bind via session, so without this the
                // markers were read aloud as ordinary text (the
                // 2026-10-26 failed live trigger test).
                String text = applyBankMarkers(replyText);
                if (handlePhraseMarker(text)) return null;
                String out = stripSfxMarkers(text);
                // v1.77: bound replies are main-chat replies — the
                // home thread's transcript grows by message id.
                transcriptAppend(HOME_THREAD, "alli", out, messageId);
                return out;
            }
            @Override public void onSpeakInterrupt() {
                if (gen == linkGeneration) {
                    log("Marker arrived mid-reply — stopping the spoken chunks.");
                    stopSpeechEngines();
                }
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
                // v1.47: bare activity only, no "the agent: " prefix (Stuart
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
            rowAutospeak.state.setTextColor(Th.accent);
            rowAutospeak.label.setTextColor(Th.text);
        }
        if (speakerOverrideButton != null) {
            speakerOverrideButton.setTextSize(13.5f);
            speakerOverrideButton.setSingleLine(true);
            if (fontTextSemi != null) {
                speakerOverrideButton.setTypeface(fontTextSemi);
            }
            speakerOverrideButton.setText("Mode: " + modeName(m));
            // Palette Amendments G+H (v2.23): the intensity
            // ladder — Shut up darkest (dark strip, the tray's
            // only hairline edge), Phrases lit (amber fill),
            // Firehose loudest (white fill). Both lit states
            // share the one dark ink 0xFF211709. Theme-
            // independent constants.
            if (m == MODE_PHRASES) {
                speakerOverrideButton.setTextColor(0xFF211709);
                speakerOverrideButton.setBackground(
                        stripBg(0xFFFFB340, 0xFFFFB340, 12));
            } else if (m == MODE_FIREHOSE) {
                speakerOverrideButton.setTextColor(0xFF211709);
                speakerOverrideButton.setBackground(
                        stripBg(0xFFFFFFFF, 0xFFFFFFFF, 12));
            } else {
                speakerOverrideButton.setTextColor(0xFFF4F0FF);
                speakerOverrideButton.setBackground(
                        stripBg(0x4D000000, 0xFF6B573F, 12));
            }
        }
        refreshTraySpeaker();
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
        log("In-app: speech mode: " + modeName(m) + (m == MODE_FIREHOSE
                ? " — chat replies read aloud (route gate applies)."
                : m == MODE_PHRASES
                    ? " — chat silent; " + agentName() + "'s triggered phrases speak."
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

    /** v2.19 (Palette Amendment F): the tray’s speaker cell
     *  — one centred group: glyph + "Speaker · ON/OFF". ON =
     *  amber glyph with waves and an amber state word; OFF =
     *  the bare glyph dimmed, the whole group quiet. Never a
     *  slash; the accessibility name carries the state. Reads
     *  the same speaker_override pref the Console row carries,
     *  so the two surfaces cannot disagree. */
    void refreshTraySpeaker() {
        if (traySpeakerButton == null) return;
        boolean on = prefs.getBoolean("speaker_override", false);
        android.graphics.drawable.Drawable glyph = getResources()
                .getDrawable(on ? R.drawable.ic_speaker_on
                        : R.drawable.ic_speaker_off, null);
        if (glyph != null) {
            glyph = glyph.mutate();
            glyph.setBounds(0, 0, dp(20), dp(20));
            glyph.setColorFilter(on ? Th.LOUD : Th.text,
                    android.graphics.PorterDuff.Mode.SRC_IN);
        }
        traySpeakerButton.setCompoundDrawables(glyph, null, null, null);
        traySpeakerButton.setCompoundDrawablePadding(dp(6));
        android.text.SpannableString text =
                new android.text.SpannableString(
                        "Speaker \u00B7 " + (on ? "ON" : "OFF"));
        if (on) {
            text.setSpan(new android.text.style.ForegroundColorSpan(
                    Th.LOUD), text.length() - 2, text.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        // v2.23 (Echo's spec call; the colour forms are
        // Amendment F): the cell is edgeless on the dark
        // strip in both forms — on reads as amber text, off
        // as light text. (An earlier draft of this comment
        // attributed the edge change to a Palette ruling;
        // she issued none — corrected 2026-11-20.)
        traySpeakerButton.setBackground(
                stripBg(0x4D000000, 0x4D000000, 12));
        traySpeakerButton.setTextColor(on ? Th.LOUD : Th.text);
        traySpeakerButton.setText(text);
        traySpeakerButton.setContentDescription(
                "Speaker override, " + (on ? "on" : "off"));
    }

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
                rowShutUp.label.setTextColor(Th.text);
                rowShutUp.state.setTextColor(Th.accent);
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
        r.label.setTextColor(Th.text);
        if (fontTextMedium != null) r.label.setTypeface(fontTextMedium);
        r.label.setSingleLine(true);
        r.label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        r.label.setTag("keep");
        r.label.setLayoutParams(new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f));
        r.box.addView(r.label);
        r.state = new TextView(this);
        r.state.setTextSize(15);
        r.state.setTextColor(Th.accent);
        if (fontTextSemi != null) r.state.setTypeface(fontTextSemi);
        r.state.setSingleLine(true);
        r.state.setTag("keep");
        r.box.addView(r.state);
        if (click != null) r.box.setOnClickListener(click);
        if (click != null) pressFeedback(r.box);
        return r;
    }

    /** Toggle row state: ON bright, OFF dimmed — no words spent. */
    void rowToggle(Row r, boolean on) {
        if (r == null) return;
        r.state.setText(on ? "ON" : "OFF");
        r.state.setTextColor(on ? Th.accent : 0xFF9AA3B5);
        r.label.setTextColor(on ? Th.text : 0xFF9AA3B5);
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
        rowConnect.state.setTextColor(connected ? Th.accent : 0xFF9AA3B5);
    }

    /** A console card: tinted rounded panel with a bold header. */
    LinearLayout makeCard(String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(12));
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(Th.card);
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

    /** v1.95 (Stuart): a Console GROUP — a card whose header is a
     *  toggle. The body starts collapsed and every Console open
     *  resets all groups to collapsed (collapseAllGroups), so
     *  settings opens as a short list of headers, never the whole
     *  wall at once. Header carries name + state only. */
    LinearLayout makeGroupCard(String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(12));
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(Th.card);
        bg.setCornerRadius(dp(14));
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, dp(6));
        card.setLayoutParams(lp);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        head.setMinimumHeight(dp(40));
        TextView h = new TextView(this);
        h.setText(title);
        h.setTextSize(12);
        h.setLetterSpacing(0.14f);
        h.setTypeface(null, android.graphics.Typeface.BOLD);
        h.setTextColor(0xFFD1C4E9);
        h.setLayoutParams(new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f));
        head.addView(h);
        pressFeedback(head);
        final TextView st = new TextView(this);
        st.setText("Closed");
        st.setTextSize(12);
        st.setTextColor(0xFF9AA3B5);
        head.addView(st);
        final LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setVisibility(android.view.View.GONE);
        head.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                boolean open = body.getVisibility() != android.view.View.VISIBLE;
                body.setVisibility(open ? android.view.View.VISIBLE
                        : android.view.View.GONE);
                st.setText(open ? "Open" : "Closed");
                st.setTextColor(open ? Th.accent : 0xFF9AA3B5);
            }
        });
        card.addView(head);
        card.addView(body);
        groupBodies.add(body);
        groupStates.add(st);
        groupBodyOf.put(card, body);
        return card;
    }

    /** v1.95: route a control into a group's body. */
    void groupAdd(LinearLayout card, android.view.View child) {
        LinearLayout body = groupBodyOf.get(card);
        if (body != null) body.addView(child); else card.addView(child);
    }

    /** v1.95: every Console open starts from the calm state. */
    void collapseAllGroups() {
        for (int i = 0; i < groupBodies.size(); i++) {
            groupBodies.get(i).setVisibility(android.view.View.GONE);
            groupStates.get(i).setText("Closed");
            groupStates.get(i).setTextColor(0xFF9AA3B5);
        }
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
        boolean routed = replyRouteOut();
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

    // Addendum 10 (v1.0.3, Stuart's point-of-action principle):
    // every tappable surface shows its press. The code-built
    // buttons wear flat custom backgrounds with no pressed
    // state, so taps read as silent. One shared touch listener
    // dims the surface while the finger is down and restores
    // the alpha it found (some surfaces sit dimmed on purpose)
    // on release — it never consumes the event, so clicks,
    // long-presses and the hold-to-talk surfaces (which have
    // their own touch machinery and are NOT given this) are
    // unaffected.
    void pressFeedback(final android.view.View v) {
        if (v == null) return;
        v.setOnTouchListener(new android.view.View.OnTouchListener() {
            private float downAlpha = 1f;
            @Override public boolean onTouch(android.view.View view,
                    android.view.MotionEvent e) {
                if (!view.isEnabled()) return false;
                if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                    downAlpha = view.getAlpha();
                    view.setAlpha(downAlpha * 0.72f);
                } else if (e.getAction() == android.view.MotionEvent.ACTION_UP
                        || e.getAction() == android.view.MotionEvent.ACTION_CANCEL) {
                    view.setAlpha(downAlpha);
                }
                return false;
            }
        });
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
                ? renderGlyph("✕", 12, Th.accent)
                : renderGlyph("⚙", 15, Th.accent));
    }

    void styleChip(TextView b) {
        if (b == null) return;
        // Amendment B3: 11sp regular, #CBBDEE, letterSpacing 0.08 —
        // chips are deliberately the quietest text on screen.
        b.setAllCaps(false);
        b.setTextSize(11);
        if (fontText != null) b.setTypeface(fontText);
        b.setTextColor(Th.accent);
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
        g.setStroke(dp(1), Th.accent40);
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
    /** v1.90: short haptic tick (PTT convention — the press
     *  registers in the hand, not just on screen). */
    void buzz(long ms) {
        try {
            android.os.Vibrator v = (android.os.Vibrator)
                    getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) v.vibrate(ms);
        } catch (Exception ignored) {}
    }

    /** v1.90 (Stuart): the thread Talk button wears the
     *  recording state — red dress + "LISTENING — RELEASE TO
     *  SEND" — driven from refreshPresence so every recording
     *  path (button, volume keys) dresses it the same. */
    void syncThreadTalkBtn(boolean rec) {
        if (threadTalkBtn == null || rec == threadTalkRecShown) return;
        threadTalkRecShown = rec;
        threadTalkBtn.setBackground(rec ? talkBtnRecBg : talkBtnIdleBg);
        threadTalkBtn.setText(rec
                ? "LISTENING — RELEASE TO SEND" : "HOLD TO TALK");
    }

    void refreshPresence() {
        if (stateWordView == null || stateBlock == null) return;
        String word;
        String sentence;
        int[] field;      // radial stops: centre, mid, edge
        int ringStroke;
        int ringStrokeIn;
        android.graphics.drawable.GradientDrawable core;
        boolean routed = replyRouteOut();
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
                    ? agentName() + " will speak on speaker"
                    : agentName() + " will speak the replies";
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
            // v2.00: the line names the actual speaker (main ->
            // "the agent is speaking…", a side chat -> "<lane> is
            // speaking…"), from the funnel's current-speaker label.
            line1 = SpeechState.speakerLabel + " is speaking…";
            line2 = "";
            field = Th.fieldSpeaking();
            ringStroke = Th.accent;
            ringStrokeIn = Th.accent53;
            core = ringDrawable(Th.speakCore(), 0, 0, null);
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
            field = Th.fieldReady();
            ringStroke = Th.accent;
            ringStrokeIn = Th.accent53;
            core = ringDrawable(0, 0, 0, Th.corePair());
        } else {
            word = "READY";
            if (!transientNow.isEmpty()) { line1 = transientNow; line2 = ""; }
            field = Th.fieldReady();
            ringStroke = Th.accent;
            ringStrokeIn = Th.accent53;
            core = ringDrawable(0, 0, 0, Th.corePair());
        }
        // v1.85 (Palette): inside Threads the sentence is the
        // slim status line — state word + route, one line. The
        // recording/speaking sentences keep their own words.
        if (threadsShown && !recording && !SpeechState.speaking) {
            line1 = word + " · " + (linkConnected
                    ? routeLabel(routed) + " route" : "Not connected");
            line2 = "";
        }
        // v1.88: the drawer's Home strip mirrors this word in
        // the state's colour, live.
        presenceWord = word;
        presenceWordColor = ringStroke;
        if (homeStateView != null) {
            homeStateView.setText(word);
            homeStateView.setTextColor(ringStroke);
        }
        syncThreadTalkBtn(recording);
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
            sb.setSpan(new android.text.style.ForegroundColorSpan(Th.accent),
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
        // v2.08: mirror the display state to the Remote Bridge
        // companion for his watch face (debounced at the source;
        // off entirely until he pastes the companion's token).
        WatchStatusEmit.onState(this, word);
    }

    void toggleSpeakerOverride() {
        boolean on = !prefs.getBoolean("speaker_override", false);
        prefs.edit().putBoolean("speaker_override", on).apply();
        refreshSpeakerOverrideButton();
        refreshTraySpeaker();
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
        // v2.06: queued phrases die with the stop, same as queued
        // sentences always have.
        clearPhraseQueue("speech stopped");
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

    // v2.06: the pattern lives in MarkerScan, shared with
    // LinkClient — one definition, no sync-by-comment.
    private static final java.util.regex.Pattern WALKIE_MARKER =
            MarkerScan.PATTERN;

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
                // Public flavour: the markers still strip (chat
                // text stays clean) but no sound plays — the sfx
                // bindings are a personal-build integration.
                if (!BuildFlag.PERSONAL) {
                    m.appendReplacement(out, "");
                    continue;
                }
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

    /** Bank-write markers (v1.73): the agent edits the phrase bank
     *  over the link, no rebuild —
     *  [[walkie:bank_add=<trigger>|<text>]] upserts an entry,
     *  [[walkie:bank_remove=<trigger>]] deletes one. Unlike
     *  phrase/say these do NOT consume the reply: the marker is
     *  stripped and the rest of the reply stays normal chat (an
     *  edit usually rides along with telling Stuart about it).
     *  Adds go through PhraseBank.put — never pierce entries;
     *  pierce stays Stuart's design call. */
    String applyBankMarkers(String text) {
        // v2.06 fragment-hold: a completed reply that still ends in
        // an unterminated marker fragment (a generation cut off
        // mid-marker) gets the tail cut HERE — this pass runs first
        // in every completion chain, so no later pass can speak or
        // show the fragment raw. Logged, never silently dropped.
        if (text != null) {
            int fs = MarkerScan.fragmentStart(text);
            if (fs >= 0) {
                log("Held fragment never completed: " + text.substring(fs));
                text = text.substring(0, fs);
            }
        }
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

    // ---------- v2.06 speech queue (Stuart's ruling) ----------
    // A say/phrase arriving while the walkie speaks used to enter
    // speakWithMode with flush=true and CUT the playing set (or
    // collide with it). Now non-pierce phrase speech queues FIFO
    // and plays in turn. The queue changes WHEN, never WHETHER:
    // the mode gates are checked on arrival AND again at play
    // time, so a queued item still dies at any gate it fails.
    // Pierce items (the "Hey, Stuart?" summons) bypass the queue —
    // the doorbell keeps its immediacy. Skill XP announcements
    // ride the same queue (they enter through speakPhraseText).
    private static final class PhraseItem {
        final String text; final boolean pierce; final String what;
        PhraseItem(String text, boolean pierce, String what) {
            this.text = text; this.pierce = pierce; this.what = what;
        }
    }
    private static final int PHRASE_QUEUE_CAP = 8;
    private final java.util.ArrayDeque<PhraseItem> phraseQueue =
            new java.util.ArrayDeque<>();
    private int phraseDrainChecks = 0;
    private final Runnable phraseDrainCheck = new Runnable() {
        @Override public void run() {
            maybeDrainPhraseQueue();
            // Backstop for speech paths whose completions land
            // outside this activity (the Repeat service): re-check
            // while items wait and speech continues, bounded.
            synchronized (phraseQueue) {
                if (!phraseQueue.isEmpty()
                        && (SpeechState.speaking
                                || SpeechFocus.hasLiveUtterances())
                        && phraseDrainChecks < 30) {
                    phraseDrainChecks++;
                    ui.postDelayed(this, 2000);
                } else {
                    phraseDrainChecks = 0;
                }
            }
        }
    };

    private void maybeDrainPhraseQueue() {
        PhraseItem item;
        synchronized (phraseQueue) {
            if (phraseQueue.isEmpty()) return;
            if (SpeechState.speaking
                    || SpeechFocus.hasLiveUtterances()) return;
            item = phraseQueue.poll();
        }
        playPhraseItem(item);
    }

    private void playPhraseItem(PhraseItem item) {
        // Gates re-checked at PLAY time — a mode change while the
        // item waited decides its fate, per the ruling.
        if (!item.pierce) {
            if (speechMode() == MODE_SHUTUP) {
                log("Queued phrase dropped — Shut up mode ("
                        + item.what + ").");
                maybeDrainPhraseQueue();
                return;
            }
            if (SpeechState.isMuted()) {
                log("Queued phrase dropped — silenced ("
                        + item.what + ").");
                maybeDrainPhraseQueue();
                return;
            }
        }
        speakPhraseNow(item.text, item.what, true);
    }

    private void speakPhraseNow(final String speak, String what,
            boolean fromQueue) {
        log("Speaking " + what + (fromQueue ? " (from queue)" : "")
                + ": \"" + speak + "\"");
        ui.post(new Runnable() {
            @Override public void run() {
                // v1.94 (Stuart, 2026-10-28): the v1.74 silent
                // lead-in before phrases is REMOVED with every other
                // inserted beat — forced delays made readouts
                // impractical. On a car connection the set-start
                // sacrifice inside speakWithMode is the phrase's
                // only protection, as for any other set.
                speakWithMode(speak, true, mainProfile(), true, true);
            }
        });
    }

    private void clearPhraseQueue(String why) {
        int n;
        synchronized (phraseQueue) { n = phraseQueue.size(); phraseQueue.clear(); }
        if (n > 0) log("Phrase queue cleared (" + why + ") — "
                + n + " item(s) dropped.");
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
        if (pierce) {
            speakPhraseNow(speak, what, false);
            return;
        }
        // Queue behind anything already waiting or playing (strict
        // FIFO); when idle, the drain below speaks it at once.
        synchronized (phraseQueue) {
            if (phraseQueue.size() >= PHRASE_QUEUE_CAP) {
                log("Phrase queue full — dropped (" + what + "): \""
                        + speak + "\"");
                return;
            }
            boolean busy = SpeechState.speaking
                    || SpeechFocus.hasLiveUtterances();
            if (busy || !phraseQueue.isEmpty()) {
                phraseQueue.add(new PhraseItem(speak, false, what));
                log("Phrase queued (" + what + ") — will speak in"
                        + " turn: \"" + speak + "\"");
                phraseDrainChecks = 0;
                ui.postDelayed(phraseDrainCheck, 2000);
                return;
            }
        }
        speakPhraseNow(speak, what, false);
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
            // v2.14 (Stuart): phrases must be removable, not just
            // addable — HOLD a row to remove its entry (confirm
            // first; PhraseBank.remove refuses system entries).
            r.box.setOnLongClickListener(new android.view.View.OnLongClickListener() {
                @Override public boolean onLongClick(android.view.View v) {
                    confirmRemovePhrase(e);
                    return true;
                }
            });
            phraseBox.addView(r.box);
        }
        TextView phraseHint = new TextView(this);
        phraseHint.setText("Tap a phrase to hear it · hold to remove it.");
        phraseHint.setTextSize(12);
        phraseHint.setTextColor(Th.dim);
        LinearLayout.LayoutParams phLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        phLp.setMargins(dp(2), dp(8), 0, dp(2));
        phraseHint.setLayoutParams(phLp);
        phraseBox.addView(phraseHint);
    }

    /** v2.14: removal confirm for one phrase-bank entry. */
    void confirmRemovePhrase(final PhraseBank.Entry e) {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Remove phrase")
                .setMessage("Remove '" + e.trigger.replace('_', ' ')
                        + "' from the phrase bank?")
                .setPositiveButton("Remove", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        int r = PhraseBank.remove(MainActivity.this, e.trigger);
                        if (r == 1) {
                            log("Phrase bank: '" + e.trigger + "' removed.");
                        } else if (r == -1) {
                            log("That phrase is a system phrase and cannot be removed.");
                        } else {
                            log("Phrase '" + e.trigger + "' was already gone.");
                        }
                        refreshPhraseUi();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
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

    // Audit fix #8 (v1.0.3): the last engine-picker failure,
    // shown on the wizard's engine step itself (the poll
    // re-renders from this field, so it stays put).
    String wizEngineError = "";

    void enginePickerFailed(String logLine, String inPlace) {
        log(logLine);
        if (wizardShown) {
            wizEngineError = inPlace;
            refreshWizard();
        } else {
            android.widget.Toast.makeText(MainActivity.this,
                    inPlace, android.widget.Toast.LENGTH_LONG).show();
        }
    }

    void showEnginePicker() {
        log("Loading installed speech engines…");
        wizEngineError = "";
        engineProbe = new android.speech.tts.TextToSpeech(MainActivity.this,
                new android.speech.tts.TextToSpeech.OnInitListener() {
                    @Override public void onInit(int status) {
                        if (status != android.speech.tts.TextToSpeech.SUCCESS) {
                            enginePickerFailed("Could not load the engine list.",
                                    "Could not load the engine list — try again, or skip this step for now.");
                            try { engineProbe.shutdown(); } catch (Exception e) { /* ignore */ }
                            engineProbe = null;
                            return;
                        }
                        final java.util.List<String[]> engines =
                                SpeechText.engineList(engineProbe);
                        try { engineProbe.shutdown(); } catch (Exception e) { /* ignore */ }
                        engineProbe = null;
                        if (engines.isEmpty()) {
                            enginePickerFailed("No speech engines reported.",
                                    "No speech engines found on this phone — skip this step for now.");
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
                                                // wizard-setup-pass: the
                                                // wizard's engine step shows
                                                // the pick in place.
                                                refreshWizard();
                                                // v1.99: per-chat rows are
                                                // engine-conditional —
                                                // re-render them with the
                                                // engine change.
                                                refreshSideChatsUi();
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
                        ? "Auto (engine default)" : SpeechText.prettyVoice(chosen)) + " ›");
    }

    /** v1.99: one picker row's label — pretty name, family suffix
     *  for Marmalade voices ("Sarah · Kokoro"), locale, and the
     *  engine-default star. Other engines keep their raw names. */
    String pickerLabel(String[] row, String defName) {
        String fam = SpeechText.voiceFamily(row[0]);
        return SpeechText.prettyVoice(row[0])
                + (fam.isEmpty() ? "" : " · " + fam)
                + "  (" + row[1] + ")"
                + (row[0].equals(defName) ? "  ★ engine default" : "");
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
                                        return SpeechText.voiceSortKey(a[0]).compareToIgnoreCase(
                                        SpeechText.voiceSortKey(b[0]));
                                    }
                                });
                        if (voices.isEmpty()) {
                            log("This engine exposes no English voices.");
                            return;
                        }
                        final String[] labels = new String[voices.size() + 1];
                        labels[0] = "Auto (engine default)";
                        for (int i = 0; i < voices.size(); i++) {
                            labels[i + 1] = pickerLabel(voices.get(i), defName);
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
            if (linkConnected) startKeepAlive();
            log("Voice Mode signal OFF — no \"" + SignalHelper.SIGNAL_TITLE
                    + "\" notification"
                    + " will be posted when headphones connect.");
        } else {
            prefs.edit().putBoolean(MonitorService.KEY_MONITORING, true).apply();
            startBtMonitor();
            stopKeepAlive();
            log("Voice Mode signal ON — \"" + SignalHelper.SIGNAL_TITLE
                    + "\" is posted while"
                    + " headphones are connected.");
        }
        refreshBtSignalButton();
    }

    void startBtMonitor() {
        // Field fix (2026-11-21, the fresh-install crash): the
        // monitor's connectedDevice foreground type needs
        // BLUETOOTH_CONNECT held when startForeground runs —
        // on Android 14+ the system kills the process when it
        // isn't. A fresh install has never been granted it (the
        // wizard asks later), yet the monitoring pref defaults
        // ON, so the onCreate auto-start crashed every
        // first-time install on Android 14+ at open, before the
        // wizard. Established devices hold the grant, which is
        // why it hid. Gate here, at the one door every start
        // walks through; onResume retries, so the monitor
        // starts as soon as the grant lands.
        if (android.os.Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(
                        android.Manifest.permission.BLUETOOTH_CONNECT)
                        != PackageManager.PERMISSION_GRANTED) {
            log("BT monitor deferred — Nearby devices permission"
                    + " not granted yet.");
            return;
        }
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
        // v2.00: stable speaker identity for the speaking line and
        // the spoken self-introduction. sessionKey NEVER changes
        // with voice settings (unlike key), so tuning a voice can't
        // fake a speaker change. speakerName is the short display
        // name ("the agent", "Echo", …).
        final String sessionKey;
        final String speakerName;
        ChatProfile(String key, String voiceName, float pitch, float rate,
                String sessionKey, String speakerName) {
            this.key = key;
            this.voiceName = voiceName;
            this.pitch = pitch;
            this.rate = rate;
            this.sessionKey = sessionKey;
            this.speakerName = speakerName;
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

    /** v2.06: side session ids ordered most-recently-seen first
     *  (sessions with no seen stamp keep discovery order, last) —
     *  the seed order for the scoped-subscribe pool. */
    java.util.List<String> sideSessionsByRecency() {
        java.util.List<String> ids;
        final java.util.Map<String, Long> seen = new java.util.HashMap<>();
        synchronized (sideSessions) {
            ids = new java.util.ArrayList<>(sideSessions.keySet());
        }
        synchronized (sideSessionSeen) { seen.putAll(sideSessionSeen); }
        java.util.Collections.sort(ids, new java.util.Comparator<String>() {
            @Override public int compare(String a, String b) {
                Long ta = seen.get(a), tb = seen.get(b);
                if (ta == null && tb == null) return 0;
                if (ta == null) return 1;
                if (tb == null) return -1;
                return tb.compareTo(ta);
            }
        });
        return ids;
    }
    private android.widget.LinearLayout sideChatsBox;
    private String voiceChatId;
    private String appliedProfileKey = "main";

    ChatProfile mainProfile() {
        String v = prefs.getString("voice_name", "");
        // The speaker NAME is presentation, not identity: the
        // storage keys ("main", and the transcript key) are the
        // same in both flavours. Public testers hear their own
        // Muse's name (default "Muse"), never the builder's.
        return new ChatProfile("main", v == null ? "" : v, 1.0f, 1.0f,
                "main", BuildFlag.PERSONAL ? "Alli" : agentName());
    }

    ChatProfile profileFor(String sessionId) {
        String v = chatVoice(sessionId);
        if (v == null || v.isEmpty()) v = prefs.getString("voice_name", "");
        float p = chatPitch(sessionId);
        float r = chatRate(sessionId);
        return new ChatProfile("side:" + sessionId + "|" + v + "|" + p + "|" + r,
                v == null ? "" : v, p, r, sessionId, speakerShortName(sessionId));
    }

    /** v2.00: the name a side chat is announced by — the registry
     *  title's first segment ("Echo — Project Manager" -> "Echo"),
     *  matching how the intros are specified ("Echo here"). */
    String speakerShortName(String sessionId) {
        String n = sideName(sessionId);
        int cut = n.indexOf(" — ");
        if (cut < 0) cut = n.indexOf(" - ");
        if (cut > 0) n = n.substring(0, cut).trim();
        return n.isEmpty() ? "Side chat" : n;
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
                    // v2.14 (Stuart): a NAMED chat never retires —
                    // an archived chat goes quiet, not deleted, and
                    // it must stay in the list (its voice settings
                    // stay reachable, and it returns with them if it
                    // speaks again). Only placeholder entries (a
                    // session that never earned a name) still retire
                    // on the 30-day clock, as v1.69 intended.
                    if (seen < retireBefore
                            && o.optString("name").startsWith("Side chat ")) {
                        pruned = true; continue;
                    }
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
            String applied = SpeechText.applyVoice(this, localTts, p.voiceName);
            // v1.99: a fallback is spoken-about, never silent.
            if (applied != null && applied.contains("not exposed")) {
                log("Phone voice: " + applied);
            }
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
        if (text.trim().isEmpty()) {
            log("Main-chat reply was markers only — nothing to speak as chat.");
            return;
        }
        // v1.77: home-thread transcript (upsert by message id).
        transcriptAppend(HOME_THREAD, "alli", text, messageId);
        final String toSpeak = spokenSuffix(messageId, text);
        if (toSpeak.trim().isEmpty()) {
            // v2.01: named exit (audit site 9) — duplicates are
            // legitimate, but never silent.
            log("External reply: nothing new past what was spoken (id "
                    + messageId + ", " + text.length() + " chars already accounted).");
            return;
        }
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
        boolean routed = replyRouteOut();
        boolean override = prefs.getBoolean("speaker_override", false);
        if (!routed && !override) {
            log("Main-chat reply received (" + text.length() + " chars) — not spoken:"
                    + " no Bluetooth/wired audio route right now.");
            return;
        }
        markSpoken(messageId, text);
        lastReplyText = text;
        persistLastReply();
        if (speakText.trim().isEmpty()) {
            // v2.01: accounted, and the log says so — markSpoken has
            // already run, so this exit must name itself.
            log("External reply fully covered by live speech (id " + messageId
                    + ") — marked spoken, nothing left to drain.");
            return;
        }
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
        if (text.trim().isEmpty()) {
            log("Side reply was markers only — nothing to speak as chat.");
            return;
        }
        // v1.77: the thread transcript hears everything the gates
        // below may keep silent.
        transcriptAppend(sessionId, "alli", text, messageId);
        final String toSpeak = spokenSuffix(messageId, text);
        if (toSpeak.trim().isEmpty()) {
            log("Side reply: nothing new past what was spoken (id "
                    + messageId + ", " + text.length() + " chars already accounted).");
            return;
        }
        // v1.77: the gate is the THREAD's mode (per-thread override
        // or the global mode it follows).
        int tm = threadMode(sessionId);
        if (tm != MODE_FIREHOSE) {
            log("Side reply received — thread mode is " + modeName(tm)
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
        boolean routed = replyRouteOut();
        boolean override = prefs.getBoolean("speaker_override", false);
        if (!routed && !override) {
            log("Side reply from " + sideName(sessionId) + " (" + text.length()
                    + " chars) — not spoken: no Bluetooth/wired audio route right now.");
            return;
        }
        markSpoken(messageId, text);
        lastReplyText = text;
        persistLastReply();
        if (speakText.trim().isEmpty()) {
            log("Side reply fully covered by live speech (id " + messageId
                    + ") — marked spoken, nothing left to drain.");
            return;
        }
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

    /** Rebuild the per-chat voice controls in the settings panel.
     *  v2.14 (Stuart): two dependent selectors instead of a wall of
     *  per-chat groups \u2014 pick the chat (from the ACTUAL side
     *  chats, deduped by title as before), then the dependent
     *  selector: that chat's voice, with its Speak / Pitch / Rate
     *  rows under it. Same handlers and prefs as the old list. */
    void refreshSideChatsUi() {
        if (sideChatsBox == null) return;
        sideChatsBox.removeAllViews();
        java.util.List<String> ids;
        synchronized (sideSessions) {
            ids = new java.util.ArrayList<>(sideSessions.keySet());
        }
        // Dedupe by title (v1.46): one chat can surface under several
        // session IDs; one entry per resolved title, bound to the
        // most recently seen session for that title.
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
        boolean hadChats = !ids.isEmpty();
        // v2.14: the archived display choice (Stuart prefers them
        // shown; the choice is the user's). "Archived" is the app's
        // honest proxy — a named chat not seen in 30 days; Muse's
        // own archive flag never reaches the app. Default Shown.
        if (!prefs.getBoolean("voices_show_archived", true)) {
            long cutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000;
            java.util.List<String> active = new java.util.ArrayList<>();
            for (String cid : ids) {
                Long sn;
                synchronized (sideSessionSeen) { sn = sideSessionSeen.get(cid); }
                if (sn != null && sn.longValue() >= cutoff) active.add(cid);
            }
            ids = active;
        }
        if (ids.isEmpty()) {
            // v1.66: the voices card HIDES when empty (Palette) —
            // unless chats exist but are all archived-hidden, where
            // the toggle must stay reachable to bring them back.
            if (!hadChats) {
                if (cardVoicesView != null) cardVoicesView.setVisibility(android.view.View.GONE);
                return;
            }
            if (cardVoicesView != null) cardVoicesView.setVisibility(android.view.View.VISIBLE);
            addArchivedToggleRow();
            return;
        }
        if (cardVoicesView != null) cardVoicesView.setVisibility(android.view.View.VISIBLE);
        if (voiceChatId == null || !ids.contains(voiceChatId)) {
            voiceChatId = ids.get(0);
        }
        final java.util.List<String> chatIds = ids;
        final String id = voiceChatId;

        // Selector 1: the chat, from the actual side chats.
        Row chatRow = makeRow("Chat", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                showChatSelectPicker(chatIds);
            }
        });
        chatRow.state.setText(sideName(id) + " \u203a");
        sideChatsBox.addView(chatRow.box);

        Row speakRow = makeRow("Speak", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                prefs.edit().putBoolean("chatprof." + id + ".enabled",
                        !chatEnabled(id)).apply();
                refreshSideChatsUi();
            }
        });
        rowToggle(speakRow, chatEnabled(id));
        sideChatsBox.addView(speakRow.box);

        // Selector 2 (dependent): the selected chat's voice.
        String cv = chatVoice(id);
        Row voiceRow = makeRow("Voice", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                showChatVoicePicker(id);
            }
        });
        voiceRow.state.setText((cv == null || cv.isEmpty()
                ? "Main voice" : SpeechText.prettyVoice(cv)) + " \u203a");
        sideChatsBox.addView(voiceRow.box);

        // v1.99 engine condition, unchanged: under Marmalade the
        // pitch/rate steppers step aside (casting is the voice).
        if (!"app.marmalade.tts".equals(effectiveEngine())) {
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
        addArchivedToggleRow();
    }

    /** v2.14: the archived-chats display toggle for the selector. */
    void addArchivedToggleRow() {
        final boolean shown = prefs.getBoolean("voices_show_archived", true);
        Row t = makeRow("Archived chats", new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                prefs.edit().putBoolean("voices_show_archived", !shown).apply();
                refreshSideChatsUi();
            }
        });
        t.state.setText(shown ? "Shown" : "Hidden");
        sideChatsBox.addView(t.box);
    }

    /** v2.14: the chat selector \u2014 the actual side chats, by title. */
    void showChatSelectPicker(final java.util.List<String> chatIds) {
        CharSequence[] labels = new CharSequence[chatIds.size()];
        for (int i = 0; i < chatIds.size(); i++) {
            labels[i] = sideName(chatIds.get(i));
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Choose a side chat")
                .setItems(labels, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        voiceChatId = chatIds.get(w);
                        refreshSideChatsUi();
                    }
                })
                .show();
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
                                        return SpeechText.voiceSortKey(a[0]).compareToIgnoreCase(
                                        SpeechText.voiceSortKey(b[0]));
                                    }
                                });
                        if (voices.isEmpty()) {
                            log("This engine exposes no English voices.");
                            return;
                        }
                        final String[] labels = new String[voices.size() + 1];
                        labels[0] = "Main voice (follow the global choice)";
                        for (int i = 0; i < voices.size(); i++) {
                            labels[i + 1] = pickerLabel(voices.get(i), defName);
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
                if (text.length() > 3000) {
                    log("Reply capped at 3000 chars for speech; full text in chat.");
                }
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
        // v2.22: no give-up at 3. While auto-connect is on and the
        // link is wanted, retries continue with backoff — 5s, 15s,
        // 30s, 60s, then every 120s — and each attempt runs the full
        // connect path (a fresh LinkClient, a fresh fetch_vms), so a
        // VM that moved or a route that healed is picked up without
        // a manual tap. Turning auto-connect off, or disconnecting,
        // stops the chain (the guards above + the callback removals
        // on those paths).
        reconnectAttempts++;
        long delay = reconnectAttempts == 1 ? 5000
                : reconnectAttempts == 2 ? 15000
                : reconnectAttempts == 3 ? 30000
                : reconnectAttempts == 4 ? 60000 : 120000;
        log("Link lost (" + reason + ") — auto-reconnect attempt " + reconnectAttempts
                + " in " + (delay / 1000) + "s…");
        ui.removeCallbacks(reconnectRunnable);
        ui.postDelayed(reconnectRunnable, delay);
    }

    void attemptReconnect() {
        if (destroyed || !linkWanted || linkClient != null) return;
        log("Auto-reconnect attempt " + reconnectAttempts + "…");
        connectLink();
    }

    void startKeepAlive() {
        // v2.21: while the headphone monitor runs, its foreground
        // service already shields the process — a second
        // keep-alive would add only its notification row. The
        // link service runs solely as the only shield (monitor
        // off), and toggleBtSignal hands the shield over.
        if (prefs.getBoolean(MonitorService.KEY_MONITORING, true)) return;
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
        transcriptAppend(HOME_THREAD, "you", text, "");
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
     * button) and Vol Up repeats the agent's last spoken reply, both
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
            // v1.0.2 (field finding #3): a key-up reaching this
            // path stops BOTH recording paths — the activity's and
            // TalkService's split flags were part of the defect
            // surface; a release owed to one must not leave the
            // other running.
            if (TalkService.isRecording()) TalkService.stopTalk(this);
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
        // v1.77: inside a thread view, talk belongs to that
        // thread — wherever the press came from (the thread's own
        // button or press-anywhere), the note routes there.
        recordTargetSession = (threadsShown && currentThread != null
                && !HOME_THREAD.equals(currentThread)) ? currentThread : null;
        // v1.72 (the "shut up" fix): pressing to talk while the agent
        // is speaking stops her FIRST and latches silence — before,
        // the mic-drop gate ate the words spoken over her (a spoken
        // "shut up" never arrived anywhere) and queued/streaming
        // speech resumed over the recording.
        if (SpeechState.speaking) {
            interruptSpeech();
            // v1.94: the interrupt can orphan the speaking counter —
            // the engine swallows the stopped utterances' terminal
            // callbacks, the mic-drop gate stays on, and recordings
            // get eaten whole (2026-10-28: two widget notes, kept=0).
            // Speech is stopped and silence is latched; if he is
            // recording, the agent is definitionally not speaking — clear
            // the gate now instead of at the 5-minute watchdog.
            SpeechState.reset();
            // v2.09: the reset stays (his words must not be eaten),
            // but it no longer declares silence — the guard keeps
            // dropping the engines' tail and any sentence that
            // starts inside the window.
            SpeechState.noteRecordStartReset();
            log("Recording start — " + agentName() + "'s speech stopped so you can talk over it.");
            log("SpeechState reset at record start — speaking gate cleared (guard armed).");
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
                            if (SpeechState.sounding()) recDroppedBytes += n;
                        } else if (n < 0) {
                            recErrReads++;
                        }
                        if (n > 0 && !SpeechState.sounding()) {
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

    // v1.0.2 (field finding #3): the discard stop. A recording
    // latched by a lost key-up (the wizard's key-test step, a step
    // transition eating the release) must end WITHOUT sending —
    // on 2026-11-21 the 55 s cap's send path posted 55 s of room
    // audio at the void. Same teardown as stopRecordingAndSend,
    // minus the send.
    void stopRecordingDiscard(String why) {
        recordTargetSession = null;
        recording = false;
        AudioDuck.release(this);
        talkRecordingHold = false;
        talkHoldStarted = false;
        talkPressStop = false;
        talkMainLabel.setText("HOLD TO TALK");
        setTalkStyle(0);
        setStatus(linkClient != null ? "Connected — ready" : "Not connected");
        try {
            if (recorder != null) {
                recorder.stop();
                recorder.release();
                recorder = null;
            }
        } catch (Exception ignored) {}
        int kept;
        synchronized (pcmBuffer) { kept = pcmBuffer.size(); pcmBuffer.reset(); }
        log("Recording discarded — " + why + " (kept " + kept + " B, not sent).");
    }

    void stopRecordingAndSend() {
        // v1.77: capture + clear the thread target up front — every
        // exit path below leaves it null for the next recording.
        final String sendTarget = recordTargetSession;
        recordTargetSession = null;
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
        setStatus("Sent — waiting for " + agentName() + "…");
        SpeechState.clearSilence();
        final String modality = prefs.getString("voice_modality", "text");
        log("Posting this note with output_modality=" + modality
                + ("text".equals(modality) ? " (experiment)" : " (original)")
                + (sendTarget == null ? "" : " — into thread " + sideName(sendTarget)));
        new Thread(new Runnable() {
            @Override public void run() {
                String result = sendTarget != null
                        ? linkClient.sendVoiceToSession(wav, sendTarget)
                        : linkClient.sendVoice(wav, modality);
                log("Voice POST result: " + result);
                // v1.79: transcript records the note only once
                // the server accepts it (same rule as typed sends).
                if (result != null && result.startsWith("HTTP 2")) {
                    transcriptAppend(sendTarget == null ? HOME_THREAD : sendTarget,
                            "you", "(voice note)", "");
                }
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

    /** the agent styling for the big Talk button: 0 idle, 1 pressed, 2 recording. */
    void setTalkStyle(int mode) {
        if (talkBar == null) return;
        // v1.56: styles the Talk BAR container (Amendment A);
        // recording/pressed recolour it as the button did before.
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                        mode == 2 ? new int[]{0xFFE53935, 0xFF8E244D}
                                : mode == 1 ? Th.corePairPressed()
                                : Th.corePair());
        g.setCornerRadius(dp(18));
        g.setStroke(dp(2), mode == 2 ? 0xFFFFCDD2 : Th.softStroke());
        talkBar.setBackground(g);
        if (talkMainLabel != null) {
            talkMainLabel.setTextColor(0xFFFFFFFF);
            talkMainLabel.setTypeface(fontDisplay != null ? fontDisplay
                    : android.graphics.Typeface.DEFAULT_BOLD);
        }
    }

    void toggleSettings() {
        // v1.77: the Console and Threads never share the
        // surface — opening one closes the other (v1.86: the
        // drawer and any open thread both yield).
        closeDrawer();
        closeThreadDetail();
        settingsShown = !settingsShown;
        if (settingsShown) {
            // v1.95: groups default collapsed on every open.
            collapseAllGroups();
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
        placeChecklist();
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
            rowSetupToggle.state.setTextColor(setupShown ? Th.accent : 0xFF9AA3B5);
        }
    }

    // ---------- v1.77 chat section ----------

    /** v1.86: the THREADS chip opens the drawer (and closes it
     *  if it's already out). */
    void toggleThreads() {
        if (drawerOpen) closeDrawer();
        else openDrawer();
    }

    void openDrawer() {
        if (drawerOpen || drawerRoot == null) return;
        if (settingsShown) toggleSettings();
        drawerOpen = true;
        refreshThreadsList();
        refreshThreadDot();
        drawerRoot.setVisibility(android.view.View.VISIBLE);
        drawerPanel.setTranslationX(-drawerWidthPx);
        drawerPanel.animate().translationX(0).setDuration(200).start();
        drawerScrim.setAlpha(0f);
        drawerScrim.animate().alpha(1f).setDuration(200).start();
    }

    void closeDrawer() {
        if (!drawerOpen || drawerRoot == null) return;
        drawerOpen = false;
        drawerPanel.animate().translationX(-drawerWidthPx).setDuration(180).start();
        drawerScrim.animate().alpha(0f).setDuration(180)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        if (!drawerOpen) {
                            drawerRoot.setVisibility(android.view.View.GONE);
                        }
                    }
                }).start();
    }

    /** v1.86: leaving a thread returns the surface to presence —
     *  the detail card closes, the tray/hint come back, chrome
     *  restores. The drawer is the only way between threads. */
    void closeThreadDetail() {
        if (currentThread == null) return;
        currentThread = null;
        threadsShown = false;
        cancelThreadSeenTimer();
        if (threadDetailBox != null) {
            threadDetailBox.setVisibility(android.view.View.GONE);
        }
        if (threadsCard != null) {
            threadsCard.setVisibility(android.view.View.GONE);
        }
        if (trayBox != null) trayBox.setVisibility(android.view.View.VISIBLE);
        if (talkHintView != null) {
            talkHintView.setVisibility(android.view.View.VISIBLE);
        }
        applyThreadChrome();
        refreshThreadDot();
    }

    /** The chip's violet dot: any thread holding unseen the agent
     *  entries (the chip itself hides in the detail's compact
     *  chrome; the dot matters on the home surface). */
    void refreshThreadDot() {
        if (threadDot == null) return;
        boolean any = threadHasNew(HOME_THREAD);
        if (!any) {
            java.util.List<String> ids;
            synchronized (sideSessions) {
                ids = new java.util.ArrayList<>(sideSessions.keySet());
            }
            for (String id : ids) {
                if (!threadHidden(id) && threadHasNew(id)) {
                    any = true; break;
                }
            }
        }
        threadDot.setVisibility(any
                ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    /** v1.80 (Palette): while a thread is OPEN, the app title,
     *  the chip row and the card's own THREADS header all hide —
     *  the slim row (back + cog) is the whole chrome and the
     *  transcript gets the screen. The list keeps the full
     *  header. Compact is the default, not a setting. */
    void applyThreadChrome() {
        boolean compact = currentThread != null;
        if (appTitleView != null) appTitleView.setVisibility(
                compact ? android.view.View.GONE : android.view.View.VISIBLE);
        if (appChipRow != null) appChipRow.setVisibility(
                compact ? android.view.View.GONE : android.view.View.VISIBLE);
        // v1.85 (Palette): with a thread open the presence block
        // compacts too — ring and state word hide (they were
        // colliding with the chip row and clipping under the
        // card), the block's flex collapses, and one slim status
        // line remains: refreshPresence composes it as
        // "READY · Earbuds route" while a detail is open.
        // v1.86: the LIST no longer triggers this — it lives in
        // the drawer over an intact surface.
        // v1.91: the presence-layout half lives in
        // applyPresenceLayout() now — one driver shared with the
        // short-screen compaction.
        applyPresenceLayout();
        // v1.88: with a thread open the card itself flexes to
        // fill the surface, so the transcript's flex has room
        // to breathe (and to follow the keyboard via
        // adjustResize). Closed, the card wraps as before.
        if (threadsCard != null) {
            LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams)
                    threadsCard.getLayoutParams();
            if (clp != null) {
                clp.height = compact ? 0 : LayoutParams.WRAP_CONTENT;
                clp.weight = compact ? 1f : 0f;
                threadsCard.setLayoutParams(clp);
            }
        }
    }

    /** v1.91: ONE presence-layout driver for both compactions —
     *  a thread open (ring AND word hide, one slim line remains)
     *  and a short screen (Palette's cover-screen ruling: the
     *  ring hides ENTIRELY — never shrunk, a shrunken ring reads
     *  as debris — the word steps UP to ~42sp as the anchor, and
     *  the sentence keeps its full two lines reserved). */
    void applyPresenceLayout() {
        boolean inThreads = currentThread != null;
        boolean compact = inThreads || shortScreen;
        if (ringBox != null) ringBox.setVisibility(
                compact ? android.view.View.GONE : android.view.View.VISIBLE);
        if (stateWordView != null) {
            stateWordView.setVisibility(inThreads
                    ? android.view.View.GONE : android.view.View.VISIBLE);
            if (!inThreads) {
                if (shortScreen) {
                    stateWordView.setTextSize(42);
                } else if (wordPxDefault > 0) {
                    stateWordView.setTextSize(
                            android.util.TypedValue.COMPLEX_UNIT_PX,
                            wordPxDefault);
                }
            }
        }
        if (stateBlock != null) {
            stateBlock.setLayoutParams(new LinearLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    compact ? LayoutParams.WRAP_CONTENT : 0,
                    compact ? 0f : 1f));
        }
        if (stateSentenceView != null) {
            stateSentenceView.setMinLines(inThreads ? 1 : 2);
            LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams)
                    stateSentenceView.getLayoutParams();
            if (slp != null) {
                slp.height = inThreads ? LayoutParams.WRAP_CONTENT : dp(64);
                stateSentenceView.setLayoutParams(slp);
            }
        }
        applyThreadDetailLayout();
    }

    /** v1.93 (Stuart, thread focus): thread-detail survival
     * rules. Full screen: slim row, merged head line, transcript,
     * input, Talk, footer. Short screen (the cover): the thread's
     * job is read + talk, so the head line, the input and the
     * footer hide and the transcript and Talk get the screen —
     * v1.92's cover shot had the transcript invisible and Talk
     * pushed off the bottom. The input never hides while it has
     * focus: a risen keyboard also shrinks the measured zone,
     * and the field he's typing in must not vanish under him. */
    void applyThreadDetailLayout() {
        boolean shortThread = shortWindow && currentThread != null;
        if (threadHeadRow != null) threadHeadRow.setVisibility(
                shortThread ? android.view.View.GONE
                        : android.view.View.VISIBLE);
        if (threadInput != null) {
            boolean hideInput = shortThread && !threadInput.hasFocus();
            threadInput.setVisibility(hideInput
                    ? android.view.View.GONE : android.view.View.VISIBLE);
        }
        if (threadFootHint != null) threadFootHint.setVisibility(
                shortThread ? android.view.View.GONE
                        : android.view.View.VISIBLE);
    }

    /** v1.80 (Stuart): NEW tags hold while he's away from the
     *  thread; once it's on screen they fade on a timeout.
     *  v1.85 (Stuart): 15 s was too sticky — popping in and out
     *  never cleared it. 3 s of looking is the acknowledgement. */
    void scheduleThreadSeenTimer() {
        cancelThreadSeenTimer();
        final String thread = currentThread;
        if (thread == null || ui == null) return;
        threadSeenTimer = new Runnable() {
            @Override public void run() {
                threadSeenTimer = null;
                if (!thread.equals(currentThread)) return;
                long newest = newestAlliTs(thread);
                if (newest > 0) {
                    prefs.edit().putLong("threadseen." + thread, newest).apply();
                }
                threadRenderSeenTs = newest;
                renderTranscript();
                refreshThreadDot();
            }
        };
        ui.postDelayed(threadSeenTimer, 3000);
    }

    void cancelThreadSeenTimer() {
        if (threadSeenTimer != null && ui != null) {
            ui.removeCallbacks(threadSeenTimer);
            threadSeenTimer = null;
        }
    }

    /** Newest the agent-entry timestamp in a thread's transcript. */
    long newestAlliTs(String threadId) {
        loadTranscripts();
        long best = 0;
        synchronized (transcripts) {
            org.json.JSONArray arr = transcripts.get(threadId);
            if (arr != null) {
                try {
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject e = arr.getJSONObject(i);
                        if (!"you".equals(e.optString("w"))) {
                            best = Math.max(best, e.optLong("ts", 0L));
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        return best;
    }

    /** v1.86: the list state no longer exists on the surface —
     *  leaving a thread is closeThreadDetail(), and the list
     *  itself lives in the drawer (openDrawer()). */

    /** v1.85 (Palette): one grammar for thread rows — the
     *  Per-Chat strip pattern. Strips inside the card on shared
     *  edges with hairline dividers (not ten separate pills):
     *  the NAME always first and never truncated for a snippet
     *  (Manrope 600, #F4F0FF), the latest line second (13sp,
     *  #9AA3B5, single line, self-ellipsizing), the NEW marker
     *  on the right only when the thread holds unseen replies,
     *  and nothing else on the right — the repeated "Thread"
     *  label the rows used to wear is gone. */
    android.view.View makeThreadStrip(String name, String last, boolean isNew,
            android.view.View.OnClickListener click) {
        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.VERTICAL);
        strip.setPadding(dp(2), dp(10), dp(2), dp(10));
        strip.setOnClickListener(click);
        LinearLayout line1 = new LinearLayout(this);
        line1.setOrientation(LinearLayout.HORIZONTAL);
        line1.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView nameView = new TextView(this);
        nameView.setText(name);
        nameView.setTextSize(15);
        nameView.setTextColor(0xFFF4F0FF);
        if (fontTextSemi != null) nameView.setTypeface(fontTextSemi);
        nameView.setSingleLine(true);
        nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nameView.setLayoutParams(new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f));
        line1.addView(nameView);
        if (isNew) {
            TextView marker = new TextView(this);
            marker.setText("● NEW");
            marker.setTextSize(12);
            marker.setTextColor(Th.accent);
            if (fontTextSemi != null) marker.setTypeface(fontTextSemi);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            mlp.setMargins(dp(8), 0, 0, 0);
            marker.setLayoutParams(mlp);
            line1.addView(marker);
        }
        strip.addView(line1);
        if (last != null && !last.isEmpty()) {
            TextView lastView = new TextView(this);
            lastView.setText(last);
            lastView.setTextSize(13);
            lastView.setTextColor(0xFF9AA3B5);
            if (fontText != null) lastView.setTypeface(fontText);
            lastView.setSingleLine(true);
            lastView.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            llp.setMargins(0, dp(2), 0, 0);
            lastView.setLayoutParams(llp);
            strip.addView(lastView);
        }
        return strip;
    }

    android.view.View threadStripDivider() {
        android.view.View d = new android.view.View(this);
        d.setBackgroundColor(0x22B9A9E8);
        d.setLayoutParams(new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        return d;
    }

    boolean threadHasNew(String threadId) {
        return newestAlliTs(threadId)
                > prefs.getLong("threadseen." + threadId, 0L);
    }

    /** v1.88 (Stuart): threads he has removed from the list —
     *  the WhatsApp provider chat is the first: the walkie
     *  can't route to it, and since he uses that chat it keeps
     *  getting noticed, so the 30-day retire never bites.
     *  Hidden ids are filtered at display; removal is sticky. */
    boolean threadHidden(String id) {
        java.util.Set<String> h =
                prefs.getStringSet("hidden_threads", null);
        return h != null && h.contains(id);
    }

    void confirmRemoveThread(final String id, String name) {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Remove from list?")
                .setMessage(name + " will stay removed even if"
                        + " the link notices it again.")
                .setPositiveButton("Remove",
                        new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    android.content.DialogInterface d, int w) {
                                removeThread(id);
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    void removeThread(String id) {
        java.util.Set<String> h = new java.util.HashSet<>(
                prefs.getStringSet("hidden_threads",
                        new java.util.HashSet<String>()));
        h.add(id);
        prefs.edit().putStringSet("hidden_threads", h)
                .remove("threadseen." + id)
                .remove("threadmode." + id).apply();
        loadTranscripts();
        synchronized (transcripts) { transcripts.remove(id); }
        saveTranscripts();
        synchronized (sideSessions) { sideSessions.remove(id); }
        synchronized (sideSessionSeen) { sideSessionSeen.remove(id); }
        if (id.equals(currentThread)) closeThreadDetail();
        refreshThreadsList();
        refreshThreadDot();
        log("Thread removed from the list: " + id);
    }

    /** v1.88 (Palette): the drawer's HOME STRIP — a destination,
     *  not a thread: "Home" left, the live presence word in its
     *  state colour right, never a snippet or a NEW marker.
     *  Tap = drawer closes, thread closes, presence surface. */
    android.view.View makeHomeStrip() {
        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(android.view.Gravity.CENTER_VERTICAL);
        strip.setPadding(dp(2), dp(10), dp(2), dp(10));
        TextView nameView = new TextView(this);
        nameView.setText("Home");
        nameView.setTextSize(15);
        nameView.setTextColor(0xFFF4F0FF);
        if (fontTextSemi != null) nameView.setTypeface(fontTextSemi);
        nameView.setLayoutParams(new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f));
        strip.addView(nameView);
        homeStateView = new TextView(this);
        homeStateView.setText(presenceWord);
        homeStateView.setTextSize(12);
        homeStateView.setTextColor(presenceWordColor);
        if (fontTextSemi != null) homeStateView.setTypeface(fontTextSemi);
        strip.addView(homeStateView);
        strip.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                closeDrawer();
                closeThreadDetail();
            }
        });
        return strip;
    }

    /** The thread list: Main chat first, then the registry's side
     *  threads (deduped by title like the voices card), each
     *  strip showing its latest transcript line. */
    void refreshThreadsList() {
        if (threadsListBox == null) return;
        threadsListBox.removeAllViews();
        // v1.88 (Palette): Home strip at the very top, set off
        // by the hairline, then the threads.
        threadsListBox.addView(makeHomeStrip());
        threadsListBox.addView(threadStripDivider());
        threadsListBox.addView(makeThreadStrip("Main chat",
                transcriptLastLine(HOME_THREAD), threadHasNew(HOME_THREAD),
                new android.view.View.OnClickListener() {
                    @Override public void onClick(android.view.View v) {
                        openThread(HOME_THREAD);
                    }
                }));
        java.util.List<String> ids;
        synchronized (sideSessions) {
            ids = new java.util.ArrayList<>(sideSessions.keySet());
        }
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
        for (final String id : new java.util.ArrayList<>(byTitle.values())) {
            if (threadHidden(id)) continue;
            threadsListBox.addView(threadStripDivider());
            android.view.View strip = makeThreadStrip(sideName(id),
                    transcriptLastLine(id), threadHasNew(id),
                    new android.view.View.OnClickListener() {
                        @Override public void onClick(android.view.View v) {
                            openThread(id);
                        }
                    });
            // v1.88 (Stuart): long-press a strip to remove that
            // thread from the list for good.
            strip.setOnLongClickListener(
                    new android.view.View.OnLongClickListener() {
                        @Override public boolean onLongClick(
                                android.view.View v) {
                            confirmRemoveThread(id, sideName(id));
                            return true;
                        }
                    });
            threadsListBox.addView(strip);
        }
        if (byTitle.isEmpty()) {
            TextView none = new TextView(this);
            none.setText("No side threads seen yet — they appear"
                    + " here as the link notices them.");
            none.setTextSize(12);
            none.setTextColor(0xFF9AA3B5);
            if (fontText != null) none.setTypeface(fontText);
            none.setPadding(dp(2), dp(8), 0, 0);
            threadsListBox.addView(none);
        }
    }

    void openThread(String id) {
        currentThread = id;
        // v1.80: capture what he's already seen BEFORE rendering
        // — entries past this watermark carry the NEW tag until
        // the on-screen timeout advances the stored watermark.
        threadRenderSeenTs = prefs.getLong("threadseen." + id, 0L);
        // v1.86: picking a thread closes the drawer and puts the
        // detail on the surface (tray/hint yield, as the card
        // always made them).
        closeDrawer();
        threadsShown = true;
        if (threadsCard != null) {
            threadsCard.setVisibility(android.view.View.VISIBLE);
        }
        if (trayBox != null) trayBox.setVisibility(android.view.View.GONE);
        if (talkHintView != null) {
            talkHintView.setVisibility(android.view.View.GONE);
        }
        if (threadDetailBox != null) threadDetailBox.setVisibility(android.view.View.VISIBLE);
        if (threadTitleView != null) {
            threadTitleView.setText(HOME_THREAD.equals(id)
                    ? "Main chat" : sideName(id));
        }
        if (threadFootHint != null) threadFootHint.setText(THREAD_FOOTER);
        updateThreadModeRow();
        renderTranscript();
        applyThreadChrome();
    }

    /** Effective speech mode for a thread: a per-thread override
     *  when set, else the global mode. -1 in prefs = follow. */
    int threadMode(String sessionId) {
        int o = prefs.getInt("threadmode." + sessionId, -1);
        return o >= 0 ? o : speechMode();
    }

    void updateThreadModeRow() {
        if (threadModeText == null || currentThread == null) return;
        if (HOME_THREAD.equals(currentThread)) {
            threadModeText.setText(modeName(speechMode()) + " (global)");
            return;
        }
        int o = prefs.getInt("threadmode." + currentThread, -1);
        threadModeText.setText(o >= 0
                ? modeName(o) : modeName(speechMode()) + " (global)");
    }

    void cycleThreadMode() {
        if (currentThread == null || HOME_THREAD.equals(currentThread)) return;
        int o = prefs.getInt("threadmode." + currentThread, -1);
        // Cycle: follow → Firehose → Phrases → Shut up → follow.
        int next;
        if (o < 0) next = MODE_FIREHOSE;
        else if (o == MODE_FIREHOSE) next = MODE_PHRASES;
        else if (o == MODE_PHRASES) next = MODE_SHUTUP;
        else next = -1;
        if (next < 0) prefs.edit().remove("threadmode." + currentThread).apply();
        else prefs.edit().putInt("threadmode." + currentThread, next).apply();
        updateThreadModeRow();
    }

    void loadTranscripts() {
        if (transcriptsLoaded) return;
        transcriptsLoaded = true;
        try {
            String json = prefs.getString("transcripts_json", "");
            if (json.isEmpty()) return;
            org.json.JSONObject all = new org.json.JSONObject(json);
            java.util.Iterator<String> keys = all.keys();
            synchronized (transcripts) {
                while (keys.hasNext()) {
                    String k = keys.next();
                    transcripts.put(k, all.getJSONArray(k));
                }
            }
        } catch (Exception ignored) {}
    }

    void saveTranscripts() {
        try {
            org.json.JSONObject all = new org.json.JSONObject();
            synchronized (transcripts) {
                for (java.util.Map.Entry<String, org.json.JSONArray> e
                        : transcripts.entrySet()) {
                    all.put(e.getKey(), e.getValue());
                }
            }
            prefs.edit().putString("transcripts_json", all.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** Append (or grow, by message id) a transcript entry.
     *  who: "you" or "alli". the agent entries upsert by message id —
     *  completions re-fire with fuller text. Cap 40 per thread. */
    void transcriptAppend(String threadId, String who, String text, String mid) {
        if (text == null || text.trim().isEmpty()) return;
        loadTranscripts();
        synchronized (transcripts) {
            org.json.JSONArray arr = transcripts.get(threadId);
            if (arr == null) {
                arr = new org.json.JSONArray();
                transcripts.put(threadId, arr);
            }
            try {
                boolean done = false;
                if (mid != null && !mid.isEmpty()) {
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject e = arr.getJSONObject(i);
                        if (mid.equals(e.optString("m"))) {
                            if (text.length() > e.optString("t").length()) {
                                e.put("t", text);
                            }
                            if (e.optLong("ts", 0L) == 0L) {
                                e.put("ts", System.currentTimeMillis());
                            }
                            done = true;
                            break;
                        }
                    }
                }
                if (!done) {
                    org.json.JSONObject e = new org.json.JSONObject();
                    e.put("w", who);
                    e.put("t", text);
                    e.put("m", mid == null ? "" : mid);
                    // v1.80: entries carry their arrival time —
                    // tap-for-timestamp and the NEW tags read it.
                    e.put("ts", System.currentTimeMillis());
                    arr.put(e);
                    while (arr.length() > 40) arr.remove(0);
                }
            } catch (Exception ignored) {}
        }
        saveTranscripts();
        // v1.86: new entries refresh the drawer strips and the
        // chip dot too — unseen state lives there now, not only
        // on an open surface list.
        ui.post(new Runnable() {
            @Override public void run() {
                if (currentThread != null) renderTranscript();
                refreshThreadsList();
                refreshThreadDot();
            }
        });
    }

    String transcriptLastLine(String threadId) {
        loadTranscripts();
        synchronized (transcripts) {
            org.json.JSONArray arr = transcripts.get(threadId);
            if (arr == null || arr.length() == 0) return "";
            try {
                org.json.JSONObject e = arr.getJSONObject(arr.length() - 1);
                // v1.85 (Palette): the strip's second line
                // ellipsizes itself — no hard character cut, and
                // no markdown worn on the surface.
                return PlainText.strip(e.optString("t"))
                        .replaceAll("\\s+", " ").trim();
            } catch (Exception ignored) {
                return "";
            }
        }
    }

    /** v1.90: the Jump-to-new pill shows only while the start
     *  of the new run sits meaningfully below the fold; it hides
     *  once he scrolls there (or the seen timer clears the new
     *  state and the render rebuilds without a target). */
    void updateJumpPill() {
        if (jumpNewPill == null) return;
        boolean show = false;
        if (firstNewBlock != null && transcriptScroll != null) {
            int fold = transcriptScroll.getScrollY()
                    + transcriptScroll.getHeight();
            show = firstNewBlock.getTop() + dp(30) > fold;
        }
        jumpNewPill.setVisibility(show
                ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    /** v1.89: one entry block. Fresh (unseen) entries wear a
     *  bright violet frame + tint around the whole block
     *  (Stuart: the NEW label alone was too easy to miss); the
     *  frame clears with the tag when the 3-second seen timer
     *  advances the watermark and this re-renders. */
    android.view.View makeTranscriptEntry(final boolean you,
            final long ts, String text, boolean fresh) {
        TextView ev = new TextView(this);
        ev.setTextSize(16);
        ev.setTextColor(0xFFF4F0FF);
        if (fontTextMedium != null) ev.setTypeface(fontTextMedium);
        else if (fontText != null) ev.setTypeface(fontText);
        ev.setLineSpacing(0, 1.3f);
        ev.setPadding(dp(8), dp(6), dp(8), dp(6));
        android.text.SpannableStringBuilder sb =
                new android.text.SpannableStringBuilder();
        sb.append(you ? "You:  " : agentName() + ":  ");
        sb.append(text);
        if (fresh) sb.append("  ● NEW");
        int end = sb.length();
        sb.setSpan(new android.text.style.ForegroundColorSpan(
                you ? Th.accent : 0xFFF4F0FF),
                0, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (fresh) {
            sb.setSpan(new android.text.style.ForegroundColorSpan(
                    Th.accent), end - 5, end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            android.graphics.drawable.GradientDrawable frame =
                    new android.graphics.drawable.GradientDrawable();
            frame.setColor(0x26A78BFA);
            frame.setStroke(dp(1), Th.accent);
            frame.setCornerRadius(dp(10));
            ev.setBackground(frame);
        }
        ev.setText(sb);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        ev.setLayoutParams(lp);
        // v1.80, kept: tap a block → its timestamp in the footer.
        ev.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                if (threadFootHint == null) return;
                if (ts <= 0) {
                    threadFootHint.setText("Time not recorded"
                            + " for messages from before v1.80.");
                } else {
                    threadFootHint.setText((you ? "You" : agentName())
                            + " · " + new java.text.SimpleDateFormat(
                                    "EEE h:mm a", java.util.Locale.US)
                                    .format(new java.util.Date(ts)));
                }
            }
        });
        return ev;
    }

    void renderTranscript() {
        if (transcriptBox == null || currentThread == null) return;
        loadTranscripts();
        // Snapshot under the lock; blocks are built and applied
        // on the UI thread (appends land here from workers too).
        final java.util.List<Object[]> entries = new java.util.ArrayList<>();
        final boolean[] anyFresh = {false};
        synchronized (transcripts) {
            org.json.JSONArray arr = transcripts.get(currentThread);
            if (arr != null) {
                try {
                    // v1.79 (Stuart): newest FIRST — with the Flip
                    // bent, the latest reply sits at the top where
                    // he can see it; history scrolls away below.
                    // v1.80 (Palette + Stuart): the agent reads
                    // full-bright (#F4F0FF), his own lines dimmer
                    // lavender; unseen the agent entries are "fresh".
                    for (int i = arr.length() - 1; i >= 0; i--) {
                        org.json.JSONObject e = arr.getJSONObject(i);
                        boolean you = "you".equals(e.optString("w"));
                        long ts = e.optLong("ts", 0L);
                        boolean fresh = !you && ts > 0
                                && ts > threadRenderSeenTs;
                        if (fresh) anyFresh[0] = true;
                        entries.add(new Object[]{you, ts,
                                PlainText.strip(e.optString("t")), fresh});
                    }
                } catch (Exception ignored) {}
            }
        }
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (transcriptBox == null) return;
                transcriptBox.removeAllViews();
                firstNewBlock = null;
                if (entries.isEmpty()) {
                    TextView none = new TextView(MainActivity.this);
                    none.setText("Nothing here yet — say something below.");
                    none.setTextSize(16);
                    none.setTextColor(0xFFF4F0FF);
                    if (fontTextMedium != null) {
                        none.setTypeface(fontTextMedium);
                    }
                    none.setPadding(dp(2), dp(6), dp(2), dp(6));
                    transcriptBox.addView(none);
                } else {
                    // Entries arrive newest-first, so the LAST
                    // fresh block built is the START of the new
                    // run — the jump target (v1.90).
                    for (Object[] en : entries) {
                        android.view.View block = makeTranscriptEntry(
                                (Boolean) en[0], (Long) en[1],
                                (String) en[2], (Boolean) en[3]);
                        transcriptBox.addView(block);
                        if ((Boolean) en[3]) firstNewBlock = block;
                    }
                }
                if (transcriptScroll != null) {
                    transcriptScroll.post(new Runnable() {
                        @Override public void run() { updateJumpPill(); }
                    });
                }
                // Fresh entries on screen start their fade timer.
                if (anyFresh[0] && threadDetailBox != null
                        && threadDetailBox.getVisibility() == android.view.View.VISIBLE) {
                    scheduleThreadSeenTimer();
                }
            }
        });
    }

    /** Send the thread view's typed text into the open thread.
     *  v1.79: connection-honest — a down link keeps the text in
     *  the box and out of the transcript, and the transcript only
     *  records the message once the server accepts it. (v1.78
     *  filed two of Stuart's messages into a transcript while the
     *  POSTs quietly returned "not registered" on dead wifi.) */
    void sendThreadText() {
        final String thread = currentThread;
        if (thread == null || threadInput == null) return;
        final String text = threadInput.getText().toString().trim();
        if (text.isEmpty() || linkClient == null) return;
        if (!linkConnected) {
            log("Thread send held — the link is not connected."
                    + " Your text is still in the box.");
            return;
        }
        threadInput.setText("");
        SpeechState.clearSilence();
        log("Thread → " + (HOME_THREAD.equals(thread) ? "Main chat" : sideName(thread))
                + ": " + text);
        new Thread(new Runnable() {
            @Override public void run() {
                String result = HOME_THREAD.equals(thread)
                        ? linkClient.sendChat(text)
                        : linkClient.sendChatToSession(thread, text);
                log("Thread POST result: " + result);
                if (result != null && result.startsWith("HTTP 2")) {
                    transcriptAppend(thread, "you", text, "");
                } else {
                    log("Thread send NOT recorded in the transcript"
                            + " — it was not accepted.");
                }
            }
        }, "send-thread").start();
    }

    /**
     * The header volume icon mirrors the MEDIA stream (the one
     * the agent's voice plays on): 🔇 at zero, 🔉 low, 🔊 otherwise —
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
    /** v2.12: live states for the SETUP CHECKLIST card. Refreshed
     *  when the card is built and on every resume, so returning
     *  from a system settings page shows the step done. */

    /** v2.14: the user's own Muse's name (their avatar name).
     *  Default "Muse" — the app speaks of THEIR Muse, never of
     *  the builder's. Set via the Provisioning "Muse's name" row. */
    String agentName() {
        // Audit fix #7 (v1.0.3): delegates to the one resolver
        // (SpeechState.agentName) so services and the activity
        // can never drift apart.
        return SpeechState.agentName(this);
    }

    void refreshAgentNameRow() {
        if (rowAgentName != null) {
            rowAgentName.state.setText(agentName() + " \u203a");
        }
        if (appTitleView != null) {
            ((TextView) appTitleView).setText(BuildFlag.PERSONAL
                    ? agentName().toUpperCase(java.util.Locale.US)
                            + " WALKIE-TALKIE" + appTitleVer
                    : BuildFlag.APP_NAME + appTitleVer);
        }
        if (chatField != null) {
            chatField.setHint("Message to " + agentName() + "\u2026");
        }
    }

    void showAgentNameDialog() {
        final EditText input = new EditText(this);
        input.setHint("Your Muse's name");
        input.setText(prefs.getString("agent_name", ""));
        input.setSingleLine(true);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        box.addView(input);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Your Muse's name")
                .setView(box)
                .setPositiveButton("Save", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String n = input.getText().toString().trim();
                        prefs.edit().putString("agent_name", n).apply();
                        SpeechState.setSpeakerLabel(agentName());
                        refreshAgentNameRow();
                        WalkieWidget.refresh(MainActivity.this);
                        log("Muse's name set to " + agentName() + ".");
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }


    /** v2.14: a sub-header inside the SETUP & SYSTEM door —
     *  a label, never a card (Palette's one-door ruling). */
    TextView makeSubHeader(String text) {
        TextView h = new TextView(this);
        h.setText(text);
        h.setTextSize(11.5f);
        h.setTextColor(Th.accent);
        if (fontTextSemi != null) h.setTypeface(fontTextSemi);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), dp(14), 0, dp(4));
        h.setLayoutParams(lp);
        return h;
    }

    /** v2.14: the theme picker — six names, current checked.
     *  Choosing saves the pref and rebuilds the activity so every
     *  surface takes the new theme at once. */
    void showThemePicker() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Theme")
                .setSingleChoiceItems(Th.NAMES, Th.idx,
                        new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        prefs.edit().putString("app_theme", Th.NAMES[w]).apply();
                        d.dismiss();
                        WalkieWidget.refresh(MainActivity.this);
                        recreate();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** v2.14: the route that counts for READING REPLIES aloud.
     *  Car mode always counts (a private space). A headphones/BT
     *  route counts when the user wants headphone read-out
     *  (route_headphones_speak, default ON — the app's historic
     *  behaviour, now a choice made in setup). */
    boolean replyRouteOut() {
        try {
            if (SpeechFocus.carMode(this)) return true;
        } catch (Exception e) { /* fall through to the route check */ }
        if (!prefs.getBoolean("route_headphones_speak", true)) return false;
        return audioRouteOut();
    }

    /** v2.14: the SETUP & SYSTEM door's state-driven placement
     *  and the checklist's presentation. While setup is
     *  incomplete (and not put away), the door sits at the TOP
     *  of the Console, open, one step at a time, with the theme
     *  offer riding first while it is untaken. The moment setup
     *  completes the door sinks to the bottom, the full list
     *  returns, and it stays there — one door, moving (Palette). */
    void placeChecklist() {
        if (cardDeepView == null || settingsBox == null
                || rowCheckConn == null) return;
        LinearLayout deepBody = groupBodyOf.get(cardDeepView);
        if (deepBody == null) return;
        boolean dismissed = prefs.getBoolean("setup_checklist_dismissed", false);
        // v2.16: the door never promotes now — the full-screen
        // wizard owns first run; the door keeps the full list.
        boolean surfaced = false;
        boolean wasSurfaced = checklistSurfaced;
        if (cardDeepView.getParent() == settingsBox) {
            settingsBox.removeView(cardDeepView);
            int idx;
            if (surfaced) {
                idx = (rowTheme != null && rowTheme.box.getParent() == settingsBox)
                        ? 1 : 0;
            } else {
                idx = settingsBox.getChildCount();
            }
            settingsBox.addView(cardDeepView, idx);
        }
        if (surfaced) deepBody.setVisibility(android.view.View.VISIBLE);
        boolean themeChosen = prefs.getString("app_theme", null) != null;
        if (rowTheme != null) {
            android.view.ViewGroup cur =
                    (android.view.ViewGroup) rowTheme.box.getParent();
            if (surfaced && !themeChosen) {
                if (cur != deepBody) {
                    if (cur != null) cur.removeView(rowTheme.box);
                    deepBody.addView(rowTheme.box, 1);
                }
            } else if (cur != settingsBox) {
                if (cur != null) cur.removeView(rowTheme.box);
                settingsBox.addView(rowTheme.box, 0);
            }
            rowTheme.state.setText(Th.name() + " \u203a");
        }
        Row[] gating = new Row[]{ rowCheckConn, rowCheckMic, rowCheckKeys,
                rowCheckBattery, rowCheckNotif, rowCheckWidget, rowCheckTest };
        if (surfaced) {
            for (int i = 0; i < gating.length; i++) {
                gating[i].box.setVisibility(i == lastCheckStep
                        ? android.view.View.VISIBLE : android.view.View.GONE);
            }
            if (rowCheckEngine != null) {
                rowCheckEngine.box.setVisibility(android.view.View.GONE);
            }
            boolean spkSeen = prefs.getBoolean("route_q_speaker_seen", false);
            boolean hpSeen = prefs.getBoolean("route_q_headphones_seen", false);
            boolean showSpk = lastCheckStep < 0 && !spkSeen;
            boolean showHp = lastCheckStep < 0 && spkSeen && !hpSeen;
            if (rowCheckSpeaker != null) {
                rowCheckSpeaker.box.setVisibility(showSpk
                        ? android.view.View.VISIBLE : android.view.View.GONE);
            }
            if (rowCheckHeadphones != null) {
                rowCheckHeadphones.box.setVisibility(showHp
                        ? android.view.View.VISIBLE : android.view.View.GONE);
            }
            if (rowCheckDismiss != null) {
                rowCheckDismiss.box.setVisibility(android.view.View.VISIBLE);
            }
            if (checkStepLabel != null) {
                checkStepLabel.setVisibility(android.view.View.VISIBLE);
                checkStepLabel.setText(lastCheckStep >= 0
                        ? "Step " + (lastCheckStep + 1) + " of "
                                + gating.length + " — one thing at a time."
                        : "Two quick choices about hearing replies.");
            }
        } else {
            for (Row r : gating) r.box.setVisibility(android.view.View.VISIBLE);
            if (rowCheckEngine != null) {
                rowCheckEngine.box.setVisibility(android.view.View.VISIBLE);
            }
            if (rowCheckSpeaker != null) {
                rowCheckSpeaker.box.setVisibility(android.view.View.VISIBLE);
            }
            if (rowCheckHeadphones != null) {
                rowCheckHeadphones.box.setVisibility(android.view.View.VISIBLE);
            }
            if (rowCheckDismiss != null) {
                rowCheckDismiss.box.setVisibility(android.view.View.GONE);
            }
            if (checkStepLabel != null) {
                checkStepLabel.setVisibility(android.view.View.GONE);
            }
            if (wasSurfaced && lastCheckStep < 0) {
                log("Setup complete — the checklist now lives at"
                        + " the bottom of Settings, in SETUP & SYSTEM.");
            }
        }
        checklistSurfaced = surfaced;
    }


    // ---------- v2.16: the first-run wizard (Stuart) ----------
    // Full screen, one step at a time, Next for the next screen.
    // It is the ONLY first-run surface: it opens solely for an
    // install that is not already set up (no token latched at
    // first run of this version) and has not put setup away.
    // The checklist in SETUP & SYSTEM remains the full list for
    // recovery; its rows carry the very actions the wizard's
    // buttons press, so the two can never drift apart.

    void buildWizard() {
        wizardRoot = new android.widget.FrameLayout(this);
        wizardRoot.setBackgroundColor(Th.bg);
        wizardRoot.setVisibility(android.view.View.GONE);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(28), dp(44), dp(28), dp(24));
        wizCol = col;
        wizardRoot.addView(col, new android.widget.FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        // v1.0.2 (field finding #2, second half): the wizard's
        // middle SCROLLS. It didn't, and a tall step (step 0's
        // disclosure + six theme rows) overflowed the screen and
        // squeezed the footer row into the leftover strip —
        // measured on the rig: the Next pill rendered 67 px of
        // its ~150 px height, its bottom exactly at the padding
        // boundary. The footer now always gets its full height;
        // the scroll area takes the weight the spacer used to.
        android.widget.ScrollView wizScroll = new android.widget.ScrollView(this);
        LinearLayout wizScrollCol = new LinearLayout(this);
        wizScrollCol.setOrientation(LinearLayout.VERTICAL);
        wizScroll.addView(wizScrollCol);
        col.addView(wizScroll, new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f));
        wizTitle = new TextView(this);
        wizTitle.setTextSize(26);
        wizTitle.setTextColor(Th.text);
        if (fontTextSemi != null) wizTitle.setTypeface(fontTextSemi);
        wizScrollCol.addView(wizTitle);
        wizBody = new TextView(this);
        wizBody.setTextSize(15);
        wizBody.setTextColor(Th.text);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        bLp.setMargins(0, dp(12), 0, 0);
        wizBody.setLayoutParams(bLp);
        wizScrollCol.addView(wizBody);
        wizState = new TextView(this);
        wizState.setTextSize(14);
        wizState.setTextColor(Th.accent);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        sLp.setMargins(0, dp(10), 0, 0);
        wizState.setLayoutParams(sLp);
        wizScrollCol.addView(wizState);
        wizContent = new LinearLayout(this);
        wizContent.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        cLp.setMargins(0, dp(22), 0, 0);
        wizContent.setLayoutParams(cLp);
        wizScrollCol.addView(wizContent);
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setGravity(android.view.Gravity.CENTER_VERTICAL);
        wizBackBtn = wizNavButton("Back", false, new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                if (wizardStep > 0) showWizardStep(wizardStep - 1);
            }
        });
        nav.addView(wizBackBtn, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        wizLaterBtn = new TextView(this);
        wizLaterBtn.setText("Set up later");
        wizLaterBtn.setTextSize(13.5f);
        wizLaterBtn.setTextColor(Th.dim);
        wizLaterBtn.setGravity(android.view.Gravity.CENTER);
        wizLaterBtn.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                prefs.edit().putBoolean("setup_checklist_dismissed", true)
                        .remove("wizard_resume_step").apply();
                log("Setup put away — the full checklist lives"
                        + " under Settings, SETUP & SYSTEM.");
                closeWizard();
            }
        });
        pressFeedback(wizLaterBtn);
        nav.addView(wizLaterBtn, new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f));
        wizNextBtn = wizNavButton("Next", true, new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                if (wizardStep >= WIZ_DONE) {
                    closeWizard();
                } else {
                    // wizard-setup-pass: Finish is the completion
                    // point — it sets the setup latch BEFORE the
                    // done screen shows, so the guide cannot
                    // reopen on the next launch.
                    if (wizardStep + 1 == WIZ_DONE) completeWizardSetup();
                    showWizardStep(wizardStep + 1);
                }
            }
        });
        nav.addView(wizNextBtn, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        col.addView(nav);
        windowRoot.addView(wizardRoot,
                new android.widget.FrameLayout.LayoutParams(
                        LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
    }

    TextView wizNavButton(String label, boolean primary,
            android.view.View.OnClickListener click) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(15);
        t.setGravity(android.view.Gravity.CENTER);
        t.setMinWidth(dp(96));
        t.setMinHeight(dp(50));
        t.setPadding(dp(18), 0, dp(18), 0);
        if (primary) {
            t.setBackground(stripBg(Th.hero, Th.hero, 12));
            t.setTextColor(0xFFFFFFFF);
        } else {
            t.setBackground(stripBg(0x14FFFFFF, 0x26FFFFFF, 12));
            t.setTextColor(Th.text);
        }
        t.setOnClickListener(click);
        pressFeedback(t);
        return t;
    }

    TextView wizOption(String label, boolean selected,
            android.view.View.OnClickListener click) {
        TextView t = new TextView(this);
        t.setText(selected ? label + " — current" : label);
        t.setTextSize(15);
        t.setGravity(android.view.Gravity.CENTER_VERTICAL);
        t.setMinHeight(dp(52));
        t.setPadding(dp(14), dp(6), dp(14), dp(6));
        t.setBackground(stripBg(selected ? Th.hero : 0x14FFFFFF,
                selected ? Th.hero : 0x26FFFFFF, 12));
        t.setTextColor(selected ? 0xFFFFFFFF : Th.text);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        t.setLayoutParams(lp);
        t.setOnClickListener(click);
        pressFeedback(t);
        return t;
    }

    // v1.0.2 (Palette's app-wide insets ruling, field finding
    // #2): no control and no resting content renders under the
    // system bar. Each surface keeps its designed bottom padding
    // as the base and adds the navigation-bar inset on top — the
    // inset itself carries the difference between the button and
    // gesture configurations, and absorbs display scaling.
    // Applied by direct read at show time (onResume / wizard
    // open): the first listener-based pass never moved the
    // wizard footer on the rig (v1.0.2's first build) — insets
    // dispatch does not reach these views in this window, so the
    // value is read from the decor view when the surface shows.
    int lastNavInset = -1;

    int navBarInsetNow() {
        android.view.WindowInsets wi =
                getWindow().getDecorView().getRootWindowInsets();
        int nav = 0;
        if (wi != null) {
            nav = android.os.Build.VERSION.SDK_INT >= 30
                    ? wi.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
                    : wi.getSystemWindowInsetBottom();
        }
        if (nav <= 0) {
            // Measured on the S20 rig (2026-11-21): this window's
            // flags (LAYOUT_INSET_DECOR family) make the root
            // insets report 0 for the nav bar even with a button
            // bar present. The system dimen carries the current
            // configuration's bar height — fall back to it.
            int id = getResources().getIdentifier(
                    "navigation_bar_height", "dimen", "android");
            if (id > 0) nav = getResources().getDimensionPixelSize(id);
        }
        return nav;
    }

    void applyNavBarPadding(android.view.View v, int baseDp) {
        if (v == null) return;
        int nav = navBarInsetNow();
        int target = dp(baseDp) + nav;
        if (v.getPaddingBottom() != target) {
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(),
                    v.getPaddingRight(), target);
        }
        if (nav != lastNavInset) {
            lastNavInset = nav;
            log("Insets: navigation bar bottom = " + nav
                    + " px — clearances applied.");
        }
    }

    void applyAllNavBarPaddings() {
        applyNavBarPadding(mainRoot, 15);
        applyNavBarPadding(settingsBox, 8);
        applyNavBarPadding(wizCol, 24);
    }

    // wizard-setup-pass: step numbers. Token, pairing and the
    // link are three steps now (was one), so the rest moved up
    // by two; the done screen is WIZ_DONE, Finish sits before it.
    static final int WIZ_TOKEN = 1;
    static final int WIZ_PAIR = 2;
    static final int WIZ_CONNECT = 3;
    static final int WIZ_DONE = 12;

    /** wizard-setup-pass (the wizard-reopens defect): the
     *  setup_established latch used to be written once, at the
     *  first launch of a version, from token presence — and never
     *  by the wizard. A fresh install latched false, so a
     *  completed wizard reopened on every launch (the opener's
     *  checklist gate reads the link as down at onCreate).
     *  Completing the wizard now sets it. "Set up later" keeps
     *  its own flag (setup_checklist_dismissed), untouched. */
    void completeWizardSetup() {
        android.content.SharedPreferences.Editor ed = prefs.edit()
                .putBoolean("setup_established", true)
                .remove("wizard_resume_step");
        // Review pass W1: a finished setup also keeps the link up
        // (reconnect retries after a drop), unless the tester has
        // already set the toggle themselves.
        if (!prefs.contains("auto_connect")) ed.putBoolean("auto_connect", true);
        ed.apply();
        log("Setup finished — the setup guide won't open again;"
                + " the full checklist lives under Settings,"
                + " SETUP & SYSTEM.");
    }

    // wizard-setup-pass (confirm at point of action): the step
    // whose action was last tapped, so the step's state line can
    // report the outcome in place — including a tap that changed
    // nothing — instead of only in the log. Cleared on a step change.
    int wizActedStep = -1;
    boolean wizPairNeededPerm = false;
    boolean wizPairWindowSeen = false;
    long wizPairTapMs = 0;
    boolean wizConnectAsked = false;
    String wizEngineAtTap = "";
    EditText wizTokenField;
    final Runnable wizPoll = new Runnable() {
        @Override public void run() { refreshWizard(); }
    };

    void openWizard(int step) {
        if (wizardRoot == null) return;
        wizardShown = true;
        wizardRoot.setVisibility(android.view.View.VISIBLE);
        // v1.0.2: clearances land once the wizard is attached and
        // the decor's insets are readable.
        wizardRoot.post(new Runnable() {
            @Override public void run() { applyAllNavBarPaddings(); }
        });
        showWizardStep(step);
    }

    void closeWizard() {
        // v1.0.2 (field finding #3): leaving the wizard ends any
        // in-progress recording, discarded (see showWizardStep).
        if (recording) stopRecordingDiscard("wizard closed mid-recording");
        ui.removeCallbacks(wizPoll);
        wizardShown = false;
        prefs.edit().remove("wizard_resume_step").apply();
        if (wizardRoot != null) {
            wizardRoot.setVisibility(android.view.View.GONE);
        }
    }

    void refreshWizard() {
        if (wizardShown && wizardRoot != null
                && wizardRoot.getVisibility() == android.view.View.VISIBLE) {
            showWizardStep(wizardStep);
        }
    }

    void wizAction(String label, final android.view.View.OnClickListener click) {
        // wizard-setup-pass: every wizard action records that it
        // was tapped, so its step reports the outcome in place.
        wizContent.addView(wizOption(label, false,
                new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                wizActedStep = wizardStep;
                click.onClick(v);
            }
        }));
    }

    /** A secondary line of plain text inside a step's content. */
    TextView wizNote(String text, int topDp) {
        TextView t = new TextView(this);
        t.setTextSize(13.5f);
        t.setTextColor(0xFF9AA3B5);
        if (fontText != null) t.setTypeface(fontText);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(topDp), 0, 0);
        t.setLayoutParams(lp);
        t.setText(text);
        wizContent.addView(t);
        return t;
    }

    boolean btPairPermsOk() {
        if (android.os.Build.VERSION.SDK_INT < 31) return true;
        return checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(android.Manifest.permission.BLUETOOTH_ADVERTISE)
                == PackageManager.PERMISSION_GRANTED;
    }

    boolean btOn() {
        try {
            android.bluetooth.BluetoothManager bm = (android.bluetooth.BluetoothManager)
                    getSystemService(Context.BLUETOOTH_SERVICE);
            android.bluetooth.BluetoothAdapter a = bm != null ? bm.getAdapter() : null;
            return a != null && a.isEnabled();
        } catch (Exception e) { return false; }
    }

    void showWizardStep(int step) {
        // v1.0.2 (field finding #3): a step CHANGE ends any
        // in-progress recording, discarded — a key-up lost across
        // the transition latched one for the full 55 s cap on
        // 2026-11-21. Same-step refreshes (refreshWizard) do not
        // trip this.
        if (step != wizardStep && recording) {
            stopRecordingDiscard("wizard step changed mid-recording");
        }
        if (step != wizardStep) {
            wizActedStep = -1;
            // Audit fix #10 (v1.0.3): the resume point follows
            // EVERY step change, not only the theme step — an
            // app kill mid-guide reopens where the tester left
            // off. A clean close still clears it (closeWizard),
            // and completion clears it (completeWizardSetup).
            prefs.edit().putInt("wizard_resume_step", step).apply();
        }
        ui.removeCallbacks(wizPoll);
        boolean poll = false;
        wizardStep = step;
        final boolean acted = wizActedStep == step;
        wizContent.removeAllViews();
        wizBackBtn.setVisibility(step == 0 || step == WIZ_DONE
                ? android.view.View.GONE : android.view.View.VISIBLE);
        wizLaterBtn.setVisibility(step == WIZ_DONE
                ? android.view.View.GONE : android.view.View.VISIBLE);
        wizNextBtn.setText(step == WIZ_DONE ? "Start using the walkie"
                : step == WIZ_DONE - 1 ? "Finish" : "Next");
        String tok = prefs.getString("sdk_token", "");
        boolean hasToken = tok != null && !tok.trim().isEmpty();
        boolean paired = !prefs.getString("pairing_record", "").isEmpty();
        switch (step) {
            case 0: {
                wizTitle.setText("Make it yours");
                wizBody.setText("Pick a colour theme. This is an"
                        + " offer, not a test — you can change it"
                        + " any time in Settings.");
                wizState.setText("");
                if (!BuildFlag.PERSONAL) {
                    // The pre-pairing disclosure (Lex's
                    // condition; short form drafted by Echo,
                    // delta spec Addendum 2) rides the wizard's
                    // opening step — the one surface every fresh
                    // installer passes before pairing.
                    TextView disc = new TextView(this);
                    disc.setTextSize(13);
                    disc.setTextColor(0xFF9AA3B5);
                    if (fontText != null) disc.setTypeface(fontText);
                    LinearLayout.LayoutParams dLp =
                            new LinearLayout.LayoutParams(
                                    LayoutParams.MATCH_PARENT,
                                    LayoutParams.WRAP_CONTENT);
                    dLp.setMargins(0, dp(18), 0, 0);
                    disc.setLayoutParams(dLp);
                    disc.setText("Before you pair: this app is an"
                            + " independent project — it isn't made"
                            + " or endorsed by Meta. It connects to"
                            + " your own Muse with your own"
                            + " sign-in; no access token is built"
                            + " into the app, and nothing you say"
                            + " goes anywhere except to your Muse."
                            + " It works through Muse's gadget"
                            + " pairing, which Meta controls and"
                            + " could change or withdraw — if that"
                            + " happened, the app would stop"
                            + " working. The setup guide walks"
                            + " through each step before you pair.");
                    wizContent.addView(disc);
                }
                for (int i = 0; i < Th.NAMES.length; i++) {
                    final int w = i;
                    wizContent.addView(wizOption(Th.NAMES[i], i == Th.idx,
                            new android.view.View.OnClickListener() {
                        @Override public void onClick(android.view.View v) {
                            prefs.edit().putString("app_theme", Th.NAMES[w])
                                    .putInt("wizard_resume_step", 0).apply();
                            WalkieWidget.refresh(MainActivity.this);
                            recreate();
                        }
                    }));
                }
                break;
            }
            case WIZ_TOKEN: {
                // wizard-setup-pass: the token is entered and
                // saved HERE, in the wizard — it used to close
                // the wizard and drop the tester into Settings,
                // with no way back to the guide. The wizard's
                // field feeds the Settings field and presses its
                // Save row, so the two can never drift apart.
                wizTitle.setText("Your Muse token");
                wizBody.setText("The walkie talks to your own"
                        + " Muse, on your own account — nothing"
                        + " is shared with anyone else's."
                        + (BuildFlag.PERSONAL ? ""
                            : " Your token comes from"
                            + " gadgets.muse.ai and stays on this"
                            + " phone.")
                        + " Paste it below and tap Save token.");
                if (wizTokenField == null) {
                    wizTokenField = new EditText(this);
                    wizTokenField.setSingleLine(true);
                    wizTokenField.setText(tok == null ? "" : tok);
                    wizTokenField.setHint("mgst_…");
                    wizTokenField.setTextColor(Th.text);
                    wizTokenField.setHintTextColor(0xFF9AA3B5);
                    wizTokenField.setTextSize(15);
                    if (fontText != null) wizTokenField.setTypeface(fontText);
                    wizTokenField.setBackground(stripBg(0x14FFFFFF, 0x26FFFFFF, 12));
                    wizTokenField.setPadding(dp(14), dp(12), dp(14), dp(12));
                    wizTokenField.addTextChangedListener(new android.text.TextWatcher() {
                        @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                        @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                        @Override public void afterTextChanged(android.text.Editable s) {
                            if (wizardStep != WIZ_TOKEN) return;
                            String saved = prefs.getString("sdk_token", "");
                            if (!s.toString().trim().equals(saved == null ? "" : saved.trim())) {
                                wizState.setText("Not saved yet — tap Save token.");
                            }
                        }
                    });
                }
                if (wizTokenField.getParent() != null) {
                    ((android.view.ViewGroup) wizTokenField.getParent())
                            .removeView(wizTokenField);
                }
                wizContent.addView(wizTokenField);
                String typed = wizTokenField.getText().toString().trim();
                String savedTok = tok == null ? "" : tok.trim();
                if (acted) {
                    wizState.setText(hasToken
                            ? "Token saved (" + savedTok.length()
                                    + " characters). Next: pairing."
                            : "Token cleared — nothing is saved.");
                } else if (!typed.equals(savedTok)) {
                    wizState.setText("Not saved yet — tap Save token.");
                } else {
                    wizState.setText(hasToken ? "Token saved" : "No token yet");
                }
                wizAction("Save token", new android.view.View.OnClickListener() {
                    @Override public void onClick(android.view.View v) {
                        if (tokenField != null) {
                            tokenField.setText(wizTokenField.getText().toString());
                        }
                        if (rowSaveToken != null) rowSaveToken.box.performClick();
                        showWizardStep(WIZ_TOKEN);
                    }
                });
                break;
            }
            case WIZ_PAIR: {
                // wizard-setup-pass (pairing honesty): the second-
                // device requirement is said plainly, up front,
                // before the tester reaches the pairing wall.
                wizTitle.setText("Pair with your Muse");
                wizBody.setText("Pairing needs a SECOND device."
                        + " Have another phone or an Android tablet"
                        + " ready, with the Muse app installed and"
                        + " signed in as you — your own Muse"
                        + " account. This phone can't pair with"
                        + " itself.");
                wizNote("How it works: tap Start pairing. For 3"
                        + " minutes this phone shows up as a gadget"
                        + " named " + bleName + ". On the second"
                        + " device, open the Muse app, add a"
                        + " device, pick " + bleName + " and"
                        + " accept. Pairing pop-ups on this phone"
                        + " during the window are expected.", 4);
                wizNote("No second device right now? Tap Set up"
                        + " later — you can pair any time under"
                        + " Settings, SETUP & SYSTEM — the Setup"
                        + " checklist's Pair row.", 10);
                if (advertising) wizPairWindowSeen = true;
                if (paired && !advertising) {
                    wizState.setText("Paired ✓");
                } else if (!hasToken) {
                    wizState.setText("Save your token first — go"
                            + " Back one step.");
                } else if (advertising) {
                    wizState.setText("Pairing window open — on your"
                            + " second device, add " + bleName
                            + " in the Muse app now.");
                    poll = true;
                } else if (acted && wizPairNeededPerm && btPairPermsOk()) {
                    wizState.setText("Nearby devices allowed — tap"
                            + " Start pairing again.");
                } else if (acted && !btPairPermsOk()) {
                    wizState.setText("Allow Nearby devices when"
                            + " Android asks, then tap Start pairing"
                            + " again.");
                } else if (acted && !btOn()) {
                    wizState.setText("Bluetooth is off — turn it on,"
                            + " then tap Start pairing again.");
                } else if (acted && wizPairWindowSeen) {
                    wizState.setText("The 3-minute window closed"
                            + " with nothing paired — tap Start"
                            + " pairing to open it again.");
                } else if (acted && System.currentTimeMillis()
                        - wizPairTapMs < 3000) {
                    // Advertising starts asynchronously; give the
                    // callback a moment before calling it a miss.
                    wizState.setText("Starting…");
                    poll = true;
                } else if (acted) {
                    wizState.setText("Pairing didn't start — tap"
                            + " Start pairing again. The app's log"
                            + " (Settings) has the reason.");
                } else {
                    wizState.setText("Not paired yet");
                }
                if (hasToken && !advertising && !paired) {
                    wizAction("Start pairing (3-minute window)",
                            new android.view.View.OnClickListener() {
                        @Override public void onClick(android.view.View v) {
                            wizPairNeededPerm = !btPairPermsOk();
                            wizPairWindowSeen = false;
                            wizPairTapMs = System.currentTimeMillis();
                            if (rowRepair != null) rowRepair.box.performClick();
                            showWizardStep(WIZ_PAIR);
                        }
                    });
                }
                if (paired && !advertising) {
                    // A pairing record is not proof the server
                    // still honours it — the Connect step tests it.
                    wizNote("Next, the link test shows whether the"
                            + " pairing works.", 10);
                }
                break;
            }
            case WIZ_CONNECT: {
                wizTitle.setText("Connect to your Muse");
                wizBody.setText("This tests the link end to end:"
                        + " the walkie signs in with the pairing"
                        + " and reaches your Muse.");
                boolean connecting = linkClient != null && !linkConnected;
                if (!paired) {
                    wizState.setText("Not paired yet — go Back one"
                            + " step and pair first.");
                } else if (linkConnected) {
                    wizState.setText(acted ? "Connected ✓ — the link"
                            + " works." : "Connected");
                } else if (connecting) {
                    wizState.setText("Connecting…");
                    poll = true;
                } else if (acted && !wizConnectAsked) {
                    wizState.setText("Disconnected");
                } else if (acted) {
                    wizState.setText("Couldn't connect. Check this"
                            + " phone's internet and tap Connect"
                            + " again; if it keeps failing, pair"
                            + " again (Back).");
                } else {
                    wizState.setText("Not connected");
                }
                if (paired) {
                    wizAction(linkConnected || connecting ? "Disconnect"
                            : "Connect",
                            new android.view.View.OnClickListener() {
                        @Override public void onClick(android.view.View v) {
                            wizConnectAsked = linkClient == null;
                            toggleLink();
                            showWizardStep(WIZ_CONNECT);
                        }
                    });
                }
                break;
            }
            case 4: {
                boolean ok = checkSelfPermission(
                        android.Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED;
                wizTitle.setText("Microphone");
                wizBody.setText("The walkie records your voice"
                        + " notes with the microphone — only while"
                        + " you hold to talk.");
                wizState.setText(ok ? (acted ? "Allowed ✓" : "Allowed")
                        : acted ? "Still not allowed. If Android"
                                + " didn't ask, allow the microphone"
                                + " in this app's App info,"
                                + " Permissions."
                        : "Not allowed yet");
                if (!ok) {
                    wizAction("Allow the microphone",
                            new android.view.View.OnClickListener() {
                        @Override public void onClick(android.view.View v) {
                            rowCheckMic.box.performClick();
                        }
                    });
                }
                break;
            }
            case 5: {
                boolean ok = keyServiceEnabled();
                wizTitle.setText("Volume keys");
                wizBody.setText("With the key service on, Volume"
                        + " Down is talk and Volume Up repeats the"
                        + " last reply — from any app, screen off"
                        + " included. Turn on “"
                        + BuildFlag.APP_NAME
                        + " keys” on the next"
                        + " screen.");
                wizState.setText(ok ? (acted ? "Keys are on ✓" : "Keys are on")
                        : acted ? "Keys are still off — turn on “"
                                + BuildFlag.APP_NAME + " keys”"
                                + " under Installed apps."
                        : "Keys are off");
                if (!ok) {
                    wizAction("Open Accessibility settings",
                            new android.view.View.OnClickListener() {
                        @Override public void onClick(android.view.View v) {
                            rowCheckKeys.box.performClick();
                        }
                    });
                }
                break;
            }
            case 6: {
                // v2.17 (Stuart): battery and notifications are
                // ONE permissions step, not two screens.
                boolean battOk = false;
                try {
                    android.os.PowerManager pm = (android.os.PowerManager)
                            getSystemService(Context.POWER_SERVICE);
                    battOk = pm != null && pm.isIgnoringBatteryOptimizations(
                            getPackageName());
                } catch (Exception e) { /* not exempt */ }
                boolean notifOk = android.os.Build.VERSION.SDK_INT < 33
                        || checkSelfPermission(
                                android.Manifest.permission.POST_NOTIFICATIONS)
                                == PackageManager.PERMISSION_GRANTED;
                wizTitle.setText("Permissions");
                wizBody.setText("Two permissions, one screen."
                        + " Battery keeps the link alive — Android"
                        + " puts apps to sleep, and a sleeping"
                        + " walkie misses replies; the"
                        + " never-sleeping list and a Recents pin"
                        + " help too. Notifications carry the"
                        + " small keys-live status.");
                wizState.setText(acted ? (battOk && notifOk
                        ? "Both allowed ✓"
                        : "Still open: " + (!battOk ? "battery" : "")
                                + (!battOk && !notifOk ? " and " : "")
                                + (!notifOk ? "notifications" : "") + ".")
                        : "");
                TextView bLab = new TextView(this);
                bLab.setTextSize(14);
                bLab.setTextColor(Th.accent);
                bLab.setText("Battery — " + (battOk
                        ? "allowed to run" : "Android may put it to sleep"));
                wizContent.addView(bLab);
                if (!battOk) {
                    wizAction("Allow background running",
                            new android.view.View.OnClickListener() {
                        @Override public void onClick(android.view.View v) {
                            rowCheckBattery.box.performClick();
                        }
                    });
                }
                TextView nLab = new TextView(this);
                nLab.setTextSize(14);
                nLab.setTextColor(Th.accent);
                LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(
                        LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
                nLp.setMargins(0, dp(16), 0, 0);
                nLab.setLayoutParams(nLp);
                nLab.setText("Notifications — " + (notifOk
                        ? "allowed" : "not allowed yet"));
                wizContent.addView(nLab);
                if (!notifOk) {
                    wizAction("Allow notifications",
                            new android.view.View.OnClickListener() {
                        @Override public void onClick(android.view.View v) {
                            rowCheckNotif.box.performClick();
                        }
                    });
                }
                break;
            }
            case 7: {
                boolean ok = false;
                try {
                    int[] ids = android.appwidget.AppWidgetManager
                            .getInstance(this).getAppWidgetIds(
                                    new android.content.ComponentName(
                                            this, WalkieWidget.class));
                    ok = ids != null && ids.length > 0;
                } catch (Exception e) { /* no widget */ }
                wizTitle.setText("Home-screen widget");
                wizBody.setText("The widget puts Talk, Repeat and"
                        + " the speech mode on your home screen,"
                        + " and shows the walkie's state.");
                wizState.setText(ok ? (acted ? "Widget added ✓" : "Widget added")
                        : acted ? "Not added yet — confirm the"
                                + " launcher's prompt. No prompt?"
                                + " Long-press the home screen,"
                                + " choose Widgets, and add "
                                + BuildFlag.APP_NAME + "."
                        : "Not added yet");
                if (!ok) {
                    wizAction("Add the widget",
                            new android.view.View.OnClickListener() {
                        @Override public void onClick(android.view.View v) {
                            rowCheckWidget.box.performClick();
                            showWizardStep(7);
                        }
                    });
                }
                break;
            }
            case 8: {
                String eng = effectiveEngine();
                wizTitle.setText("Speech engine");
                wizBody.setText("Any engine works. The setup this"
                        + " app is tuned with is Marmalade with the"
                        + " Kokoro voice pack — the Heart voice is"
                        + " the recommended start.");
                String engName = eng == null || eng.isEmpty()
                        ? "system default" : eng;
                wizState.setText(!wizEngineError.isEmpty()
                        ? wizEngineError
                        : (acted && !engName.equals(wizEngineAtTap)
                                ? "Saved: " : "Current: ") + engName);
                final String engNow = engName;
                wizAction("Choose the speech engine",
                        new android.view.View.OnClickListener() {
                    @Override public void onClick(android.view.View v) {
                        wizEngineAtTap = engNow;
                        showEnginePicker();
                    }
                });
                break;
            }
            case 9: {
                final boolean on = prefs.getBoolean("speaker_override", false);
                final boolean seen = prefs.getBoolean("route_q_speaker_seen", false);
                wizTitle.setText("Hear replies on the speaker?");
                wizBody.setText("Replies normally speak only into"
                        + " headphones or a car — never out loud in"
                        + " a room. If you're mostly somewhere"
                        + " private, the speaker can speak too.");
                wizState.setText(seen ? "Saved: " + (on
                        ? "replies read on the speaker"
                        : "headphones or car only") : "");
                wizContent.addView(wizOption("Yes — read on the speaker",
                        on, new android.view.View.OnClickListener() {
                    @Override public void onClick(android.view.View v) {
                        prefs.edit().putBoolean("speaker_override", true)
                                .putBoolean("route_q_speaker_seen", true).apply();
                        refreshSpeakerOverrideButton();
                        showWizardStep(9);
                    }
                }));
                wizContent.addView(wizOption("No — headphones or car only",
                        !on, new android.view.View.OnClickListener() {
                    @Override public void onClick(android.view.View v) {
                        prefs.edit().putBoolean("speaker_override", false)
                                .putBoolean("route_q_speaker_seen", true).apply();
                        refreshSpeakerOverrideButton();
                        showWizardStep(9);
                    }
                }));
                break;
            }
            case 10: {
                final boolean on = prefs.getBoolean("route_headphones_speak", true);
                final boolean seen = prefs.getBoolean("route_q_headphones_seen", false);
                wizTitle.setText("Hear replies in headphones?");
                wizBody.setText("When headphones connect, replies"
                        + " can read themselves aloud into them."
                        + " If you wear headphones for music and"
                        + " don't want replies over it, say no —"
                        + " the car still counts either way.");
                wizState.setText(seen ? "Saved: " + (on
                        ? "replies read into headphones"
                        : "headphones kept for music") : "");
                wizContent.addView(wizOption("Yes — read into headphones",
                        on, new android.view.View.OnClickListener() {
                    @Override public void onClick(android.view.View v) {
                        prefs.edit().putBoolean("route_headphones_speak", true)
                                .putBoolean("route_q_headphones_seen", true).apply();
                        showWizardStep(10);
                    }
                }));
                wizContent.addView(wizOption("No — keep headphones for music",
                        !on, new android.view.View.OnClickListener() {
                    @Override public void onClick(android.view.View v) {
                        prefs.edit().putBoolean("route_headphones_speak", false)
                                .putBoolean("route_q_headphones_seen", true).apply();
                        showWizardStep(10);
                    }
                }));
                break;
            }
            case 11: {
                boolean ok = keyServiceEnabled();
                wizTitle.setText("Test the volume keys");
                wizBody.setText("Press Volume Up — you should"
                        + " hear the last reply repeated. Volume"
                        + " Down is talk: hold it, speak, let go"
                        + " to send.");
                wizState.setText(ok ? "Keys are on — try them"
                        : acted ? "Keys are still off — turn on “"
                                + BuildFlag.APP_NAME + " keys”"
                                + " under Installed apps."
                        : "Keys are off");
                if (!ok) {
                    wizAction("Open Accessibility settings",
                            new android.view.View.OnClickListener() {
                        @Override public void onClick(android.view.View v) {
                            rowCheckTest.box.performClick();
                        }
                    });
                }
                break;
            }
            default: {
                // wizard-setup-pass: the done screen says only what
                // is true — "set up" when the link works, otherwise
                // "finished" plus what is still open — and confirms
                // the latch in place (set by Finish).
                wizTitle.setText(linkConnected ? "You're set up"
                        : "Setup finished");
                wizBody.setText("Hold anywhere on the main screen"
                        + " — or hold Volume Down anywhere — and"
                        + " talk. The full checklist lives under"
                        + " Settings, in SETUP & SYSTEM, if"
                        + " anything ever needs redoing.");
                String open = !hasToken ? "your token and pairing"
                        : !paired ? "pairing (needs your second device)"
                        : !linkConnected ? "the link isn't connected yet"
                        : "";
                wizState.setText("Saved — this guide won't open on"
                        + " its own again."
                        + (open.isEmpty() ? ""
                            : " Still open: " + open + " — under"
                            + " Settings, SETUP & SYSTEM."));
                break;
            }
        }
        if (poll && wizardShown) ui.postDelayed(wizPoll, 1000);
    }

    void refreshChecklist() {
        if (rowCheckPair != null) {
            boolean paired = !prefs.getString("pairing_record", "").isEmpty();
            rowCheckPair.state.setText(paired ? "Paired" : "Tap to pair ›");
            rowCheckPair.state.setTextColor(paired ? Th.accent : 0xFF9AA3B5);
            rowCheckPair.label.setTextColor(paired ? Th.text : 0xFF9AA3B5);
        }
        if (rowCheckConn != null) {
            rowCheckConn.state.setText(linkConnected ? "Connected" : "Tap to connect ›");
            rowCheckConn.state.setTextColor(linkConnected ? Th.accent : 0xFF9AA3B5);
            rowCheckConn.label.setTextColor(linkConnected ? Th.text : 0xFF9AA3B5);
        }
        if (rowCheckMic != null) {
            boolean ok = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
            rowCheckMic.state.setText(ok ? "Granted" : "Tap to allow ›");
            rowCheckMic.state.setTextColor(ok ? Th.accent : 0xFF9AA3B5);
        }
        if (rowCheckKeys != null) {
            boolean ok = keyServiceEnabled();
            rowCheckKeys.state.setText(ok ? "ON" : "Tap to open ›");
            rowCheckKeys.state.setTextColor(ok ? Th.accent : 0xFF9AA3B5);
            rowCheckKeys.label.setTextColor(ok ? Th.text : 0xFF9AA3B5);
        }
        if (rowCheckBattery != null) {
            boolean ok = false;
            try {
                android.os.PowerManager pm = (android.os.PowerManager)
                        getSystemService(Context.POWER_SERVICE);
                ok = pm != null
                        && pm.isIgnoringBatteryOptimizations(getPackageName());
            } catch (Exception e) { /* state stays Tap */ }
            rowCheckBattery.state.setText(ok ? "Exempt" : "Tap to exempt ›");
            rowCheckBattery.state.setTextColor(ok ? Th.accent : 0xFF9AA3B5);
        }
        if (rowCheckNotif != null) {
            boolean ok = android.os.Build.VERSION.SDK_INT < 33
                    || checkSelfPermission(
                            android.Manifest.permission.POST_NOTIFICATIONS)
                            == PackageManager.PERMISSION_GRANTED;
            rowCheckNotif.state.setText(ok ? "Granted" : "Tap to open ›");
            rowCheckNotif.state.setTextColor(ok ? Th.accent : 0xFF9AA3B5);
        }
        if (rowCheckWidget != null) {
            boolean ok = false;
            try {
                int[] ids = android.appwidget.AppWidgetManager.getInstance(this)
                        .getAppWidgetIds(new android.content.ComponentName(
                                this, WalkieWidget.class));
                ok = ids != null && ids.length > 0;
            } catch (Exception e) { /* state stays Tap */ }
            rowCheckWidget.state.setText(ok ? "Added" : "Tap to add ›");
            rowCheckWidget.state.setTextColor(ok ? Th.accent : 0xFF9AA3B5);
        }
        if (rowCheckEngine != null) {
            String chosen = prefs.getString("tts_engine", "");
            rowCheckEngine.state.setText((chosen == null || chosen.isEmpty()
                    ? "System default" : chosen) + " ›");
        }
        if (rowCheckSpeaker != null) {
            boolean on = prefs.getBoolean("speaker_override", false);
            rowCheckSpeaker.state.setText(on ? "ON" : "Off");
            rowCheckSpeaker.state.setTextColor(on ? Th.accent : 0xFF9AA3B5);
        }
        if (rowCheckHeadphones != null) {
            boolean on = prefs.getBoolean("route_headphones_speak", true);
            rowCheckHeadphones.state.setText(on ? "ON" : "Off");
            rowCheckHeadphones.state.setTextColor(on ? Th.accent : 0xFF9AA3B5);
        }
        if (rowCheckTest != null) {
            rowCheckTest.state.setText("Try Vol Up ›");
        }
        // v2.14: the stepper's step — the first functional step
        // not yet done. (Engine is a recommendation, not a gate;
        // the key test completes when the keys are on.)
        boolean micOk = checkSelfPermission(
                android.Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        boolean battOk = false;
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    getSystemService(Context.POWER_SERVICE);
            battOk = pm != null
                    && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) { /* not exempt */ }
        boolean notifOk = android.os.Build.VERSION.SDK_INT < 33
                || checkSelfPermission(
                        android.Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED;
        boolean widOk = false;
        try {
            int[] wids = android.appwidget.AppWidgetManager.getInstance(this)
                    .getAppWidgetIds(new android.content.ComponentName(
                            this, WalkieWidget.class));
            widOk = wids != null && wids.length > 0;
        } catch (Exception e) { /* no widget */ }
        boolean[] gating = new boolean[]{ linkConnected, micOk,
                keyServiceEnabled(), battOk, notifOk, widOk,
                keyServiceEnabled() };
        int step = -1;
        for (int i = 0; i < gating.length; i++) {
            if (!gating[i]) { step = i; break; }
        }
        lastCheckStep = step;
        placeChecklist();
    }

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
                    .setTitle(BuildFlag.PERSONAL
                            ? "Media volume — " + agentName() + "'s voice plays on this stream"
                            : "Media volume — the voice plays on this stream")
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
            rowLog.state.setTextColor(logShown ? Th.accent : 0xFF9AA3B5);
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

    /** Vol Up: replay the agent's last spoken reply (server MP3 if there was one, else its text). */
    void repeatLastReply() {
        final String mp3 = lastReplyMp3Path;
        if (mp3 != null && new java.io.File(mp3).exists()) {
            log("🔁 Repeating " + agentName() + "'s last reply (audio)…");
            playMp3(mp3);
            return;
        }
        final String text = lastReplyText;
        if (text != null && !text.trim().isEmpty()) {
            log("🔁 Repeating " + agentName() + "'s last reply…");
            speakLocal(text);
            return;
        }
        log("Nothing to repeat yet — no reply has been spoken.");
        // Addendum 10 (v1.0.3): the outcome shows where the
        // user is standing (the main screen's status line),
        // not only in the console log.
        setStatus("Nothing to repeat yet");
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
                if (text.length() > 3000) {
                    log("Reply capped at 3000 chars for speech; full text in chat.");
                }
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
        // v1.0.2: nav-bar clearances (see applyNavBarPadding).
        applyAllNavBarPaddings();
        // Field fix (2026-11-21): retry the monitor start —
        // startBtMonitor gates on the Nearby devices grant, so
        // this is a no-op until the grant lands (wizard,
        // Settings, or a pairing flow), then starts it.
        if (prefs != null
                && prefs.getBoolean(MonitorService.KEY_MONITORING, true)) {
            startBtMonitor();
        }
        registerAnnounceReceiver();
        drainAnnouncements();
        refreshVolumeButton();
        refreshKeyStateButton();
        refreshChecklist();
        refreshWizard();
        // v2.20: the widget can change the mode and the speaker
        // override while the app is away (ModeReceiver /
        // SpeakerReceiver write the same prefs). Re-read both
        // surfaces on resume so the in-app controls can never
        // show a state the widget already moved past.
        refreshModeUi();
        refreshSpeakerOverrideButton();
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

    /** Sacrificial word spoken at the start of a spoken set on a
     * car connection (v1.42; scope narrowed v1.94) — tunable: if
     * "start" proves too short a sacrifice, lengthen it to a phrase
     * here. Real speech both triggers the car path's opening and
     * absorbs the clip, which silence never did (v1.40–v1.41).
     * v1.94 (Stuart, 2026-10-28): the sacrifice is CAR-ONLY — it
     * never fired on his car kit under the old AudioManager
     * on-checks, while earbuds took it needlessly on cold routes —
     * and the v1.92 silent settle beat after it is REMOVED, with
     * every other inserted silence: forced delays between
     * sentences made readouts impractical. Detection keys on the
     * outputs enumeration (carConnectionPresent), not the
     * on-checks that read false on the VW. */
    private static final String COLD_ROUTE_SACRIFICE = "start";

    /** v1.92: describe one audio device for the route log lines. */
    private static String audioDeviceLabel(android.media.AudioDeviceInfo d) {
        String t;
        switch (d.getType()) {
            case android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: t = "BT A2DP"; break;
            case android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO: t = "BT SCO"; break;
            case android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET: t = "wired headset"; break;
            case android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES: t = "wired headphones"; break;
            case android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: t = "speaker"; break;
            case android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: t = "earpiece"; break;
            case android.media.AudioDeviceInfo.TYPE_USB_HEADSET: t = "USB headset"; break;
            case android.media.AudioDeviceInfo.TYPE_USB_DEVICE: t = "USB device"; break;
            case android.media.AudioDeviceInfo.TYPE_HEARING_AID: t = "hearing aid"; break;
            default: t = "type " + d.getType(); break;
        }
        try {
            CharSequence n = d.getProductName();
            if (n != null && n.length() > 0) t += " (" + n + ")";
        } catch (Exception e) { /* label stands */ }
        return t;
    }

    private boolean routeWatchRegistered = false;

    /** v1.92: log audio-output changes as they happen. The
     * 2026-10-26 car dropouts left no trace because nothing recorded
     * the route itself; with this watch, the next dropout's moment
     * shows exactly which device vanished or arrived. Registered
     * lazily on the first speech call, which always precedes a
     * readout. */
    private void ensureRouteWatch() {
        if (routeWatchRegistered) return;
        routeWatchRegistered = true;
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            am.registerAudioDeviceCallback(
                    new android.media.AudioDeviceCallback() {
                        @Override public void onAudioDevicesAdded(
                                android.media.AudioDeviceInfo[] devices) {
                            for (android.media.AudioDeviceInfo d : devices) {
                                if (d.isSink()) log("Audio route + " + audioDeviceLabel(d));
                            }
                        }
                        @Override public void onAudioDevicesRemoved(
                                android.media.AudioDeviceInfo[] devices) {
                            for (android.media.AudioDeviceInfo d : devices) {
                                if (d.isSink()) log("Audio route − " + audioDeviceLabel(d));
                            }
                        }
                    }, null);
            log("Audio route watch on — output changes will be logged.");
        } catch (Exception e) {
            // Logging aid only; speech proceeds without it.
        }
    }

    /** v1.92: one-line snapshot of the current outputs, taken at
     * the start of each fresh readout so a later dropout can be
     * lined up against the route the readout began on. */
    private void logRouteSnapshot() {
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            android.media.AudioDeviceInfo[] outs =
                    am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS);
            StringBuilder sb = new StringBuilder("Audio outputs now:");
            for (android.media.AudioDeviceInfo d : outs) {
                if (d.isSink()) sb.append(' ').append(audioDeviceLabel(d)).append(';');
            }
            log(sb.toString());
        } catch (Exception e) { /* snapshot is best-effort */ }
    }

    /** v1.94: is a car connection among the current outputs?
     * Android Auto car mode, or a Bluetooth SCO sink in the device
     * enumeration. The enumeration is the evidence that works: on
     * Stuart's VW the SCO device sits in the outputs list while
     * isBluetoothScoOn() still reads false at speak-start
     * (2026-10-28 log), so the on-checks are deliberately NOT used. */
    private boolean carConnectionPresent() {
        if (SpeechFocus.carMode(this)) return true;
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            android.bluetooth.BluetoothAdapter adapter =
                    android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            android.media.AudioDeviceInfo[] outs =
                    am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS);
            for (android.media.AudioDeviceInfo d : outs) {
                if (!d.isSink() || d.getType()
                        != android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                    continue;
                }
                // v2.06 (car-classifier pack): classify the SCO sink
                // instead of treating every SCO sink as a car — the
                // Clip1 earbud presents as SCO and was paying the
                // sacrifice + reading as a car. HEADPHONE keeps
                // scanning; CAR_OR_SPEAKER answers true; UNKNOWN
                // keeps today's behaviour (true).
                SignalHelper.BtVerdict v =
                        SignalHelper.classifyAudioOutput(d, adapter);
                CharSequence n = d.getProductName();
                SignalHelper.noteVerdict(
                        "audio:" + d.getType() + ":" + d.getId(),
                        (n != null && n.length() > 0 ? n.toString() : "SCO device")
                                + " (SCO)", v);
                if (v == SignalHelper.BtVerdict.HEADPHONE) continue;
                return true;
            }
        } catch (Exception e) { /* classification is best-effort */ }
        return false;
    }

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
                                // Track playback so the mic drops the agent's own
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
                                                // v2.00: speech-end stamp for the intro silence reset.
                                                lastSpeechEndMs = System.currentTimeMillis();
                                                // v1.50: focus release is
                                                // anchored to completions.
                                                SpeechFocus.utteranceFinished(utteranceId);
                                                maybeDrainPhraseQueue();
                                            }
                                            @Override public void onError(String utteranceId) {
                                                // v1.37: synthesis failures were
                                                // invisible in the log; record them.
                                                log("Phone TTS playback error (utterance "
                                                        + utteranceId + ").");
                                                SpeechState.stop();
                                                lastSpeechEndMs = System.currentTimeMillis();
                                                SpeechFocus.utteranceFinished(utteranceId);
                                                maybeDrainPhraseQueue();
                                            }
                                            @Override public void onStop(String utteranceId,
                                                    boolean interrupted) {
                                                // v1.52: completion logging (see onDone).
                                                log("Utterance stopped: " + utteranceId
                                                        + (interrupted ? " (interrupted)" : ""));
                                                SpeechState.stop();
                                                lastSpeechEndMs = System.currentTimeMillis();
                                                SpeechFocus.utteranceFinished(utteranceId);
                                                maybeDrainPhraseQueue();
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
            // v1.92: route evidence — watch for output changes and
            // snapshot the outputs each fresh readout starts on.
            ensureRouteWatch();
            if (!wasWarm) logRouteSnapshot();
            // v1.36: hold audio focus so an idle BT sink wakes for the
            // head of the utterance instead of only its tail.
            SpeechFocus.hold(MainActivity.this);
            // v2.00: the speaking line names this utterance's
            // speaker, set where its per-chat profile applies.
            SpeechState.setSpeakerLabel(profile.speakerName);
            // v2.00: the intro decision — reply read-outs only
            // (firstOfSet, never the forced phrase path). The
            // intro is queued below as utterance zero of the set,
            // after any car sacrifice, in this speaker's profile,
            // and registered with SpeechFocus like any content.
            boolean wantIntro = false;
            String introText = null;
            if (firstOfSet && !force) {
                synchronized (introLock) {
                    long now = System.currentTimeMillis();
                    boolean changed = lastSpokenSession == null
                            || !lastSpokenSession.equals(profile.sessionKey);
                    boolean silent = lastSpeechEndMs > 0
                            && now - lastSpeechEndMs >= INTRO_SILENCE_MS;
                    if (changed || silent) {
                        wantIntro = true;
                        introText = profile.speakerName + " here";
                        log("Speaker intro: \"" + introText + "\" ("
                                + (changed ? "speaker change" : "silence reset") + ")");
                    }
                    lastSpokenSession = profile.sessionKey;
                }
            }
            // v1.94 (Stuart, 2026-10-28): the sacrifice survives ONLY
            // as a car-connection set start — "first" means the first
            // utterance of a spoken response (walkie turns via flush,
            // external/side replies via speakQueued's firstOfSet,
            // Repeat and phrases likewise); "over" is a trailer, not
            // a set start, so it never takes it. Every other route
            // and every later sentence speaks immediately, and no
            // silent beat is inserted anywhere anymore.
            boolean carConn = carConnectionPresent();
            if (!wasWarm) log("Route check: car connection "
                    + (carConn ? "DETECTED" : "not detected")
                    + ", firstOfSet=" + firstOfSet + ".");
            if (carConn && firstOfSet) {
                // The sacrifice mirrors the caller's flush flag so
                // queue semantics don't change; the content queues
                // directly behind it — no settle, no silence (v1.94).
                log("Speaking sacrifice word before content (car connection)…");
                applyProfile(profile);
                int firstFlag = flush
                        ? android.speech.tts.TextToSpeech.QUEUE_FLUSH
                        : android.speech.tts.TextToSpeech.QUEUE_ADD;
                // v1.50: unique utterance IDs + in-flight tracking,
                // so SpeechFocus holds until playback completes.
                String sacrificeId = "walkie-sacrifice-" + (++utteranceSeq);
                if (localTts.speak(COLD_ROUTE_SACRIFICE, firstFlag,
                        null, sacrificeId)
                        == android.speech.tts.TextToSpeech.SUCCESS) {
                    SpeechFocus.utteranceQueued(sacrificeId, flush, true);
                }
                // v2.00: the intro rides between the sacrifice and
                // the content — the design's queue order.
                if (wantIntro) {
                    String introId = "walkie-intro-" + (++utteranceSeq);
                    if (localTts.speak(introText,
                            android.speech.tts.TextToSpeech.QUEUE_ADD,
                            null, introId)
                            == android.speech.tts.TextToSpeech.SUCCESS) {
                        SpeechFocus.utteranceQueued(introId, false, false);
                    }
                }
                String replyId = "walkie-reply-" + (++utteranceSeq);
                if (localTts.speak(text,
                        android.speech.tts.TextToSpeech.QUEUE_ADD, null, replyId)
                        == android.speech.tts.TextToSpeech.SUCCESS) {
                    SpeechFocus.utteranceQueued(replyId, false, false);
                }
            } else {
                // Every other case: speak immediately — no inserted
                // silence on any route but the car, and never
                // between sentences (v1.94). The one v2.00 addition
                // is the speaker intro: when it fires it takes the
                // caller's queue flag as utterance zero of the set
                // and the content queues directly behind it.
                applyProfile(profile);
                if (wantIntro) {
                    String introId = "walkie-intro-" + (++utteranceSeq);
                    int introFlag = flush
                            ? android.speech.tts.TextToSpeech.QUEUE_FLUSH
                            : android.speech.tts.TextToSpeech.QUEUE_ADD;
                    if (localTts.speak(introText, introFlag, null, introId)
                            == android.speech.tts.TextToSpeech.SUCCESS) {
                        SpeechFocus.utteranceQueued(introId, flush, firstOfSet);
                    }
                    String replyId = "walkie-reply-" + (++utteranceSeq);
                    if (localTts.speak(text,
                            android.speech.tts.TextToSpeech.QUEUE_ADD,
                            null, replyId)
                            == android.speech.tts.TextToSpeech.SUCCESS) {
                        SpeechFocus.utteranceQueued(replyId, false, false);
                    }
                } else {
                    String replyId = "walkie-reply-" + (++utteranceSeq);
                    int replyFlag = flush
                            ? android.speech.tts.TextToSpeech.QUEUE_FLUSH
                            : android.speech.tts.TextToSpeech.QUEUE_ADD;
                    if (localTts.speak(text, replyFlag, null, replyId)
                            == android.speech.tts.TextToSpeech.SUCCESS) {
                        SpeechFocus.utteranceQueued(replyId, flush, firstOfSet);
                    }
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
                            // v2.00: server-MP3 playback is main's
                            // speech for intro-tracking purposes.
                            synchronized (introLock) { lastSpokenSession = "main"; }
                            lastSpeechEndMs = System.currentTimeMillis();
                            log("Reply playback finished.");
                            mp.release();
                            if (player == mp) player = null;
                            // v2.06: a queued phrase plays next.
                            maybeDrainPhraseQueue();
                        }
                    });
                    player.prepare();
                    SpeechState.setSpeakerLabel(agentName());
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

    // v1.0.2: probeApi() is REMOVED. It sent the raw SDK token as
    // a Bearer to fetch_vms — a shape the API does not accept (the
    // link authenticates with the pairing record's access token;
    // the SDK token serves the refresh exchange). It therefore
    // answered 401 for every token on every phone, good or bad,
    // and cost a supervised install its evening on 2026-11-21
    // before the gauge itself was indicted on the owner's phone
    // (his Probe: 401 beside his link's HTTP 200 fetches). A
    // diagnostic that always says fail is worse than none.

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
