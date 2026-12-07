package com.newtube.mobile.ui.meetune;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import com.newtube.mobile.dsp.DeviceAudioProfileManager;
import com.newtube.mobile.player.AudioPathMonitor;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

/**
 * Verifies TuneDAC Mix Mode / DJ Auto-Mix config, LUFS & BS2B preferences,
 * per-device DSP snapshots, and {@link AudioPathMonitor} Rust AAudio badge reporting.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TuneDacMixAndDspTest {
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        AudioPathMonitor.clearRustEngineStatus();
        AudioPathMonitor.clearAddonStreamHint();
    }

    @Test
    public void mixModeWindowAndDspPreferencesClampAndPersist() {
        assertTrue(MeeTune.rustAudioEngine(context));
        // Fresh installs default to Smart DJ Mix (8s) so DJ Auto-Mix is ready out of the box.
        assertEquals(MeeTune.MIX_MODE_SMART_DJ, MeeTune.mixMode(context));
        assertEquals(8, MeeTune.mixWindowSeconds(context));
        assertTrue(MeeTune.automix(context));

        MeeTune.setMixMode(context, MeeTune.MIX_MODE_SMART_DJ);
        assertEquals(MeeTune.MIX_MODE_SMART_DJ, MeeTune.mixMode(context));
        assertTrue(MeeTune.automix(context));

        MeeTune.setMixMode(context, MeeTune.MIX_MODE_GAPLESS);
        assertEquals(MeeTune.MIX_MODE_GAPLESS, MeeTune.mixMode(context));
        assertFalse(MeeTune.automix(context));

        MeeTune.setMixMode(context, MeeTune.MIX_MODE_SMOOTH);
        assertEquals(MeeTune.MIX_MODE_SMOOTH, MeeTune.mixMode(context));

        MeeTune.setCrossfadeSeconds(context, 25);
        assertEquals(16, MeeTune.mixWindowSeconds(context));
        MeeTune.setCrossfadeSeconds(context, 1);
        assertEquals(4, MeeTune.mixWindowSeconds(context));
        MeeTune.setCrossfadeSeconds(context, 10);
        assertEquals(10, MeeTune.mixWindowSeconds(context));

        MeeTune.setBs2bMode(context, 2);
        assertEquals(2, MeeTune.bs2bMode(context));

        MeeTune.setLufsEnabled(context, true);
        assertTrue(MeeTune.lufsEnabled(context));
        MeeTune.setLufsTarget(context, -14.0f);
        assertEquals(-14.0f, MeeTune.lufsTarget(context), 1e-4f);
        MeeTune.setLufsTarget(context, -30.0f);
        assertEquals(-24.0f, MeeTune.lufsTarget(context), 1e-4f);
    }

    @Test
    public void audioPathMonitorReportsRustAaudioFloatBadgeAndDeviceProfilesSaveCleanly() {
        AudioPathMonitor.setRustEngineStatus(true, 96_000, "FLAC", 96_000, 24);
        String badge = AudioPathMonitor.badge();
        assertNotNull(badge);
        assertTrue("Expected Rust Engine in badge, got: " + badge, badge.contains("Rust Engine"));
        assertTrue("Expected AAudio Float in badge, got: " + badge, badge.contains("AAudio Float"));

        DeviceAudioProfileManager.setEnabled(context, true);
        assertTrue(DeviceAudioProfileManager.isEnabled(context));
        MeeTune.setBs2bMode(context, 1);
        assertNotNull(com.newtube.mobile.dsp.RustMasterProcessor.processor(context));
        DeviceAudioProfileManager.saveActiveDeviceSnapshot(context);
        assertNotNull(DeviceAudioProfileManager.getActiveDeviceKey());
        assertNotNull(DeviceAudioProfileManager.getActiveDeviceLabel());
    }
}
