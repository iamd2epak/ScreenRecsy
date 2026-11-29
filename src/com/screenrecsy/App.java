package com.screenrecsy;

import android.app.Application;
import android.os.Build;
import android.util.Log;

import java.io.PrintWriter;
import java.io.StringWriter;

/** Saves any crash so the next app launch can show exactly what went wrong. */
public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    StringWriter sw = new StringWriter();
                    e.printStackTrace(new PrintWriter(sw));
                    String txt = "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), "
                            + Build.MANUFACTURER + " " + Build.MODEL + "\n\n" + sw;
                    getSharedPreferences("crash", MODE_PRIVATE).edit().putString("log", txt).commit();
                } catch (Throwable ignored) { }
                Log.e("ScreenRecsy", "crash", e);
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }
}
