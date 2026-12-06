package com.newtube.mobile.ui.common;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Persistent Performance Mode (Solid UI / Reduce Blurs & Glass Effects).
 * Defaults to ON so 60/120 Hz feeds, navigation bars, sheets, and players skip expensive
 * RenderEffect blurs, live AGSL shaders, ambient glows, and PixelCopy glass readbacks.
 */
public final class PerformanceMode {
    private static final String PREFS = "meetube_app";
    private static final String KEY_ENABLED = "performance_mode_solid_ui";

    @Nullable
    private static volatile Boolean sEnabled;

    private PerformanceMode() {
    }

    public static void init(@NonNull Context context) {
        isEnabled(context);
    }

    /** Fast lock-free check safe inside high-frequency onDraw/scroll callbacks. */
    public static boolean isEnabled() {
        Boolean cached = sEnabled;
        return cached != null && cached;
    }

    public static boolean isEnabled(@Nullable Context context) {
        Boolean cached = sEnabled;
        if (cached != null) {
            return cached;
        }
        if (context == null) {
            return false;
        }
        boolean enabled = prefs(context).getBoolean(KEY_ENABLED, true);
        sEnabled = enabled;
        return enabled;
    }

    public static void setEnabled(@NonNull Context context, boolean enabled) {
        sEnabled = enabled;
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
