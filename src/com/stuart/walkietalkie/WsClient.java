package com.stuart.walkietalkie;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal RFC 6455 WebSocket client over TLS — just what the Muse noise
 * endpoint needs: wss connect with extra headers (Authorization), binary
 * and text frames, fragmentation reassembly, ping->pong, masked sends,
 * close handshake. One reader thread; sends are synchronized.
 */
final class WsClient {
    interface Listener {
        void onBinary(byte[] data);
        void onText(String text);
        void onClosed(String reason);
        void onError(Exception e);
    }

    private final Listener listener;
    private SSLSocket socket;
    private InputStream in;
    private OutputStream out;
    private volatile boolean open = false;
    private final SecureRandom random = new SecureRandom();
    private final ByteArrayOutputStream fragmentBuffer = new ByteArrayOutputStream();
    private int fragmentOpcode = -1;

    WsClient(Listener listener) { this.listener = listener; }

    boolean isOpen() { return open; }

    /** Blocking connect incl. the HTTP upgrade. Throws IOException with HTTP status on refusal. */
    void connect(String url, Map<String, String> headers) throws IOException {
        URI uri = URI.create(url);
        String scheme = uri.getScheme();
        if (!"wss".equals(scheme) && !"ws".equals(scheme)) {
            throw new IOException("unsupported scheme: " + scheme);
        }
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : ("wss".equals(scheme) ? 443 : 80);
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();

        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        // v2.22 fail-fast: createSocket(host, port) connects with the
        // OS default timeout — a blackholed route could stall a
        // connect attempt for minutes. Connect explicitly at 6s and
        // hold the handshake + upgrade read to 10s, so a dead route
        // fails in seconds and the reconnect backoff stays in charge.
        socket = (SSLSocket) factory.createSocket();
        socket.connect(new InetSocketAddress(host, port), 6000);
        socket.setSoTimeout(10000);
        socket.startHandshake();
        in = socket.getInputStream();
        out = socket.getOutputStream();

        byte[] keyBytes = new byte[16];
        random.nextBytes(keyBytes);
        String key = Base64.getEncoder().encodeToString(keyBytes);
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host);
        if (port != 443 && port != 80) req.append(":").append(port);
        req.append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        req.append("\r\n");
        out.write(req.toString().getBytes("UTF-8"));
        out.flush();

        // Read the response head byte-by-byte until CRLFCRLF.
        ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        while ((b = in.read()) != -1) {
            headBuf.write(b);
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') {
                matched++;
                if (matched == 4) break;
            } else matched = (b == '\r') ? 1 : 0;
        }
        String head = headBuf.toString("ISO-8859-1");
        String firstLine = head.split("\r\n", 2)[0];
        if (!firstLine.contains("101")) {
            closeQuietly();
            throw new IOException("WebSocket upgrade refused: " + firstLine.trim());
        }
        open = true;
        socket.setSoTimeout(0);
        Thread reader = new Thread(new Runnable() {
            @Override public void run() { readLoop(); }
        }, "ws-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void readLoop() {
        try {
            while (open) {
                int b0 = in.read();
                if (b0 == -1) break;
                int b1 = in.read();
                if (b1 == -1) break;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0f;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                if (len == 126) len = (readByte() << 8) | readByte();
                else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
                }
                if (len < 0 || len > 16 * 1024 * 1024) throw new IOException("frame too large: " + len);
                byte[] maskKey = null;
                if (masked) {
                    maskKey = new byte[4];
                    readFully(maskKey);
                }
                byte[] payload = new byte[(int) len];
                readFully(payload);
                if (maskKey != null) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= maskKey[i & 3];
                }
                switch (opcode) {
                    case 0x9: // ping
                        sendFrame(0xA, payload);
                        break;
                    case 0xA: // pong
                        break;
                    case 0x8: // close
                        open = false;
                        listener.onClosed("server close frame");
                        closeQuietly();
                        return;
                    case 0x0: // continuation
                    case 0x1: // text
                    case 0x2: // binary
                        if (opcode != 0x0) {
                            fragmentOpcode = opcode;
                            fragmentBuffer.reset();
                        }
                        fragmentBuffer.write(payload, 0, payload.length);
                        if (fin) {
                            byte[] whole = fragmentBuffer.toByteArray();
                            int op = fragmentOpcode;
                            fragmentOpcode = -1;
                            fragmentBuffer.reset();
                            if (op == 0x2) listener.onBinary(whole);
                            else if (op == 0x1) listener.onText(new String(whole, "UTF-8"));
                        }
                        break;
                    default:
                        break;
                }
            }
        } catch (Exception e) {
            if (open) listener.onError(e);
        } finally {
            if (open) {
                open = false;
                listener.onClosed("connection ended");
            }
            closeQuietly();
        }
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b == -1) throw new EOFException("eof in frame header");
        return b;
    }

    private void readFully(byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n == -1) throw new EOFException("eof in frame payload");
            off += n;
        }
    }

    synchronized void sendBinary(byte[] data) throws IOException {
        sendFrame(0x2, data);
    }

    synchronized void sendPing() throws IOException {
        sendFrame(0x9, new byte[0]);
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        if (!open && opcode != 0x8) throw new IOException("socket closed");
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x80 | opcode);
        byte[] maskKey = new byte[4];
        random.nextBytes(maskKey);
        int len = payload.length;
        if (len < 126) {
            frame.write(0x80 | len);
        } else if (len <= 0xffff) {
            frame.write(0x80 | 126);
            frame.write((len >>> 8) & 0xff);
            frame.write(len & 0xff);
        } else {
            frame.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) frame.write((int) ((long) len >>> (8 * i)) & 0xff);
        }
        frame.write(maskKey, 0, 4);
        for (int i = 0; i < len; i++) frame.write(payload[i] ^ maskKey[i & 3]);
        out.write(frame.toByteArray());
        out.flush();
    }

    void close() {
        if (!open) return;
        try {
            sendFrame(0x8, new byte[0]);
        } catch (Exception ignored) {}
        open = false;
        closeQuietly();
    }

    private void closeQuietly() {
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
    }

    static Map<String, String> headers(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }
}
