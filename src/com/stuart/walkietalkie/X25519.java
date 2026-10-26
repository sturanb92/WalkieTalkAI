package com.stuart.walkietalkie;

import java.math.BigInteger;
import java.security.SecureRandom;

/**
 * Minimal X25519 (RFC 7748) on BigInteger. A Noise session needs only a
 * handful of DH operations, so clarity beats speed here. Verified offline
 * against the RFC 7748 section 5.2 and 6.1 test vectors.
 */
final class X25519 {
    private static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger A24 = BigInteger.valueOf(121665);
    private static final BigInteger BASE = BigInteger.valueOf(9);

    private X25519() {}

    static byte[] generatePrivate() {
        byte[] priv = new byte[32];
        new SecureRandom().nextBytes(priv);
        return priv;
    }

    /** Decode a little-endian u-coordinate, masking the top bit per RFC 7748. */
    private static BigInteger decodeU(byte[] in) {
        byte[] le = new byte[32];
        System.arraycopy(in, 0, le, 0, 32);
        le[31] &= 0x7f;
        return decodeLE(le);
    }

    private static BigInteger decodeLE(byte[] le) {
        BigInteger v = BigInteger.ZERO;
        for (int i = 31; i >= 0; i--) {
            v = v.shiftLeft(8).or(BigInteger.valueOf(le[i] & 0xff));
        }
        return v;
    }

    private static byte[] encodeU(BigInteger v) {
        byte[] out = new byte[32];
        BigInteger x = v.mod(P);
        for (int i = 0; i < 32; i++) {
            out[i] = (byte) x.intValue();
            x = x.shiftRight(8);
        }
        return out;
    }

    private static byte[] clamp(byte[] k) {
        byte[] out = k.clone();
        out[0] &= 248;
        out[31] &= 127;
        out[31] |= 64;
        return out;
    }

    /** Montgomery ladder: returns X25519(scalar, u) as 32 little-endian bytes. */
    static byte[] x25519(byte[] scalar, byte[] uBytes) {
        BigInteger k = decodeLE(clamp(scalar));
        BigInteger x1 = decodeU(uBytes);
        BigInteger x2 = BigInteger.ONE, z2 = BigInteger.ZERO;
        BigInteger x3 = x1, z3 = BigInteger.ONE;
        int swap = 0;
        for (int t = 254; t >= 0; t--) {
            int kt = k.testBit(t) ? 1 : 0;
            swap ^= kt;
            if (swap == 1) {
                BigInteger tmp = x2; x2 = x3; x3 = tmp;
                tmp = z2; z2 = z3; z3 = tmp;
            }
            swap = kt;
            BigInteger a = x2.add(z2).mod(P);
            BigInteger aa = a.multiply(a).mod(P);
            BigInteger b = x2.subtract(z2).mod(P);
            BigInteger bb = b.multiply(b).mod(P);
            BigInteger e = aa.subtract(bb).mod(P);
            BigInteger c = x3.add(z3).mod(P);
            BigInteger d = x3.subtract(z3).mod(P);
            BigInteger da = d.multiply(a).mod(P);
            BigInteger cb = c.multiply(b).mod(P);
            BigInteger s1 = da.add(cb).mod(P);
            x3 = s1.multiply(s1).mod(P);
            BigInteger s2 = da.subtract(cb).mod(P);
            z3 = x1.multiply(s2.multiply(s2).mod(P)).mod(P);
            x2 = aa.multiply(bb).mod(P);
            z2 = e.multiply(aa.add(A24.multiply(e).mod(P)).mod(P)).mod(P);
        }
        if (swap == 1) {
            BigInteger tmp = x2; x2 = x3; x3 = tmp;
            tmp = z2; z2 = z3; z3 = tmp;
        }
        BigInteger result = x2.multiply(z2.modInverse(P)).mod(P);
        return encodeU(result);
    }

    static byte[] publicKey(byte[] priv) {
        byte[] base = new byte[32];
        base[0] = 9;
        return x25519(priv, base);
    }

    /** DH with the low-order / all-zero checks the SDK performs. */
    static byte[] dh(byte[] priv, byte
[] pub) {
        if (pub.length != 32) throw new IllegalArgumentException("public key must be 32 bytes");
        for (byte[] low : LOW_ORDER) {
            boolean same = true;
            for (int i = 0; i < 32; i++) if (pub[i] != low[i]) { same = false; break; }
            if (same) throw new IllegalArgumentException("low-order public key rejected");
        }
        byte[] out = x25519(priv, pub);
        boolean zero = true;
        for (byte b : out) if (b != 0) { zero = false; break; }
        if (zero) throw new IllegalArgumentException("DH produced all-zero output");
        return out;
    }

    // The seven low-order points the SDK rejects (noise_xx.py X25519_LOW_ORDER_POINTS).
    private static final byte[][] LOW_ORDER = buildLowOrder();

    private static byte[][] buildLowOrder() {
        byte[][] pts = new byte[7][32];
        pts[0] = new byte[32]; // 0
        pts[1][0] = 1;        // 1
        pts[2] = fromHex("e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800");
        pts[3] = fromHex("5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157");
        pts[4] = fromHex("ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f");
        pts[5] = fromHex("edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f");
        pts[6] = fromHex("eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f");
        return pts;
    }

    private static byte[] fromHex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }
}
