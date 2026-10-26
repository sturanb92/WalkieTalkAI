package com.stuart.walkietalkie;

import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import javax.crypto.KeyAgreement;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import java.util.function.Supplier;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Java port of the device side of Muse Gadget pairing protocol v5
 * (muse-gadget-sdk/linux pairing.py), community mode:
 * pairing_auth "none", policy "confirm_app".
 */
public class Pairing {

    public static final int VERSION = 5;
    public static final String MODEL = "hatch_link";
    public static final String SUITE = "p256-hkdf-sha256-aes-gcm-v1";
    public static final String AUTH_COMMUNITY = "none";
    public static final String POLICY_APP = "confirm_app";
    static final String RECORD_LABEL = "hatch-link ble setup v1";
    static final byte[] SESSION_ID_LABEL = "hatch-link session id v1".getBytes(StandardCharsets.UTF_8);

    public static final String ERROR_INVALID_HELLO = "error_pairing_invalid_hello";
    public static final String ERROR_DECRYPT = "error_pairing_decrypt";

    static final int ST_IDLE = 0, ST_WAIT_FINISHED = 1, ST_READY = 2, ST_PROVISIONING = 3;
    static final long TIMEOUT_FINISHED_MS = 60_000;
    static final long TIMEOUT_CONFIRMED_MS = 120_000;
    static final long TIMEOUT_PROVISIONING_MS = 120_000;

    public static class PairingError extends Exception {
        public final String status;
        PairingError(String status) { super(status); this.status = status; }
    }

    private final String nodeId, deviceId, mac, fwVersion;
    private final Supplier<String> sdkToken;
    private java.util.function.Consumer<String> diag;

    public void setDiag(java.util.function.Consumer<String> diag) { this.diag = diag; }
    private void diag(String msg) { if (diag != null) diag.accept(msg); }

    private int state = ST_IDLE;
    private long deadline = 0;
    private int generation = 0;
    private byte[] rxKey, txKey;
    private String sessionIdB64 = "";
    private int rxCounter = 0, txCounter = 0;

    public Pairing(String nodeId, String mac, String fwVersion, Supplier<String> sdkToken) {
        this.nodeId = nodeId;
        this.mac = mac;
        this.deviceId = "hatch-link:" + mac;
        this.fwVersion = fwVersion;
        this.sdkToken = sdkToken;
    }

    // ---------- helpers ----------

    static String b64urlEncode(byte[] data) {
        return Base64.encodeToString(data, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    static byte[] b64urlDecode(String text, int maxChars) throws PairingError {
        if (text == null || text.isEmpty() || text.length() > maxChars || text.length() % 4 == 1
                || !text.matches("[A-Za-z0-9_-]+")) {
            throw new PairingError(ERROR_DECRYPT);
        }
        String padded = text + "====".substring(0, (4 - text.length() % 4) % 4);
        try {
            return Base64.decode(padded, Base64.URL_SAFE);
        } catch (IllegalArgumentException e) {
            throw new PairingError(ERROR_DECRYPT);
        }
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static byte[] hkdfExpand(byte[] prk, byte[] info, int length) {
        // HKDF-Expand (RFC 5869), hash len 32
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] t = new byte[0];
        int counter = 1;
        while (out.size() < length) {
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            buf.write(t, 0, t.length);
            buf.write(info, 0, info.length);
            buf.write(counter);
            t = hmacSha256(prk, buf.toByteArray());
            out.write(t, 0, t.length);
            counter++;
        }
        byte[] result = out.toByteArray();
        return result.length == length ? result : Arrays.copyOf(result, length);
    }

    static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info, int length) {
        byte[] prk = hmacSha256(salt, ikm); // extract
        return hkdfExpand(prk, info, length);
    }

    static ECParameterSpec p256Params() {
        try {
            java.security.AlgorithmParameters ap = java.security.AlgorithmParameters.getInstance("EC");
            ap.init(new ECGenParameterSpec("secp256r1"));
            return ap.getParameterSpec(ECParameterSpec.class);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static byte[] encodePoint(ECPoint w) {
        byte[] out = new byte[65];
        out[0] = 0x04;
        byte[] x = toFixed32(w.getAffineX().toByteArray());
        byte[] y = toFixed32(w.getAffineY().toByteArray());
        System.arraycopy(x, 0, out, 1, 32);
        System.arraycopy(y, 0, out, 33, 32);
        return out;
    }

    static byte[] toFixed32(byte[] b) {
        byte[] out = new byte[32];
        int srcPos = Math.max(0, b.length - 32);
        int len = Math.min(32, b.length);
        System.arraycopy(b, srcPos, out, 32 - len, len);
        return out;
    }

    static byte[] aesGcm(byte[] key, byte[] nonce, byte[] aad, byte[] data, boolean encrypt) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        if (aad != null) c.updateAAD(aad);
        return c.doFinal(data);
    }

    static byte[] recordNonce(int direction, int counter) {
        // Counter is widened to long BEFORE shifting: Java masks int shift
        // distances mod 32, so (counter >>> 32) on an int is counter >>> 0 —
        // that bug put a second copy of the counter at byte 7 and was
        // invisible at counter 0 (all zeros either way). Found 2026-10-21
        // after two live pairing attempts failed on record counter 1.
        byte[] n = new byte[12];
        n[0] = (byte) direction;
        long c = counter & 0xffffffffL;
        for (int i = 0; i < 8; i++) n[4 + i] = (byte) (c >>> (56 - 8 * i));
        return n;
    }

    static byte[] recordAad(String sessionIdB64, int direction, int counter) {
        String arrow = direction == 0 ? "m2d" : "d2m";
        return (RECORD_LABEL + "|" + sessionIdB64 + "|" + arrow + "|" + counter)
                .getBytes(StandardCharsets.UTF_8);
    }

    // ---------- session state ----------

    private boolean expiredLocked() {
        if (state == ST_IDLE || System.currentTimeMillis() <= deadline) return false;
        clearLocked();
        return true;
    }

    private void clearLocked() {
        state = ST_IDLE;
        deadline = 0;
        rxKey = null; txKey = null;
        sessionIdB64 = "";
        rxCounter = 0; txCounter = 0;
    }

    private void resetLocked() {
        generation++;
        clearLocked();
    }

    public synchronized void reset() { resetLocked(); }

    public synchronized boolean confirmed() {
        expiredLocked();
        return state == ST_READY || state == ST_PROVISIONING;
    }

    public synchronized JSONObject deviceInfoFields() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("device_id", deviceId);
        o.put("mac", mac);
        o.put("model", MODEL);
        o.put("pairing_protocol", VERSION);
        o.put("pairing_auth", AUTH_COMMUNITY);
        o.put("pairing_auth_epoch", 0);
        o.put("pairing_policy", POLICY_APP);
        return o;
    }

    // ---------- hello ----------

    public synchronized JSONObject handleHello(JSONObject message) throws PairingError {
        Object version = message.opt("version");
        boolean versionOk = (version instanceof Number) && ((Number) version).doubleValue() == VERSION;
        if (!versionOk
                || !AUTH_COMMUNITY.equals(message.optString("pairing_auth", ""))
                || !POLICY_APP.equals(message.optString("pairing_policy", ""))) {
            throw new PairingError(ERROR_INVALID_HELLO);
        }
        resetLocked();
        try {
            byte[] mobilePub = b64urlDecode(message.optString("mobile_pub", ""), 4096);
            byte[] mobileNonce = b64urlDecode(message.optString("mobile_nonce", ""), 4096);
            if (mobilePub.length != 65 || mobilePub[0] != 0x04 || mobileNonce.length != 16) {
                throw new PairingError(ERROR_INVALID_HELLO);
            }
            // Rebuild the peer public key from the uncompressed point.
            ECPoint point = new ECPoint(
                    new java.math.BigInteger(1, Arrays.copyOfRange(mobilePub, 1, 33)),
                    new java.math.BigInteger(1, Arrays.copyOfRange(mobilePub, 33, 65)));
            ECPublicKey peerKey = (ECPublicKey) KeyFactory.getInstance("EC")
                    .generatePublic(new ECPublicKeySpec(point, p256Params()));

            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair deviceKeyPair = kpg.generateKeyPair();
            byte[] devicePub = encodePoint(((ECPublicKey) deviceKeyPair.getPublic()).getW());
            byte[] deviceNonce = new byte[16];
            new SecureRandom().nextBytes(deviceNonce);

            KeyAgreement ka = KeyAgreement.getInstance("ECDH");
            ka.init(deviceKeyPair.getPrivate());
            ka.doPhase(peerKey, true);
            byte[] ecdhSecret = ka.generateSecret();

            String mobilePubB64 = b64urlEncode(mobilePub);
            String devicePubB64 = b64urlEncode(devicePub);
            String mobileNonceB64 = b64urlEncode(mobileNonce);
            String deviceNonceB64 = b64urlEncode(deviceNonce);

            String transcript = String.join("\n",
                    "hatch-link-pairing-v" + VERSION,
                    "version=" + VERSION,
                    "initiator_role=mobile",
                    "responder_role=link",
                    "device_id=" + deviceId,
                    "node_id=" + nodeId,
                    "mac=" + mac,
                    "model=" + MODEL,
                    "firmware_version=" + fwVersion,
                    "selected_cipher_suite=" + SUITE,
                    "pairing_auth=" + AUTH_COMMUNITY,
                    "pairing_auth_epoch=0",
                    "pairing_policy=" + POLICY_APP,
                    "confirm_timeout_seconds=0",
                    "mobile_pub=" + mobilePubB64,
                    "device_pub=" + devicePubB64,
                    "mobile_nonce=" + mobileNonceB64,
                    "device_nonce=" + deviceNonceB64);
            byte[] transcriptHash = sha256(transcript.getBytes(StandardCharsets.UTF_8));

            // derive_session_keys: returns (mobile_tx, mobile_rx, session_id);
            // device RX = mobile_tx, device TX = mobile_rx.
            byte[] saltInput = concat(mobileNonce, deviceNonce, transcriptHash);
            byte[] salt = sha256(saltInput);
            byte[] sessionSecret = hkdf(salt, ecdhSecret, RECORD_LABEL.getBytes(StandardCharsets.UTF_8), 32);
            this.rxKey = hkdfExpand(sessionSecret, "mobile->device".getBytes(StandardCharsets.UTF_8), 32);
            this.txKey = hkdfExpand(sessionSecret, "device->mobile".getBytes(StandardCharsets.UTF_8), 32);
            byte[] sessionId = Arrays.copyOf(
                    sha256(concat(SESSION_ID_LABEL, transcriptHash, ecdhSecret)), 16);
            this.sessionIdB64 = b64urlEncode(sessionId);
            this.rxCounter = 0;
            this.txCounter = 0;
            this.state = ST_WAIT_FINISHED;
            this.deadline = System.currentTimeMillis() + TIMEOUT_FINISHED_MS;

            JSONObject ready = new JSONObject();
            ready.put("type", "pairing_ready");
            ready.put("version", VERSION);
            ready.put("device_id", deviceId);
            ready.put("node_id", nodeId);
            ready.put("mac", mac);
            ready.put("model", MODEL);
            ready.put("firmware_version", fwVersion);
            ready.put("pairing_auth", AUTH_COMMUNITY);
            ready.put("pairing_auth_epoch", 0);
            ready.put("pairing_policy", POLICY_APP);
            ready.put("device_pub", devicePubB64);
            ready.put("device_nonce", deviceNonceB64);
            ready.put("transcript_hash", b64urlEncode(transcriptHash));
            ready.put("session_id", sessionIdB64);
            return ready;
        } catch (PairingError e) {
            resetLocked();
            throw e;
        } catch (Exception e) {
            resetLocked();
            throw new PairingError(ERROR_INVALID_HELLO);
        }
    }

    static byte[] concat(byte[]... parts) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    // ---------- records ----------

    public synchronized String decrypt(JSONObject envelope) throws PairingError {
        if (expiredLocked() || state == ST_IDLE) {
            diag("DECRYPT FAIL stage=state (expired or idle, state=" + state + ")");
            resetLocked();
            throw new PairingError(ERROR_DECRYPT);
        }
        String envSession = envelope.optString("session_id", "");
        if (!sessionIdB64.equals(envSession)) {
            diag("DECRYPT FAIL stage=session (expected " + sessionIdB64 + ", got " + envSession + ")");
            resetLocked();
            throw new PairingError(ERROR_DECRYPT);
        }
        String counterText = envelope.optString("counter", "");
        if (!counterText.matches("[0-9]+")) {
            diag("DECRYPT FAIL stage=counter-parse ('" + counterText + "')");
            resetLocked();
            throw new PairingError(ERROR_DECRYPT);
        }
        long counterLong = Long.parseLong(counterText);
        if (counterLong != rxCounter) {
            diag("DECRYPT FAIL stage=counter (expected " + rxCounter + ", got " + counterLong + ")");
            resetLocked();
            throw new PairingError(ERROR_DECRYPT);
        }
        int counter = (int) counterLong;
        final byte[] ciphertext;
        final byte[] tag;
        try {
            ciphertext = b64urlDecode(envelope.optString("ciphertext", ""), 16384);
            tag = b64urlDecode(envelope.optString("tag", ""), 4096);
        } catch (PairingError e) {
            diag("DECRYPT FAIL stage=b64");
            resetLocked();
            throw e;
        }
        if (tag.length != 16) {
            diag("DECRYPT FAIL stage=tag-length (" + tag.length + ")");
            resetLocked();
            throw new PairingError(ERROR_DECRYPT);
        }
        byte[] sealed = concat(ciphertext, tag);
        try {
            byte[] plain = aesGcm(rxKey, recordNonce(0, counter), recordAad(sessionIdB64, 0, counter),
                    sealed, false);
            rxCounter++;
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception gcm) {
            diag("DECRYPT FAIL stage=gcm (" + gcm.getClass().getSimpleName() + ": " + gcm.getMessage()
                    + ") ct=" + ciphertext.length + "B counter=" + counter + " — probing variants (log-only)");
            probeVariants(sealed, counter);
            resetLocked();
            throw new PairingError(ERROR_DECRYPT);
        }
    }

    /** Diagnostic only: try alternative constructions, report which verifies. Never used for real traffic. */
    private void probeVariants(byte[] sealed, int counter) {
        Object[][] variants = {
                {"txKey, nonce dir0, aad dir0", txKey, recordNonce(0, counter), recordAad(sessionIdB64, 0, counter)},
                {"rxKey, nonce dir1, aad dir0", rxKey, recordNonce(1, counter), recordAad(sessionIdB64, 0, counter)},
                {"rxKey, nonce dir0, aad dir1(d2m)", rxKey, recordNonce(0, counter), recordAad(sessionIdB64, 1, counter)},
                {"rxKey, nonce/aad counter+1", rxKey, recordNonce(0, counter + 1), recordAad(sessionIdB64, 0, counter + 1)},
                {"rxKey, nonce/aad counter-1", rxKey, recordNonce(0, Math.max(0, counter - 1)), recordAad(sessionIdB64, 0, Math.max(0, counter - 1))},
                {"txKey, nonce dir1, aad dir1", txKey, recordNonce(1, counter), recordAad(sessionIdB64, 1, counter)},
        };
        for (Object[] v : variants) {
            try {
                byte[] plain = aesGcm((byte[]) v[1], (byte[]) v[2], (byte[]) v[3], sealed, false);
                String action = "?";
                try {
                    JSONObject o = new JSONObject(new String(plain, StandardCharsets.UTF_8));
                    action = o.optString("action", o.optString("type", "?"));
                } catch (Exception ignored) {}
                diag("DIAG: variant [" + v[0] + "] DECRYPTED (" + plain.length + "B, action=" + action + ")");
                return;
            } catch (Exception ignored) {}
        }
        diag("DIAG: no variant decrypted — keys themselves diverged after record 0");
    }

    public synchronized JSONObject encryptJson(String plaintext, int generationWanted) {
        if ((generationWanted != 0 && generationWanted != generation)
                || expiredLocked() || state == ST_IDLE) {
            return null;
        }
        try {
            int counter = txCounter;
            byte[] sealed = aesGcm(txKey, recordNonce(1, counter), recordAad(sessionIdB64, 1, counter),
                    plaintext.getBytes(StandardCharsets.UTF_8), true);
            txCounter++;
            JSONObject o = new JSONObject();
            o.put("type", "pairing_encrypted");
            o.put("session_id", sessionIdB64);
            o.put("counter", String.valueOf(counter));
            o.put("ciphertext", b64urlEncode(Arrays.copyOf(sealed, sealed.length - 16)));
            o.put("tag", b64urlEncode(Arrays.copyOfRange(sealed, sealed.length - 16, sealed.length)));
            o.put("_counter_int", counter); // local bookkeeping; stripped before send
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    public synchronized JSONObject encryptStatus(String status, int generationWanted) {
        try {
            JSONObject message = new JSONObject();
            message.put("type", "status");
            message.put("status", status);
            String token = sdkToken == null ? null : sdkToken.get();
            if (token != null && !token.isEmpty() && "pairing_confirmed".equals(status)) {
                message.put("sdk_token", token);
            }
            return encryptJson(message.toString(), generationWanted);
        } catch (JSONException e) {
            return null;
        }
    }

    // ---------- state transitions ----------

    public synchronized int handleClientFinished(JSONObject command) {
        boolean exact = command.length() == 1
                && "pairing_client_finished".equals(command.optString("action", ""));
        boolean ok = exact && !expiredLocked() && state == ST_WAIT_FINISHED && rxCounter == 1;
        if (!ok) {
            resetLocked();
            return 0;
        }
        generation++;
        state = ST_READY;
        deadline = System.currentTimeMillis() + TIMEOUT_CONFIRMED_MS;
        return generation;
    }

    public synchronized int markProvisioning() {
        if (!expiredLocked() && state == ST_READY) {
            generation++;
            state = ST_PROVISIONING;
            deadline = System.currentTimeMillis() + TIMEOUT_PROVISIONING_MS;
        }
        return state == ST_PROVISIONING ? generation : 0;
    }

    public synchronized boolean extendProvisioning(int generationWanted) {
        if (provisioningLocked(generationWanted)) {
            deadline = System.currentTimeMillis() + TIMEOUT_PROVISIONING_MS;
            return true;
        }
        return false;
    }

    public interface SaveFn { boolean run(); }

    public synchronized boolean commitProvisioning(int generationWanted, SaveFn save) {
        return provisioningLocked(generationWanted) && save.run();
    }

    private boolean provisioningLocked(int generationWanted) {
        return generationWanted != 0 && generationWanted == generation
                && !expiredLocked() && state == ST_PROVISIONING;
    }

    public synchronized int generation() { return generation; }
}
