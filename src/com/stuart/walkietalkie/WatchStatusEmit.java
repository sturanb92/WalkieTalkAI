package com.stuart.walkietalkie;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * v2.08 (Stuart's go, 2026-11-09, via Forge/Echo): mirror the
 * walkie's DISPLAY state text ("Recording", "Speaking", "Thinking",
 * "Ready", "Offline") to the Remote Bridge companion on this same
 * phone, so his watch face can show what the walkie is doing.
 *
 * Contract (agreed lane-to-lane, Echo/Forge 2026-11-09):
 *   POST http://127.0.0.1:47811/bridge/walkie-status
 *   Header X-Bridge-Token: the COMPANION's token (pasted once into
 *   the walkie's "Remote Bridge token" settings row).
 *   Body: {"state":"Speaking","since":1731177600000} — since is the
 *   epoch-ms at which the walkie entered the state.
 *
 * Personal fence: no token configured => no emit, the feature is
 * simply off. Fire-and-forget: a dead or absent companion changes
 * nothing; failures log at most one line per state change and are
 * never retried. Debounced at the source: a state is emitted only
 * after it has held for DEBOUNCE_MS, and a state the walkie has
 * already left by then is never sent — the watch face stays calm
 * instead of flickering through the machinery.
 */
public class WatchStatusEmit {

    static final String PREF_RB_TOKEN = "rb_token";
    private static final String URL_STATUS =
            "http://127.0.0.1:47811/bridge/walkie-status";
    private static final long DEBOUNCE_MS = 1200;

    private static final android.os.Handler HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());

    private static String lastSent = null;
    private static String pending = null;
    private static long pendingSince = 0;
    private static Runnable pendingFire = null;

    static String token(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(
                "walkie", Context.MODE_PRIVATE);
        String t = sp.getString(PREF_RB_TOKEN, "");
        return t == null ? "" : t.trim();
    }

    /**
     * Called from the presence renderer with the walkie's current
     * display-state word. Cheap and safe on the UI thread: it only
     * schedules (or cancels) a debounced send.
     */
    public static void onState(final Context ctx, final String word) {
        // Personal builds only: the emit mirrors the walkie to
        // Stuart's watch companion; the public flavour never emits.
        if (!BuildFlag.PERSONAL) return;
        if (word == null || word.isEmpty()) return;
        if (word.equals(pending)) return; // same state still holding
        pending = word;
        pendingSince = System.currentTimeMillis();
        if (pendingFire != null) HANDLER.removeCallbacks(pendingFire);
        pendingFire = new Runnable() {
            @Override public void run() {
                // Fire only if this state is still the latest one.
                if (!word.equals(pending)) return;
                if (word.equals(lastSent)) return;
                lastSent = word;
                send(ctx, word, pendingSince);
            }
        };
        HANDLER.postDelayed(pendingFire, DEBOUNCE_MS);
    }

    private static void send(final Context ctx, final String state,
                             final long since) {
        final String tok = token(ctx);
        if (tok.isEmpty()) return; // the fence: unset means off
        new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection c = null;
                try {
                    String body = "{\"state\":\"" + state
                            + "\",\"since\":" + since + "}";
                    c = (HttpURLConnection) new URL(URL_STATUS)
                            .openConnection();
                    c.setConnectTimeout(800);
                    c.setReadTimeout(800);
                    c.setRequestMethod("POST");
                    c.setRequestProperty("X-Bridge-Token", tok);
                    c.setRequestProperty("Content-Type",
                            "application/json");
                    c.setDoOutput(true);
                    OutputStream os = c.getOutputStream();
                    os.write(body.getBytes("UTF-8"));
                    os.close();
                    int code = c.getResponseCode();
                    if (code != 200) {
                        LogStore.appendLine("Watch status emit: "
                                + "companion answered " + code
                                + " for state " + state + ".");
                    }
                } catch (Exception e) {
                    LogStore.appendLine("Watch status emit: no "
                            + "companion for state " + state + " ("
                            + e.getClass().getSimpleName() + ").");
                } finally {
                    if (c != null) c.disconnect();
                }
            }
        }, "watch-status-emit").start();
    }
}
