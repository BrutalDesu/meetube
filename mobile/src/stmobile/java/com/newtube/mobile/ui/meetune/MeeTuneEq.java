package com.newtube.mobile.ui.meetune;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import com.newtube.mobile.dsp.MeetubeNative;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * MEETUNE audio companion stage: provides the 10-band spectrum meter for {@link MeeTunePulse}
 * backed by native Rust zero-allocation DSP, tracks whether a MeeTune song is playing
 * ({@link #isPlaying()}), enforces idle DSP gating when hidden/backgrounded/screen-off, and applies
 * L/R stereo balance. Full 64-bit Parametric EQ runs universally via
 * {@link com.newtube.mobile.player.ParametricEq}.
 */
public final class MeeTuneEq {
    /** How many bands the player's glow beats with, 60 Hz to 10 kHz. */
    public static final int BANDS = 10;
    private static final float[] sBands = new float[BANDS];

    private static volatile boolean sPlaying;
    private static volatile boolean sEnvironmentActive = true;
    private static volatile boolean sVisualizerVisible;
    private static volatile float sBalance;
    private static boolean sLoaded;

    private MeeTuneEq() {
    }

    public static AudioProcessor processor(Context context) {
        synchronized (MeeTuneEq.class) {
            if (!sLoaded) {
                sLoaded = true;
                sBalance = balance(context);
            }
        }
        return new Processor();
    }

    /** Each band's loudness in the last audio buffer (the player's glowing bars beat with them). */
    public static void bands(float[] out) {
        com.newtube.mobile.dsp.RustAudioEngine.get().pollSpectrumForUi();
        synchronized (sBands) {
            System.arraycopy(sBands, 0, out, 0, Math.min(BANDS, out.length));
        }
    }

    /** Updates the shared 10-band visualizer array from native Rust engine output. */
    public static void updateExternalSpectrum(float[] bands) {
        if (bands == null) return;
        synchronized (sBands) {
            System.arraycopy(bands, 0, sBands, 0, Math.min(BANDS, bands.length));
        }
    }

    /** The player says whether what plays now is a MeeTune song. */
    public static void setPlaying(boolean playing) {
        sPlaying = playing;
        syncNativeSpectrumGate();
    }

    /** A MeeTune song is playing now (MeeTuneSpatial and Karaoke follow it too). */
    static boolean isPlaying() {
        return sPlaying;
    }

    /** Lifecycle gate from {@code DspLifecycle}: false when app is stopped or screen is off. */
    public static void setEnvironmentActive(boolean active) {
        sEnvironmentActive = active;
        syncNativeSpectrumGate();
    }

    /** UI gate from {@code MeeTunePlayerSkin}: false when visualizer/pulse is hidden or off. */
    public static void setVisualizerVisible(boolean visible) {
        sVisualizerVisible = visible;
        syncNativeSpectrumGate();
    }

    /** Returns true only when playing stereo MeeTune audio with visible UI, screen on, in foreground. */
    public static boolean isSpectrumActive() {
        return sPlaying
                && sEnvironmentActive
                && sVisualizerVisible
                && !MeeTuneBitPerfect.isBitPerfectBypassActive();
    }

    private static void syncNativeSpectrumGate() {
        boolean active = isSpectrumActive();
        if (!active) {
            synchronized (sBands) {
                Arrays.fill(sBands, 0f);
            }
        }
        if (MeetubeNative.isAvailable()) {
            MeetubeNative.nativeSpectrumSetGlobalActive(active);
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("meetune", Context.MODE_PRIVATE);
    }

    /** -1 (left only) .. 0 (centre) .. 1 (right only). */
    public static float balance(Context context) {
        return Math.max(-1f, Math.min(1f, prefs(context).getFloat("eq_balance", 0f)));
    }

    static void setBalance(Context context, float balance) {
        float clamped = Math.max(-1f, Math.min(1f, balance));
        prefs(context).edit().putFloat("eq_balance", clamped).apply();
        sBalance = clamped;
        com.newtube.mobile.dsp.RustAudioEngine.get().syncVolumeBalance(context);
    }

    private static final class Processor extends BaseAudioProcessor {
        private long mSpectrumHandle;
        private int mSpectrumRate;
        private final float[] mSpectrumOut = new float[BANDS];
        private byte[] mSpectrumScratch = new byte[0];
        private boolean mWasSpectrumActive;

        @Override
        protected AudioFormat onConfigure(AudioFormat format) {
            if (format.encoding != C.ENCODING_PCM_16BIT && format.encoding != C.ENCODING_PCM_FLOAT) {
                return AudioFormat.NOT_SET;
            }
            return format;
        }

        @Override
        protected void onFlush() {
            if (mSpectrumHandle != 0 && MeetubeNative.isAvailable()) {
                MeetubeNative.nativeSpectrumReset(mSpectrumHandle);
            }
        }

        @Override
        protected void onReset() {
            if (mSpectrumHandle != 0) {
                if (MeetubeNative.isAvailable()) {
                    MeetubeNative.nativeSpectrumDestroy(mSpectrumHandle);
                }
                mSpectrumHandle = 0;
            }
            mSpectrumRate = 0;
            mWasSpectrumActive = false;
        }

        @Override
        public void queueInput(ByteBuffer input) {
            int size = input.remaining();
            if (size == 0) return;
            meter(input);
            ByteBuffer output = replaceOutputBuffer(size);
            float bal = (sPlaying && !MeeTuneBitPerfect.isBitPerfectBypassActive()) ? sBalance : 0f;
            if (Math.abs(bal) < 1e-4f || inputAudioFormat.channelCount != 2) {
                output.put(input);
                output.flip();
                return;
            }
            boolean isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
            double leftGain = Math.min(1.0, 1.0 - bal);
            double rightGain = Math.min(1.0, 1.0 + bal);
            int ch = 0;
            while (input.hasRemaining()) {
                double s = isFloat ? input.getFloat() : input.getShort() / 32768.0;
                s *= (ch == 0 ? leftGain : rightGain);
                if (isFloat) {
                    output.putFloat((float) s);
                } else {
                    long pcm = Math.round(s * 32768.0);
                    output.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, pcm)));
                }
                ch ^= 1;
            }
            output.flip();
        }

        /**
         * Measures 10-band spectrum magnitudes in native Rust without disturbing {@code input}'s cursor.
         * Strictly short-circuits with zero native CPU work or Java heap allocations when idle-gated.
         */
        private void meter(ByteBuffer input) {
            if (!isSpectrumActive() || !MeetubeNative.isAvailable()) {
                if (mWasSpectrumActive) {
                    mWasSpectrumActive = false;
                    if (mSpectrumHandle != 0) {
                        MeetubeNative.nativeSpectrumReset(mSpectrumHandle);
                    }
                }
                return;
            }
            mWasSpectrumActive = true;
            int rate = Math.max(8_000, inputAudioFormat.sampleRate);
            int channels = Math.max(1, inputAudioFormat.channelCount);
            int len = input.remaining();
            if (len <= 0) return;
            boolean isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
            if (mSpectrumHandle == 0) {
                mSpectrumHandle = MeetubeNative.nativeSpectrumCreate(rate);
                mSpectrumRate = rate;
            } else if (mSpectrumRate != rate) {
                mSpectrumRate = rate;
                MeetubeNative.nativeSpectrumConfigure(mSpectrumHandle, rate);
            }
            boolean computed;
            if (input.isDirect()) {
                computed = MeetubeNative.nativeSpectrumProcessDirect(
                        mSpectrumHandle, input, input.position(), len, channels, isFloat, mSpectrumOut);
            } else {
                if (mSpectrumScratch.length < len) {
                    mSpectrumScratch = new byte[len];
                }
                int pos = input.position();
                ByteBuffer dup = input.duplicate();
                dup.get(mSpectrumScratch, 0, len);
                input.position(pos);
                computed = MeetubeNative.nativeSpectrumProcessBytes(
                        mSpectrumHandle, mSpectrumScratch, len, channels, isFloat, mSpectrumOut);
            }
            if (computed) {
                synchronized (sBands) {
                    System.arraycopy(mSpectrumOut, 0, sBands, 0, BANDS);
                }
            }
        }
    }
}
