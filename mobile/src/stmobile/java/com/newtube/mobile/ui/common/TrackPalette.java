package com.newtube.mobile.ui.common;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Small per-track artwork palette cache. Pixel sampling + hue extraction run on one background worker;
 * callbacks return on Android's main thread. Only muted, dark colours are emitted; no bitmap is retained.
 */
public final class TrackPalette {
    public static final int BASE = VisualEffectsStyle.TONAL_BACKGROUND;
    public static final int MAX_ENTRIES = 64;
    public static final int BORDER = VisualEffectsStyle.BORDER;

    public static final class Palette {
        public final int accent;       // readable but muted accent
        public final int accentDim;    // darker accent for controls
        public final int gradientStart;
        public final int gradientEnd;
        public final int border;
        public final int base;

        Palette(int accent, int accentDim, int gradientStart, int gradientEnd) {
            this.accent = accent;
            this.accentDim = accentDim;
            this.gradientStart = gradientStart;
            this.gradientEnd = gradientEnd;
            this.border = BORDER;
            this.base = BASE;
        }
    }

    private static final Palette FALLBACK = new Palette(0xFF6C6C74, 0xFF3A3A42, BASE, BASE);
    private static final LinkedHashMap<String, Palette> CACHE = new LinkedHashMap<String, Palette>(16, .75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Palette> eldest) {
            return size() > MAX_ENTRIES;
        }
    };
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "TrackPalette");
        thread.setDaemon(true);
        return thread;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private TrackPalette() {
    }

    @Nullable
    public static Palette get(String key) {
        if (key == null) return null;
        synchronized (CACHE) {
            return CACHE.get(key);
        }
    }

    public static int cacheSize() {
        synchronized (CACHE) {
            return CACHE.size();
        }
    }

    public static void clear() {
        synchronized (CACHE) {
            CACHE.clear();
        }
    }

    /** Keyed by stable per-track id, not artwork URL. Repeated songs reuse LRU output; cached results return immediately. */
    public static void loadAsync(@Nullable String key, int[] pixels, Consumer<Palette> callback) {
        String cacheKey = key == null || key.isEmpty() ? pixelsKey(pixels) : key;
        Palette cached = get(cacheKey);
        if (cached != null) {
            callback.accept(cached);
            return;
        }
        // Copy pixels cheaply at the call site; no Android Bitmap/Canvas object crosses the worker boundary.
        int[] snapshot = pixels.clone();
        WORKER.execute(() -> {
            Palette palette;
            try {
                palette = fromPixels(snapshot);
            } catch (RuntimeException e) {
                palette = FALLBACK;
            }
            synchronized (CACHE) {
                CACHE.put(cacheKey, palette);
            }
            Palette result = palette;
            MAIN.post(() -> callback.accept(result));
        });
    }

    /** Safe fallback artwork uses the same background + hairline; no vivid accent flash. */
    public static Palette fallback() {
        return FALLBACK;
    }

    /** Pure extraction, package-public for tests and callers that already copied artwork pixels. */
    public static Palette fromPixels(int[] pixels) {
        float[] weight = new float[12], saturation = new float[12], value = new float[12];
        float[] x = new float[12], y = new float[12];
        float[] hsv = new float[3];
        int colorful = 0;
        for (int pixel : pixels) {
            if ((pixel >>> 24) < 32) continue; // transparent
            android.graphics.Color.colorToHSV(pixel, hsv);
            float score = hsv[1] * (.20f + hsv[2]);
            if (score < .05f) continue; // black/white/grey do not invent a hue
            int bin = Math.min(11, (int) (hsv[0] / 30f));
            weight[bin] += score;
            saturation[bin] += hsv[1] * score;
            value[bin] += hsv[2] * score;
            x[bin] += (float) Math.cos(Math.toRadians(hsv[0])) * score;
            y[bin] += (float) Math.sin(Math.toRadians(hsv[0])) * score;
            colorful++;
        }
        if (colorful == 0) return FALLBACK;
        int best = 0;
        for (int bin = 1; bin < 12; bin++) if (weight[bin] > weight[best]) best = bin;
        if (weight[best] <= 0f) return FALLBACK;
        float hue = (float) Math.toDegrees(Math.atan2(y[best], x[best]));
        if (hue < 0) hue += 360f;
        float sat = clamp((saturation[best] / weight[best]) * .48f, .10f, .28f); // muted, never neon
        float val = clamp((value[best] / weight[best]) * .58f, .16f, .30f);      // always dark
        int accent = android.graphics.Color.HSVToColor(new float[] {hue, sat, val});
        int accentDim = blend(accent, BASE, .48f);
        int gradientStart = blend(accent, BASE, .17f); // subtle artwork tint over a stable #0A0A0C base
        int gradientEnd = blend(accent, BASE, .05f);
        return new Palette(accent, accentDim, gradientStart, gradientEnd);
    }

    /** Banding-free helper for renderers; callers use GradientDrawable.setDither(true). Colors remain within base + muted palette. */
    public static int[] gradientColors(Palette palette) {
        List<Integer> colors = new ArrayList<>(3);
        colors.add(palette.gradientStart);
        colors.add(BASE);
        colors.add(palette.gradientEnd);
        int[] out = new int[colors.size()];
        for (int i = 0; i < out.length; i++) out[i] = colors.get(i);
        return out;
    }

    private static String pixelsKey(int[] pixels) {
        return "pixels:" + java.util.Arrays.hashCode(pixels);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int blend(int color, int over, float overWeight) {
        float keep = 1f - overWeight;
        int r = Math.round(android.graphics.Color.red(color) * keep + android.graphics.Color.red(over) * overWeight);
        int g = Math.round(android.graphics.Color.green(color) * keep + android.graphics.Color.green(over) * overWeight);
        int b = Math.round(android.graphics.Color.blue(color) * keep + android.graphics.Color.blue(over) * overWeight);
        return android.graphics.Color.rgb(r, g, b);
    }
}
