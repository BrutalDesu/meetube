package com.newtube.mobile.ui.meetune;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import androidx.recyclerview.widget.RecyclerView;

import com.newtube.mobile.ui.common.VisualEffectsStyle;
import com.newtube.mobile.ui.playback.MeeTunePlayerSkin;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

/** Structural regression checks for rendering removals; class names are intentionally unchanged. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class RenderingStyleStaticTest {
    private Application context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("meetube_app", Application.MODE_PRIVATE).edit().clear().apply();
    }

    @Test
    public void coverGlowIsNotEvenAttachedUnlessLegacy() {
        VisualEffectsStyle.set(context, VisualEffectsStyle.TONAL_STUDIO);
        RecyclerView list = new RecyclerView(context);
        CoverGlow.attach(list);
        assertEquals(0, list.getItemDecorationCount());
    }

    @Test
    public void glowSeekCustomRenderingIsLegacyOnlyAndClassNameIsRetained() throws Exception {
        String source = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/stmobile/java/com/newtube/mobile/ui/playback/MeeTunePlayerSkin.java"));
        int start = source.indexOf("public static final class GlowSeek");
        int end = source.indexOf("/** Clean bold transport skip buttons", start);
        String glowSeek = source.substring(start, end);
        int draw = glowSeek.indexOf("protected synchronized void onDraw");
        int guard = glowSeek.indexOf("if (!renderingLegacy()) return;", draw);
        int customDraw = glowSeek.indexOf("mTrackPaint", guard);
        assertTrue(guard >= 0);
        assertTrue(customDraw > guard); // custom rendering exists, but Legacy-only guard comes first
        assertTrue(glowSeek.contains("if (renderingLegacy())")); // scrub animation also Legacy-only
        assertFalse(glowSeek.contains("BlurMaskFilter"));
    }
}
