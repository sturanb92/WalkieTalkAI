package com.stuart.walkietalkie;

import android.os.SystemClock;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Stage 3: the gadget link session, mirroring musegadget/link_client.py.
 *
 * fetch_vms (device token) -> default VM -> wss://<noise_host>/v1/noise
 * with the per-VM bearer -> Noise XX handshake -> POST /link-control
 * stream -> link.register (commands_v2 EMPTY: this app offers the VM no
 * callable commands — no file/exec surface, per Stuart's rule) -> chat via
 * POST /chat/stream, plus a /chat/subscribe stream so replies are visible.
 */
final class LinkClient {
    interface Store {
        String getPairingJson();
        void savePairingJson(String json);
        String getSdkToken();
    }

    interface Events {
        void log(String line);
        void onRegistered();
        void onDisconnected(String reason);
        void onTtsReady(String mp3Path);
        void onTtsUnavailable(String messageId, String replyText);
        /** A sentence-sized chunk of a streaming reply, ready to speak locally. */
        void onSpeak(String chunk, boolean flush);
        /** A completed reply that did NOT come from a walkie turn (e.g. Alli
         *  answering a message typed in the main Muse app). */
        void onExternalReply(String messageId, String replyText);
        /** A reply that already spoke some sentences live (via onSpeak)
         *  but whose tail this client will not drain itself (not a
         *  walkie-opened text turn). Reports how many leading chars
         *  were already spoken, so the autospeak completion can finish
         *  the reply instead of gating or repeating it (v1.52). */
        void onLiveReplyPartial(String messageId, int spokenChars);
        /** v1.75: a bound (conversational-path) reply completed. The
         *  app runs the walkie marker pass over the full text and
         *  returns null when a phrase/say marker consumed the reply
         *  (nothing further speaks for it), otherwise the text to
         *  continue with (bank/sfx markers stripped). */
        String onBoundReply(String messageId, String replyText);
        /** v1.75: a marker was detected mid-stream in a reply that
         *  had already spoken chunks — stop in-flight chunk speech. */
        void onSpeakInterrupt();
        /** A reply from a SIDE chat, delivered on that session's scoped
         *  subscription (v1.30 per-chat voices). Fires on each segment
         *  completion with the fullest text so far, like onExternalReply. */
        void onSideReply(String sessionId, String messageId, String replyText);
        /** A side session was seen on the stream (title may be empty). */
        void onSessionSeen(String sessionId, String title);
        /** Agent activity changed (v1.46 widget thinking status). */
        void onAgentStatus(String activity);
        /** A walkie voice-note turn ended (v1.43 "over" signal). */
        void onTurnOver();
    }

    private static final String DEFAULT_NOISE_HOST = "hatch.metaaivm.com";
    private static final String API_BASE = "https://api.muse.ai";

    private final Store store;
    private final Events events;
    private final String nodeId;
    private final String version;

    private volatile boolean running = false;
    private volatile boolean registered = false;
    private WsClient ws;
    private NoiseTransport transport;
    private long controlStreamId = -1;
    private String registerId = "";
    private final Object sendLock = new Object();
    private final BlockingQueue<byte[]> handshakeInbox = new LinkedBlockingQueue<>();
    private Thread pingThread;

    // Control-stream JSON framing (LE u32 length prefix)
    private final ByteArrayOutputStream controlBuffer = new ByteArrayOutputStream();

    // Pending one-shot HTTP requests over the noise session (chat posts)
    private static final class Pending {
        int status = -1;
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        boolean done = false;
        String error;
    }
    private final Map<Long, Pending> pending = new HashMap<>();
    // Long-lived subscribe stream id (body chunks are NDJSON events)
    private volatile long subscribeStreamId = -1;
    private final ByteArrayOutputStream subscribeBuffer = new ByteArrayOutputStream();

    // Side-session probe (v1.28): scoped subscriptions to thread
    // sessions harvested from status events, learning whether the
    // server will stream a side chat's reply text to this link when
    // asked for that session explicitly. Observation only — probe
    // text never enters the speech pipeline.
    private static final class ScopedSub {
        final String sessionId;
        volatile long streamId = -1;
        volatile boolean mainFlag = false;
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        final Map<String, ReplyState> subReplies = new HashMap<>();
        final java.util.Set<String> seenNames = new java.util.HashSet<>();
        ScopedSub(String sessionId) { this.sessionId = sessionId; }
    }
    private final Map<String, ScopedSub> scopedBySession = new HashMap<>();
    private final Map<Long, ScopedSub> scopedByStreamId = new HashMap<>();
    // v2.06: the scoped-subscribe pool cap. The probe-era cap of 8
    // silently starved the roster (12+ lane chats): sessions that
    // announced late — or never — got no stream, and their replies
    // never arrived at the speech path (the 2026-11-07 roll call).
    private static final int MAX_SCOPED_SUBS = 24;
    private final java.util.Set<String> loggedThreadSessions = new java.util.HashSet<>();
    // Sessions positively identified as the link's home (main)
    // session — from POST acks and is_thread=false events (v1.29).
    private final java.util.Set<String> mainSessions = new java.util.HashSet<>();

    static String shortId(String id) {
        if (id == null) return "?";
        return id.length() > 8 ? id.substring(0, 8) : id;
    }

    // Stage 4: turn tracking (mirrors muse_turn.py) + TTS streaming sinks
    private final File ttsDir;
    private volatile String pendingUserMsgId = "";
    // v1.37: whether any chunk of the current turn has been spoken.
    // Flushing belongs to the turn, not to each reply bound to it —
    // four replies in a burst each flushed the previous reply's queued
    // speech before it sounded. Reset when a new turn opens (noteAck).
    private volatile boolean turnChunkFlushed = false;
    // v1.43: "over" support. openTurnFromVoice marks turns opened by
    // a walkie voice note (sendVoice), as opposed to sendChat text —
    // output modality reads "text" for both, so it can't tell them
    // apart. turnSpoke/overFired gate one "over" per speaking turn.
    private volatile boolean openTurnFromVoice = false;
    private volatile boolean turnSpoke = false;
    private volatile boolean overFired = false;
    private volatile String pendingSessionId = "";
    private volatile String openTurnModality = "text";
    private static final class ReplyState {
        final StringBuilder text = new StringBuilder();
        boolean done = false;
        boolean ttsStarted = false;
        int spokenUpTo = 0;
        int chunksSpoken = 0;
        boolean textReplaced = false;
        boolean speechStarted = false;
        // v1.97: a paragraph-final chunk held back so the next
        // chunk can join it in one utterance (see drainSentences).
        String heldChunk = null;
        // v1.75: marker gating on the conversational path — a
        // complete marker in the accumulated text holds the reply
        // as a control message (no live drains).
        boolean markerHeld = false;
        boolean markerInterruptFired = false;
        // v2.06 fragment-hold: the tail of the accumulated text
        // while it is a plausible unterminated marker fragment
        // (recomputed on every append); drains and the marker
        // gate operate on the text WITHOUT it.
        String heldFragment = null;
        // External replies only: the last cumulative text handed to
        // autospeak. A multi-segment reply (text on both sides of a
        // tool call, one message id) completes more than once; each
        // completion re-fires with the fullest text so far and the app
        // speaks only the new suffix. Null until the first completion.
        String lastFiredText = null;
    }
    // v1.75: the walkie marker grammar. v2.06: the pattern now
    // lives in MarkerScan, shared with MainActivity — one
    // definition, no sync-by-comment. The conversational path
    // scans accumulated reply text for it while streaming; the
    // app resolves markers at completion.
    private static final java.util.regex.Pattern WALKIE_MARKER =
            MarkerScan.PATTERN;
    private final Map<String, ReplyState> replies = new HashMap<>();
    // Replies that arrive on the stream but are NOT bound to a walkie turn
    // (e.g. answers to messages typed in the main Muse app) — autospeak source.
    private final Map<String, ReplyState> externalReplies = new HashMap<>();
    private final java.util.Set<String> ownReplyIds = new java.util.HashSet<>();
    private static final class TtsSink {
        File file;
        FileOutputStream out;
        int status = -1;
        boolean done = false;
        String messageId;
    }
    private final Map<Long, TtsSink> ttsSinks = new HashMap<>();
    private final java.util.Set<String> seenEventShapes = new java.util.HashSet<>();

    LinkClient(Store store, Events events, String nodeId, String version, File ttsDir) {
        this.store = store;
        this.events = events;
        this.nodeId = nodeId;
        this.version = version;
        this.ttsDir = ttsDir;
    }

    boolean isRegistered() { return registered; }

    // ---------- connection ----------

    // v2.25 (delta E): per-attempt phase timings. One summary
    // line per connect attempt names how long each phase took
    // (fetch_vms, token_refresh when it runs, ws_connect,
    // noise_handshake, register), so a slow or dying attempt in
    // a field log shows WHERE it spent its time. A fresh
    // LinkClient is built per attempt (v2.22), so these fields
    // are per-attempt by construction.
    private final StringBuilder phaseSb = new StringBuilder();
    private long phaseStartMs = 0;
    private long phaseLastMs = 0;

    private void phasesBegin() {
        phaseSb.setLength(0);
        phaseStartMs = phaseLastMs = SystemClock.elapsedRealtime();
    }

    private void phasesMark(String name) {
        long now = SystemClock.elapsedRealtime();
        if (phaseSb.length() > 0) phaseSb.append(" · ");
        phaseSb.append(name).append(' ').append(now - phaseLastMs).append("ms");
        phaseLastMs = now;
    }

    private String phasesSummary() {
        return phaseSb.toString() + " · total "
                + (SystemClock.elapsedRealtime() - phaseStartMs) + "ms";
    }

    void connectAsync() {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    connect();
                } catch (Exception e) {
                    events.log("Link connect failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                    if (phaseStartMs > 0) {
                        events.log("Link attempt phases (incomplete): " + phasesSummary());
                    }
                    events.onDisconnected("connect failed");
                }
            }
        }, "link-connect").start();
    }

    private void connect() throws Exception {
        phasesBegin();
        JSONObject record = new JSONObject(store.getPairingJson());
        String accessToken = record.optString("access_token");
        String apiRoot = record.optString("api_url_v2");
        if (!apiRoot.startsWith("https://")) apiRoot = API_BASE;
        apiRoot = apiRoot.replaceAll("/+$", "");
        String noiseHost = record.optString("noise_host");
        if (noiseHost.isEmpty()) noiseHost = DEFAULT_NOISE_HOST;

        JSONObject vm = fetchVm(apiRoot, accessToken);
        phasesMark("fetch_vms");
        if (vm == null) {
            events.log("Device token rejected — attempting refresh…");
            JSONObject refreshed = refresh(record, apiRoot);
            phasesMark("token_refresh");
            if (refreshed == null) throw new Exception("token refresh failed; pairing may be revoked");
            record = refreshed;
            accessToken = record.optString("access_token");
            vm = fetchVm(apiRoot, accessToken);
            phasesMark("fetch_vms_retry");
            if (vm == null) throw new Exception("fetch_vms still failing after refresh");
        }
        String vmId = vm.optString("vm_id");
        if (vmId.isEmpty()) vmId = vm.optString("vm_name");
        String vmToken = vm.optString("vm_auth" + "_token");
        events.log("VM: " + vm.optString("vm_name") + " (" + vmId + ")");

        String url = "wss://" + noiseHost + "/v1/noise?vm_id=" + URLEncoder.encode(vmId, "UTF-8");
        handshakeInbox.clear();
        ws = new WsClient(new WsClient.Listener() {
            @Override public void onBinary(byte[] data) { onWsBinary(data); }
            @Override public void onText(String text) { events.log("WS text frame (ignored): " + text); }
            @Override public void onClosed(String reason) {
                if (running) {
                    running = false;
                    registered = false;
                    events.log("Link closed: " + reason);
                    events.onDisconnected(reason);
                }
            }
            @Override public void onError(Exception e) {
                events.log("WS error: " + e.getMessage());
            }
        });
        Map<String, String> headers = WsClient.headers(
                "Authorization", "Bearer " + vmToken,
                "User-Agent", "musegadget/" + version + " (Android)");
        events.log("Opening noise socket to " + noiseHost + " …");
        ws.connect(url, headers);
        phasesMark("ws_connect");
        running = true;

        // Noise XX handshake: raw WS binary frames.
        Noise.Initiator initiator = new Noise.Initiator();
        initiator.initialize();
        ws.sendBinary(initiator.writeMessage1());
        byte[] msg2 = handshakeInbox.poll(20, TimeUnit.SECONDS);
        if (msg2 == null) throw new Exception("Noise handshake timed out waiting for message 2");
        initiator.readMessage2(msg2);
        ws.sendBinary(initiator.writeMessage3());
        Noise.CipherState[] cs = initiator.split();
        transport = new NoiseTransport(cs[0], cs[1]);
        phasesMark("noise_handshake");
        events.log("Noise session established");

        startPingLoop();

        // Open the control stream, then register.
        synchronized (sendLock) {
            NoiseTransport.EncryptedRequest open = transport.startStreamRequest(
                    "POST", "/link-control", null);
            controlStreamId = open.streamId;
            for (byte[] f : open.frames) ws.sendBinary(f);
            registerId = UUID.randomUUID().toString();
            JSONObject params = new JSONObject();
            params.put("node_id", nodeId);
            params.put("display_name", "AlliWalkieTalkie");
            params.put("platform", "android");
            params.put("version", version);
            params.put("device_family", "homehub");
            params.put("model_id", "android");
            params.put("is_wakeup_supported", false);
            params.put("commands_v2", new JSONObject());
            JSONObject reg = new JSONObject();
            reg.put("type", "req");
            reg.put("id", registerId);
            reg.put("method", "link.register");
            reg.put("params", params);
            sendControl(reg);
        }
        events.log("link.register sent (no device commands offered)");
        phasesMark("register");
        events.log("Link attempt phases: " + phasesSummary());
    }

    void disconnect() {
        running = false;
        registered = false;
        synchronized (scopedByStreamId) {
            scopedByStreamId.clear();
            for (ScopedSub s : scopedBySession.values()) s.streamId = -1;
        }
        if (pingThread != null) pingThread.interrupt();
        if (ws != null) ws.close();
    }

    /**
     * Link failure NOT initiated by the user (the VM reset a stream):
     * tear down AND notify, so the app can auto-reconnect. Plain
     * disconnect() cannot do this — it flips `running` off before
     * closing the socket, and the socket's close callback only
     * notifies while `running` is set, so a reset used to kill the
     * link silently (2026-10-23 log: control-stream reset at 21:25,
     * no reconnect, voice posts failing "not registered" after).
     */
    void failLink(String reason) {
        boolean wasRunning = running;
        disconnect();
        if (wasRunning) events.onDisconnected(reason);
    }

    private void startPingLoop() {
        pingThread = new Thread(new Runnable() {
            @Override public void run() {
                while (running) {
                    try {
                        Thread.sleep(20000);
                        if (running && ws != null && ws.isOpen()) ws.sendPing();
                    } catch (InterruptedException e) {
                        return;
                    } catch (Exception e) {
                        return;
                    }
                }
            }
        }, "link-ping");
        pingThread.setDaemon(true);
        pingThread.start();
    }

    // ---------- API: fetch_vms + refresh ----------

    /** Returns the default (or first usable) VM entry, or null on 401/no usable VM. */
    private JSONObject fetchVm(String apiRoot, String accessToken) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(apiRoot + "/fetch_vms").openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(6000);
            c.setReadTimeout(8000);
            c.setRequestProperty("Authorization", "Bearer " + accessToken);
            c.setRequestProperty("X-API-Version", "1.0.0");
            c.setRequestProperty("User-Agent", "musegadget/" + version + " (Android)");
            int status = c.getResponseCode();
            String body = readAll(status >= 400 ? c.getErrorStream() : c.getInputStream());
            events.log("fetch_vms: HTTP " + status);
            if (status != 200) return null;
            JSONObject o = new JSONObject(body);
            if (!o.optString("error_title").isEmpty() || !o.optString("backend_error_code").isEmpty()) {
                return null;
            }
            JSONArray list = o.optJSONArray("vm_list");
            if (list == null) return null;
            JSONObject first = null;
            for (int i = 0; i < list.length(); i++) {
                JSONObject e = list.optJSONObject(i);
                if (e == null) continue;
                String u = e.optString("vm_ws_url");
                if (u.isEmpty()) u = e.optString("vm_url");
                String t = e.optString("vm_auth" + "_token");
                if (u.isEmpty() || t.isEmpty()) continue;
                if (e.optBoolean("default")) return e;
                if (first == null) first = e;
            }
            return first;
        } catch (Exception e) {
            events.log("fetch_vms error: " + e.getMessage());
            return null;
        }
    }

    private JSONObject refresh(JSONObject record, String apiRoot) {
        try {
            String refreshToken = record.optString("refresh_token");
            String raw = refreshToken;
            int colon = raw.lastIndexOf(':');
            if (colon >= 0) raw = raw.substring(colon + 1);
            JSONObject bodyObj = new JSONObject();
            bodyObj.put("device_id", nodeId);
            String sdk = store.getSdkToken();
            if (sdk != null && !sdk.isEmpty()) bodyObj.put("sdk_token", sdk);
            HttpURLConnection c = (HttpURLConnection) new URL(apiRoot + "/device_token/refresh").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(6000);
            c.setReadTimeout(8000);
            c.setRequestProperty("Authorization", "Bearer hatch_refresh:" + raw);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("User-Agent", "musegadget/" + version + " (Android)");
            byte[] payload = bodyObj.toString().getBytes(StandardCharsets.UTF_8);
            c.getOutputStream().write(payload);
            int status = c.getResponseCode();
            String body = readAll(status >= 400 ? c.getErrorStream() : c.getInputStream());
            events.log("token refresh: HTTP " + status);
            if (status != 200) return null;
            JSONObject o = new JSONObject(body);
            if (o.optJSONObject("payload") != null) o = o.getJSONObject("payload");
            String newAccess = o.optString("access" + "_token");
            String newRefresh = o.optString("refresh" + "_token");
            if (newAccess.isEmpty() || newRefresh.isEmpty()) return null;
            record.put("access_token", newAccess);
            record.put("refresh_token", newRefresh);
            record.put("access_token_saved_at", System.currentTimeMillis() / 1000);
            store.savePairingJson(record.toString());
            events.log("Device token rotated and saved");
            return record;
        } catch (Exception e) {
            events.log("token refresh error: " + e.getMessage());
            return null;
        }
    }

    static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toString("UTF-8");
    }

    // ---------- receiving ----------

    private void onWsBinary(byte[] data) {
        if (transport == null) {
            handshakeInbox.offer(data);
            return;
        }
        NoiseTransport.Decoded d;
        try {
            d = transport.decryptFrame(data);
        } catch (Exception e) {
            events.log("Noise decrypt failed: " + e.getMessage());
            return;
        }
        if (d == null) return; // chunk assembly in progress
        try {
            routeFrame(d);
        } catch (Exception e) {
            events.log("Frame routing error: " + e.getMessage());
        }
    }

    private void routeFrame(NoiseTransport.Decoded d) throws Exception {
        if (d.streamId == controlStreamId) {
            if ("reset".equals(d.kind)) {
                events.log("Control stream reset by VM: " + d.resetReason);
                failLink("control stream reset");
                return;
            }
            byte[] data = "response".equals(d.kind) ? d.body : d.data;
            if ("response".equals(d.kind) && d.status >= 400) {
                events.log("/link-control refused: HTTP " + d.status);
                return;
            }
            if (data != null && data.length > 0) feedControl(data);
            if (d.endBody) events.log("Control stream ended by VM");
            return;
        }
        if (d.streamId == subscribeStreamId) {
            if ("reset".equals(d.kind)) {
                events.log("Subscribe stream reset by VM: " + d.resetReason);
                failLink("subscribe stream reset");
                return;
            }
            byte[] data = "response".equals(d.kind) ? d.body : d.data;
            if (data != null && data.length > 0) feedSubscribe(data);
            return;
        }
        ScopedSub sub;
        synchronized (scopedByStreamId) { sub = scopedByStreamId.get(d.streamId); }
        if (sub != null) {
            if ("response".equals(d.kind) && d.status >= 400) {
                events.log("Side stream: subscribe REFUSED (HTTP " + d.status
                        + ") for session " + shortId(sub.sessionId));
                synchronized (scopedByStreamId) { scopedByStreamId.remove(d.streamId); }
                sub.streamId = -1;
                return;
            }
            if ("reset".equals(d.kind)) {
                events.log("Side stream reset for session "
                        + shortId(sub.sessionId) + " — will re-open on next register.");
                synchronized (scopedByStreamId) { scopedByStreamId.remove(d.streamId); }
                sub.streamId = -1;
                return;
            }
            byte[] data = "response".equals(d.kind) ? d.body : d.data;
            if (data != null && data.length > 0) feedScoped(sub, data);
            return;
        }
        TtsSink sink;
        synchronized (ttsSinks) { sink = ttsSinks.get(d.streamId); }
        if (sink != null) {
            handleTtsFrame(d, sink);
            return;
        }
        Pending p;
        synchronized (pending) { p = pending.get(d.streamId); }
        if (p != null) {
            synchronized (p) {
                if ("reset".equals(d.kind)) {
                    p.error = "stream reset: " + d.resetReason;
                    p.done = true;
                    p.notifyAll();
                } else if ("response".equals(d.kind)) {
                    p.status = d.status;
                    if (d.body != null) p.body.write(d.body);
                    if (d.endBody) { p.done = true; p.notifyAll(); }
                } else if ("body_chunk".equals(d.kind)) {
                    if (d.data != null) p.body.write(d.data);
                    if (d.endBody) { p.done = true; p.notifyAll(); }
                }
            }
            return;
        }
        events.log("Frame for unknown stream " + d.streamId + " (" + d.kind + ")");
    }

    /** Control stream payloads are LE-u32-length-prefixed JSON messages. */
    private void feedControl(byte[] data) throws Exception {
        synchronized (controlBuffer) {
            controlBuffer.write(data);
            byte[] all = controlBuffer.toByteArray();
            int off = 0;
            while (all.length - off >= 4) {
                int len = (all[off] & 0xff) | ((all[off + 1] & 0xff) << 8)
                        | ((all[off + 2] & 0xff) << 16) | ((all[off + 3] & 0xff) << 24);
                if (len < 0 || len > 4 * 1024 * 1024) {
                    events.log("Control framing error (len=" + len + ")");
                    controlBuffer.reset();
                    return;
                }
                if (all.length - off - 4 < len) break;
                if (len > 0) {
                    String json = new String(all, off + 4, len, StandardCharsets.UTF_8);
                    handleControlMessage(new JSONObject(json));
                }
                off += 4 + len;
            }
            controlBuffer.reset();
            if (off < all.length) controlBuffer.write(all, off, all.length - off);
        }
    }

    private void handleControlMessage(JSONObject msg) {
        try {
            String id = msg.optString("id");
            if (id.equals(registerId) && !msg.has("method")) {
                if (msg.has("error") || Boolean.FALSE.equals(msg.opt("ok"))) {
                    events.log("link.register REJECTED: " + msg.optString("error"));
                } else {
                    registered = true;
                    events.log("** REGISTERED with the Muse **");
                    events.onRegistered();
                    openSubscribe();
                }
                return;
            }
            String event = msg.optString("event");
            if ("link.unpaired".equals(event) || "node.unpaired".equals(event)) {
                events.log("The Muse removed this device (unpaired)");
                disconnect();
                return;
            }
            if ("link.invoke".equals(msg.optString("method"))) {
                String command = msg.optString("command");
                events.log("link.invoke received: " + command + " — declining (no device commands in Stage 3)");
                JSONObject result = new JSONObject();
                result.put("method", "link.result");
                result.put("id", id);
                result.put("ok", false);
                result.put("error", "unsupported_command: AlliWalkieTalkie offers no device commands");
                sendControlQuiet(result);
                return;
            }
            events.log("Control message: " + summarize(msg));
        } catch (Exception e) {
            events.log("Control message error: " + e.getMessage());
        }
    }

    private String summarize(JSONObject msg) throws Exception {
        StringBuilder sb = new StringBuilder();
        JSONArray names = msg.names();
        if (names != null) {
            for (int i = 0; i < names.length(); i++) {
                String k = names.getString(i);
                Object v = msg.get(k);
                sb.append(k).append("=");
                sb.append(v instanceof String ? truncate((String) v, 60) : v.getClass().getSimpleName());
                sb.append(" ");
            }
        }
        return sb.toString().trim();
    }

    static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    // ---------- sending ----------

    private void sendControl(JSONObject msg) throws Exception {
        byte[] json = msg.toString().getBytes(StandardCharsets.UTF_8);
        byte[] framed = new byte[4 + json.length];
        framed[0] = (byte) (json.length & 0xff);
        framed[1] = (byte) ((json.length >>> 8) & 0xff);
        framed[2] = (byte) ((json.length >>> 16) & 0xff);
        framed[3] = (byte) ((json.length >>> 24) & 0xff);
        System.arraycopy(json, 0, framed, 4, json.length);
        List<byte[]> frames = transport.encryptBodyChunk(controlStreamId, framed, false);
        for (byte[] f : frames) ws.sendBinary(f);
    }

    private void sendControlQuiet(JSONObject msg) {
        synchronized (sendLock) {
            try {
                sendControl(msg);
            } catch (Exception e) {
                events.log("sendControl failed: " + e.getMessage());
            }
        }
    }

    /** Subscribe to chat events so assistant replies are visible in the log. */
    private void openSubscribe() {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject bodyObj = new JSONObject();
                    byte[] body = bodyObj.toString().getBytes(StandardCharsets.UTF_8);
                    List<NoiseTransport.Header> headers = httpHeaders(
                            new NoiseTransport.Header("Content-Type", "application/json"),
                            new NoiseTransport.Header("Accept", "application/x-ndjson"));
                    synchronized (sendLock) {
                        NoiseTransport.EncryptedRequest req = transport.encryptHttpRequest(
                                "POST", "/chat/subscribe", body, headers);
                        subscribeStreamId = req.streamId;
                        for (byte[] f : req.frames) ws.sendBinary(f);
                    }
                    events.log("Subscribed to chat events");
                    // Re-open any probe subscriptions from before a reconnect.
                    List<ScopedSub> subs;
                    synchronized (scopedBySession) {
                        subs = new ArrayList<>(scopedBySession.values());
                    }
                    for (ScopedSub s : subs) openScopedSubscribe(s);
                } catch (Exception e) {
                    events.log("Subscribe failed: " + e.getMessage());
                }
            }
        }, "link-subscribe").start();
    }

    private void feedSubscribe(byte[] data) {
        synchronized (subscribeBuffer) {
            subscribeBuffer.write(data, 0, data.length);
            byte[] all = subscribeBuffer.toByteArray();
            int start = 0;
            for (int i = 0; i < all.length; i++) {
                if (all[i] == '\n') {
                    String line = new String(all, start, i - start, StandardCharsets.UTF_8).trim();
                    if (!line.isEmpty()) logChatEvent(line);
                    start = i + 1;
                }
            }
            subscribeBuffer.reset();
            if (start < all.length) subscribeBuffer.write(all, start, all.length - start);
        }
    }

    /**
     * v2.06 pickup fix: seed the scoped-subscribe pool from the
     * app's persisted side-session list (most-recently-seen first)
     * instead of waiting for each session to announce itself on
     * the unscoped stream — a lane posting a reply does not
     * reliably announce, which is why the roll-call replies never
     * arrived. Sessions past the pool cap are NAMED in the log,
     * never silently dropped. The announcement harvest remains
     * the discovery path for brand-new chats.
     */
    void seedSideSessions(List<String> sessionIdsByRecency) {
        if (sessionIdsByRecency == null) return;
        java.util.Set<String> mains;
        synchronized (mainSessions) { mains = new java.util.HashSet<>(mainSessions); }
        List<ScopedSub> toOpen = new ArrayList<>();
        List<String> overflow = new ArrayList<>();
        int poolSize;
        synchronized (scopedBySession) {
            for (String id : sessionIdsByRecency) {
                if (id == null || id.isEmpty() || mains.contains(id)) continue;
                if (scopedBySession.containsKey(id)) continue;
                if (scopedBySession.size() >= MAX_SCOPED_SUBS) {
                    overflow.add(id);
                    continue;
                }
                ScopedSub s = new ScopedSub(id);
                scopedBySession.put(id, s);
                toOpen.add(s);
            }
            poolSize = scopedBySession.size();
        }
        events.log("Pickup: seeded side-chat streams from the saved list — "
                + toOpen.size() + " new, pool holds " + poolSize
                + (overflow.isEmpty() ? "."
                        : "; OVER CAP, not subscribed: " + overflow));
        if (registered) {
            for (ScopedSub s : toOpen) openScopedSubscribe(s);
        }
    }

    /** Probe: open a /chat/subscribe stream scoped to one thread session. */
    private void openScopedSubscribe(final ScopedSub sub) {
        if (sub.streamId != -1) return;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject bodyObj = new JSONObject();
                    bodyObj.put("session_id", sub.sessionId);
                    byte[] body = bodyObj.toString().getBytes(StandardCharsets.UTF_8);
                    List<NoiseTransport.Header> headers = httpHeaders(
                            new NoiseTransport.Header("Content-Type", "application/json"),
                            new NoiseTransport.Header("Accept", "application/x-ndjson"));
                    synchronized (sendLock) {
                        if (transport == null || ws == null) return;
                        NoiseTransport.EncryptedRequest req = transport.encryptHttpRequest(
                                "POST", "/chat/subscribe", body, headers);
                        sub.streamId = req.streamId;
                        synchronized (scopedByStreamId) {
                            scopedByStreamId.put(req.streamId, sub);
                        }
                        for (byte[] f : req.frames) ws.sendBinary(f);
                    }
                    events.log("Side-chat stream opened for session "
                            + shortId(sub.sessionId)
                            + " — its replies will be spoken with that chat's voice.");
                } catch (Exception e) {
                    events.log("Side stream: subscribe failed for session "
                            + shortId(sub.sessionId) + ": " + e.getMessage());
                }
            }
        }, "link-subscribe-scoped").start();
    }

    private void feedScoped(ScopedSub sub, byte[] data) {
        List<String> lines = new ArrayList<>();
        synchronized (sub.buf) {
            sub.buf.write(data, 0, data.length);
            byte[] all = sub.buf.toByteArray();
            int start = 0;
            for (int i = 0; i < all.length; i++) {
                if (all[i] == '\n') {
                    String line = new String(all, start, i - start, StandardCharsets.UTF_8).trim();
                    if (!line.isEmpty()) lines.add(line);
                    start = i + 1;
                }
            }
            sub.buf.reset();
            if (start < all.length) sub.buf.write(all, start, all.length - start);
        }
        for (String line : lines) logScopedEvent(sub, line);
    }

    /**
     * Event handling for a side session's scoped stream (production
     * since v1.30; this was the v1.28/v1.29 probe, which proved the
     * server streams side-session text on a scoped subscribe).
     * Accumulates reply text exactly like the unscoped external path
     * and hands completions to Events.onSideReply; the app speaks
     * them with the chat's own voice profile. Sessions identified as
     * MAIN are ignored — their text already arrives unscoped.
     */
    private void logScopedEvent(ScopedSub sub, String line) {
        try {
            JSONObject ev = new JSONObject(line);
            if (!"event".equals(ev.optString("type"))) return;
            String name = ev.optString("event");
            JSONObject payload = ev.optJSONObject("payload");
            if (payload == null) payload = new JSONObject();
            boolean isMessageEvent = "delta.message_start".equals(name)
                    || "delta.text_append".equals(name)
                    || "delta.message_done".equals(name)
                    || "message.assistant".equals(name);
            if (!isMessageEvent) {
                boolean first;
                synchronized (sub.seenNames) { first = sub.seenNames.add(name); }
                if (first) {
                    events.log("Side stream (" + shortId(sub.sessionId)
                            + ") carries event: " + name);
                }
                return;
            }
            if ("user".equals(payload.optString("role"))) return;
            String messageId = payload.optString("message_id");
            if (messageId.isEmpty()) messageId = ev.optString("message_id");
            if (messageId.isEmpty()) return;
            boolean isMainNow;
            synchronized (mainSessions) { isMainNow = mainSessions.contains(sub.sessionId); }
            if (sub.mainFlag || isMainNow) return;
            ReplyState st;
            synchronized (sub.subReplies) {
                st = sub.subReplies.get(messageId);
                if (st == null) {
                    st = new ReplyState();
                    sub.subReplies.put(messageId, st);
                    if (sub.subReplies.size() > 60) sub.subReplies.clear();
                }
            }
            if ("delta.text_append".equals(name)) {
                String delta = payload.optString("text");
                synchronized (st) {
                    if (!delta.isEmpty()) st.text.append(delta);
                }
                return;
            }
            if ("delta.message_done".equals(name) || "message.assistant".equals(name)) {
                String completed = payload.optString("display_text");
                // v2.01 parity: the transcript fallback its sibling
                // completion sites (bound + external) already have.
                if (completed.isEmpty()) {
                    Object transcript = payload.opt("transcript");
                    if (transcript instanceof String) completed = (String) transcript;
                    else if (transcript instanceof JSONObject) {
                        completed = transcriptText((JSONObject) transcript, messageId);
                    }
                }
                if (completed.isEmpty()) completed = payload.optString("content");
                String text;
                boolean fire;
                synchronized (st) {
                    if (!completed.isEmpty()) {
                        // Same no-rewind rule as the unscoped path
                        // (v1.36): keep the longer of accumulated
                        // deltas vs. the completion's text.
                        String acc = st.text.toString();
                        if (acc.isEmpty() || completed.startsWith(acc)
                                || completed.length() > acc.length()) {
                            st.text.setLength(0);
                            st.text.append(completed);
                        }
                    }
                    st.done = true;
                    text = st.text.toString();
                    fire = !text.equals(st.lastFiredText);
                    if (fire) st.lastFiredText = text;
                }
                if (!fire) {
                    events.log("Side completion suppressed — text identical to the last"
                            + " fire (id " + shortId(messageId) + ", " + text.length() + " chars).");
                    return;
                }
                if (text.isEmpty()) {
                    events.log("Side reply completed with NO text — nothing to speak (id "
                            + shortId(messageId) + ").");
                    return;
                }
                events.onSideReply(sub.sessionId, messageId, text);
            }
        } catch (Exception e) {
            events.log("Side stream event parse error: " + e.getMessage());
        }
    }

    /** Chat events, parsed the way muse_turn.py reads them. */
    private void logChatEvent(String line) {
        try {
            JSONObject ev = new JSONObject(line);
            if (!"event".equals(ev.optString("type"))) {
                events.log("Subscribe line (not an event): " + truncate(line, 160));
                return;
            }
            String name = ev.optString("event");
            JSONObject payload = ev.optJSONObject("payload");
            if (payload == null) payload = new JSONObject();
            // Probe harvest (v1.28, widened v1.29): note sessions as
            // they appear on the unscoped stream and probe-subscribe
            // to candidate side sessions. Sources: any event flagged
            // is_thread=true, and sessions.updated — which carries a
            // session_id but NO is_thread flag (the v1.28 run missed
            // a side chat that announced itself only that way).
            // Sessions positively identified as main (POST acks,
            // is_thread=false events) are excluded, and a candidate
            // identified as main later has its probe results ignored.
            String evSession = payload.optString("session_id");
            String evTitle = "";
            if ("sessions.updated".equals(name)) {
                JSONObject sObj = payload.optJSONObject("session");
                if (sObj != null) {
                    if (evSession.isEmpty()) {
                        evSession = sObj.optString("session_id");
                        if (evSession.isEmpty()) evSession = sObj.optString("id");
                    }
                    evTitle = sObj.optString("title");
                    if (evTitle.isEmpty()) evTitle = sObj.optString("name");
                }
            }
            if (!evSession.isEmpty() && payload.has("is_thread")
                    && !payload.optBoolean("is_thread")) {
                synchronized (mainSessions) { mainSessions.add(evSession); }
                ScopedSub known;
                synchronized (scopedBySession) { known = scopedBySession.get(evSession); }
                if (known != null && !known.mainFlag) {
                    known.mainFlag = true;
                    events.log("PROBE: session " + shortId(evSession)
                            + " is the MAIN session — its scoped results will be ignored.");
                }
            }
            boolean candidate = payload.optBoolean("is_thread")
                    || "sessions.updated".equals(name);
            if (candidate && !evSession.isEmpty()) {
                boolean isMain;
                synchronized (mainSessions) { isMain = mainSessions.contains(evSession); }
                if (!isMain) {
                    boolean firstSighting;
                    synchronized (loggedThreadSessions) {
                        firstSighting = loggedThreadSessions.add(evSession);
                    }
                    if (firstSighting) {
                        events.log("Saw session " + shortId(evSession) + " via " + name
                                + (payload.optBoolean("is_thread")
                                        ? " (thread)." : " (sessions.updated)."));
                    }
                    ScopedSub sub;
                    synchronized (scopedBySession) {
                        sub = scopedBySession.get(evSession);
                        if (sub == null && scopedBySession.size() < MAX_SCOPED_SUBS) {
                            sub = new ScopedSub(evSession);
                            scopedBySession.put(evSession, sub);
                        }
                    }
                    if (sub != null) {
                        events.onSessionSeen(evSession, evTitle);
                        if (sub.streamId == -1 && registered) {
                            openScopedSubscribe(sub);
                        }
                    }
                }
            }
            boolean firstShape;
            synchronized (seenEventShapes) { firstShape = seenEventShapes.add(name); }
            if (firstShape) {
                JSONArray keys = payload.names();
                events.log("Chat event shape: " + name + " payload keys: "
                        + (keys == null ? "(none)" : keys.toString()));
            }
            if ("agent.status".equals(name)) {
                String activity = payload.optString("activity_text");
                if (!activity.isEmpty()) {
                    events.log("Alli: " + activity);
                    events.onAgentStatus(activity);
                }
                return;
            }
            if ("task.status".equals(name)) {
                String status = payload.optString("status");
                if ("completed".equals(status) || "failed".equals(status)
                        || "errored".equals(status) || "cancelled".equals(status)) {
                    events.log("Task " + status);
                    if (pendingUserMsgId.isEmpty()) {
                        events.log("That task was not a walkie turn — if it was a main-app"
                                + " reply, 'External reply' lines should appear; none means"
                                + " its text did not arrive on this stream.");
                    }
                    if (("errored".equals(status) || "failed".equals(status))
                            && !pendingUserMsgId.isEmpty()) {
                        events.log("⚠ That status is for the open turn — it ended on the Muse side"
                                + " before a reply completed. Check main chat for its error.");
                    }
                    // v1.43: walkie-turn completion signal ("over").
                    // Only for voice-note turns that actually spoke:
                    // external/side replies never touch this path, and
                    // a turn that errored before any speech gets no
                    // "over". Once per turn — later task.status lines
                    // (e.g. main-app tasks) must not re-fire it.
                    if (!pendingUserMsgId.isEmpty() && openTurnFromVoice
                            && turnSpoke && !overFired) {
                        overFired = true;
                        events.log("Walkie turn ended — speaking “over”.");
                        events.onTurnOver();
                    }
                }
                return;
            }
            boolean isMessageEvent = "delta.message_start".equals(name)
                    || "delta.text_append".equals(name)
                    || "delta.message_done".equals(name)
                    || "message.assistant".equals(name);
            if (!isMessageEvent) return;
            if ("user".equals(payload.optString("role"))) return;
            String messageId = payload.optString("message_id");
            if (messageId.isEmpty()) messageId = ev.optString("message_id");
            if (messageId.isEmpty()) messageId = payload.optString("id");
            if (messageId.isEmpty()) return;
            String parent = payload.optString("reply_to_message_id");
            if (parent.isEmpty()) parent = payload.optString("parent_message_id");
            String evtSession = payload.optString("session_id");
            ReplyState reply;
            String bindHow = null;
            synchronized (replies) {
                reply = replies.get(messageId);
                if (reply == null) {
                    if (!pendingUserMsgId.isEmpty() && parent.equals(pendingUserMsgId)) {
                        bindHow = "parent";
                    } else if (!pendingSessionId.isEmpty() && evtSession.equals(pendingSessionId)) {
                        bindHow = "session";
                    } else if (!parent.isEmpty() && replies.containsKey(parent)) {
                        bindHow = "chain";
                    } else {
                        bindHow = "external";
                    }
                    if (!"external".equals(bindHow)) {
                        reply = new ReplyState();
                        replies.put(messageId, reply);
                    }
                }
            }
            if ("external".equals(bindHow)) {
                handleExternalEvent(name, payload, messageId);
                return;
            }
            if (bindHow != null) {
                events.log("Reply event bound via " + bindHow + ": " + name + " id=" + messageId);
            }
            boolean finished = false;
            List<String> speakChunks = null;
            synchronized (reply) {
                if ("delta.text_append".equals(name)) {
                    String delta = payload.optString("text");
                    if (!delta.isEmpty() && !reply.done) {
                        reply.text.append(delta);
                        if ("text".equals(openTurnModality)) {
                            // v1.75: marker gating. A reply carrying
                            // a walkie marker is a control message,
                            // not conversation — never drain it live.
                            // Short replies are also held whole until
                            // they pass 350 chars or complete, so a
                            // marker riding at the end is seen BEFORE
                            // anything speaks (the 2026-10-26 failed
                            // live test: the markers arrived on THIS
                            // path, bound via session, and were read
                            // aloud as ordinary text).
                            // v2.06 fragment-hold: recompute the
                            // held fragment on the accumulated text;
                            // the gate scans the text without it, so
                            // a marker straddling a chunk boundary
                            // holds the reply BEFORE its first half
                            // can drain as prose.
                            int fragStart = MarkerScan.fragmentStart(reply.text);
                            reply.heldFragment = fragStart >= 0
                                    ? reply.text.substring(fragStart) : null;
                            CharSequence gateText = reply.heldFragment != null
                                    ? reply.text.subSequence(0, fragStart)
                                    : reply.text;
                            if (!reply.markerHeld
                                    && WALKIE_MARKER.matcher(gateText).find()) {
                                reply.markerHeld = true;
                                events.log("Walkie marker detected in reply "
                                        + messageId + " — holding it as a"
                                        + " control message.");
                                if ((reply.chunksSpoken > 0 || reply.speechStarted)
                                        && !reply.markerInterruptFired) {
                                    reply.markerInterruptFired = true;
                                    events.onSpeakInterrupt();
                                }
                            }
                            if (!reply.markerHeld && reply.text.length() >= 350) {
                                speakChunks = drainSentences(reply, false);
                            }
                        }
                    }
                }
                if ("delta.message_done".equals(name) || "message.assistant".equals(name)) {
                    if ("delta.message_done".equals(name)) {
                        Object tr = payload.opt("transcript");
                        String trDesc = (tr == null || tr == JSONObject.NULL) ? "absent"
                                : (tr instanceof String) ? "string(" + ((String) tr).length() + " chars)"
                                : (tr instanceof JSONObject) ? "object" : tr.getClass().getSimpleName();
                        events.log("delta.message_done: status=" + payload.optString("status")
                                + " transcript=" + trDesc
                                + " display_text=" + payload.optString("display_text").length() + " chars"
                                + " content=" + payload.optString("content").length() + " chars");
                    }
                    String completed = payload.optString("display_text");
                    if (completed.isEmpty()) {
                        Object transcript = payload.opt("transcript");
                        if (transcript instanceof String) completed = (String) transcript;
                        else if (transcript instanceof JSONObject) {
                            completed = transcriptText((JSONObject) transcript, messageId);
                        }
                    }
                    if (completed.isEmpty()) completed = payload.optString("content");
                    if (!completed.isEmpty()) {
                        synchronized (reply) {
                            // v2.01 (truncation fix, Echo's spec): when
                            // live speech already advanced into the
                            // streamed text, spokenUpTo indexes the OLD
                            // string — snapshot it and re-anchor the
                            // frontier into the completed text BEFORE
                            // the finish drain reads it, or the tail is
                            // dropped (Case W) or garbage is drained.
                            if (reply.chunksSpoken > 0 && reply.spokenUpTo > 0) {
                                String oldText = reply.text.toString();
                                int oldFrontier = reply.spokenUpTo;
                                boolean held = reply.heldChunk != null;
                                reply.heldChunk = null; // stale once the text is replaced
                                reply.text.setLength(0);
                                reply.text.append(completed);
                                reply.spokenUpTo = reanchor(completed, oldText,
                                        oldFrontier, held, messageId);
                            } else {
                                reply.text.setLength(0);
                                reply.text.append(completed);
                            }
                            reply.textReplaced = true;
                        }
                    }
                    if ("delta.message_done".equals(name)
                            || !payload.has("display_text_ready")
                            || payload.optBoolean("display_text_ready", true)) {
                        reply.done = true;
                        if (!reply.ttsStarted) {
                            reply.ttsStarted = true;
                            finished = true;
                        }
                    }
                }
            }
            if (speakChunks != null && !speakChunks.isEmpty()) fireSpeak(reply, speakChunks);
            if (finished) {
                final String mid = messageId;
                synchronized (ownReplyIds) {
                    ownReplyIds.add(mid);
                    if (ownReplyIds.size() > 60) {
                        ownReplyIds.clear();
                        ownReplyIds.add(mid);
                    }
                }
                String text;
                synchronized (reply) { text = reply.text.toString(); }
                final String ftext = text;
                events.log("Reply received (" + text.length() + " chars): " + truncate(text, 300));
                // v1.75: the marker pass runs on bound replies too —
                // main-chat replies bind via session, so this IS the
                // main-chat route for markers. null = a phrase/say
                // marker consumed the reply: nothing further speaks
                // for it (no local drain, no server-TTS fetch).
                final String processed = text.isEmpty()
                        ? text : events.onBoundReply(mid, ftext);
                if (processed == null) {
                    events.log("Reply consumed by a walkie marker — not spoken as chat.");
                } else if (text.isEmpty()) {
                    events.log("⚠ Reply finished with NO text — nothing to speak."
                            + " If the task errored, the failure is on the Muse side; check main chat.");
                } else if ("text".equals(openTurnModality)) {
                    // Text-mode turn: server TTS refuses these by rule, so the
                    // reply is spoken locally — stream chunks already went out
                    // live; drain whatever is left (or everything, if the text
                    // only arrived with the done event).
                    List<String> rest = null;
                    synchronized (reply) {
                        if (reply.chunksSpoken == 0 && !processed.equals(ftext)) {
                            // Nothing spoke live and markers were
                            // stripped at completion: drain the
                            // STRIPPED text, never the raw markers.
                            reply.text.setLength(0);
                            reply.text.append(processed);
                            reply.spokenUpTo = 0;
                            reply.textReplaced = false;
                        }
                        // v2.01: drain whenever a remainder exists —
                        // spokenUpTo was re-anchored into the final
                        // text at replacement time, so the offset is
                        // truthful again. (The old condition skipped
                        // the drain whenever a completion had replaced
                        // text after live speech: Case W's lost tail.)
                        // heldChunk != null: a held paragraph chunk is
                        // still owed even at spokenUpTo == length.
                        if ((reply.spokenUpTo < reply.text.length() || reply.heldChunk != null)
                                && !(reply.markerHeld && reply.chunksSpoken > 0)) {
                            int remainder = reply.text.length() - reply.spokenUpTo;
                            rest = drainSentences(reply, true);
                            if (remainder > 0) {
                                events.log("Final drain: " + remainder + " chars past the frontier.");
                            }
                        }
                    }
                    if (rest != null && !rest.isEmpty()) fireSpeak(reply, rest);
                    if (reply.chunksSpoken > 1) {
                        events.log("Reply fired " + reply.chunksSpoken + " chunks live.");
                    }
                } else {
                    // v1.52: if sentences of this reply already spoke
                    // live, tell the app how far live speech got —
                    // the autospeak completion must finish the reply,
                    // not gate its tail on the audio route (the tail
                    // was stranded mid-reply on 2026-10-25 12:40,
                    // and a routed completion would otherwise repeat
                    // the head). Server TTS never speaks these tails
                    // anyway (the platform catch-22).
                    if (reply.chunksSpoken > 0) {
                        int spoken;
                        synchronized (reply) { spoken = reply.spokenUpTo; }
                        events.onLiveReplyPartial(mid, spoken);
                    }
                    new Thread(new Runnable() {
                        @Override public void run() { streamTts(mid, processed); }
                    }, "tts-fetch").start();
                }
            }
        } catch (Exception e) {
            events.log("Chat event parse error: " + e.getMessage() + " — raw: " + truncate(line, 160));
        }
    }

    /**
     * A reply that is NOT bound to a walkie turn — e.g. Alli answering a message
     * Stuart typed in the main Muse app. Accumulate its text and, when it
     * completes, hand it over via Events.onExternalReply; the app decides
     * whether to speak it (autospeak toggle + audio-route gate live there).
     * Replies the walkie itself handled are never re-fired (ownReplyIds).
     * A reply with a tool call in the middle streams as several text
     * segments under ONE message id and completes once per segment;
     * completions therefore re-fire whenever the accumulated text has
     * grown (v1.25) — the app diffs against what it already spoke and
     * speaks only the new suffix. Before v1.25 the first completion
     * was final and everything after it was silently dropped.
     */
    private void handleExternalEvent(String name, JSONObject payload, String messageId) {
        synchronized (ownReplyIds) {
            if (ownReplyIds.contains(messageId)) return;
        }
        ReplyState st;
        synchronized (externalReplies) {
            st = externalReplies.get(messageId);
            if (st == null) {
                st = new ReplyState();
                externalReplies.put(messageId, st);
                if (externalReplies.size() > 60) {
                    java.util.Iterator<String> it = externalReplies.keySet().iterator();
                    while (it.hasNext()) {
                        ReplyState old = externalReplies.get(it.next());
                        if (old != null && old.done) it.remove();
                    }
                }
            }
        }
        if ("delta.message_start".equals(name)) {
            synchronized (st) {
                if (!st.speechStarted) {
                    st.speechStarted = true;
                    events.log("External reply started (not from walkie): id=" + messageId);
                }
            }
            return;
        }
        if ("delta.text_append".equals(name)) {
            String delta = payload.optString("text");
            synchronized (st) {
                // Keep accumulating even after a completion: a later
                // segment of the same reply appends here (v1.25).
                if (!delta.isEmpty()) st.text.append(delta);
            }
            return;
        }
        if ("delta.message_done".equals(name) || "message.assistant".equals(name)) {
            String completed = payload.optString("display_text");
            if (completed.isEmpty()) {
                Object transcript = payload.opt("transcript");
                if (transcript instanceof String) completed = (String) transcript;
                else if (transcript instanceof JSONObject) {
                    completed = transcriptText((JSONObject) transcript, messageId);
                }
            }
            if (completed.isEmpty()) completed = payload.optString("content");
            synchronized (st) {
                if (!completed.isEmpty()) {
                    // v1.36: never let a completion rewind the text.
                    // A completion can repeat an earlier prefix while
                    // deltas appended since already hold more (the
                    // first-bullet bug: the tail was wiped, then the
                    // duplicate check suppressed the fire entirely).
                    // Keep whichever is longer; adopt the completion
                    // only when it extends what was accumulated.
                    String acc = st.text.toString();
                    if (acc.isEmpty() || completed.startsWith(acc)
                            || completed.length() > acc.length()) {
                        st.text.setLength(0);
                        st.text.append(completed);
                    }
                }
                st.done = true;
            }
            String text;
            boolean fire;
            synchronized (st) {
                text = st.text.toString();
                fire = !text.equals(st.lastFiredText);
                if (fire) st.lastFiredText = text;
            }
            if (!fire) {
                // v2.01: a suppression is a named exit, never silence
                // (Case L's shape was a completion dying here).
                events.log("External completion suppressed — text identical to the last"
                        + " fire (id " + shortId(messageId) + ", " + text.length() + " chars).");
                return;
            }
            if (text.isEmpty()) {
                events.log("External reply completed with NO text — nothing to speak.");
            } else {
                events.log("External reply complete: " + text.length()
                        + " chars — handing to autospeak.");
                events.onExternalReply(messageId, text);
            }
        }
    }

    /**
     * Pull complete sentences out of a reply's accumulated text, starting where
     * the last drain stopped. A sentence ends at . ! ? or a newline followed by
     * whitespace/end; fragments under 8 chars wait for more text unless this is
     * the final drain, which also emits the unterminated tail. Caller holds the
     * reply lock (or accepts the small race — drains run on the reader thread).
     */
    // v1.97: mirror of SpeechText.PARAGRAPH_MERGE_CAP — keep in sync.
    private static final int PARAGRAPH_MERGE_CAP = 160;

    /** v2.01: sentence spans of a text under the drain's own boundary
     *  rule (terminator . ! ? or newline, followed by space/newline/end).
     *  Each span is [start, endNext, contentEnd): endNext skips the
     *  spaces that follow — the same coordinates drainSentences
     *  advances by. (Echo's spec named SpeechText.splitSentences; it
     *  merges fragments and returns no coordinates, so it cannot yield
     *  a frontier. The boundary rule here is the drain's own; only the
     *  wrapper differs.) */
    private static java.util.List<int[]> sentenceSpans(String t) {
        java.util.List<int[]> out = new ArrayList<>();
        int i = 0;
        while (true) {
            int end = -1;
            for (int j = i; j < t.length(); j++) {
                char c = t.charAt(j);
                if (c == '.' || c == '!' || c == '?' || c == '\n') {
                    if (j + 1 >= t.length() || t.charAt(j + 1) == ' ' || t.charAt(j + 1) == '\n') {
                        end = j;
                        break;
                    }
                }
            }
            if (end < 0) break;
            int next = end + 1;
            while (next < t.length() && t.charAt(next) == ' ') next++;
            out.add(new int[]{i, next, end + 1});
            i = next;
        }
        return out;
    }

    /** v2.01: map the live-speech frontier from the streamed text into
     *  a completion that replaced it. Layered per Echo's spec; every
     *  outcome logs its layer. The never-repeat-the-head invariant
     *  (v1.52) governs L4: a shrunk completion speaks nothing more. */
    private int reanchor(String completed, String oldText, int oldFrontier,
            boolean held, String messageId) {
        // L1 — prefix: the completion kept everything already spoken.
        if (completed.startsWith(oldText.substring(0, oldFrontier))) {
            events.log("Re-anchor " + shortId(messageId) + ": L1 prefix — frontier "
                    + oldFrontier + " of " + completed.length() + ".");
            return oldFrontier;
        }
        java.util.List<int[]> spans = sentenceSpans(oldText);
        // Sentences fully spoken = spans ending at or before the
        // frontier. A held chunk was consumed but never emitted, so
        // the last such span does not count as spoken.
        int n = 0;
        while (n < spans.size() && spans.get(n)[1] <= oldFrontier) n++;
        if (held && n > 0) n--;
        if (n > 0) {
            String lastSpoken = oldText.substring(spans.get(n - 1)[0], spans.get(n - 1)[2]).trim();
            if (!lastSpoken.isEmpty()) {
                int idx = completed.lastIndexOf(lastSpoken);
                if (idx >= 0) {
                    int f = idx + lastSpoken.length();
                    while (f < completed.length() && completed.charAt(f) == ' ') f++;
                    events.log("Re-anchor " + shortId(messageId) + ": L2 sentence — frontier "
                            + f + " of " + completed.length()
                            + " (old frontier " + oldFrontier + ").");
                    return f;
                }
            }
            // L3 — index: the Nth sentence of the completion.
            java.util.List<int[]> cSpans = sentenceSpans(completed);
            if (cSpans.size() >= n) {
                int f = Math.min(cSpans.get(n - 1)[1], completed.length());
                events.log("Re-anchor " + shortId(messageId) + ": L3 index (" + n
                        + " sentences) — frontier " + f + " of " + completed.length()
                        + " (old frontier " + oldFrontier + ").");
                return f;
            }
        }
        // L4 — no anchor holds.
        if (completed.length() < oldFrontier) {
            events.log("⚠ RE-ANCHOR ANOMALY " + shortId(messageId) + ": completion ("
                    + completed.length() + " chars) is shorter than the spoken head ("
                    + oldFrontier + ") and no sentence anchor holds — speaking nothing"
                    + " more; the tail is sacrificed rather than repeat the head.");
        } else {
            events.log("⚠ Re-anchor " + shortId(messageId) + ": no anchor held (L3 exhausted,"
                    + " old frontier " + oldFrontier + ") — completion treated as fully"
                    + " accounted at " + completed.length() + " chars.");
        }
        return completed.length();
    }

    private List<String> drainSentences(ReplyState reply, boolean finalDrain) {
        List<String> out = new ArrayList<>();
        // v1.98: paragraph flag per emitted chunk, for the
        // absorb pass at the end of the drain.
        List<Boolean> outPara = new ArrayList<>();
        String t = reply.text.toString();
        // v2.06 fragment-hold: a non-final drain never speaks into
        // the held fragment (it is a marker still arriving). At the
        // final drain a fragment that never completed is logged
        // and excluded — dropped, never spoken raw. (If the
        // completed text replaced the streamed text and no longer
        // ends with the fragment, the completion path in
        // MainActivity applies the same cut.)
        if (reply.heldFragment != null && t.endsWith(reply.heldFragment)) {
            if (finalDrain) {
                events.log("Held fragment never completed: "
                        + reply.heldFragment);
            }
            t = t.substring(0, t.length() - reply.heldFragment.length());
        }
        if (finalDrain) reply.heldFragment = null;
        int i = reply.spokenUpTo;
        while (true) {
            int end = -1;
            for (int j = i; j < t.length(); j++) {
                char c = t.charAt(j);
                if (c == '.' || c == '!' || c == '?' || c == '\n') {
                    if (j + 1 >= t.length() || t.charAt(j + 1) == ' ' || t.charAt(j + 1) == '\n') {
                        end = j;
                        break;
                    }
                }
            }
            if (end < 0) break;
            String chunk = t.substring(i, end + 1).trim();
            if (chunk.length() < 8 && !finalDrain && reply.heldChunk == null) break; // let it merge with what follows
            // Paragraph-final: the break was a newline, or a
            // newline follows in the gap before more text.
            boolean para = t.charAt(end) == '\n';
            if (!para) {
                int g = end + 1;
                while (g < t.length() && t.charAt(g) == ' ') g++;
                para = g < t.length() && t.charAt(g) == '\n';
            }
            int next = end + 1;
            while (next < t.length() && t.charAt(next) == ' ') next++;
            if (!chunk.isEmpty()) {
                if (reply.heldChunk != null) {
                    chunk = reply.heldChunk + " " + chunk;
                    reply.heldChunk = null;
                }
                // v1.97: hold a short paragraph-final chunk so
                // the next chunk joins it in ONE utterance — the
                // paragraph break then costs no fresh synthesis
                // startup. The final drain always flushes it.
                if (para && chunk.length() < PARAGRAPH_MERGE_CAP && !finalDrain) {
                    reply.heldChunk = chunk;
                } else {
                    out.add(chunk);
                    outPara.add(para);
                }
            }
            i = next;
        }
        if (finalDrain) {
            String tail = t.substring(Math.min(i, t.length())).trim();
            if (!tail.isEmpty()) {
                out.add(reply.heldChunk != null
                        ? reply.heldChunk + " " + tail : tail);
                outPara.add(false);
                reply.heldChunk = null;
                i = t.length();
            } else if (reply.heldChunk != null) {
                out.add(reply.heldChunk);
                outPara.add(false);
                reply.heldChunk = null;
            }
        }
        // v1.98: the absorb pass — in the final drain this is the
        // ONLY merge (the v1.97 hold joins chunks across calls,
        // but a short reply is cut entirely here). In a mid-reply
        // drain it is inert: paragraph-final chunks under the cap
        // are held, never emitted, so nothing here can absorb.
        if (out.size() > 1) out = SpeechText.absorbParagraphs(out, outPara);
        reply.spokenUpTo = i;
        reply.chunksSpoken += out.size();
        return out;
    }

    /** Fire speech chunks: the first chunk of a turn flushes, the rest queue. */
    private void fireSpeak(ReplyState reply, List<String> chunks) {
        boolean flush = !turnChunkFlushed;
        for (String chunk : chunks) {
            events.onSpeak(chunk, flush);
            flush = false;
            reply.speechStarted = true;
        }
        if (!chunks.isEmpty()) {
            turnChunkFlushed = true;
            turnSpoke = true;
        }
    }

    /** Assistant text out of a structured transcript object, per muse_turn.transcript_text. */
    private String transcriptText(JSONObject transcript, String messageId) {
        try {
            JSONArray messages = transcript.optJSONArray("messages");
            if (messages == null) return "";
            JSONObject chosen = null;
            for (int i = 0; i < messages.length(); i++) {
                JSONObject m = messages.optJSONObject(i);
                if (m == null || !"assistant".equals(m.optString("role"))) continue;
                if (m.optString("id").equals(messageId)) { chosen = m; break; }
                chosen = m;
            }
            if (chosen == null) return "";
            JSONArray content = chosen.optJSONArray("content");
            if (content == null) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < content.length(); i++) {
                JSONObject item = content.optJSONObject(i);
                if (item != null && "text".equals(item.optString("type"))) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(item.optString("text"));
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private List<NoiseTransport.Header> httpHeaders(NoiseTransport.Header... extra) {
        List<NoiseTransport.Header> list = new ArrayList<>();
        for (NoiseTransport.Header h : extra) list.add(h);
        list.add(new NoiseTransport.Header("x-request-id", UUID.randomUUID().toString()));
        list.add(new NoiseTransport.Header("x-app-id", "musegadget"));
        return list;
    }

    private static final class ChatAck {
        int status;
        String body = "";
        String error;
    }

    /** POST /chat/stream with the given body; blocks up to 60s for the ack. */
    private ChatAck postChatStream(JSONObject bodyObj) {
        ChatAck ack = new ChatAck();
        try {
            byte[] body = bodyObj.toString().getBytes(StandardCharsets.UTF_8);
            List<NoiseTransport.Header> headers = httpHeaders(
                    new NoiseTransport.Header("Content-Type", "application/json"));
            final Pending p = new Pending();
            final long streamId;
            boolean chunked = body.length > 64 * 1024;
            synchronized (sendLock) {
                NoiseTransport.EncryptedRequest req = chunked
                        ? transport.startStreamRequest("POST", "/chat/stream", headers)
                        : transport.encryptHttpRequest("POST", "/chat/stream", body, headers);
                streamId = req.streamId;
                synchronized (pending) { pending.put(streamId, p); }
                for (byte[] f : req.frames) ws.sendBinary(f);
                if (chunked) {
                    // Stream the body in 16 KiB parts, as link_client._post_chat does.
                    for (int off = 0; off < body.length; off += 16384) {
                        int len = Math.min(16384, body.length - off);
                        byte[] part = new byte[len];
                        System.arraycopy(body, off, part, 0, len);
                        boolean last = off + len == body.length;
                        List<byte[]> chunkFrames = transport.encryptBodyChunk(streamId, part, last);
                        for (byte[] f : chunkFrames) ws.sendBinary(f);
                    }
                }
            }
            synchronized (p) {
                long deadline = System.currentTimeMillis() + 60000;
                while (!p.done && System.currentTimeMillis() < deadline) {
                    p.wait(Math.max(1, deadline - System.currentTimeMillis()));
                }
            }
            synchronized (pending) { pending.remove(streamId); }
            if (!p.done) { ack.error = "timed out waiting for /chat/stream response"; return ack; }
            if (p.error != null) { ack.error = "stream error: " + p.error; return ack; }
            ack.status = p.status;
            ack.body = new String(p.body.toByteArray(), StandardCharsets.UTF_8);
            return ack;
        } catch (Exception e) {
            ack.error = "post failed: " + e.getMessage();
            return ack;
        }
    }

    /** Remember the acknowledged user message id so reply events can bind to it. */
    private void noteAck(ChatAck ack, String modality) {
        if (ack.status < 200 || ack.status >= 300 || ack.body.isEmpty()) return;
        try {
            JSONObject o = new JSONObject(ack.body);
            String mid = o.optString("message_id");
            if (!mid.isEmpty()) {
                synchronized (replies) { replies.clear(); }
                pendingUserMsgId = mid;
                turnChunkFlushed = false;
                turnSpoke = false;
                overFired = false;
                openTurnModality = modality == null ? "text" : modality;
                pendingSessionId = o.optString("session_id");
                if (!pendingSessionId.isEmpty()) {
                    synchronized (mainSessions) { mainSessions.add(pendingSessionId); }
                }
                events.log("Turn open — replies will bind to user message " + mid
                        + (pendingSessionId.isEmpty() ? "" : " (session " + pendingSessionId + ")"));
            }
        } catch (Exception ignored) {}
    }

    /** Post a user message to the Muse from this device. Blocks; call off-UI. */
    String sendChat(final String message) {
        if (!registered || transport == null) return "not registered";
        try {
            JSONObject bodyObj = new JSONObject();
            bodyObj.put("message", message);
            bodyObj.put("output_modality", "text");
            bodyObj.put("device_id", nodeId);
            ChatAck ack = postChatStream(bodyObj);
            if (ack.error != null) return ack.error;
            noteAck(ack, "text");
            openTurnFromVoice = false;
            return "HTTP " + ack.status + " — " + truncate(ack.body, 400);
        } catch (Exception e) {
            return "sendChat failed: " + e.getMessage();
        }
    }

    /** v1.76 PROBE: post a user message addressed to a SPECIFIC
     *  session — the /chat/subscribe body already speaks
     *  session_id; the send body never has. Observe-only: the ack
     *  is logged in full and turn state is NOT touched, so where
     *  any reply binds (scoped side stream / external / bound) is
     *  the data. Phase 0 of the chat-section design brief. */
    String probeSendToSession(final String sessionId, final String message) {
        if (!registered || transport == null) return "not registered";
        try {
            JSONObject bodyObj = new JSONObject();
            bodyObj.put("message", message);
            bodyObj.put("output_modality", "text");
            bodyObj.put("device_id", nodeId);
            bodyObj.put("session_id", sessionId);
            ChatAck ack = postChatStream(bodyObj);
            if (ack.error != null) return ack.error;
            String ackSession = "";
            try {
                ackSession = new JSONObject(ack.body).optString("session_id");
            } catch (Exception ignored) {}
            events.log("PROBE: send addressed to session " + shortId(sessionId)
                    + " — HTTP " + ack.status + ", ack session "
                    + (ackSession.isEmpty() ? "(none)" : shortId(ackSession))
                    + (ackSession.equals(sessionId)
                            ? " — TARGET ACCEPTED."
                            : " — server used its own session."));
            return "HTTP " + ack.status + " — " + truncate(ack.body, 400);
        } catch (Exception e) {
            return "probe failed: " + e.getMessage();
        }
    }

    /** v1.77 (chat section): post a text message INTO a chosen
     *  thread — the probe's session_id send, promoted to a real
     *  send. Turn state is NOT touched: the reply arrives on that
     *  thread's scoped stream and is handled as a side reply. */
    String sendChatToSession(final String sessionId, final String message) {
        if (!registered || transport == null) return "not registered";
        try {
            JSONObject bodyObj = new JSONObject();
            bodyObj.put("message", message);
            bodyObj.put("output_modality", "text");
            bodyObj.put("device_id", nodeId);
            bodyObj.put("session_id", sessionId);
            ChatAck ack = postChatStream(bodyObj);
            if (ack.error != null) return ack.error;
            events.log("Thread send → session " + shortId(sessionId)
                    + ": HTTP " + ack.status);
            return "HTTP " + ack.status + " — " + truncate(ack.body, 400);
        } catch (Exception e) {
            return "sendChatToSession failed: " + e.getMessage();
        }
    }

    /** v1.77 (chat section): post a WAV voice note INTO a chosen
     *  thread. Modality pinned to "text" (the platform catch-22);
     *  the reply arrives on the thread's scoped stream. Turn state
     *  is NOT touched. */
    String sendVoiceToSession(final byte[] wavBytes, final String sessionId) {
        if (!registered || transport == null) return "not registered";
        if (wavBytes == null || wavBytes.length == 0 || wavBytes.length > 2 * 1024 * 1024) {
            return "voice note must be 1 byte – 2 MiB of WAV";
        }
        try {
            JSONObject item = new JSONObject();
            item.put("type", "file");
            item.put("mime_type", "audio/wav");
            item.put("filename", "voice_note.wav");
            item.put("data_base64", Base64.encodeToString(wavBytes, Base64.NO_WRAP));
            JSONArray items = new JSONArray();
            items.put(item);
            JSONObject bodyObj = new JSONObject();
            bodyObj.put("message", "");
            bodyObj.put("device_id", nodeId);
            bodyObj.put("items", items);
            bodyObj.put("output_modality", "text");
            bodyObj.put("session_id", sessionId);
            ChatAck ack = postChatStream(bodyObj);
            if (ack.error != null) return ack.error;
            events.log("Thread voice → session " + shortId(sessionId)
                    + ": HTTP " + ack.status);
            return "HTTP " + ack.status + " — " + truncate(ack.body, 300);
        } catch (Exception e) {
            return "sendVoiceToSession failed: " + e.getMessage();
        }
    }

    /** Post a WAV voice note with the given output_modality ("text" = experiment, "voice" = original). */
    String sendVoice(final byte[] wavBytes, final String modality) {
        if (!registered || transport == null) return "not registered";
        if (wavBytes == null || wavBytes.length == 0 || wavBytes.length > 2 * 1024 * 1024) {
            return "voice note must be 1 byte – 2 MiB of WAV";
        }
        try {
            JSONObject item = new JSONObject();
            item.put("type", "file");
            item.put("mime_type", "audio/wav");
            item.put("filename", "voice_note.wav");
            item.put("data_base64", Base64.encodeToString(wavBytes, Base64.NO_WRAP));
            JSONArray items = new JSONArray();
            items.put(item);
            JSONObject bodyObj = new JSONObject();
            bodyObj.put("message", "");
            bodyObj.put("device_id", nodeId);
            bodyObj.put("items", items);
            bodyObj.put("output_modality", modality);
            ChatAck ack = postChatStream(bodyObj);
            if (ack.error != null) return ack.error;
            noteAck(ack, modality);
            openTurnFromVoice = true;
            return "HTTP " + ack.status + " — " + truncate(ack.body, 300);
        } catch (Exception e) {
            return "sendVoice failed: " + e.getMessage();
        }
    }

    // ---------- TTS ----------

    private void handleTtsFrame(NoiseTransport.Decoded d, TtsSink sink) {
        try {
            synchronized (sink) {
                if ("reset".equals(d.kind)) {
                    sink.done = true;
                    sink.notifyAll();
                    return;
                }
                if ("response".equals(d.kind)) {
                    sink.status = d.status;
                    if (d.body != null && d.body.length > 0 && sink.out != null) sink.out.write(d.body);
                    if (d.endBody) { sink.done = true; sink.notifyAll(); }
                } else if ("body_chunk".equals(d.kind)) {
                    if (d.data != null && d.data.length > 0 && sink.out != null) sink.out.write(d.data);
                    if (d.endBody) { sink.done = true; sink.notifyAll(); }
                }
            }
        } catch (Exception e) {
            events.log("TTS frame error: " + e.getMessage());
        }
    }

    /** Read a small file as text (for TTS error bodies); "" if absent/empty/large. */
    private static String readSmallText(File f) {
        try {
            if (f == null || !f.exists() || f.length() == 0 || f.length() > 4096) return "";
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            in.close();
            return new String(buf, 0, off, StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    /** Fetch the spoken reply for an assistant message id; plays via Events.onTtsReady.
     *  Tries both endpoint paths on any failure; if neither yields audio, reports
     *  Events.onTtsUnavailable so the app can speak the reply text locally. */
    void streamTts(final String messageId, final String replyText) {
        if (transport == null || ttsDir == null) return;
        String encoded = messageId;
        try {
            encoded = URLEncoder.encode(messageId, "UTF-8").replace("+", "%20");
        } catch (Exception ignored) {}
        String[] prefixes = {"/api/voice/tts-stream", "/voice/tts-stream"};
        for (int i = 0; i < prefixes.length; i++) {
            String path = prefixes[i] + "?message_id=" + encoded;
            final TtsSink sink = new TtsSink();
            sink.messageId = messageId;
            try {
                sink.file = new File(ttsDir, "reply_" + System.currentTimeMillis() + ".mp3");
                sink.out = new FileOutputStream(sink.file);
                List<NoiseTransport.Header> headers = httpHeaders(
                        new NoiseTransport.Header("Accept", "audio/mpeg"));
                final long streamId;
                synchronized (sendLock) {
                    NoiseTransport.EncryptedRequest req = transport.encryptHttpRequest(
                            "GET", path, new byte[0], headers);
                    streamId = req.streamId;
                    synchronized (ttsSinks) { ttsSinks.put(streamId, sink); }
                    for (byte[] f : req.frames) ws.sendBinary(f);
                }
                events.log("Fetching spoken reply (" + prefixes[i] + ") …");
                synchronized (sink) {
                    long deadline = System.currentTimeMillis() + 90000;
                    while (!sink.done && System.currentTimeMillis() < deadline) {
                        sink.wait(Math.max(1, deadline - System.currentTimeMillis()));
                    }
                }
                synchronized (ttsSinks) { ttsSinks.remove(streamId); }
                try { sink.out.close(); } catch (Exception ignored) {}
                long size = sink.file.exists() ? sink.file.length() : 0;
                events.log("TTS response: HTTP " + sink.status + ", " + size + " bytes");
                if (sink.status >= 200 && sink.status < 300 && size > 0) {
                    events.onTtsReady(sink.file.getAbsolutePath());
                    return;
                }
                String errBody = readSmallText(sink.file);
                if (!errBody.isEmpty()) {
                    events.log("TTS error body (" + prefixes[i] + "): " + truncate(errBody, 200));
                }
                sink.file.delete();
                if (i + 1 < prefixes.length) {
                    events.log("Trying the other TTS path…");
                    continue;
                }
                events.log("Server TTS unavailable — the phone will speak the reply instead.");
                events.onTtsUnavailable(messageId, replyText);
                return;
            } catch (Exception e) {
                events.log("TTS fetch error: " + e.getMessage());
                try { if (sink.out != null) sink.out.close(); } catch (Exception ignored) {}
                if (i + 1 < prefixes.length) continue;
                events.onTtsUnavailable(messageId, replyText);
                return;
            }
        }
    }
}
