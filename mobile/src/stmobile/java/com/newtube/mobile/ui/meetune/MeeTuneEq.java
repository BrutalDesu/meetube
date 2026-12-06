package com.newtube.mobile.ui.meetune;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import java.nio.ByteBuffer;

/**
 * MEETUNE audio companion stage: provides the 10-band spectrum meter for {@link MeeTunePulse},
 * tracks whether a MeeTune song is playing ({@link #isPlaying()}), and applies L/R stereo balance.
 * Full 64-bit Parametric EQ now runs universally via {@link com.newtube.mobile.player.ParametricEq}.
 */
public final class MeeTuneEq {
    /** How many bands the player's glow beats with, 60 Hz to 10 kHz. */
    public static final int BANDS = 10;
    private static final float[] sBands = new float[BANDS];

    private static volatile boolean sPlaying;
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
        synchronized (sBands) {
            System.arraycopy(sBands, 0, out, 0, BANDS);
        }
    }

    /** The player says whether what plays now is a MeeTune song. */
    public static void setPlaying(boolean playing) {
        sPlaying = playing;
    }

    /** A MeeTune song is playing now (MeeTuneSpatial and Karaoke follow it too). */
    static boolean isPlaying() {
        return sPlaying;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("meetune", Context.MODE_PRIVATE);
    }

    /** -1 (left only) .. 0 (centre) .. 1 (right only). */
    static float balance(Context context) {
        return Math.max(-1f, Math.min(1f, prefs(context).getFloat("eq_balance", 0f)));
    }

    static void setBalance(Context context, float balance) {
        float clamped = Math.max(-1f, Math.min(1f, balance));
        prefs(context).edit().putFloat("eq_balance", clamped).apply();
        sBalance = clamped;
    }

    private static final class Processor extends BaseAudioProcessor {
        private double[][] mBandFilter; // per band: b0, b2 (b1 = 0), a1, a2
        private final double[][] mBandState = new double[BANDS][4];
        private int mBandRate;

        @Override
        protected AudioFormat onConfigure(AudioFormat format) {
            if (format.encoding != C.ENCODING_PCM_16BIT && format.encoding != C.ENCODING_PCM_FLOAT) {
                return AudioFormat.NOT_SET;
            }
            return format;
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
            double leftGain = bal > 0f ? 1.0 - bal : 1.0;
            double rightGain = bal < 0f ? 1.0 + bal : 1.0;
            boolean isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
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

        /** Each band's RMS in this buffer: the mix through a band pass per band, read without consuming it. */
        private void meter(ByteBuffer input) {
            if (!sPlaying) return;
            boolean isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
            int channels = Math.max(1, inputAudioFormat.channelCount);
            int bytes = isFloat ? 4 : 2;
            int rate = Math.max(1, inputAudioFormat.sampleRate);
            if (mBandFilter == null || mBandRate != rate) {
                mBandRate = rate;
                mBandFilter = new double[BANDS][];
                for (int b = 0; b < BANDS; b++) { // log spaced, a constant 0-dB-peak band pass, Q 1.4
                    double f = 60 * Math.pow(10000 / 60.0, b / (double) (BANDS - 1));
                    double w = 2 * Math.PI * Math.min(f, rate * 0.45) / rate, alpha = Math.sin(w) / (2 * 1.4), a0 = 1 + alpha;
                    mBandFilter[b] = new double[] {alpha / a0, -alpha / a0, -2 * Math.cos(w) / a0, (1 - alpha) / a0};
                }
            }
            double[] sum = new double[BANDS];
            int frames = 0;
            for (int at = input.position(); at + channels * bytes <= input.limit(); at += channels * bytes) {
                double mix = 0;
                for (int c = 0; c < channels; c++) {
                    int i = at + c * bytes;
                    mix += isFloat ? input.getFloat(i) : input.getShort(i) / 32768.0;
                }
                mix /= channels;
                for (int b = 0; b < BANDS; b++) {
                    double[] k = mBandFilter[b], s = mBandState[b];
                    double y = k[0] * mix + k[1] * s[1] - k[2] * s[2] - k[3] * s[3];
                    s[1] = s[0];
                    s[0] = mix;
                    s[3] = s[2];
                    s[2] = y;
                    sum[b] += y * y;
                }
                frames++;
            }
            if (frames == 0) return;
            synchronized (sBands) {
                for (int b = 0; b < BANDS; b++) sBands[b] = (float) Math.sqrt(sum[b] / frames);
            }
        }
    }
}
