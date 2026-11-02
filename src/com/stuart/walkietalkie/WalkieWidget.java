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
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_walkie);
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
                stateBackground(status, recording));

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

        // Token check (v1.43): asks Alli for the weekly usage
        // percentage without opening the app.
        Intent token = new Intent(context, TokenCheckReceiver.class);
        token.setAction(TokenCheckReceiver.ACTION_TOKEN);
        PendingIntent tokenPi = PendingIntent.getBroadcast(context, 14, token,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        views.setOnClickPendingIntent(R.id.btn_widget_token, tokenPi);
        return views;
    }

    /** Amendment E state map: recording red, speaking bright,
     *  connected ready-glow, everything else flat offline. */
    static int stateBackground(String status, boolean recording) {
        if (recording) return R.drawable.widget_bg_recording;
        if (status != null) {
            if (status.contains("Listening") || status.contains("Recording")) {
                return R.drawable.widget_bg_recording;
            }
            if (status.contains("Speaking") || status.contains("Playing")) {
                return R.drawable.widget_bg_speaking;
            }
            if (status.startsWith("Connected")) return R.drawable.widget_bg;
        }
        return R.drawable.widget_bg_offline;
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
