package com.newtube.mobile.ui.meetune;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Build;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import com.newtube.mobile.dsp.MeetubeNative;

import java.nio.ByteBuffer;

/**
 * MEETUNE(issue #262): Spatial sound for MeeTune songs on headphones, in software so it works on any
 * phone. All on stereo: the stereo image is widened above ~200 Hz (the bass stays in the middle), a
 * head model (MIT KEMAR, {@link MeeTuneHrtf}) plays it as two speakers in front of you rather than
 * inside your head, and a few early reflections that differ per ear give it a room. Cinema adds a
 * deeper bass. Loudness is kept level with the dry sound and peaks are softly held, and changes glide
 * in over ~50 ms so switching never clicks. Off, or a MeeTube video: an untouched copy.
 *
 * <p>Wide (the default) is Auris's simpler, brighter trick instead of the head model: the stereo
 * difference times 2.5 and a dulled 15 ms crossfeed from the other ear, at 0.82 to make room.
 *
 * <p>Head tracking (Android 13+): when it is on and the phone's own spatial audio would take this
 * song, the song is handed over as 5.1 (the room in the back channels) and Android renders it for the
 * ears and follows the head, so the head model is skipped. Decided when a song's audio starts.
 */
public final class MeeTuneSpatial {
    static final int OFF = 0;
    static final int LIGHT = 1;
    static final int STRONG = 2;
    static final int CINEMA = 3;
    static final int WIDE = 4;
    private static final float[] AMOUNTS = {0f, 0.5f, 1f, 1.3f, 0f};
    private static final float[] BASS = {0f, 0f, 0f, 1f, 0f};

    /** The wanted amount, 0..1.3, and bass, 0..1, read on the audio thread. */
    private static volatile float sAmount = -1f;
    private static volatile float sBass;
    private static volatile boolean sWide;
    private static volatile boolean sHeadTracking;
    private static Context sContext;

    private MeeTuneSpatial() {
    }

    public static AudioProcessor processor(Context context) {
        if (sAmount < 0f) {
            int level = level(context);
            sAmount = AMOUNTS[level];
            sBass = BASS[level];
            sWide = level == WIDE;
            sHeadTracking = headTracking(context);
        }
        sContext = context.getApplicationContext();
        return new Processor();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("meetune", Context.MODE_PRIVATE);
    }

    public static int level(Context context) {
        int level = prefs(context).getInt("spatial", WIDE);
        return level >= OFF && level <= WIDE ? level : WIDE;
    }

    public static void setLevel(Context context, int level) {
        prefs(context).edit().putInt("spatial", level).apply();
        sBass = BASS[level];
        sWide = level == WIDE;
        setAmount(AMOUNTS[level]);
        com.newtube.mobile.dsp.RustAudioEngine.get().syncDsp(context);
        com.newtube.mobile.dsp.DeviceAudioProfileManager.saveActiveDeviceSnapshot(context);
    }

    public static float currentAmount(Context context) {
        int level = level(context);
        return sAmount >= 0f ? sAmount : AMOUNTS[level];
    }

    public static float currentBass(Context context) {
        int level = level(context);
        return sAmount >= 0f ? sBass : BASS[level];
    }

    public static boolean isWideEnabled(Context context) {
        return sAmount >= 0f ? sWide : level(context) == WIDE;
    }

    static void setWide(boolean on) {
        sWide = on;
    }

    static void setAmount(float amount) {
        sAmount = amount;
    }

    static void setBass(float bass) {
        sBass = bass;
    }

    static boolean headTracking(Context context) {
        return prefs(context).getBoolean("head_tracking", false);
    }

    static void setHeadTracking(Context context, boolean on) {
        prefs(context).edit().putBoolean("head_tracking", on).apply();
        sHeadTracking = on;
    }

    /** The phone's spatial audio is on and would take 5.1 at this rate on the current output. */
    static boolean systemSpatializes(Context context, int rate) {
        if (Build.VERSION.SDK_INT < 33 || context == null) {
            return false;
        }
        try {
            android.media.Spatializer spatializer =
                    ((AudioManager) context.getSystemService(Context.AUDIO_SERVICE)).getSpatializer();
            return spatializer.getImmersiveAudioLevel() != android.media.Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE
                    && spatializer.isAvailable() && spatializer.isEnabled()
                    && spatializer.canBeSpatialized(new android.media.AudioAttributes.Builder()
                                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build(),
                            new android.media.AudioFormat.Builder()
                                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_5POINT1)
                                    .setSampleRate(rate).build());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** A processor with no settings read (tests). */
    static AudioProcessor processor() {
        return new Processor();
    }

    private static final class Processor extends BaseAudioProcessor {
        private final long mHandle = MeetubeNative.nativeSpatialCreate();
        private boolean mFloat;
        private boolean mConfigured;
        /** Hand Android 5.1 for its spatial audio (head tracking) instead of rendering for the ears here. */
        private boolean mSurround;
        private boolean mPendingSurround;
        private byte[] mInScratch = new byte[0];
        private byte[] mOutScratch = new byte[0];

        @Override
        protected AudioFormat onConfigure(AudioFormat format) {
            if (format.channelCount != 2
                    || format.encoding != C.ENCODING_PCM_16BIT && format.encoding != C.ENCODING_PCM_FLOAT) {
                return AudioFormat.NOT_SET; // inactive: passes through untouched
            }
            // ponytail: decided per song; turning head tracking or earbuds on mid-song applies from the next one.
            mPendingSurround = !MeeTuneBitPerfect.isEnabled(sContext) && sHeadTracking && MeeTuneEq.isPlaying()
                    && systemSpatializes(sContext, format.sampleRate);
            mConfigured = true;
            return mPendingSurround ? new AudioFormat(format.sampleRate, 6, format.encoding) : format;
        }

        @Override
        protected void onFlush() {
            // Media3 flushes on every speed change (Automix nudges it ~5x/s): a flush on the same stream
            // keeps the delay lines, filters and peak gain, or each one is a click and a level jump.
            if (!mConfigured) return;
            mConfigured = false;
            int rate = inputAudioFormat.sampleRate;
            mFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
            mSurround = mPendingSurround; // the new format is in force from here
            MeetubeNative.nativeSpatialConfigure(mHandle, rate, mSurround);
        }

        @Override
        protected void onReset() {
            mSurround = mPendingSurround = false;
            MeetubeNative.nativeSpatialReset(mHandle);
        }

        @Override
        public void queueInput(ByteBuffer input) {
            int size = input.remaining();
            if (size == 0) {
                return;
            }
            if (MeeTuneBitPerfect.isBitPerfectBypassActive() && !mSurround) {
                ByteBuffer passthrough = replaceOutputBuffer(size);
                passthrough.put(input);
                passthrough.flip();
                return;
            }
            int frameBytes = mFloat ? 8 : 4;
            int outSize = mSurround ? (size / frameBytes) * frameBytes * 3 : size;
            ByteBuffer output = replaceOutputBuffer(outSize);
            boolean music = MeeTuneEq.isPlaying();
            float goal = music ? Math.max(0f, sAmount) : 0f;
            float bassGoal = music ? sBass : 0f;
            float wideGoal = music && sWide ? 1f : 0f;
            if (input.isDirect() && output.isDirect()) {
                int written = MeetubeNative.nativeSpatialProcessDirect(
                        mHandle, input, input.position(), size,
                        output, output.position(), output.capacity() - output.position(),
                        mFloat, goal, bassGoal, wideGoal, music);
                if (written >= 0) {
                    input.position(input.limit());
                    output.position(output.position() + written);
                    output.flip();
                    return;
                }
            }
            if (mInScratch.length < size) mInScratch = new byte[size];
            if (mOutScratch.length < outSize) mOutScratch = new byte[outSize];
            input.get(mInScratch, 0, size);
            int written = MeetubeNative.nativeSpatialProcessBytes(
                    mHandle, mInScratch, size, mOutScratch,
                    mFloat, goal, bassGoal, wideGoal, music);
            output.put(mOutScratch, 0, written);
            output.flip();
        }

        /** Untouched up to 0.9, then bent so it never passes 1. */
        static float soft(float x) {
            float a = Math.abs(x);
            if (a <= 0.9f) {
                return x;
            }
            float over = a - 0.9f;
            float y = 0.9f + over / (1f + over * 10f);
            return x < 0 ? -y : y;
        }
    }
}
