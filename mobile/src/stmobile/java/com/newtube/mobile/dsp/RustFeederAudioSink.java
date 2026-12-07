package com.newtube.mobile.dsp;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;

import java.nio.ByteBuffer;

/**
 * Wraps the Media3 {@link AudioSink} so that YouTube / YT Music DASH streams in MeeTune
 * audio-only mode feed decoded PCM directly into {@link RustAudioEngine}'s lock-free ring buffer
 * (AAudio float32 + 64-bit Master DSP + Dual-Deck AutoMix), while seamlessly delegating synced
 * YouTube video playback and API 34+ USB Bit-Perfect mode to Android {@code AudioTrack}.
 */
public final class RustFeederAudioSink extends ForwardingAudioSink {
    private static final int DEFAULT_SAMPLE_RATE = 48_000;
    private static final int DEFAULT_CHANNELS = 2;

    /**
     * The slice of {@link RustAudioEngine} this sink drives. Kept as an interface so track-switch,
     * seek-after-flush and PCM-format regressions can run without a native deck; production always
     * uses the process-wide {@link RustAudioEngine#get()}.
     */
    interface FeederEngine {
        int getActiveDeck();
        boolean isDirectActive();
        void setFeederDeckActive(int deck, boolean active);
        void openPcmFeeder(int deck, int sampleRate, int channels, long durationMs, boolean autoPlay);
        int pushPcm(int deck, ByteBuffer buffer, int channels, boolean isFloat);
        void flushPcmFeeder(int deck, long newPosMs);
        void setPcmEos(int deck, boolean eos);
        boolean isDeckEnded(int deck);
        long deckBufferedMs(int deck);
        int deckFreeFrames(int deck);
        void setDeckPlaying(int deck, boolean playing);
        void setMasterPlaying(boolean playing);
    }

    private final Context mContext;
    private final int mConfiguredDeck;
    private final FeederEngine mEngine;
    private final boolean mForceInterceptForTest;
    private volatile int mResolvedDeck;
    private volatile boolean mMusicMode;
    private volatile boolean mHasVideoTrack;
    private volatile long mExpectedDurationMs;
    private volatile boolean mFeedingRust;
    private int mSampleRate = DEFAULT_SAMPLE_RATE;
    private int mChannels = DEFAULT_CHANNELS;
    private boolean mIsFloat = true;
    private long mFramesFed;
    private long mBaseAnchorUs;
    private long mOutputStreamOffsetUs;
    private volatile boolean mNeedAnchorSync;
    private volatile boolean mFlushAnchorPending;
    private boolean mEosSent;
    private boolean mPlaying;
    private PlaybackParameters mPlaybackParams = PlaybackParameters.DEFAULT;

    public RustFeederAudioSink(@NonNull Context context, @NonNull AudioSink delegate, int targetDeck) {
        this(context, delegate, targetDeck, RustAudioEngine.get(), false);
    }

    RustFeederAudioSink(@NonNull Context context, @NonNull AudioSink delegate, int targetDeck,
            @NonNull FeederEngine engine, boolean forceInterceptForTest) {
        super(delegate);
        mContext = context.getApplicationContext();
        mConfiguredDeck = targetDeck;
        mEngine = engine;
        mForceInterceptForTest = forceInterceptForTest;
        mResolvedDeck = targetDeck < 0 ? 0 : (targetDeck & 1);
    }

    public void setSessionHints(boolean musicAudioOnly, boolean hasVideoTrack, long durationMs) {
        mMusicMode = musicAudioOnly;
        mHasVideoTrack = hasVideoTrack;
        mExpectedDurationMs = Math.max(0L, durationMs);
    }

    private boolean canIntercept() {
        if (mForceInterceptForTest) {
            return true;
        }
        return mMusicMode
                && !mHasVideoTrack
                && RustAudioEngine.isEngineSupported()
                && com.newtube.mobile.ui.meetune.MeeTune.rustAudioEngine(mContext)
                && !com.newtube.mobile.ui.meetune.MeeTuneBitPerfect.isEnabled(mContext)
                && !mEngine.isDirectActive();
    }

    @Override
    public void configure(AudioSinkConfig config)
            throws ConfigurationException {
        Format inputFormat = config.format;
        boolean intercept = canIntercept()
                && (inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT
                || inputFormat.pcmEncoding == C.ENCODING_PCM_16BIT);
        boolean wasFeedingRust = mFeedingRust;
        mFeedingRust = intercept;
        if (intercept) {
            mResolvedDeck = mConfiguredDeck < 0 ? mEngine.getActiveDeck() : (mConfiguredDeck & 1);
            // Media3 reports the decoded PCM output rate/channel count. A container's 22.05/44.1 kHz
            // source header is not substituted here; re-init cleanly whenever any stream parameter
            // (rate, width, PCM_16BIT/PCM_FLOAT, or track) changes. Unknown NO_VALUE fields keep a
            // sane PCM default instead of accidentally clamping to 8 kHz / mono.
            mSampleRate = inputFormat.sampleRate > 0 ? inputFormat.sampleRate : DEFAULT_SAMPLE_RATE;
            mChannels = inputFormat.channelCount > 0 ? inputFormat.channelCount : DEFAULT_CHANNELS;
            mIsFloat = inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT;
            mFramesFed = 0;
            mBaseAnchorUs = 0;
            mNeedAnchorSync = true;
            mFlushAnchorPending = false;
            mEosSent = false;
            mEngine.setFeederDeckActive(mResolvedDeck, true);
            mEngine.openPcmFeeder(
                    mResolvedDeck, mSampleRate, mChannels, mExpectedDurationMs,
                    mConfiguredDeck < 0 || mResolvedDeck == mEngine.getActiveDeck());
            return;
        }
        if (wasFeedingRust) {
            mEngine.flushPcmFeeder(mResolvedDeck, 0L);
            mEngine.setPcmEos(mResolvedDeck, false);
        }
        mEngine.setFeederDeckActive(mResolvedDeck, false);
        super.configure(config);
    }

    @Override
    public boolean supportsFormat(Format format) {
        if (canIntercept() && (format.pcmEncoding == C.ENCODING_PCM_FLOAT || format.pcmEncoding == C.ENCODING_PCM_16BIT)) {
            return true;
        }
        return super.supportsFormat(format);
    }

    @Override
    public @SinkFormatSupport int getFormatSupport(Format format) {
        if (canIntercept() && (format.pcmEncoding == C.ENCODING_PCM_FLOAT || format.pcmEncoding == C.ENCODING_PCM_16BIT)) {
            return SINK_FORMAT_SUPPORTED_DIRECTLY;
        }
        return super.getFormatSupport(format);
    }

    @Override
    public void play() {
        mPlaying = true;
        if (mFeedingRust) {
            // Re-assert output on every start/track switch. setDeckPlaying restarts the shared
            // output only for the active deck; setMasterPlaying also recovers a stopped/underrun
            // AAudio stream. No decoded PCM remains blocked behind mNeedAnchorSync.
            mEngine.setDeckPlaying(mResolvedDeck, true);
            mEngine.setMasterPlaying(true);
            return;
        }
        super.play();
    }

    @Override
    public void pause() {
        mPlaying = false;
        if (mFeedingRust) {
            if (mResolvedDeck == mEngine.getActiveDeck()) {
                mEngine.setDeckPlaying(mResolvedDeck, false);
            }
            return;
        }
        super.pause();
    }

    @Override
    public boolean handleBuffer(ByteBuffer buffer, long presentationTimeUs, int encodedAccessUnitCount)
            throws InitializationException, WriteException {
        if (!mFeedingRust) {
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount);
        }
        int remaining = buffer.remaining();
        if (remaining <= 0) {
            return true;
        }
        int bytesPerFrame = mChannels * (mIsFloat ? 4 : 2);
        int frames = remaining / bytesPerFrame;
        if (frames <= 0) {
            buffer.position(buffer.limit());
            return true;
        }
        FeederEngine eng = mEngine;
        if (eng.deckBufferedMs(mResolvedDeck) > 4_000 || eng.deckFreeFrames(mResolvedDeck) < frames) {
            return false;
        }
        if (mNeedAnchorSync || mFramesFed == 0) {
            long mediaPtsUs = toMediaPtsUs(presentationTimeUs, mOutputStreamOffsetUs);
            // A seek can land anywhere, including timestamp 0. Always move the deck anchor,
            // including the very first PCM buffer after prepare/flush/configure; never leave a
            // post-"Best Part" track waiting with mNeedAnchorSync latched or stale deck frames.
            // Flush stale samples and preserve this first buffer's actual media timestamp.
            eng.flushPcmFeeder(mResolvedDeck, Math.max(0L, mediaPtsUs / 1000L));
            mBaseAnchorUs = mediaPtsUs;
            mNeedAnchorSync = false;
            mFlushAnchorPending = false;
        }
        int pushedFrames = eng.pushPcm(mResolvedDeck, buffer, mChannels, mIsFloat);
        if (pushedFrames <= 0) {
            return false;
        }
        int consumedBytes = pushedFrames * bytesPerFrame;
        buffer.position(buffer.position() + consumedBytes);
        mFramesFed += pushedFrames;
        return !buffer.hasRemaining();
    }

    @Override
    public void playToEndOfStream() throws WriteException {
        if (mFeedingRust) {
            mEosSent = true;
            mEngine.setPcmEos(mResolvedDeck, true);
            return;
        }
        super.playToEndOfStream();
    }

    @Override
    public boolean isEnded() {
        if (mFeedingRust) {
            return mEosSent && mEngine.isDeckEnded(mResolvedDeck);
        }
        return super.isEnded();
    }

    @Override
    public boolean hasPendingData() {
        if (mFeedingRust) {
            return mEngine.deckBufferedMs(mResolvedDeck) > 0;
        }
        return super.hasPendingData();
    }

    @Override
    public long getCurrentPositionUs(boolean sourceEnded) {
        if (mFeedingRust) {
            return computePositionUs(mNeedAnchorSync, mFramesFed, mSampleRate,
                    mOutputStreamOffsetUs, mBaseAnchorUs,
                    mEngine.deckBufferedMs(mResolvedDeck));
        }
        return super.getCurrentPositionUs(sourceEnded);
    }

    static long toMediaPtsUs(long presentationTimeUs, long outputStreamOffsetUs) {
        return presentationTimeUs >= outputStreamOffsetUs
                ? (presentationTimeUs - outputStreamOffsetUs)
                : Math.max(0L, presentationTimeUs);
    }

    static long computePositionUs(boolean needAnchorSync, long framesFed, int sampleRate,
            long outputStreamOffsetUs, long mediaAnchorUs, long deckBufferedMs) {
        if (needAnchorSync || framesFed <= 0) {
            return CURRENT_POSITION_NOT_SET;
        }
        long bufferedUs = Math.max(0L, deckBufferedMs) * 1000L;
        long fedUs = (framesFed * 1_000_000L) / Math.max(1, sampleRate);
        return outputStreamOffsetUs + mediaAnchorUs + Math.max(0L, fedUs - bufferedUs);
    }

    @Override
    public void flush() {
        if (mFeedingRust) {
            mFramesFed = 0;
            mBaseAnchorUs = 0;
            mNeedAnchorSync = true;
            mFlushAnchorPending = true;
            mEosSent = false;
            mEngine.flushPcmFeeder(mResolvedDeck, 0L);
            return;
        }
        super.flush();
    }

    @Override
    public void reset() {
        boolean wasFeedingRust = mFeedingRust;
        mPlaying = false;
        mFramesFed = 0;
        mBaseAnchorUs = 0;
        mNeedAnchorSync = true;
        mFlushAnchorPending = false;
        mEosSent = false;
        if (wasFeedingRust) {
            mFeedingRust = false;
            mEngine.flushPcmFeeder(mResolvedDeck, 0L);
            mEngine.setPcmEos(mResolvedDeck, false);
            if (mResolvedDeck == mEngine.getActiveDeck()) {
                mEngine.setDeckPlaying(mResolvedDeck, false);
            }
            mEngine.setFeederDeckActive(mResolvedDeck, false);
        }
        super.reset();
    }

    @Override
    public void handleDiscontinuity() {
        if (mFeedingRust) {
            mFramesFed = 0;
            mBaseAnchorUs = 0;
            mNeedAnchorSync = true;
            return;
        }
        super.handleDiscontinuity();
    }

    @Override
    public void setOutputStreamOffsetUs(long outputStreamOffsetUs) {
        mOutputStreamOffsetUs = Math.max(0L, outputStreamOffsetUs);
        super.setOutputStreamOffsetUs(outputStreamOffsetUs);
    }

    @Override
    public void setVolume(float volume) {
        if (!mFeedingRust) {
            super.setVolume(volume);
        }
    }

    @Override
    public void setPlaybackParameters(PlaybackParameters playbackParameters) {
        mPlaybackParams = playbackParameters;
        if (!mFeedingRust) {
            super.setPlaybackParameters(playbackParameters);
        }
    }

    @Override
    public PlaybackParameters getPlaybackParameters() {
        return mFeedingRust ? mPlaybackParams : super.getPlaybackParameters();
    }

    @Override
    public void setAudioAttributes(androidx.media3.common.AudioAttributes audioAttributes) {
        if (!mFeedingRust) {
            super.setAudioAttributes(audioAttributes);
        }
    }
}
