package com.newtube.mobile.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.audio.AudioProcessor;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class ParametricEqTest {
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        ParametricEq.applyBuiltinPreset(context, "Flat");
    }

    @Test
    public void builtinPresetsContainExpected10Bands() {
        assertEquals(
                Arrays.asList("Flat", "Bass Boost", "Vocal Clarity", "Studio Monitor", "V-Shape"),
                ParametricEq.BUILTIN_PRESET_NAMES);
        for (String name : ParametricEq.BUILTIN_PRESET_NAMES) {
            ParametricEq.Profile p = ParametricEq.builtinPreset(name);
            assertEquals(name, 10, p.bands.size());
        }
    }

    @Test
    public void customPresetsSaveRenameDeletePersistAcrossLoads() {
        ParametricEq.Profile custom = ParametricEq.builtinPreset("V-Shape");
        custom.bands.add(new ParametricEq.Band(true, ParametricEq.FilterType.NOTCH, 1000.0, 0.0, 8.0));
        ParametricEq.saveCustomPreset(context, "Late Night", custom);

        List<ParametricEq.CustomPreset> loaded = ParametricEq.customPresets(context);
        assertEquals(1, loaded.size());
        assertEquals("Late Night", loaded.get(0).name);
        assertEquals(11, loaded.get(0).profile.bands.size());

        ParametricEq.renameCustomPreset(context, "Late Night", "Studio Warm");
        assertEquals("Studio Warm", ParametricEq.activePresetName(context));
        assertEquals("Studio Warm", ParametricEq.customPresets(context).get(0).name);

        ParametricEq.deleteCustomPreset(context, "Studio Warm");
        assertTrue(ParametricEq.customPresets(context).isEmpty());
    }

    @Test
    public void equalizingAudioWithStackedBoostsStaysStrictlyBoundedAndAccurate() throws Exception {
        assertTrue("MeetubeNative must be loaded in test sandbox", com.newtube.mobile.dsp.MeetubeNative.isAvailable());
        ParametricEq.Profile profile = new ParametricEq.Profile(
                12.0,
                false,
                false,
                Arrays.asList(
                        new ParametricEq.Band(true, ParametricEq.FilterType.PEAKING, 100.0, 15.0, 1.0),
                        new ParametricEq.Band(true, ParametricEq.FilterType.LOW_SHELF, 150.0, 15.0, 0.71)
                ));
        ParametricEq.applyLive(context, profile, "Overload");

        AudioProcessor processor = ParametricEq.processor(context);
        processor.configure(new AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT));
        processor.flush();

        int frames = 4096;
        ByteBuffer input = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.nativeOrder());
        for (int f = 0; f < frames; f++) {
            float s = (float) (0.95 * Math.sin(2 * Math.PI * 100.0 * f / 48_000.0));
            input.putFloat(s);
            input.putFloat(s);
        }
        input.flip();
        processor.queueInput(input);
        ByteBuffer output = processor.getOutput();
        assertEquals(frames * 8, output.remaining());
        while (output.hasRemaining()) {
            float sample = output.getFloat();
            assertTrue("Sample bounded and finite: " + sample,
                    Float.isFinite(sample) && sample >= -1f && sample <= 1f);
        }
        processor.reset();
    }

    @Test
    public void equalizerApoImportExportHandlesValidAndInvalidText() {
        String sample = "Preamp: -4.50 dB\n"
                + "Filter 1: ON LSC Fc 80.00 Hz Gain 5.00 dB Q 0.707\n"
                + "Filter 2: OFF PK Fc 500.00 Hz Gain -2.50 dB Q 1.400\n"
                + "Filter 3: ON HP Fc 30.00 Hz Q 0.707\n"
                + "# comment ignored\nBAD LINE\n";
        ParametricEq.Profile parsed = ParametricEq.parseApo(sample);
        assertNotNull(parsed);
        assertEquals(-4.5, parsed.preampDb, 0.05);
        assertEquals(3, parsed.bands.size());
        assertEquals(ParametricEq.FilterType.LOW_SHELF, parsed.bands.get(0).type);
        assertFalse(parsed.bands.get(1).enabled);
        assertEquals(ParametricEq.FilterType.HIGH_PASS, parsed.bands.get(2).type);

        String exported = ParametricEq.exportApo(parsed);
        ParametricEq.Profile roundtrip = ParametricEq.parseApo(exported);
        assertNotNull(roundtrip);
        assertEquals(3, roundtrip.bands.size());

        assertNull(ParametricEq.parseApo("not valid eq text"));
        assertNull(ParametricEq.parseApo(""));
    }

    @Test
    public void hiResFloatPcmProcessesCleanlyAcross44To192kHz() throws Exception {
        int[] sampleRates = {44_100, 48_000, 88_200, 96_000, 192_000};
        ParametricEq.Profile warm = ParametricEq.builtinPreset("Bass Boost");
        ParametricEq.applyLive(context, warm, "Bass Boost");

        AudioProcessor processor = ParametricEq.processor(context);
        for (int rate : sampleRates) {
            AudioProcessor.AudioFormat outFmt = processor.configure(
                    new AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT));
            assertEquals("Rate preserved for " + rate, rate, outFmt.sampleRate);
            assertEquals("Float encoding preserved for " + rate, C.ENCODING_PCM_FLOAT, outFmt.encoding);
            processor.flush();

            int frames = 2048;
            ByteBuffer input = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.nativeOrder());
            for (int f = 0; f < frames; f++) {
                float s = (float) (0.5 * Math.sin(2 * Math.PI * 60.0 * f / rate));
                input.putFloat(s);
                input.putFloat(-s);
            }
            input.flip();
            processor.queueInput(input);
            ByteBuffer output = processor.getOutput();
            assertEquals("Output frame size matches at " + rate, frames * 8, output.remaining());
            while (output.hasRemaining()) {
                float sample = output.getFloat();
                assertTrue("Finite bounded float sample at " + rate,
                        Float.isFinite(sample) && sample >= -1f && sample <= 1f);
            }
            processor.reset();
        }
    }

    @Test
    public void audioPathMonitorFormatsFloatAndBitPerfectBadges() {
        AudioPathMonitor.clearAddonStreamHint();
        AudioPathMonitor.onInputFormatChanged(new Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(96_000)
                .setPcmEncoding(C.ENCODING_PCM_24BIT)
                .build());
        AudioPathMonitor.onSinkConfigured(96_000, C.ENCODING_PCM_FLOAT, "FiiO KA13", true, false);
        assertEquals("FLAC \u2022 96 kHz \u2022 32-bit Float \u2192 Rust DSP (USB Hi-Res)", AudioPathMonitor.badge());

        AudioPathMonitor.onSinkConfigured(192_000, C.ENCODING_PCM_24BIT, "FiiO KA13", false, true);
        assertEquals("FLAC \u2022 192 kHz \u2022 24-bit USB Bit-Perfect (DSP bypassed)", AudioPathMonitor.badge());

        AudioPathMonitor.clearAddonStreamHint();
        AudioPathMonitor.onSinkConfigured(0, C.ENCODING_INVALID, null, false, false);
    }
}
