package com.stuart.walkietalkie;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Noise_XX_25519_AESGCM_SHA256, mirroring the Muse gadget SDK's
 * musegadget/noise implementation (noise_xx.py) construction-for-construction:
 * protocol name zero-padded to 32 bytes as the initial h/ck, empty prologue,
 * HKDF = HMAC-SHA256 chain, AES-GCM with nonce 00000000 || u64be(counter).
 *
 * Key generation is injectable so offline tests can pin the ephemeral and
 * static keys and compare wire bytes against the SDK's Python build.
 */
final class Noise {
    private Noise() {}

    static final class NoiseException extends Exception {
        NoiseException(String msg) { super(msg); }
        NoiseException(String msg, Throwable cause) { super(msg, cause); }
    }

    interface KeyGen {
        byte[] nextPrivate();
    }

    private static final KeyGen RANDOM_KEYS = new KeyGen() {
        @Override public byte[] nextPrivate() { return X25519.generatePrivate(); }
    };

    // ---------- primitives ----------

    static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) md.update(p);
            return md.digest();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Noise HKDF: returns 2 or 3 32-byte outputs. */
    static byte[][] hkdf(byte[] ck, byte[] ikm, int numOutputs) {
        byte[] tempKey = hmacSha256(ck, ikm);
        byte[] o1 = hmacSha256(tempKey, new byte[]{1});
        byte[] o2 = hmacSha256(tempKey, concat(o1, new byte[]{2}));
        if (numOutputs == 2) return new byte[][]{o1, o2};
        byte[] o3 = hmacSha256(tempKey, concat(o2, new byte[]{3}));
        return new byte[][]{o1, o2, o3};
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    private static byte[] aesGcm(boolean encrypt, byte[] key, long nonce, byte[] ad, byte[] data)
            throws NoiseException {
        try {
            byte[] iv = new byte[12];
            for (int i = 0; i < 8; i++) iv[4 + i] = (byte) (nonce >>> (56 - 8 * i));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                    new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            if (ad != null && ad.length > 0) c.updateAAD(ad);
            return c.doFinal(data);
        } catch (Exception e) {
            throw new NoiseException("AES-GCM " + (encrypt ? "encrypt" : "decrypt") + " failed", e);
        }
    }

    // ---------- CipherState ----------

    static final class CipherState {
        private byte[] key; // null = unkeyed
        private long nonce = 0;

        void initializeKey(byte[] k) {
            if (k.length != 32) throw new IllegalArgumentException("AES-GCM key must be 32 bytes");
            key = k.clone();
            nonce = 0;
        }

        boolean hasKey() { return key != null; }

        byte[] encryptWithAd(byte[] ad, byte[] plaintext) throws NoiseException {
            if (key == null) return plaintext;
            return aesGcm(true, key, nonce++, ad, plaintext);
        }

        byte[] decryptWithAd(byte[] ad, byte[] ciphertext) throws NoiseException {
            if (key == null) return ciphertext;
            return aesGcm(false, key, nonce++, ad, ciphertext);
        }
    }

    // ---------- SymmetricState ----------

    private static final class SymmetricState {
        private byte[] ck;
        private byte[] h;
        private CipherState cipher = new CipherState();

        void initialize() {
            byte[] name = "Noise_XX_25519_AESGCM_SHA256".getBytes(StandardCharsets.US_ASCII);
            byte[] padded = new byte[32];
            System.arraycopy(name, 0, padded, 0, name.length);
            h = padded;
            ck = h.clone();
            mixHash(new byte[0]);
        }

        void mixHash(byte[] data) {
            h = sha256(h, data);
        }

        void mixKey(byte[] ikm) {
            byte[][] out = hkdf(ck, ikm, 2);
            ck = out[0];
            cipher = new CipherState();
            cipher.initializeKey(out[1]);
        }

        byte[] encryptAndHash(byte[] plaintext) throws NoiseException {
            byte[] ct = cipher.encryptWithAd(h, plaintext);
            mixHash(ct);
            return ct;
        }

        byte[] decryptAndHash(byte[] ciphertext) throws NoiseException {
            byte[] pt = cipher.decryptWithAd(h, ciphertext);
            mixHash(ciphertext);
            return pt;
        }

        CipherState[] split() {
            byte[][] out = hkdf(ck, new byte[0], 2);
            CipherState c1 = new CipherState();
            c1.initializeKey(out[0]);
            CipherState c2 = new CipherState();
            c2.initializeKey(out[1]);
            return new CipherState[]{c1, c2};
        }

        byte[] handshakeHash() { return h.clone(); }
    }

    // ---------- XX initiator ----------

    static final class Initiator {
        private final SymmetricState ss = new SymmetricState();
        private final KeyGen keyGen;
        private byte[] ePriv, sPriv;
        private byte[] re, rs;
        private int phase = 0; // 0 created, 1 initialized, 2 msg1 sent, 3 msg2 read, 4 msg3 sent

        Initiator() { this(RANDOM_KEYS); }

        Initiator(KeyGen keyGen) { this.keyGen = keyGen; }

        void initialize() {
            if (phase != 0) throw new IllegalStateException("initialize out of phase");
            ss.initialize();
         
            phase = 1;
        }

        byte[] writeMessage1() throws NoiseException {
            if (phase != 1) throw new IllegalStateException("writeMessage1 out of phase");
            ePriv = keyGen.nextPrivate();
            byte[] ePub = X25519.publicKey(ePriv);
            ss.mixHash(ePub);
            ss.encryptAndHash(new byte[0]);
            phase = 2;
            return ePub;
        }

        byte[] readMessage2(byte[] msg) throws NoiseException {
            if (phase != 2) throw new IllegalStateException("readMessage2 out of phase");
            if (msg.length < 32 + 48 + 16) throw new NoiseException("message 2 too short: " + msg.length);
            int off = 0;
            re = Arrays.copyOfRange(msg, off, off + 32);
            off += 32;
            ss.mixHash(re);
            ss.mixKey(X25519.dh(ePriv, re));
            rs = ss.decryptAndHash(Arrays.copyOfRange(msg, off, off + 48));
            off += 48;
            ss.mixKey(X25519.dh(ePriv, rs));
            byte[] payload = ss.decryptAndHash(Arrays.copyOfRange(msg, off, msg.length));
            phase = 3;
            return payload;
        }

        byte[] writeMessage3() throws NoiseException {
            if (phase != 3) throw new IllegalStateException("writeMessage3 out of phase");
            sPriv = keyGen.nextPrivate();
            byte[] sPub = X25519.publicKey(sPriv);
            byte[] encS = ss.encryptAndHash(sPub);
            ss.mixKey(X25519.dh(sPriv, re));
            byte[] encPayload = ss.encryptAndHash(new byte[0]);
            phase = 4;
            return concat(encS, encPayload);
        }

        /** Returns {sendCipher, recvCipher} for the initiator, as the SDK's split does. */
        CipherState[] split() {
            if (phase != 4) throw new IllegalStateException("split out of phase");
            phase = 5;
            return ss.split();
        }

        byte[] remoteStaticPublicKey() { return rs == null ? null : rs.clone(); }

        byte[] handshakeHash() { return ss.handshakeHash(); }
    }
}
