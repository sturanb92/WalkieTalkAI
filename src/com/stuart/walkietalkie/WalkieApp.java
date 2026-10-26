package com.stuart.walkietalkie;

import android.app.Application;

import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * App-wide setup (v1.26): initializes the persistent LogStore and
 * installs the crash-catcher. Living in the Application class
 * matters: the reported crashes happen while the app sits idle in
 * the background, when no Activity may exist — a handler installed
 * only in MainActivity would miss exactly those deaths. The handler
 * records the stack trace (plus the log tail) to disk, then chains
 * to the system handler so Android's own crash flow still runs.
 */
public class WalkieApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        LogStore.init(this);
        final Thread.UncaughtExceptionHandler prev =
                Thread.getDefaultUncaughtExceptionHandler();
        final Application app = this;
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    StringWriter sw = new StringWriter();
                    e.printStackTrace(new PrintWriter(sw));
                    StringBuilder sb = new StringBuilder();
                    sb.append("WALKIE CRASH — ").append(LogStore.stamp()).append("\n");
                    sb.append("App: ").append(LogStore.version(app)).append("\n");
                    sb.append("Thread: ").append(t.getName()).append("\n\n");
                    sb.append(sw.toString());
                    sb.append("\n--- log tail (last 60 lines) ---\n");
                    sb.append(LogStore.tail(60));
                    LogStore.appendLine("CRASH recorded: " + e);
                    LogStore.writeCrash(sb.toString());
                } catch (Exception ignored) {}
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }
}
