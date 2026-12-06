package com.newtube.mobile.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.media.audiofx.AudioEffect;

import androidx.annotation.Nullable;

import com.newtube.mobile.dsp.MeetubeNative;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies legacy {@code LoudnessEnhancer} and Dolby effect-session broadcast hooks automatically
 * detach and stay bypassed whenever Rust {@link ParametricEq} or {@link HeadphoneEq} is active.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class AudioEffectsBypassTest {
    private static final String SAMPLE_AUTOEQ =
            "Preamp: -4.0 dB\nFilter 1: ON PK Fc 1000 Hz Gain 4.0 dB Q 1.41\n";

    private static final class RecordingBridge implements AudioEffects.SystemDspBridge {
        int enhancerCreates;
        int enhancerReleases;
        final List<String> broadcasts = new ArrayList<>();

        @Override
        public @Nullable AudioEffects.EnhancerHandle createEnhancer(int sessionId) {
            enhancerCreates++;
            return new AudioEffects.EnhancerHandle() {
                @Override public void setTargetGain(int gainMb) { }
                @Override public void setEnabled(boolean enabled) { }
                @Override public void release() { enhancerReleases++; }
            };
        }

        @Override
        public void sendEffectBroadcast(Context context, String action, int sessionId) {
            broadcasts.add(action + ":" + sessionId);
        }
    }

    private Context context;
    private RecordingBridge bridge;
    private AudioEffects effects;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        HeadphoneEq.clear(context);
        ParametricEq.applyBuiltinPreset(context, "Flat");
        ParametricEq.setBypassed(context, true);
        bridge = new RecordingBridge();
        effects = new AudioEffects(context, v -> { }, bridge);
    }

    @After
    public void tearDown() {
        effects.release();
        HeadphoneEq.clear(context);
        ParametricEq.setBypassed(context, true);
    }

    @Test
    public void detachesEnhancerAndDolbySessionWhenParametricOrHeadphoneEqActive() {
        assertTrue("MeetubeNative required", MeetubeNative.isAvailable());
        assertFalse(AudioEffects.isRustEqActive(context));

        // 1. Both Rust EQs bypassed -> legacy LoudnessEnhancer & Dolby session attach cleanly
        effects.attach(42);
        assertEquals(42, AudioEffects.tailSessionId(context));
        effects.setVolume(1.5f);
        assertEquals(1, bridge.enhancerCreates);
        assertTrue(effects.isEnhancerAttached());
        assertEquals(42, effects.getAnnouncedSessionId());
        assertEquals(0, AudioEffects.tailSessionId(context));
        assertTrue(bridge.broadcasts.contains(
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION + ":42"));

        // 2. Enabling Rust Parametric EQ immediately releases LoudnessEnhancer and closes Dolby session
        ParametricEq.applyBuiltinPreset(context, "Bass Boost");
        assertTrue(AudioEffects.isRustEqActive(context));
        assertFalse(effects.isEnhancerAttached());
        assertEquals(1, bridge.enhancerReleases);
        assertEquals(0, effects.getAnnouncedSessionId());
        assertEquals(0, AudioEffects.tailSessionId(context));
        assertTrue(bridge.broadcasts.contains(
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION + ":42"));

        // Further volume boost or session changes keep legacy DSP completely detached
        bridge.broadcasts.clear();
        effects.attach(99);
        effects.setVolume(2.0f);
        assertEquals(1, bridge.enhancerCreates);
        assertFalse(effects.isEnhancerAttached());
        assertEquals(0, effects.getAnnouncedSessionId());
        assertTrue("No Dolby/OEM broadcasts while Rust EQ owns audio stage", bridge.broadcasts.isEmpty());

        // 3. Bypassing Parametric EQ while HeadphoneEq is active keeps legacy DSP bypassed
        assertTrue(HeadphoneEq.set(context, "Test Cans", SAMPLE_AUTOEQ));
        ParametricEq.setBypassed(context, true);
        assertTrue(AudioEffects.isRustEqActive(context));
        assertFalse(effects.isEnhancerAttached());
        assertEquals(0, effects.getAnnouncedSessionId());

        // 4. Clearing HeadphoneEq too restores legacy hook cleanly for session 99
        HeadphoneEq.clear(context);
        assertFalse(AudioEffects.isRustEqActive(context));
        assertTrue(effects.isEnhancerAttached());
        assertEquals(99, effects.getAnnouncedSessionId());
    }
}
