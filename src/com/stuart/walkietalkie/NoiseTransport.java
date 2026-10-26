package com.stuart.walkietalkie;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The HTTP-over-Noise transport from musegadget/noise (transport.py,
 * envelope.py, framing.py), client side: application requests out,
 * responses / body chunks / resets in. Protobuf envelopes, chunked at
 * 65489 payload bytes per NoiseTransportFrame, each frame AES-GCM sealed
 * with the session's send CipherState (empty AD).
 */
final class NoiseTransport {
    static final int MAX_CHUNK_PAYLOAD = 65489;

    static final class Header {
        final String key;
        final String value;
        Header(String key, String value) { this.key = key; this.value = value; }
    }

    /** A completed inbound frame after decryption + reassembly + envelope decode. */
    static final class Decoded {
        String kind; // "response" | "body_chunk" | "reset"
        long streamId;
        // response fields
        int status;
        List<Header> headers = new ArrayList<>();
        byte[] body = new byte[0];
        boolean endBody;
        // body_chunk fields
        byte[] data = new byte[0];
        // reset fields
        int resetCode;
        String resetReason = "";
    }

    static final class EncryptedRequest {
        long streamId;
        List<byte[]> frames;
    }

    private final Noise.CipherState sendCipher;
    private final Noise.CipherState recvCipher;
    private long nextStreamId = 1;
    private final SecureRandom random = new SecureRandom();

    // inbound chunk reassembly, keyed by chunk_id
    private static final class Assembly {
        int total;
        int totalBytes;
        final Map<Integer, byte[]> chunks = new HashMap<>();
    }
    private final Map<Long, Assembly> pending = new HashMap<>();

    NoiseTransport(Noise.CipherState sendCipher, Noise.CipherState recvCipher) {
        this.sendCipher = sendCipher;
        this.recvCipher = recvCipher;
    }

    // ---------- envelope encoding ----------

    static byte[] encodeHeader(Header h) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!h.key.isEmpty()) Proto.writeStringField(out, 1, h.key);
        if (!h.value.isEmpty()) Proto.writeStringField(out, 2, h.value);
        return out.toByteArray();
    }

    static byte[] encodeApplicationRequest(String verb, String path, List<Header> headers,
                                             byte[] body, boolean endBody) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!verb.isEmpty()) Proto.writeStringField(out, 1, verb);
        if (!path.isEmpty()) Proto.writeStringField(out, 2, path);
        if (headers != null) {
            for (Header h : headers) Proto.writeBytesField(out, 3, encodeHeader(h));
        }
        if (body != null && body.length > 0) Proto.writeBytesField(out, 4, body);
        if (endBody) Proto.writeBoolField(out, 5, true);
        return out.toByteArray();
    }

    static byte[] encodeBodyChunk(byte[] data, boolean endBody) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (data != null && data.length > 0) Proto.writeBytesField(out, 1, data);
        if (endBody) Proto.writeBoolField(out, 2, true);
        return out.toByteArray();
    }

    static byte[] encodeReset(int code, String reason) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (code != 0) Proto.writeVarintField(out, 1, code);
        if (reason != null && !reason.isEmpty()) Proto.writeStringField(out, 2, reason);
        return out.toByteArray();
    }

    /** ServiceFrame: field 1 stream_id, then one of 2=request 3=response 4=body_chunk 5=reset. */
    static byte[] encodeServiceFrame(long streamId, int kindField, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (streamId != 0) Proto.writeVarintField(out, 1, streamId);
        Proto.writeBytesField(out, kindField, payload);
        return out.toByteArray();
    }

    /** ServiceRequest for the daemon service (0): field 1 omitted, field 2 = payload. */
    static byte[] encodeServiceRequest(byte[] serviceFrameBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (serviceFrameBytes.length > 0) Proto.writeBytesField(out, 2, serviceFrameBytes);
        return out.toByteArray();
    }

    static byte[] encodeNoiseFrame(long chunkId, int chunkIndex, int totalChunks, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (chunkId != 0) Proto.writeVarintField(out, 1, chunkId);
        if (chunkIndex != 0) Proto.writeVarintField(out, 2, chunkIndex);
        if (totalChunks != 0) Proto.writeVarintField(out, 3, totalChunks);
        if (payload.length > 0) Proto.writeBytesField(out, 4, payload);
        return out.toByteArray();
    }

    // ---------- sending ----------

    private List<byte[]> encryptServiceFrameBytes(byte[] serviceFrameBytes) throws Noise.NoiseException {
        byte[] requestBytes = encodeServiceRequest(serviceFrameBytes);
        long chunkId = random.nextLong();
        int total = Math.max(1, (requestBytes.length + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD);
        List<byte[]> out = new ArrayList<>();
        if (requestBytes.length == 0) {
            out.add(sendCipher.encryptWithAd(new byte[0],
                    encodeNoiseFrame(chunkId, 0, 1, new byte[0])));
            return out;
        }
        for (int i = 0; i < total; i++) {
            int start = i * MAX_CHUNK_PAYLOAD;
            int len = Math.min(MAX_CHUNK_PAYLOAD, requestBytes.length - start);
            byte[] part = new byte[len];
            System.arraycopy(requestBytes, start, part, 0, len);
            out.add(sendCipher.encryptWithAd(new byte[0], encodeNoiseFrame(chunkId, i, total, part)));
        }
        return out;
    }

    /** Test hook: same as above but with a pinned chunk_id so offline vectors can match. */
    List<byte[]> encryptServiceFrameBytesPinned(byte[] serviceFrameBytes, long chunkId)
            throws Noise.NoiseException {
        byte[] requestBytes = encodeServiceRequest(serviceFrameBytes);
        int total = Math.max(1, (requestBytes.length + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD);
        List<byte[]> out = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            int start = i * MAX_CHUNK_PAYLOAD;
            int len = Math.min(MAX_CHUNK_PAYLOAD, Math.max(0, requestBytes.length - start));
            byte[] part = new byte[len];
            if (len > 0) System.arraycopy(requestBytes, start, part, 0, len);
            out.add(sendCipher.encryptWithAd(new byte[0], encodeNoiseFrame(chunkId, i, total, part)));
        }
        return out;
    }

    EncryptedRequest encryptHttpRequest(String verb, String path, byte[] body,
                                        List<Header> headers) throws Noise.NoiseException {
        return request(verb, path, body, headers, true);
    }

    EncryptedRequest startStreamRequest(String verb, String path,
                                        List<Header> headers) throws Noise.NoiseException {
        return request(verb, path, new byte[0], headers, false);
    }

    private EncryptedRequest request(String verb, String path, byte[] body,
                                     List<Header> headers, boolean endBody) throws Noise.NoiseException {
        EncryptedRequest r = new EncryptedRequest();
        r.streamId = nextStreamId++;
        byte[] appReq = encodeApplicationRequest(verb, path, headers, body, endBody);
        r.frames = encryptServiceFrameBytes(encodeServiceFrame(r.streamId, 2, appReq));
        return r;
    }

    List<byte[]> encryptBodyChunk(long streamId, byte[] data, boolean endBody) throws Noise.NoiseException {
        return encryptServiceFrameBytes(encodeServiceFrame(streamId, 4, encodeBodyChunk(data, endBody)));
    }

    List<byte[]> encryptReset(long streamId, String reason) throws Noise.NoiseException {
        return encryptServiceFrameBytes(encodeServiceFrame(streamId, 5, encodeReset(1, reason)));
    }

    // ---------- receiving ----------

    /** Returns null when the frame only advances a multi-chunk assembly. */
    Decoded decryptFrame(byte[] ciphertext) throws Noise.NoiseException {
        byte[] plain = recvCipher.decryptWithAd(new byte[0], ciphertext);
        byte[] reassembled = decodeNoiseFrame(plain);
        if (reassembled == null) return null;
        // ServiceResponse: field 1 = payload bytes.
        byte[] payload = null;
        Proto.Reader r = new Proto.Reader(reassembled);
        while (r.hasNext() && r.next()) {
            if (r.field == 1 && r.wireType == Proto.WIRE_DELIMITED) payload = r.readBytes();
            else r.skip();
        }
        if (payload == null || payload.length == 0) {
            throw new Noise.NoiseException("empty ServiceResponse payload");
        }
        return decodeServiceFrame(payload);
    }

    private byte[] decodeNoiseFrame(byte[] frameBytes) {
        long chunkId = 0;
        int chunkIndex = 0;
        int totalChunks = 1;
        byte[] payload = new byte[0];
        Proto.Reader r = new Proto.Reader(frameBytes);
        while (r.hasNext() && r.next()) {
            switch (r.field) {
                case 1: chunkId = r.readVarint(); break;
                case 2: chunkIndex = (int) r.readVarint(); break;
                case 3: totalChunks = (int) r.readVarint(); break;
                case 4: payload = r.readBytes(); break;
                default: r.skip();
            }
        }
        if (totalChunks < 1 || totalChunks > 256) throw new IllegalArgumentException("bad totalChunks");
        if (chunkIndex < 0 || chunkIndex >= totalChunks) throw new IllegalArgumentException("bad chunkIndex");
        Assembly a = pending.get(chunkId);
        if (a == null) {
            a = new Assembly();
            a.total = totalChunks;
            pending.put(chunkId, a);
        }
        if (a.total != totalChunks) {
            pending.remove(chunkId);
            throw new IllegalArgumentException("inconsistent totalChunks");
        }
        a.chunks.put(chunkIndex, payload);
        a.totalBytes += payload.length;
        if (a.chunks.size() < a.total) return null;
        pending.remove(chunkId);
        if (a.total == 1) return a.chunks.get(0);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < a.total; i++) {
            byte[] part = a.chunks.get(i);
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    private Decoded decodeServiceFrame(byte[] data) {
        Decoded d = new Decoded();
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasNext() && r.next()) {
            switch (r.field) {
                case 1: d.streamId = r.readVarint(); break;
                case 3: {
                    d.kind = "response";
                    byte[] msg = r.readBytes();
                    Proto.Reader m = new Proto.Reader(msg);
                    while (m.hasNext() && m.next()) {
                        switch (m.field) {
                            case 1: d.status = (int) m.readVarint(); break;
                            case 2: d.headers.add(decodeHeader(m.readBytes())); break;
                            case 3: d.body = m.readBytes(); break;
                            case 4: d.endBody = m.readVarint() != 0; break;
                            default: m.skip();
                        }
                    }
                    break;
                }
                case 4: {
                    d.kind = "body_chunk";
                    byte[] msg = r.readBytes();
                    Proto.Reader m = new Proto.Reader(msg);
                    while (m.hasNext() && m.next()) {
                        switch (m.field) {
                            case 1: d.data = m.readBytes(); break;
                            case 2: d.endBody = m.readVarint() != 0; break;
                            default: m.skip();
                        }
                    }
                    break;
                }
                case 5: {
                    d.kind = "reset";
                    byte[] msg = r.readBytes();
                    Proto.Reader m = new Proto.Reader(msg);
                    while (m.hasNext() && m.next()) {
                        switch (m.field) {
                            case 1: d.resetCode = (int) m.readVarint(); break;
                            case 2: d.resetReason = m.readString(); break;
                            default: m.skip();
                        }
                    }
                    break;
                }
                default: r.skip();
            }
        }
        if (d.kind == null) throw new IllegalArgumentException("service frame without payload kind");
        return d;
    }

    private Header decodeHeader(byte[] data) {
        String key = "", value = "";
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasNext() && r.next()) {
            if (r.field == 1) key = r.readString();
            else if (r.field == 2) value = r.readString();
            else r.skip();
        }
        return new Header(key, value);
    }
}
