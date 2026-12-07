package com.newtube.mobile.dsp;

import static org.junit.Assert.assertEquals;

import androidx.media3.exoplayer.audio.AudioSink;

import org.junit.Test;

/**
 * Verifies {@link RustFeederAudioSink} media-time anchor math across ExoPlayer stream offsets
 * and track-switch flushes so stale song positions never leak onto new tracks.
 */
public class RustFeederAudioSinkTest {
    private static final long RENDERER_OFFSET_US = 1_000_000_000_000L;

    @Test
    public void stripsRendererOffsetForRustDeckAnchor() {
        assertEquals(0L, RustFeederAudioSink.toMediaPtsUs(RENDERER_OFFSET_US, RENDERER_OFFSET_US));
        assertEquals(115_061_000L,
                RustFeederAudioSink.toMediaPtsUs(RENDERER_OFFSET_US + 115_061_000L, RENDERER_OFFSET_US));
        assertEquals(24_641_000L, RustFeederAudioSink.toMediaPtsUs(24_641_000L, 0L));
    }

    @Test
    public void returnsUnsetPositionBeforeFirstPostFlushFrame() {
        assertEquals(AudioSink.CURRENT_POSITION_NOT_SET,
                RustFeederAudioSink.computePositionUs(true, 0L, 48_000, RENDERER_OFFSET_US, 115_061_000L, 0L));
        assertEquals(AudioSink.CURRENT_POSITION_NOT_SET,
                RustFeederAudioSink.computePositionUs(true, 4_800L, 48_000, RENDERER_OFFSET_US, 115_061_000L, 0L));
        assertEquals(AudioSink.CURRENT_POSITION_NOT_SET,
                RustFeederAudioSink.computePositionUs(false, 0L, 48_000, RENDERER_OFFSET_US, 115_061_000L, 4_000L));
    }

    @Test
    public void addsRendererOffsetBackWhenComputingActivePlaybackPosition() {
        // 48_000 frames at 48 kHz = 1 s fed; 200 ms buffered -> 800 ms played at 0 ms anchor.
        long posUs = RustFeederAudioSink.computePositionUs(
                false, 48_000L, 48_000, RENDERER_OFFSET_US, 0L, 200L);
        assertEquals(RENDERER_OFFSET_US + 800_000L, posUs);

        // After seeking to 1:51 (111_000 ms), 48_000 frames fed and 0 ms buffered -> 112_000 ms.
        long seekPosUs = RustFeederAudioSink.computePositionUs(
                false, 48_000L, 48_000, RENDERER_OFFSET_US, 111_000_000L, 0L);
        assertEquals(RENDERER_OFFSET_US + 112_000_000L, seekPosUs);
    }
}
