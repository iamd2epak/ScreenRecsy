package com.screenrecsy;

import android.content.Context;
import android.content.SharedPreferences;

/** Saved recording settings. Defaults: system sound ON, mic OFF, silence notifications ON. */
final class Prefs {
    private static SharedPreferences sp(Context c) { return c.getSharedPreferences("settings", Context.MODE_PRIVATE); }

    static boolean systemAudio(Context c) { return sp(c).getBoolean("system_audio", true); }
    static boolean mic(Context c) { return sp(c).getBoolean("mic", false); }
    static boolean dnd(Context c) { return sp(c).getBoolean("dnd", true); }

    static int mode(Context c) { return sp(c).getInt("mode", 0); }
    static void setMode(Context c, int m) { sp(c).edit().putInt("mode", m).apply(); }

    static void set(Context c, String key, boolean v) { sp(c).edit().putBoolean(key, v).apply(); }
}
