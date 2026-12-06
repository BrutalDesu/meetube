package com.newtube.mobile.ui.playback;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.AuxEffectInfo;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;

import com.newtube.mobile.dsp.MeetubeNative;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.function.Consumer;

/**
 * MEETUNE(automix): a song's beat grid (its tempo, and where its beats fall) from a stretch of its audio,
 * for Automix's beat-matched crossfade. A {@link Probe} decodes the stretch with a silent player that runs
 * as fast as the network and decoder allow; an {@link Onsets} meter turns the sound into an onset curve
 * (how sharply the loudness, overall and in the bass, rises every 10 ms) and {@link #analyze} finds the
 * beat in it: the tempo from the curve's autocorrelation, the phase from where the beats land, both
 * refined by a fit through the beats' peaks. Too weak a beat (speech, ambient, rubato) gives no grid.
 */
final class MeeTuneBeats {
    private static final String TAG = "MeeTuneBeats";
    static final int HOP_MS = 10;
    private static final double MIN_BPM = 70;
    private static final double MAX_BPM = 180;
    /** Onset on the beats over onset at any phase, below which the beat is too weak to mix on. */
    // ponytail: one fixed threshold; tune per genre from the "grid" log lines if it lets bad grids through.
    static final double MIN_STRENGTH = 1.8;

    private static volatile boolean sEnvironmentActive =
            com.newtube.mobile.dsp.DspLifecycle.isUiActive();

    static {
        com.newtube.mobile.dsp.DspLifecycle.addListener(MeeTuneBeats::setEnvironmentActive);
    }

    private MeeTuneBeats() {
    }

    static void setEnvironmentActive(boolean active) {
        sEnvironmentActive = active;
        if (MeetubeNative.isAvailable()) {
            MeetubeNative.nativeBeatsSetGlobalActive(active);
        }
    }

    static boolean isEnvironmentActive() {
        return sEnvironmentActive;
    }

    /**
     * Beats every {@link #periodMs}, one of them at {@link #firstMs} (both in the song's own time), the first
     * of a bar as far as the kick tells (a bar is 4 beats from it), with each analyzed beat's loudness.
     */
    static final class Grid {
        /** Under the stretch's median beat by this much (ln of power): quiet; by the second: near silent. */
        private static final double QUIET = Math.log(Math.pow(10, 0.6)); // 6 dB
        private static final double SILENT = Math.log(Math.pow(10, 1.2)); // 12 dB

        final double periodMs;
        final double firstMs;
        final double strength;
        /** Mean ln power of beat {@code k} from {@link #firstMs}; null on a {@link #scaled} grid. */
        @Nullable final double[] levels;

        Grid(double periodMs, double firstMs, double strength, @Nullable double[] levels) {
            this.periodMs = periodMs;
            this.firstMs = firstMs;
            this.strength = strength;
            this.levels = levels;
        }

        /** The first bar line from which a whole bar plays above near silence (past a silent intro), or NaN. */
        double mixInMs() {
            double floor = median() - SILENT;
            for (int k = 0; levels != null && k + 4 <= levels.length; k += 4) {
                if (barLevel(k) >= floor) return firstMs + k * periodMs;
            }
            return Double.NaN;
        }

        /** The bar line ending the last bar at full level (before a fade-out, a quiet outro or silence), or NaN. */
        double musicEndMs() {
            double floor = median() - QUIET;
            for (int k = levels != null ? (levels.length / 4 - 1) * 4 : -1; k >= 0; k -= 4) {
                if (barLevel(k) >= floor) return firstMs + (k + 4) * periodMs;
            }
            return Double.NaN;
        }

        private double barLevel(int k) {
            return (levels[k] + levels[k + 1] + levels[k + 2] + levels[k + 3]) / 4;
        }

        private double median() {
            if (levels == null || levels.length == 0) return Double.NaN;
            double[] sorted = levels.clone();
            Arrays.sort(sorted);
            return sorted[sorted.length / 2];
        }

        /** A beat steady enough to mix on. */
        boolean strong() {
            return strength >= MIN_STRENGTH;
        }

        double bpm() {
            return 60_000 / periodMs;
        }

        /** Where {@code posMs} falls between two beats, 0 (on a beat) to 1. */
        double phase(double posMs) {
            double beats = (posMs - firstMs) / periodMs;
            return beats - Math.floor(beats);
        }

        /** The same beat counted every {@code times} its period (2: every other beat; 0.5: on the half beats). */
        Grid scaled(double times) {
            return new Grid(periodMs * times, firstMs, strength, null);
        }

        @Override
        public String toString() {
            return String.format(java.util.Locale.US, "%.2fbpm@%.0fms s=%.2f", bpm(), firstMs, strength);
        }
    }

    /** Mono samples in, one onset value per {@link #HOP_MS} out, backed by native Rust DSP. */
    static final class Onsets {
        private long mHandle;
        private boolean mActive = true;
        private final float[] mBatch = new float[4096];
        private int mBatchLen;
        private byte[] mI16Scratch = new byte[0];
        double firstMs = Double.NaN;

        Onsets(int sampleRate) {
            mHandle = MeetubeNative.nativeBeatsCreate(sampleRate);
        }

        void setActive(boolean active) {
            mActive = active;
            if (!active) {
                mBatchLen = 0;
            }
            if (mHandle != 0 && MeetubeNative.isAvailable()) {
                MeetubeNative.nativeBeatsSetActive(mHandle, active);
            }
        }

        boolean isActive() {
            return mActive && sEnvironmentActive;
        }

        void add(float sample) {
            if (!isActive() || mHandle == 0) {
                mBatchLen = 0;
                return;
            }
            mBatch[mBatchLen++] = sample;
            if (mBatchLen == mBatch.length) {
                flushBatch();
            }
        }

        void feedI16Buffer(ByteBuffer pcm, int lenBytes, int channels) {
            if (!isActive() || mHandle == 0 || lenBytes <= 0) return;
            flushBatch();
            if (pcm.isDirect()) {
                MeetubeNative.nativeBeatsFeedI16Direct(mHandle, pcm, pcm.position(), lenBytes, channels);
                return;
            }
            if (mI16Scratch.length < lenBytes) mI16Scratch = new byte[lenBytes];
            ByteBuffer dup = pcm.duplicate();
            dup.get(mI16Scratch, 0, lenBytes);
            MeetubeNative.nativeBeatsFeedI16Bytes(mHandle, mI16Scratch, lenBytes, channels);
        }

        void flushBatch() {
            if (!isActive()) {
                mBatchLen = 0;
                return;
            }
            if (mHandle != 0 && mBatchLen > 0) {
                MeetubeNative.nativeBeatsFeedF32(mHandle, mBatch, mBatchLen);
                mBatchLen = 0;
            }
        }

        int size() {
            flushBatch();
            return mHandle != 0 ? MeetubeNative.nativeBeatsSize(mHandle) : 0;
        }

        float[] values() {
            flushBatch();
            return mHandle != 0 ? MeetubeNative.nativeBeatsValues(mHandle) : new float[0];
        }

        void release() {
            if (mHandle != 0) {
                MeetubeNative.nativeBeatsDestroy(mHandle);
                mHandle = 0;
            }
        }
    }

    /** The beat grid of what {@code onsets} measured (see {@link Grid#strong}), or null when shorter than 10 s or silent. */
    @Nullable
    static Grid analyze(Onsets onsets) {
        if (!onsets.isActive()) return null;
        onsets.flushBatch();
        if (onsets.mHandle == 0) return null;
        double[] packed = MeetubeNative.nativeBeatsAnalyze(onsets.mHandle, onsets.firstMs);
        if (packed == null || packed.length < 3) return null;
        double[] levels = new double[packed.length - 3];
        System.arraycopy(packed, 3, levels, 0, levels.length);
        return new Grid(packed[0], packed[1], packed[2], levels);
    }

    /**
     * Analyzes {@code [fromMs, fromMs + lengthMs)} of the song {@code source} plays, then hands the grid (or
     * null) to {@code done} on main. Main thread only; {@link #release} drops it unanswered.
     */
    static final class Probe {
        private final Handler mMain = new Handler(Looper.getMainLooper());
        private final Consumer<Grid> mDone;
        private final String mLabel;
        private final long mFromMs;
        private final long mStartedAt = android.os.SystemClock.uptimeMillis();
        @Nullable private ExoPlayer mPlayer;
        @Nullable private TapSink mSink;

        Probe(Context context, MediaSource source, long fromMs, long lengthMs, String label, Consumer<Grid> done) {
            mDone = done;
            mLabel = label;
            mFromMs = fromMs;
            TapSink sink = new TapSink(fromMs + lengthMs, () -> mMain.post(this::finish));
            mSink = sink;
            DefaultTrackSelector selector = new DefaultTrackSelector(context);
            selector.setParameters(selector.buildUponParameters()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .setForceLowestBitrate(true));
            mPlayer = new ExoPlayer.Builder(context, new DefaultRenderersFactory(context) {
                @Override
                protected AudioSink buildAudioSink(Context c, boolean floatOutput, boolean playbackParams) {
                    return sink;
                }
            }).setTrackSelector(selector)
                    // It always plays up to what is loaded: start again at once, not after 5 s more.
                    .setLoadControl(new androidx.media3.exoplayer.DefaultLoadControl.Builder()
                            .setBufferDurationsMs(30_000, 60_000, 500, 500).build())
                    .build();
            mPlayer.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_ENDED) finish(); // the song ended inside the stretch
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    Log.w(TAG, mLabel + " probe failed: " + error.getErrorCodeName());
                    finish();
                }
            });
            mPlayer.setMediaSource(source, fromMs);
            mPlayer.setPlayWhenReady(true);
            mPlayer.prepare();
        }

        private void finish() {
            if (mPlayer == null) return;
            TapSink sink = mSink;
            release();
            Onsets onsets = sink.mOnsets;
            // A first sample far from where the probe started means the timestamps are not the song's own.
            Grid grid = onsets != null && Math.abs(onsets.firstMs - mFromMs) < 3000
                    ? analyze(onsets) : null;
            Log.d(TAG, mLabel + " grid=" + grid + " frames=" + (onsets != null ? onsets.size() : 0)
                    + " from=" + (onsets != null ? Math.round(onsets.firstMs) : -1)
                    + " took=" + (android.os.SystemClock.uptimeMillis() - mStartedAt) + "ms"
                    + (grid != null ? " in=" + Math.round(grid.mixInMs()) + " end=" + Math.round(grid.musicEndMs()) : ""));
            if (onsets != null) onsets.release();
            mDone.accept(grid);
        }

        void release() {
            if (mPlayer != null) {
                mPlayer.release();
                mPlayer = null;
            }
            if (mSink != null) {
                if (mSink.mOnsets != null) mSink.mOnsets.release();
                mSink = null;
            }
        }
    }

    /**
     * An audio "output" that only measures: it takes every buffer at once and reports the position as the end
     * of the last one, so the player decodes as fast as it can and plays nothing. 16-bit PCM only (what the
     * MediaCodec decoders give unless asked for float).
     */
    private static final class TapSink implements AudioSink {
        private final long mEndUs;
        private final Runnable mOnFull;
        @Nullable volatile Onsets mOnsets;
        private int mChannels = 2;
        private int mSampleRate = 48_000;
        private long mOffsetUs;
        private long mPositionUs = CURRENT_POSITION_NOT_SET;
        private boolean mFull;
        private boolean mEnded;
        private PlaybackParameters mParameters = PlaybackParameters.DEFAULT;
        private AudioAttributes mAttributes = AudioAttributes.DEFAULT;
        private boolean mSkipSilence;

        TapSink(long endMs, Runnable onFull) {
            mEndUs = endMs * 1000;
            mOnFull = onFull;
        }

        @Override
        public boolean supportsFormat(Format format) {
            return getFormatSupport(format) != SINK_FORMAT_UNSUPPORTED;
        }

        @Override
        public int getFormatSupport(Format format) {
            return MimeTypes.AUDIO_RAW.equals(format.sampleMimeType) && format.pcmEncoding == C.ENCODING_PCM_16BIT
                    ? SINK_FORMAT_SUPPORTED_DIRECTLY : SINK_FORMAT_UNSUPPORTED;
        }

        @Override
        public void configure(Format format, int bufferSize, @Nullable int[] outputChannels) {
            mChannels = Math.max(1, format.channelCount);
            mSampleRate = Math.max(1, format.sampleRate);
        }

        @Override
        public boolean handleBuffer(ByteBuffer buffer, long presentationTimeUs, int count) {
            int frames = buffer.remaining() / (2 * mChannels);
            if (!mFull && frames > 0 && sEnvironmentActive) {
                Onsets onsets = mOnsets;
                if (onsets == null) {
                    onsets = new Onsets(mSampleRate);
                    onsets.firstMs = (presentationTimeUs - mOffsetUs) / 1000.0;
                    mOnsets = onsets;
                }
                onsets.feedI16Buffer(buffer, buffer.remaining(), mChannels);
                if (presentationTimeUs - mOffsetUs >= mEndUs) {
                    mFull = true;
                    mOnFull.run();
                }
            }
            mPositionUs = presentationTimeUs + frames * 1_000_000L / mSampleRate;
            buffer.position(buffer.limit());
            return true;
        }

        @Override
        public long getCurrentPositionUs(boolean sourceEnded) {
            return mPositionUs;
        }

        @Override
        public void setOutputStreamOffsetUs(long offsetUs) {
            mOffsetUs = offsetUs;
        }

        @Override
        public void playToEndOfStream() {
            mEnded = true;
            // The song ended inside the stretch (a song's ending always does): done now. Waiting for the
            // player's own ENDED took ~38 s more, so the blend began before the ending's beats were known.
            if (!mFull) {
                mFull = true;
                mOnFull.run();
            }
        }

        @Override
        public boolean isEnded() {
            return mEnded;
        }

        @Override
        public boolean hasPendingData() {
            return false;
        }

        @Override
        public void flush() {
            mPositionUs = CURRENT_POSITION_NOT_SET;
            mEnded = false;
        }

        @Override
        public void reset() {
            flush();
        }

        @Override
        public void setListener(Listener listener) {
        }

        @Override
        public void play() {
        }

        @Override
        public void pause() {
        }

        @Override
        public void handleDiscontinuity() {
        }

        @Override
        public void setPlaybackParameters(PlaybackParameters parameters) {
            mParameters = parameters;
        }

        @Override
        public PlaybackParameters getPlaybackParameters() {
            return mParameters;
        }

        @Override
        public void setSkipSilenceEnabled(boolean enabled) {
            mSkipSilence = enabled;
        }

        @Override
        public boolean getSkipSilenceEnabled() {
            return mSkipSilence;
        }

        @Override
        public void setAudioAttributes(AudioAttributes attributes) {
            mAttributes = attributes;
        }

        @Override
        public AudioAttributes getAudioAttributes() {
            return mAttributes;
        }

        @Override
        public void setAudioSessionId(int id) {
        }

        @Override
        public void setAuxEffectInfo(AuxEffectInfo info) {
        }

        @Override
        public long getAudioTrackBufferSizeUs() {
            return C.TIME_UNSET;
        }

        @Override
        public void enableTunnelingV21() {
        }

        @Override
        public void disableTunneling() {
        }

        @Override
        public void setVolume(float volume) {
        }
    }
}
