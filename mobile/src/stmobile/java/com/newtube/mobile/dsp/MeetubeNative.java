package com.newtube.mobile.dsp;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;

/**
 * JNI boundary to the native {@code meetube_dsp} Rust library.
 *
 * <p>All heavy per-buffer DSP runs natively over batch buffers or direct {@link ByteBuffer}s so
 * the Java/Kotlin UI thread and audio sink never bridge per-sample across JNI.
 */
public final class MeetubeNative {
    private static volatile boolean sLoaded;

    static {
        try {
            System.loadLibrary("meetube_dsp");
            sLoaded = true;
        } catch (UnsatisfiedLinkError e) {
            System.err.println("MeetubeNative: failed to load meetube_dsp: " + e.getMessage());
            sLoaded = false;
        }
    }

    private MeetubeNative() {
    }

    public static boolean isAvailable() {
        return sLoaded;
    }

    // -------------------------------------------------------------------------
    // Spatial audio + 160-tap MIT KEMAR HRTF FIR + soft limiter
    // -------------------------------------------------------------------------

    public static native long nativeSpatialCreate();

    public static native void nativeSpatialDestroy(long handle);

    public static native void nativeSpatialConfigure(long handle, int sampleRate, boolean surround);

    public static native void nativeSpatialReset(long handle);

    public static native int nativeSpatialProcessDirect(
            long handle,
            ByteBuffer input, int inPos, int inLenBytes,
            ByteBuffer output, int outPos, int outCapBytes,
            boolean isFloat,
            float amountGoal, float bassGoal, float wideGoal, boolean musicPlaying);

    public static native int nativeSpatialProcessBytes(
            long handle,
            byte[] input, int inLenBytes,
            byte[] output,
            boolean isFloat,
            float amountGoal, float bassGoal, float wideGoal, boolean musicPlaying);

    // -------------------------------------------------------------------------
    // Karaoke 6144-point mixed-radix STFT / ISTFT
    // -------------------------------------------------------------------------

    public static native void nativeFft6144(float[] real, float[] imag, boolean inverse);

    public static native void nativeKaraokeAnalyzeChunk(float[] segment, float[] inputOut);

    public static native void nativeKaraokeSynthesizeChunk(
            float[] segment, float[] vocals, float[] instrumentalOut, int count);

    // -------------------------------------------------------------------------
    // Automix Beat Tracker (onset curves + autocorrelation tempo/phase/bar)
    // -------------------------------------------------------------------------

    public static native long nativeBeatsCreate(int sampleRate);

    public static native void nativeBeatsDestroy(long handle);

    public static native int nativeBeatsFeedF32(long handle, float[] samples, int count);

    public static native int nativeBeatsFeedI16Direct(
            long handle, ByteBuffer buf, int pos, int lenBytes, int channels);

    public static native int nativeBeatsFeedI16Bytes(
            long handle, byte[] bytes, int lenBytes, int channels);

    public static native int nativeBeatsSize(long handle);

    public static native float[] nativeBeatsValues(long handle);

    @Nullable
    public static native double[] nativeBeatsAnalyze(long handle, double firstMs);

    // -------------------------------------------------------------------------
    // AutoEq INDEX.md catalog parser & multi-word filter
    // -------------------------------------------------------------------------

    public static native long nativeAutoEqCreate(String markdown);

    public static native void nativeAutoEqDestroy(long handle);

    public static native String[] nativeAutoEqPackEntries(long handle);

    public static native int[] nativeAutoEqFilter(long handle, String queryLower);
}
