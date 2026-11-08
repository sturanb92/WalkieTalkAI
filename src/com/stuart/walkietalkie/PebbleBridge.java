package com.stuart.walkietalkie;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Locale;
import java.util.UUID;

/**
 * Pebble walkie remote bridge (v2.03).
 *
 * A tiny HTTP listener bound to 127.0.0.1 ONLY — nothing off the
 * phone can reach it. The Pebble watchapp's PebbleKit JS runs inside
 * the Pebble app on this same phone and calls these endpoints when a
 * watch button event or a finished dictation arrives.
 *
 * Every request must carry the per-install token in the
 * X-Bridge-Token header. The token is generated once, stored in the
 * "walkie" prefs, and written to the app log at generation time so it
 * can be pasted into the watchapp's settings page on the phone.
 *
 * Endpoints (all JSON out):
 *   GET  /pebble/ping       -> {ok, recording, link}
 *   POST /pebble/talk-start -> explicit TalkService START (never a toggle)
 *   POST /pebble/talk-stop  -> explicit TalkService STOP
 *   POST /pebble/text       -> body = message text; sent via the live
 *                              link's sendChat, like typed chat text.
 *
 * Hosted by MonitorService (the app's always-on foreground service):
 * the bridge is up whenever the walkie's monitoring world is up.
 */
public class PebbleBridge {
    public static final int PORT = 47810;
    private static final String PREF_TOKEN = "pebble_bridge_token";

    private static volatile boolean running = false;
    private static ServerSocket server;
    private static Context appCtx;

    public static synchronized void start(Context ctx) {
        if (running) return;
        appCtx = ctx.getApplicationContext();
        token(appCtx); // generate + log on first ever start
        running = true;
        new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "pebble-bridge").start();
        LogStore.appendLine("Pebble bridge listening on 127.0.0.1:" + PORT + ".");
    }

    public static synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception e) { /* ignore */ }
        server = null;
    }

    static String token(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("walkie", Context.MODE_PRIVATE);
        String t = sp.getString(PREF_TOKEN, null);
        if (t == null || t.length() < 8) {
            t = UUID.randomUUID().toString();
            sp.edit().putString(PREF_TOKEN, t).apply();
            LogStore.appendLine("Pebble bridge token (paste into the watchapp settings): " + t);
        }
        return t;
    }

    private static void acceptLoop() {
        try {
            server = new ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"));
            while (running) {
                final Socket s = server.accept();
                new Thread(new Runnable() {
                    @Override public void run() { handle(s); }
                }, "pebble-bridge-conn").start();
            }
        } catch (Exception e) {
            if (running) LogStore.appendLine("Pebble bridge accept loop ended: " + e.getMessage());
        }
    }

    private static void handle(Socket s) {
        try {
            s.setSoTimeout(5000);
            InputStream in = s.getInputStream();
            String requestLine = readLine(in);
            if (requestLine == null) { s.close(); return; }
            String tokenHeader = null;
            int contentLength = 0;
            boolean chunked = false;
            String line;
            while ((line = readLine(in)) != null && line.length() > 0) {
                String low = line.toLowerCase(Locale.US);
                if (low.startsWith("x-bridge-token:")) {
                    tokenHeader = line.substring(line.indexOf(':') + 1).trim();
                } else if (low.startsWith("content-length:")) {
                    try { contentLength = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim()); }
                    catch (Exception e) { /* ignore */ }
                } else if (low.startsWith("transfer-encoding:")) {
                    if (low.contains("chunked")) chunked = true;
                }
            }
            byte[] body = new byte[0];
            if (chunked) {
                // v2.05: some HTTP clients send chunked bodies (no
                // Content-Length). Decode the chunks rather than
                // reading an empty body.
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                while (true) {
                    String sizeLine = readLine(in);
                    if (sizeLine == null) break;
                    int semi = sizeLine.indexOf(';');
                    if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
                    int size;
                    try { size = Integer.parseInt(sizeLine.trim(), 16); }
                    catch (Exception e) { break; }
                    if (size <= 0) {
                        // Trailer part: consume until the blank line.
                        String t;
                        while ((t = readLine(in)) != null && t.length() > 0) { /* discard */ }
                        break;
                    }
                    byte[] chunk = new byte[size];
                    int off = 0;
                    while (off < size) {
                        int n = in.read(chunk, off, size - off);
                        if (n < 0) break;
                        off += n;
                    }
                    buf.write(chunk, 0, off);
                    readLine(in); // trailing CRLF after each chunk
                }
                body = buf.toByteArray();
            } else if (contentLength > 0) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int remaining = contentLength;
                while (remaining > 0) {
                    int n = in.read(chunk, 0, Math.min(chunk.length, remaining));
                    if (n < 0) break;
                    buf.write(chunk, 0, n);
                    remaining -= n;
                }
                body = buf.toByteArray();
            }

            String expected = token(appCtx);
            if (tokenHeader == null || !expected.equals(tokenHeader)) {
                LogStore.appendLine("Pebble bridge: rejected request (bad token): " + requestLine);
                respond(s, 401, "{\"ok\":false,\"error\":\"bad_token\"}");
                return;
            }

            String path = requestLine.split(" ")[1];
            if ("/pebble/ping".equals(path)) {
                LinkClient c = LinkHolder.client;
                boolean link = c != null && c.isRegistered();
                respond(s, 200, "{\"ok\":true,\"recording\":" + TalkService.isRecording()
                        + ",\"link\":" + link + "}");
                LogStore.appendLine("Pebble bridge: ping (recording=" + TalkService.isRecording()
                        + ", link=" + link + ").");
            } else if ("/pebble/talk-start".equals(path)) {
                LogStore.appendLine("Pebble bridge: talk-start.");
                TalkService.startTalk(appCtx);
                boolean rec = waitRecording(true, 1500);
                respond(s, 200, "{\"ok\":true,\"recording\":" + rec + "}");
            } else if ("/pebble/talk-stop".equals(path)) {
                LogStore.appendLine("Pebble bridge: talk-stop.");
                TalkService.stopTalk(appCtx);
                boolean rec = waitRecording(false, 1500);
                respond(s, 200, "{\"ok\":true,\"recording\":" + rec + "}");
            } else if ("/pebble/text".equals(path)) {
                final String text = new String(body, "UTF-8").trim();
                if (text.length() == 0) {
                    respond(s, 400, "{\"ok\":false,\"error\":\"empty\"}");
                    return;
                }
                final LinkClient c = LinkHolder.client;
                if (c == null || !c.isRegistered()) {
                    LogStore.appendLine("Pebble bridge: text held — link not registered: \""
                            + abbrev(text) + "\"");
                    respond(s, 200, "{\"ok\":false,\"error\":\"link_down\"}");
                    return;
                }
                LogStore.appendLine("Pebble bridge: text → Muse: \"" + abbrev(text) + "\"");
                // sendChat blocks on network I/O; we are already on a
                // bridge worker thread, so call it inline.
                String result = c.sendChat(text);
                LogStore.appendLine("Pebble bridge: text POST result: " + result);
                respond(s, 200, "{\"ok\":true}");
            } else {
                respond(s, 404, "{\"ok\":false,\"error\":\"not_found\"}");
            }
        } catch (Exception e) {
            try { respond(s, 500, "{\"ok\":false,\"error\":\"server\"}"); } catch (Exception e2) { /* ignore */ }
        } finally {
            try { s.close(); } catch (Exception e) { /* ignore */ }
        }
    }

    private static boolean waitRecording(boolean want, long maxMs) {
        long deadline = System.currentTimeMillis() + maxMs;
        while (System.currentTimeMillis() < deadline) {
            if (TalkService.isRecording() == want) return want;
            try { Thread.sleep(50); } catch (Exception e) { break; }
        }
        return TalkService.isRecording();
    }

    private static String abbrev(String text) {
        return text.length() <= 60 ? text : text.substring(0, 60) + "…";
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) >= 0) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
        }
        if (!any && buf.size() == 0) return null;
        return new String(buf.toByteArray(), "UTF-8");
    }

    private static void respond(Socket s, int code, String json) throws Exception {
        byte[] body = json.getBytes("UTF-8");
        String head = "HTTP/1.0 " + code + (code == 200 ? " OK" : " ERR") + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = s.getOutputStream();
        out.write(head.getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }
}
