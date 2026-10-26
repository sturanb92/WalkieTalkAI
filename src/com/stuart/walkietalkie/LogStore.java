package com.stuart.walkietalkie;

import android.content.Context;
import android.content.pm.PackageInfo;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Persistent session log + last-crash record (v1.26, the change-list
 * items "crash-catcher" and "share log as file"). The in-app log view
 * is in-memory only, so a crash used to erase the only evidence of
 * itself. Every line passed to MainActivity.log() is also appended
 * here with a timestamp, the file survives process death, and the
 * uncaught-exception handler in WalkieApp writes the stack trace to
 * the crash file before the process dies. Capped at ~512 KB, trimmed
 * to the most recent lines.
 */
final class LogStore {
    private static final long MAX_BYTES = 512 * 1024;
    private static File logFile;
    private static File crashFile;
    private static int appends = 0;

    private LogStore() {}

    static synchronized void init(Context ctx) {
        if (logFile != null) return;
        File dir = ctx.getFilesDir();
        logFile = new File(dir, "walkie-log.txt");
        crashFile = new File(dir, "walkie-crash.txt");
        appendLine("=== process start " + stamp() + " — app " + version(ctx) + " ===");
    }

    static String stamp() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new java.util.Date());
    }

    private static String timeOfDay() {
        return new java.text.SimpleDateFormat("HH:mm:ss", Locale.US)
                .format(new java.util.Date());
    }

    static String version(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return "v" + pi.versionName + " (" + pi.versionCode + ")";
        } catch (Exception e) {
            return "v?";
        }
    }

    static synchronized void appendLine(String line) {
        if (logFile == null) return;
        try {
            FileWriter w = new FileWriter(logFile, true);
            w.write("[" + timeOfDay() + "] " + line + "\n");
            w.close();
            if (++appends >= 200) { appends = 0; trimIfNeeded(); }
        } catch (Exception ignored) {}
    }

    private static void trimIfNeeded() {
        try {
            if (logFile.length() <= MAX_BYTES) return;
            List<String> lines = readLines(logFile);
            int keep = Math.min(lines.size(), 1500);
            FileWriter w = new FileWriter(logFile, false);
            w.write("=== log trimmed " + stamp() + " — keeping last " + keep + " lines ===\n");
            for (int i = lines.size() - keep; i < lines.size(); i++) {
                w.write(lines.get(i) + "\n");
            }
            w.close();
        } catch (Exception ignored) {}
    }

    private static List<String> readLines(File f) throws Exception {
        List<String> out = new ArrayList<>();
        BufferedReader r = new BufferedReader(new FileReader(f));
        String l;
        while ((l = r.readLine()) != null) out.add(l);
        r.close();
        return out;
    }

    static synchronized String readAll() {
        if (logFile == null || !logFile.exists()) return "";
        try {
            List<String> lines = readLines(logFile);
            StringBuilder sb = new StringBuilder();
            for (String l : lines) sb.append(l).append("\n");
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    static synchronized String tail(int n) {
        if (logFile == null || !logFile.exists()) return "(no log)";
        try {
            List<String> lines = readLines(logFile);
            StringBuilder sb = new StringBuilder();
            for (int i = Math.max(0, lines.size() - n); i < lines.size(); i++) {
                sb.append(lines.get(i)).append("\n");
            }
            return sb.toString();
        } catch (Exception e) {
            return "(log unreadable)";
        }
    }

    static synchronized void writeCrash(String text) {
        if (crashFile == null) return;
        try {
            FileWriter w = new FileWriter(crashFile, false);
            w.write(text);
            w.close();
        } catch (Exception ignored) {}
    }

    static synchronized String readCrash() {
        if (crashFile == null || !crashFile.exists()) return null;
        try {
            List<String> lines = readLines(crashFile);
            if (lines.isEmpty()) return null;
            StringBuilder sb = new StringBuilder();
            for (String l : lines) sb.append(l).append("\n");
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }
}
