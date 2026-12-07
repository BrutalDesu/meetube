package com.newtube.mobile.ui.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class VisualEffectsStyleTest {
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("meetube_app", Context.MODE_PRIVATE).edit().clear().apply();
    }

    @Test
    public void tonalStudioIsDefaultAndOnlyExplicitLegacyEnablesBlurGlow() {
        assertEquals(VisualEffectsStyle.TONAL_STUDIO, VisualEffectsStyle.current(context));
        assertTrue(VisualEffectsStyle.isTonalStudio(context));
        assertFalse(VisualEffectsStyle.isLegacyGlassGlow(context));
        VisualEffectsStyle.set(context, VisualEffectsStyle.PURE_OLED);
        assertTrue(VisualEffectsStyle.isPureOled(context));
        assertFalse(VisualEffectsStyle.isLegacyGlassGlow(context));
        VisualEffectsStyle.set(context, VisualEffectsStyle.LEGACY_GLASS_GLOW);
        assertTrue(VisualEffectsStyle.isLegacyGlassGlow(context));
        VisualEffectsStyle.set(context, "unknown"); // corrupted prefs fall back safe
        assertEquals(VisualEffectsStyle.TONAL_STUDIO, VisualEffectsStyle.current(context));
    }

    @Test
    public void pureOledUsesBlackAndStudioUsesExactBaseAndBorderTokens() {
        assertEquals(0xFF0A0A0C, VisualEffectsStyle.TONAL_BACKGROUND);
        assertEquals(0x14FFFFFF, VisualEffectsStyle.BORDER);
        assertEquals(0xFF000000, VisualEffectsStyle.OLED_BLACK);
        VisualEffectsStyle.set(context, VisualEffectsStyle.PURE_OLED);
        assertEquals(0xFF000000, VisualEffectsStyle.background(context));
        assertEquals(0xFF000000, VisualEffectsStyle.surface(context));
    }

    @Test
    public void minimalSpectrumIsOptionalAndPersisted() {
        assertFalse(VisualEffectsStyle.minimalSpectrum(context));
        VisualEffectsStyle.setMinimalSpectrum(context, true);
        assertTrue(VisualEffectsStyle.minimalSpectrum(context)); // reads back SharedPreferences
        VisualEffectsStyle.setMinimalSpectrum(context, false);
        assertFalse(VisualEffectsStyle.minimalSpectrum(context));
    }
}
