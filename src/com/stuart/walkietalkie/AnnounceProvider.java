package com.stuart.walkietalkie;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

/** Skill XP level-ups arrive here; callers are checked by package name, queued, and spoken by MainActivity's one speech path. */
public class AnnounceProvider extends ContentProvider {

    static final String PREFS = "walkie_announce";
    static final String ACTION = "com.stuart.walkietalkie.ANNOUNCE";
    // One lock serializes the queue read-modify-write; concurrent binder calls used to overwrite each other.
    private static final Object QUEUE_LOCK = new Object();
    private static final String SKILLXP_PACKAGE = "com.stuart.skillxp.game";

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        if (!"announce".equals(method)) {
            out.putString("result", "unknown method");
            return out;
        }
        try {
            String[] pkgs = getContext().getPackageManager()
                    .getPackagesForUid(Binder.getCallingUid());
            boolean fromSkillXp = false;
            if (pkgs != null) {
                for (String p : pkgs) {
                    if (SKILLXP_PACKAGE.equals(p)) fromSkillXp = true;
                }
            }
            if (!fromSkillXp) {
                LogStore.appendLine("AnnounceProvider: REJECTED caller (not Skill XP).");
                out.putString("result", "rejected: caller is not Skill XP");
                return out;
            }
            String text = extras == null ? null : extras.getString("text");
            String family = extras == null ? null : extras.getString("family");
            if (text == null || text.trim().isEmpty()) {
                out.putString("result", "rejected: empty text");
                return out;
            }
            if (family == null || family.isEmpty()) family = "level_up";

            SharedPreferences sp = getContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            synchronized (QUEUE_LOCK) {
                JSONArray q;
                try {
                    q = new JSONArray(sp.getString("queue", "[]"));
                } catch (Exception e) {
                    q = new JSONArray();
                }
                JSONObject item = new JSONObject();
                item.put("text", text);
                item.put("family", family);
                item.put("ts", System.currentTimeMillis());
                q.put(item);
                sp.edit().putString("queue", q.toString()).apply();
            }
            LogStore.appendLine("AnnounceProvider: queued Skill XP announcement ("
                    + family + "): \"" + text + "\"");

            android.content.Intent nudge = new android.content.Intent(ACTION);
            nudge.setPackage(getContext().getPackageName());
            getContext().sendBroadcast(nudge);
            out.putString("result", "queued for the walkie");
            return out;
        } catch (Exception e) {
            LogStore.appendLine("AnnounceProvider: error " + e.getMessage());
            out.putString("result", "error: " + e.getMessage());
            return out;
        }
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String o) { return null; }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
