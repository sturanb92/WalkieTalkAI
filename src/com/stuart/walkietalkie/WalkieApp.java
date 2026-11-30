package com.stuart.walkietalkie;

import android.app.Application;

import java.io.PrintWriter;
import java.io.StringWriter;

/** Init LogStore and the crash catcher in Application, so background crashes are recorded. */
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
                    sb.append("WALKIE CRASH: ").append(LogStore.stamp()).append("\n");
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
