package com.newtube.mobile.ui.meetune;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;

import com.newtube.mobile.dsp.DspLifecycle;
import com.newtube.mobile.dsp.MeetubeNative;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Verifies native Rust 10-band spectrum analysis and strict idle DSP gating in {@link MeeTuneEq}. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class MeeTuneSpectrumIdleTest {
    private static final int SAMPLE_RATE = 48_000;
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        DspLifecycle.setUiActiveForTest(true);
        MeeTuneEq.setEnvironmentActive(true);
        MeeTuneEq.setPlaying(true);
        MeeTuneEq.setVisualizerVisible(true);
    }

    @After
    public void tearDown() {
        MeeTuneEq.setVisualizerVisible(false);
        MeeTuneEq.setPlaying(false);
        MeeTuneEq.setEnvironmentActive(true);
        DspLifecycle.setUiActiveForTest(true);
    }

    @Test
    public void silentBufferZeroesSpectrumAndSinePeaksExpectedBand() throws Exception {
        assertTrue("MeetubeNative required", MeetubeNative.isAvailable());
        AudioProcessor processor = MeeTuneEq.processor(context);
        processor.configure(new AudioProcessor.AudioFormat(SAMPLE_RATE, 2, C.ENCODING_PCM_FLOAT));
        processor.flush();

        int frames = 4096;
        ByteBuffer silence = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.nativeOrder());
        silence.limit(frames * 8);
        processor.queueInput(silence);
        processor.getOutput();

        float[] bands = new float[MeeTuneEq.BANDS];
        MeeTuneEq.bands(bands);
        for (float b : bands) {
            assertEquals(0f, b, 1e-6f);
        }

        // Feed 0.5 s of 1 kHz sine wave -> peaks in middle band 5 (~995 Hz).
        int sineFrames = SAMPLE_RATE / 2;
        ByteBuffer sine = ByteBuffer.allocateDirect(sineFrames * 8).order(ByteOrder.nativeOrder());
        for (int f = 0; f < sineFrames; f++) {
            float s = (float) (0.5 * Math.sin(2.0 * Math.PI * 995.0 * f / SAMPLE_RATE));
            sine.putFloat(s);
            sine.putFloat(s);
        }
        sine.flip();
        processor.queueInput(sine);
        ByteBuffer out = processor.getOutput();
        assertEquals(sineFrames * 8, out.remaining());

        MeeTuneEq.bands(bands);
        int peakBand = 0;
        for (int i = 1; i < bands.length; i++) {
            if (bands[i] > bands[peakBand]) {
                peakBand = i;
            }
        }
        assertEquals("Expected ~1 kHz peak at band 5", 5, peakBand);
        assertTrue("Expected non-trivial peak magnitude: " + bands[peakBand], bands[peakBand] > 0.2f);
        processor.reset();
    }

    @Test
    public void idleGateShortCircuitsSpectrumWhenHiddenOrBackgrounded() throws Exception {
        assertTrue("MeetubeNative required", MeetubeNative.isAvailable());
        AudioProcessor processor = MeeTuneEq.processor(context);
        processor.configure(new AudioProcessor.AudioFormat(SAMPLE_RATE, 2, C.ENCODING_PCM_FLOAT));
        processor.flush();

        int frames = SAMPLE_RATE / 2;
        ByteBuffer sine = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.nativeOrder());
        for (int f = 0; f < frames; f++) {
            float s = (float) (0.6 * Math.sin(2.0 * Math.PI * 995.0 * f / SAMPLE_RATE));
            sine.putFloat(s);
            sine.putFloat(s);
        }

        // Visualizer hidden -> clears bins and skips native processing
        MeeTuneEq.setVisualizerVisible(false);
        assertFalse(MeeTuneEq.isSpectrumActive());
        sine.rewind();
        processor.queueInput(sine);
        processor.getOutput();
        float[] bands = new float[MeeTuneEq.BANDS];
        MeeTuneEq.bands(bands);
        for (float b : bands) {
            assertEquals(0f, b, 1e-6f);
        }

        // App backgrounded / screen off while visualizer wanted -> stays idle
        MeeTuneEq.setVisualizerVisible(true);
        DspLifecycle.setUiActiveForTest(false);
        assertFalse(MeeTuneEq.isSpectrumActive());
        sine.rewind();
        processor.queueInput(sine);
        processor.getOutput();
        MeeTuneEq.bands(bands);
        for (float b : bands) {
            assertEquals(0f, b, 1e-6f);
        }

        processor.reset();
    }
}
