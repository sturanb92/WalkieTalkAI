package com.stuart.walkietalkie;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Java port of muse-gadget-sdk/linux ble_setup.py SetupController.
 * Handles one BLE setup client: action dispatch, the pairing handshake,
 * encrypted records, wifi_scan and provision_v2. Credential values are
 * never logged — only action names, statuses, and field names.
 */
public class SetupController {

    public static class Credentials {
        public String accessToken, refreshToken, username, apiUrl, apiUrlV2, noiseHost;
    }

    public static class ProvisionFailed extends Exception {
        public final String status;
        ProvisionFailed(String status) { super(status); this.status = status; }
    }

    public interface Host {
        void log(String msg);
        void sendPackets(List<byte[]> packets);
        void disconnectClient(long delayMs);
        int mtu();
        boolean isOnline();
        String wifiSsid(); // null if unknown
        void provision(Credentials credentials, int generation) throws ProvisionFailed;
        void onSetupComplete();
    }

    static final Set<String> SENSITIVE_ACTIONS = new HashSet<>(Arrays.asList(
            "provision", "provision_v2", "wifi_scan", "ota", "device.ota",
            "unpair", "set_wifi", "set_auth"));
    static final Set<String> PLAINTEXT_STATUSES = new HashSet<>(Arrays.asList(
            "error_encryption_required", "error_pairing_invalid_hello",
            "error_pairing_unavailable", "error_pairing_decrypt"));

    private final Pairing pairing;
    private final Host host;
    private final String version;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    // chunk assembler state
    private final java.io.ByteArrayOutputStream asmBuf = new java.io.ByteArrayOutputStream();
    private int asmTotal = 0, asmNext = 0;

    private boolean plaintextBlocked = false;
    private boolean provisioning = false;

    public SetupController(Pairing pairing, Host host, String version) {
        this.pairing = pairing;
        this.host = host;
        this.version = version;
        this.pairing.setDiag(new java.util.function.Consumer<String>() {
            @Override public void accept(String msg) { host.log(msg); }
        });
    }

    // ---------- transport ----------

    public void onWrite(byte[] packet) {
        final byte[] message = assemblerFeed(packet);
        if (message != null) {
            worker.execute(new Runnable() {
                @Override public void run() {
                    try {
                        handleMessage(message, false);
                    } catch (Exception e) {
                        host.log("Setup error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                }
            });
        }
    }

    public void onDisconnect() {
        asmBuf.reset(); asmTotal = 0; asmNext = 0;
        plaintextBlocked = false;
        pairing.reset();
    }

    synchronized byte[] assemblerFeed(byte[] packet) {
        if (packet.length < 3 || (packet[0] & 0xff) != 0xFE) return packet;
        int index = packet[1] & 0xff;
        int total = packet[2] & 0xff;
        if (total == 0) { asmBuf.reset(); asmTotal = 0; asmNext = 0; return null; }
        if (index == 0 || total != asmTotal) { asmBuf.reset(); asmTotal = total; asmNext = 0; }
        if (index != asmNext || index >= asmTotal) { asmBuf.reset(); asmTotal = 0; asmNext = 0; return null; }
        asmBuf.write(packet, 3, packet.length - 3);
        asmNext = index + 1;
        if (asmNext < asmTotal) return null;
        byte[] out = asmBuf.toByteArray();
        asmBuf.reset(); asmTotal = 0; asmNext = 0;
        return out;
    }

    static List<byte[]> encodeChunks(byte[] data, int mtu) {
        int notifyMax = Math.min(mtu > 3 ? mtu - 3 : 20, 160);
        int usable = Math.max(1, notifyMax - 3);
        List<byte[]> out = new ArrayList<>();
        List<byte[]> fragments = new ArrayList<>();
        for (int i = 0; i < data.length; i += usable) {
            fragments.add(Arrays.copyOfRange(data, i, Math.min(data.length, i + usable)));
        }
        if (fragments.isEmpty()) fragments.add(new byte[0]);
        int total = fragments.size();
        for (int i = 0; i < total; i++) {
            byte[] frag = fragments.get(i);
            byte[] packet = new byte[3 + frag.length];
            packet[0] = (byte) 0xFE;
            packet[1] = (byte) i;
            packet[2] = (byte) total;
            System.arraycopy(frag, 0, packet, 3, frag.length);
            out.add(packet);
        }
        return out;
    }

    // ---------- dispatch (mirrors ble_setup.handle_message) ----------

    void handleMessage(byte[] raw, boolean decrypted) {
        JSONObject command;
        try {
            command = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        } catch (Exception e) {
            host.log("Invalid command JSON (" + raw.length + " bytes)");
            sendStatus("error_invalid_command", 0);
            return;
        }
        String action = command.optString("action", "");
        host.log("RX action: " + (action.isEmpty() ? "?" : action) + (decrypted ? " (encrypted)" : ""));

        if (!decrypted && "pairing_client_hello".equals(action)) {
            handleHello(command);
        } else if (!decrypted && "pairing_encrypted".equals(action)) {
            handleRecord(command);
        } else if ("get_device_info".equals(action)) {
            sendJson(deviceInfo());
        } else if (!decrypted && plaintextBlocked) {
            host.log("Plaintext command ignored after pairing started: " + action);
        } else if (!decrypted && SENSITIVE_ACTIONS.contains(action)) {
            sendStatus("error_encryption_required", 0);
        } else if (decrypted && "pairing_client_finished".equals(action)) {
            handleClientFinished(command);
        } else if (decrypted && SENSITIVE_ACTIONS.contains(action) && !pairing.confirmed()) {
            sendStatus("error_pairing_confirm_required", 0);
        } else if (decrypted && "wifi_scan".equals(action)) {
            handleWifiScan();
        } else if (decrypted && "provision_v2".equals(action)) {
            handleProvision(command);
        } else {
            sendStatus("error_unknown_action", 0);
        }
    }

    JSONObject deviceInfo() {
        try {
            JSONObject info = new JSONObject();
            info.put("type", "device_info");
            // node_id filled from pairing fields below via deviceInfoFields extras
            JSONObject fields = pairing.deviceInfoFields();
            info.put("node_id", pairingNodeId());
            info.put("version", version);
            java.util.Iterator<String> keys = fields.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                info.put(k, fields.get(k));
            }
            info.put("build_sha", "");
            info.put("network_ready", host.isOnline());
            return info;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private String pairingNodeId() {
        return nodeId;
    }

    private String nodeId;
    public void setNodeId(String nodeId) { this.nodeId = nodeId; }

    void handleHello(JSONObject command) {
        final JSONObject ready;
        try {
            ready = pairing.handleHello(command);
        } catch (Pairing.PairingError e) {
            sendStatus(e.status, 0);
            return;
        }
        plaintextBlocked = true;
        host.log("Handshake OK — sending pairing_ready (session " + ready.optString("session_id") + ")");
        sendJson(ready);
    }

    void handleRecord(JSONObject envelope) {
        final String plaintext;
        try {
            plaintext = pairing.decrypt(envelope);
        } catch (Pairing.PairingError e) {
            sendStatus(e.status, 0);
            host.disconnectClient(300);
            return;
        }
        handleMessage(plaintext.getBytes(StandardCharsets.UTF_8), true);
    }

    void handleClientFinished(JSONObject command) {
        int generation = pairing.handleClientFinished(command);
        if (generation == 0) {
            sendStatus("error_pairing_decrypt", 0);
            host.disconnectClient(300);
            return;
        }
        host.log("** PAIRING CONFIRMED (app consent) **");
        sendStatus("pairing_confirmed", generation);
    }

    void handleWifiScan() {
        try {
            JSONArray networks = new JSONArray();
            if (host.isOnline()) {
                JSONObject entry = new JSONObject();
                String ssid = host.wifiSsid();
                entry.put("ssid", ssid != null ? ssid : "Current connection");
                entry.put("rssi", -40);
                entry.put("secure", false);
                networks.put(entry);
            }
            JSONObject result = new JSONObject();
            result.put("type", "wifi_scan_result");
            result.put("networks", networks);
            sendEncryptedJson(result, 0);
        } catch (Exception e) {
            host.log("wifi_scan failed: " + e.getMessage());
        }
    }

    static String text(JSONObject o, String key) {
        Object v = o.opt(key);
        return v instanceof String ? (String) v : "";
    }

    void handleProvision(final JSONObject command) {
        if (!(command.opt("ssid") instanceof String)
                || !(command.opt("password") instanceof String)
                || text(command, "access_token").isEmpty()
                || text(command, "refresh_token").isEmpty()
                || !"device".equals(text(command, "token_type"))) {
            sendStatus("error_missing_credentials", 0);
            return;
        }
        final int generation;
        synchronized (this) {
            if (provisioning) {
                sendStatus("error_operation_in_progress", 0);
                return;
            }
            generation = pairing.markProvisioning();
            if (generation == 0) {
                sendStatus("error_pairing_confirm_required", 0);
                return;
            }
            provisioning = true;
        }
        // Wi-Fi fields deliberately dropped: this device sets up only when
        // already online (same as the Linux gadget).
        final Credentials credentials = new Credentials();
        credentials.accessToken = text(command, "access_token");
        credentials.refreshToken = text(command, "refresh_token");
        credentials.username = text(command, "username");
        credentials.apiUrl = text(command, "api_url");
        credentials.apiUrlV2 = text(command, "api_url_v2");
        credentials.noiseHost = text(command, "noise_host");
        host.log("Provision received (fields: access_token, refresh_token, username, api urls, noise host) — verifying with the API…");
        new Thread(new Runnable() {
            @Override public void run() { runProvision(credentials, generation); }
        }, "provision").start();
    }

    void runProvision(Credentials credentials, final int generation) {
        try {
            sendStatus("wifi_connecting", generation);
            if (!host.isOnline()) {
                pairing.extendProvisioning(generation);
                sendStatus("wifi_failed", generation);
                return;
            }
            sendStatus("wifi_connected", generation);
            try {
                host.provision(credentials, generation);
            } catch (ProvisionFailed e) {
                host.log("Provisioning failed: " + e.status);
                sendStatus(e.status, generation);
                host.disconnectClient(500);
                return;
            }
            sendStatus("auth_ok", generation);
            host.log("** SETUP COMPLETE — device token saved **");
            host.onSetupComplete();
        } finally {
            synchronized (this) { provisioning = false; }
        }
    }

    // ---------- sending ----------

    void sendStatus(String status, int generation) {
        JSONObject envelope = pairing.encryptStatus(status, generation);
        if (envelope != null) {
            int counter = envelope.optInt("_counter_int", -1);
            envelope.remove("_counter_int");
            sendRaw(envelope.toString());
            host.log("TX status (encrypted #" + counter + "): " + status);
            return;
        }
        if (generation != 0 || plaintextBlocked || !PLAINTEXT_STATUSES.contains(status)) {
            host.log("TX status suppressed: " + status);
            return;
        }
        List<byte[]> single = new ArrayList<>();
        single.add(status.getBytes(StandardCharsets.UTF_8));
        host.sendPackets(single);
        host.log("TX status (plaintext): " + status);
    }

    void sendJson(JSONObject obj) {
        sendRaw(obj.toString());
        host.log("TX " + obj.optString("type", "json"));
    }

    void sendEncryptedJson(JSONObject obj, int generation) {
        JSONObject envelope = pairing.encryptJson(obj.toString(), generation);
        if (envelope == null) {
            host.log("TX " + obj.optString("type") + " suppressed: no session");
            return;
        }
        int counter = envelope.optInt("_counter_int", -1);
        envelope.remove("_counter_int");
        sendRaw(envelope.toString());
        host.log("TX " + obj.optString("type") + " (encrypted #" + counter + ")");
    }

    void sendRaw(String text) {
        List<byte[]> packets = encodeChunks(text.getBytes(StandardCharsets.UTF_8), host.mtu());
        host.sendPackets(packets);
    }
}
