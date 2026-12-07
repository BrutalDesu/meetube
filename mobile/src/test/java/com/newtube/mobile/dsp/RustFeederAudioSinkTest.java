package com.newtube.mobile.dsp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.audio.AudioSink;

import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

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

    @Test
    public void trackSwitchTo48000ReinitializesAndImmediateSeekAfterFlushFillsDeckA() throws Exception {
        assertTrackSwitchTo48000ReinitializesAndSeekAfterFlush(22_050);
        assertTrackSwitchTo48000ReinitializesAndSeekAfterFlush(44_100);
    }

    private static void assertTrackSwitchTo48000ReinitializesAndSeekAfterFlush(int sourceRate) throws Exception {
        FakeFeederEngine engine = new FakeFeederEngine();
        RustFeederAudioSink sink = new RustFeederAudioSink(testContext(), noopAudioSink(), 0, engine, true);

        sink.configure(pcmConfig(sourceRate, 2, C.ENCODING_PCM_16BIT));
        assertEquals(sourceRate, engine.openSampleRate);
        sink.configure(pcmConfig(48_000, 2, C.ENCODING_PCM_16BIT));
        assertEquals(48_000, engine.openSampleRate);
        assertEquals(2, engine.openChannels);
        assertEquals(0, engine.lastDeck); // Deck A

        long seekTargetUs = 137_000_000L; // e.g. YouTube Music "Best Part" jump after prepare/flush
        long outputStreamOffsetUs = 1_000_000_000_000L;
        sink.setOutputStreamOffsetUs(outputStreamOffsetUs);
        sink.flush();
        sink.play();
        assertTrue(engine.masterPlaying);
        assertTrue(engine.deckPlaying);

        ByteBuffer pcm = ByteBuffer.allocateDirect(4 * 2 * 2); // four stereo PCM_16BIT frames
        pcm.put(new byte[pcm.remaining()]);
        pcm.flip();

        boolean fullyConsumed = sink.handleBuffer(pcm, outputStreamOffsetUs + seekTargetUs, 1);

        assertTrue(fullyConsumed);
        assertTrue("Deck A received PCM", engine.pushedFrames > 0);
        assertTrue("Deck A buffer fills > 0 s (test engine reports pushed frames)", sink.hasPendingData());
        assertEquals(0, engine.lastDeck);
        assertEquals(2, engine.lastChannels);
        assertFalse(engine.lastPushedFloat);
        assertEquals(seekTargetUs / 1000L, engine.lastFlushMs); // flushed stale + anchored seek target
        assertFalse(needAnchorSync(sink));
    }

    @Test
    public void trackSwitchReinitializesPcm16BitVsPcmFloat() throws Exception {
        FakeFeederEngine engine = new FakeFeederEngine();
        RustFeederAudioSink sink = new RustFeederAudioSink(testContext(), noopAudioSink(), 0, engine, true);

        sink.configure(pcmConfig(48_000, 2, C.ENCODING_PCM_16BIT));
        sink.flush();
        sink.handleBuffer(ByteBuffer.allocateDirect(16), 0L, 1);
        assertFalse(engine.lastPushedFloat);

        sink.configure(pcmConfig(48_000, 2, C.ENCODING_PCM_FLOAT));
        sink.flush();
        sink.handleBuffer(ByteBuffer.allocateDirect(32), 0L, 1); // four stereo float frames
        assertTrue(engine.lastPushedFloat);
        assertEquals(2, engine.lastChannels);
    }

    private static AudioSink.AudioSinkConfig pcmConfig(int sampleRate, int channels, int pcmEncoding) {
        Format format = new Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setSampleRate(sampleRate)
                .setChannelCount(channels)
                .setPcmEncoding(pcmEncoding)
                .build();
        return new AudioSink.AudioSinkConfig.Builder(format).build();
    }

    private static Context testContext() {
        ContextWrapper context = new ContextWrapper(null) {
            @Override
            public Context getApplicationContext() {
                return this;
            }
        };
        return context;
    }

    private static AudioSink noopAudioSink() {
        return (AudioSink) java.lang.reflect.Proxy.newProxyInstance(
                AudioSink.class.getClassLoader(),
                new Class<?>[] {AudioSink.class},
                (proxy, method, args) -> {
                    Class<?> returnType = method.getReturnType();
                    if (returnType == Boolean.TYPE) return false;
                    if (returnType == Integer.TYPE) return 0;
                    if (returnType == Long.TYPE) return 0L;
                    if (returnType == Float.TYPE) return 0f;
                    if (returnType == Double.TYPE) return 0d;
                    if (returnType == Short.TYPE) return (short) 0;
                    if (returnType == Byte.TYPE) return (byte) 0;
                    if (returnType == Character.TYPE) return (char) 0;
                    return null;
                });
    }

    private static boolean needAnchorSync(RustFeederAudioSink sink) throws Exception {
        Field field = RustFeederAudioSink.class.getDeclaredField("mNeedAnchorSync");
        field.setAccessible(true);
        return field.getBoolean(sink);
    }

    private static final class FakeFeederEngine implements RustFeederAudioSink.FeederEngine {
        int openCalls;
        int openSampleRate;
        int openChannels;
        int openDurationMs;
        boolean openAutoPlay;
        int lastDeck;
        int lastChannels;
        boolean lastPushedFloat;
        int pushedFrames;
        long lastFlushMs;
        final List<Long> flushes = new ArrayList<>();
        boolean deckPlaying;
        boolean masterPlaying;
        boolean directActive;
        boolean eos;
        long bufferedMs;
        int activeDeck;

        @Override public int getActiveDeck() { return activeDeck; }
        @Override public boolean isDirectActive() { return directActive; }
        @Override public void setFeederDeckActive(int deck, boolean active) { lastDeck = deck; }
        @Override public void openPcmFeeder(int deck, int sampleRate, int channels, long durationMs, boolean autoPlay) {
            openCalls++;
            lastDeck = deck;
            openSampleRate = sampleRate;
            openChannels = channels;
            openDurationMs = (int) durationMs;
            openAutoPlay = autoPlay;
            pushedFrames = 0;
            bufferedMs = 0;
            eos = false;
        }
        @Override public int pushPcm(int deck, ByteBuffer buffer, int channels, boolean isFloat) {
            lastDeck = deck;
            lastChannels = channels;
            lastPushedFloat = isFloat;
            int len = buffer.remaining();
            int bytesPerFrame = channels * (isFloat ? 4 : 2);
            int frames = bytesPerFrame > 0 ? len / bytesPerFrame : 0;
            pushedFrames += frames;
            bufferedMs = Math.max(1, pushedFrames); // sink.hasPendingData checks >0; content is checked separately
            return frames;
        }
        @Override public void flushPcmFeeder(int deck, long newPosMs) {
            lastDeck = deck;
            lastFlushMs = newPosMs;
            flushes.add(newPosMs);
        }
        @Override public void setPcmEos(int deck, boolean eos) { this.eos = eos; }
        @Override public boolean isDeckEnded(int deck) { return eos && bufferedMs == 0; }
        @Override public long deckBufferedMs(int deck) { return bufferedMs; }
        @Override public int deckFreeFrames(int deck) { return Integer.MAX_VALUE; }
        @Override public void setDeckPlaying(int deck, boolean playing) { lastDeck = deck; deckPlaying = playing; }
        @Override public void setMasterPlaying(boolean playing) { masterPlaying = playing; }
    }
}
