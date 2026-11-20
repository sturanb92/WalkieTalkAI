package com.stuart.walkietalkie;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.RemoteViews;

/**
 * Home-screen widget (v1.9): link status, last reply snippet, a Talk
 * button that opens the app ready to talk, and a Repeat button that
 * speaks the last reply via SpeakService without opening the app.
 * RemoteViews only supports taps, so recording still happens in-app.
 */
public class WalkieWidget extends AppWidgetProvider {

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        for (int id : appWidgetIds) {
            manager.updateAppWidget(id, buildViews(context));
        }
    }

    static RemoteViews buildViews(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("walkie", Context.MODE_PRIVATE);
        String status = prefs.getString("widget_status", "Open the app to connect");
        String last = prefs.getString("last_reply_text", "");
        boolean recording = prefs.getBoolean("widget_recording", false);
        Th.load(prefs);
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_walkie);
        // v2.14: the widget speaks of the user's own Muse, by
        // their name (default Muse) — never the builder's.
        String agent = prefs.getString("agent_name", "");
        if (agent == null || agent.trim().isEmpty()) agent = "Muse";
        views.setTextViewText(R.id.widget_title,
                agent.trim().toUpperCase(java.util.Locale.US) + " WALKIE-TALKIE");
        views.setTextViewText(R.id.widget_status, status);
        // v1.55 (spec §4): second line — route + shut-up state,
        // written by the app (it owns route/pref knowledge).
        views.setTextViewText(R.id.widget_route,
                prefs.getString("widget_route", ""));
        views.setTextViewText(R.id.widget_last,
                last.length() > 0 ? "Last reply: " + PlainText.strip(last)
                        : "No replies yet this session");
        // Amendment E: no emoji (they've bitten three times);
        // the hero button is a word, caps like the surface.
        views.setTextViewText(R.id.btn_widget_talk, recording ? "STOP" : "TALK");
        // Amendment E: the field glows its state, swapped here
        // on every update from the status the app feeds us.
        views.setInt(R.id.widget_root, "setBackgroundResource",
                stateBackground(context, status, recording));
        // v2.14: themed button skins (Purple keeps the base art;
        // other themes use their generated variants).
        views.setInt(R.id.btn_widget_talk, "setBackgroundResource",
                themed(context, "widget_btn_talk"));
        views.setInt(R.id.btn_widget_repeat, "setBackgroundResource",
                themed(context, "widget_btn"));
        views.setInt(R.id.btn_widget_speaker, "setBackgroundResource",
                themed(context, "widget_btn"));

        // Talk toggles recording directly (v1.10); everything else on
        // the widget opens the app.
        Intent talk = new Intent(context, WidgetTalkReceiver.class);
        talk.setAction(WidgetTalkReceiver.ACTION_TALK);
        PendingIntent talkPi = PendingIntent.getBroadcast(context, 13, talk,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        views.setOnClickPendingIntent(R.id.btn_widget_talk, talkPi);

        Intent open = new Intent(context, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(context, 11, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        views.setOnClickPendingIntent(R.id.widget_root, openPi);
        views.setOnClickPendingIntent(R.id.widget_title, openPi);
        views.setOnClickPendingIntent(R.id.widget_status, openPi);
        views.setOnClickPendingIntent(R.id.widget_last, openPi);

        Intent repeat = new Intent(context, RepeatReceiver.class);
        repeat.setAction(RepeatReceiver.ACTION_REPEAT);
        PendingIntent repeatPi = PendingIntent.getBroadcast(context, 12, repeat,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        views.setOnClickPendingIntent(R.id.btn_widget_repeat, repeatPi);

        // Speaker override toggle (v2.20, Stuart's swap — the
        // tray swap applied to the widget too): the button names
        // the current state and flips the same speaker_override
        // pref the app carries. The token check lives in the
        // app's Console (DIAGNOSTICS) since v2.19.
        boolean speakerOn = prefs.getBoolean("speaker_override", false);
        views.setTextViewText(R.id.btn_widget_speaker,
                speakerOn ? "Speaker ON" : "Speaker OFF");
        Intent speakerIntent = new Intent(context, SpeakerReceiver.class);
        speakerIntent.setAction(SpeakerReceiver.ACTION_TOGGLE_SPEAKER);
        PendingIntent speakerPi = PendingIntent.getBroadcast(context, 14, speakerIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        views.setOnClickPendingIntent(R.id.btn_widget_speaker, speakerPi);

        // Speech-mode cycle (v2.12): the button names the current
        // mode and cycles Firehose → Phrases → Shut up on tap.
        int mode = prefs.getInt("speech_mode", MainActivity.MODE_PHRASES);
        if (mode < MainActivity.MODE_FIREHOSE || mode > MainActivity.MODE_SHUTUP) {
            mode = MainActivity.MODE_PHRASES;
        }
        // The mode name alone: "Mode: Firehose" wrapped and
        // clipped in the third-width cell (Stuart's screenshot,
        // 2026-11-17). One word, same size as Repeat / Tokens.
        views.setTextViewText(R.id.btn_widget_mode,
                MainActivity.modeName(mode));
        // Widget Mode cell (v2.23): wears the tray's
        // three-state treatment (Palette's Amendments H + I,
        // ruling file on her lane's records) — theme-
        // independent constants, so fixed drawables, no
        // themed() variants.
        views.setInt(R.id.btn_widget_mode, "setBackgroundResource",
                mode == MainActivity.MODE_PHRASES
                        ? R.drawable.widget_mode_phrases
                        : mode == MainActivity.MODE_FIREHOSE
                            ? R.drawable.widget_mode_firehose
                            : R.drawable.widget_mode_shutup);
        views.setTextColor(R.id.btn_widget_mode,
                mode == MainActivity.MODE_SHUTUP
                        ? 0xFFF4F0FF : 0xFF211709);
        Intent modeIntent = new Intent(context, ModeReceiver.class);
        modeIntent.setAction(ModeReceiver.ACTION_CYCLE_MODE);
        PendingIntent modePi = PendingIntent.getBroadcast(context, 15, modeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        views.setOnClickPendingIntent(R.id.btn_widget_mode, modePi);
        return views;
    }

    /** v2.14: a drawable by base name, themed when a variant
     *  exists for the current theme (Purple has none — the base
     *  art IS Purple's). */
    static int themed(Context context, String base) {
        int id = context.getResources().getIdentifier(
                base + "_" + Th.suffix(), "drawable", context.getPackageName());
        if (id != 0) return id;
        return context.getResources().getIdentifier(
                base, "drawable", context.getPackageName());
    }

    /** Amendment E state map: recording red, speaking bright,
     *  connected ready-glow, everything else flat offline. */
    static int stateBackground(Context context, String status, boolean recording) {
        if (recording) return themed(context, "widget_bg_recording");
        if (status != null) {
            if (status.contains("Listening") || status.contains("Recording")) {
                return themed(context, "widget_bg_recording");
            }
            if (status.contains("Speaking") || status.contains("Playing")) {
                return themed(context, "widget_bg_speaking");
            }
            if (status.startsWith("Connected")) return themed(context, "widget_bg");
        }
        return themed(context, "widget_bg_offline");
    }

    static void refresh(Context context) {
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            int[] ids = manager.getAppWidgetIds(new ComponentName(context, WalkieWidget.class));
            if (ids != null && ids.length > 0) {
                RemoteViews views = buildViews(context);
                for (int id : ids) manager.updateAppWidget(id, views);
            }
        } catch (Exception e) {
            // widget updates are best-effort
        }
    }

    static void setStatus(Context context, String status) {
        try {
            context.getSharedPreferences("walkie", Context.MODE_PRIVATE)
                    .edit().putString("widget_status", status).apply();
        } catch (Exception e) {
            // ignore
        }
        refresh(context);
    }

    /** v1.55 (spec §4): the widget's route/shut-up line. */
    static void setRouteLine(Context context, String line) {
        try {
            context.getSharedPreferences("walkie", Context.MODE_PRIVATE)
                    .edit().putString("widget_route", line).apply();
        } catch (Exception e) {
            // ignore
        }
        refresh(context);
    }
}
