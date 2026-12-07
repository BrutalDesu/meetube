package com.newtube.mobile.ui.common;

import android.content.Context;

import androidx.annotation.Nullable;

/** Rendering-only appearance choice. It never changes playback, DSP, package, prefs-key or class names. */
public final class VisualEffectsStyle {
    public static final String TONAL_STUDIO = "tonal_studio";
    public static final String PURE_OLED = "pure_oled";
    public static final String LEGACY_GLASS_GLOW = "legacy_glass_glow";

    public static final String TONAL_STUDIO_LABEL = "Tonal Studio";
    public static final String PURE_OLED_LABEL = "Pure OLED";
    public static final String LEGACY_GLASS_GLOW_LABEL = "Legacy Glass & Glow";

    /** Key added in Step 3; existing keys are untouched. Default is lightweight static Tonal Studio. */
    public static final String KEY_STYLE = "visual_effects_style";
    public static final String KEY_MINIMAL_SPECTRUM = "minimal_spectrum";

    public static final int TONAL_BACKGROUND = 0xFF0A0A0C;
    public static final int OLED_BLACK = 0xFF000000;
    public static final int BORDER_WHITE_14 = 0x14FFFFFF; // Android AARRGGBB; source token #14FFFFFF = alpha 0x14 + FFFFFF
    public static final int BORDER = BORDER_WHITE_14;
    public static final int CARD_SURFACE = 0xFF141416;
    public static final int OLED_SURFACE = 0xFF000000;

    private VisualEffectsStyle() {
    }

    public static String current(Context context) {
        return normalize(context.getApplicationContext().getSharedPreferences("meetube_app", Context.MODE_PRIVATE)
                .getString(KEY_STYLE, TONAL_STUDIO));
    }

    public static void set(Context context, @Nullable String style) {
        context.getApplicationContext().getSharedPreferences("meetube_app", Context.MODE_PRIVATE).edit()
                .putString(KEY_STYLE, normalize(style)).apply();
    }

    public static String normalize(@Nullable String style) {
        if (PURE_OLED.equals(style)) return PURE_OLED;
        if (LEGACY_GLASS_GLOW.equals(style)) return LEGACY_GLASS_GLOW;
        return TONAL_STUDIO;
    }

    public static boolean isTonalStudio(Context context) {
        return TONAL_STUDIO.equals(current(context));
    }

    public static boolean isPureOled(Context context) {
        return PURE_OLED.equals(current(context));
    }

    public static boolean isLegacyGlassGlow(Context context) {
        return LEGACY_GLASS_GLOW.equals(current(context));
    }

    /** Non-legacy defaults + Pure OLED are static; only explicit Legacy opts back into blur/glow. */
    public static boolean isLegacyGlassGlowOnly(Context context) {
        return isLegacyGlassGlow(context);
    }

    public static int background(Context context) {
        return isPureOled(context) ? OLED_BLACK : TONAL_BACKGROUND;
    }

    public static int surface(Context context) {
        return isPureOled(context) ? OLED_SURFACE : CARD_SURFACE;
    }

    public static boolean minimalSpectrum(Context context) {
        return context.getApplicationContext().getSharedPreferences("meetube_app", Context.MODE_PRIVATE)
                .getBoolean(KEY_MINIMAL_SPECTRUM, false);
    }

    public static void setMinimalSpectrum(Context context, boolean on) {
        context.getApplicationContext().getSharedPreferences("meetube_app", Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_MINIMAL_SPECTRUM, on).apply();
    }
}
