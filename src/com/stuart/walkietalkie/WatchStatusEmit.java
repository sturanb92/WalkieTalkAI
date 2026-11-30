package com.stuart.walkietalkie;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Mirror display state to the Remote Bridge companion (127.0.0.1:47811); needs its token, debounced, never retried. */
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

    /** Schedules or cancels a debounced send; safe on the UI thread. */
    public static void onState(final Context ctx, final String word) {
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
