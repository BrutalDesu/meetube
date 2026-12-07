package com.newtube.mobile.ui.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.graphics.Color;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.Arrays;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TrackPaletteTest {
    @Test
    public void outputIsMutedDarkAndAlwaysUsesBandingFreeBase() {
        int[] pixels = new int[576];
        Arrays.fill(pixels, Color.BLUE);
        for (int i = 0; i < 30; i++) pixels[i] = Color.RED;
        TrackPalette.Palette palette = TrackPalette.fromPixels(pixels);
        float[] hsv = new float[3];
        Color.colorToHSV(palette.accent, hsv);
        assertTrue("saturation " + hsv[1], hsv[1] <= .32f);
        assertTrue("value " + hsv[2], hsv[2] <= .32f);
        assertEquals(VisualEffectsStyle.TONAL_BACKGROUND, palette.base);
        assertEquals(VisualEffectsStyle.BORDER, palette.border);
        int[] gradient = TrackPalette.gradientColors(palette);
        assertTrue(contains(gradient, VisualEffectsStyle.TONAL_BACKGROUND));
    }

    @Test
    public void emptyOrMonochromeArtUsesSafeFallbackNotWhiteNeon() {
        int[] pixels = new int[576]; // transparent black
        TrackPalette.Palette palette = TrackPalette.fromPixels(pixels);
        assertEquals(TrackPalette.fallback().accent, palette.accent);
        int[] white = new int[576];
        Arrays.fill(white, Color.WHITE);
        assertEquals(TrackPalette.fallback().accent, TrackPalette.fromPixels(white).accent);
    }

    @Test
    public void lruCacheIsPerTrackBoundedAndAccessOrdered() throws Exception {
        TrackPalette.clear();
        TrackPalette.Palette value = TrackPalette.fromPixels(new int[] {Color.BLUE});
        java.lang.reflect.Field field = TrackPalette.class.getDeclaredField("CACHE");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.LinkedHashMap<String, TrackPalette.Palette> cache =
                (java.util.LinkedHashMap<String, TrackPalette.Palette>) field.get(null);
        assertNull(TrackPalette.get("missing"));
        cache.put("track-0", value);
        for (int i = 1; i < TrackPalette.MAX_ENTRIES; i++) cache.put("track-" + i, value);
        assertEquals(TrackPalette.MAX_ENTRIES, TrackPalette.cacheSize());
        assertNotNull(TrackPalette.get("track-0")); // access keeps it; track-1 is now eldest
        cache.put("track-new", value);
        assertEquals(TrackPalette.MAX_ENTRIES, TrackPalette.cacheSize());
        assertNotNull(TrackPalette.get("track-0"));
        assertNull(TrackPalette.get("track-1"));   // evicted least-recently used
        assertNotNull(TrackPalette.get("track-new"));
        assertTrue(TrackPalette.get("track-0") == TrackPalette.get("track-0")); // per-track keys, shared output only
    }

    private static boolean contains(int[] values, int wanted) {
        for (int value : values) if (value == wanted) return true;
        return false;
    }
}
