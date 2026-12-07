package com.newtube.mobile.dsp;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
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
            sLoaded = tryLoadSandboxCopy(e);
            if (!sLoaded) {
                System.err.println("MeetubeNative: failed to load meetube_dsp: " + e.getMessage());
            }
        }
    }

    /**
     * When host unit tests mix plain JUnit and isolated Robolectric SandboxClassLoaders in one JVM,
     * HotSpot rejects loading the same library path across classloaders; load an isolated temp copy.
     */
    private static boolean tryLoadSandboxCopy(UnsatisfiedLinkError error) {
        String msg = error.getMessage();
        if (msg == null || !msg.contains("already loaded in another classloader")) {
            return false;
        }
        String mapped = System.mapLibraryName("meetube_dsp");
        String libPath = System.getProperty("java.library.path", "");
        for (String dir : libPath.split(File.pathSeparator)) {
            if (dir.isEmpty()) continue;
            File candidate = new File(dir, mapped);
            if (!candidate.isFile()) continue;
            try {
                int dot = mapped.lastIndexOf('.');
                String suffix = dot >= 0 ? mapped.substring(dot) : ".so";
                File tmp = File.createTempFile("meetube_dsp_sandbox_", suffix);
                tmp.deleteOnExit();
                try (FileInputStream in = new FileInputStream(candidate);
                     FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        out.write(buf, 0, n);
                    }
                }
                System.load(tmp.getAbsolutePath());
                return true;
            } catch (IOException | UnsatisfiedLinkError ignored) {
                return false;
            }
        }
        return false;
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

    public static native void nativeBeatsSetActive(long handle, boolean active);

    public static native void nativeBeatsSetGlobalActive(boolean active);

    public static native boolean nativeBeatsIsGlobalActive();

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

    // -------------------------------------------------------------------------
    // 64-bit Studio Parametric EQ & EqualizerAPO Bridge
    // -------------------------------------------------------------------------

    public static native long nativeEqCreate(int sampleRate, int channels);

    public static native void nativeEqDestroy(long handle);

    public static native void nativeEqConfigure(long handle, int sampleRate, int channels);

    public static native void nativeEqReset(long handle);

    public static native void nativeEqUpdate(
            long handle,
            double preampDb, boolean autoPreamp, boolean bypassed,
            boolean[] enabled, int[] types, double[] freqsHz, double[] gainsDb, double[] qs);

    public static native int nativeEqProcessDirect(
            long handle,
            ByteBuffer input, int inPos, int inLenBytes,
            ByteBuffer output, int outPos, int outCapBytes,
            boolean isFloat);

    public static native int nativeEqProcessBytes(
            long handle,
            byte[] input, int inLenBytes,
            byte[] output,
            boolean isFloat);

    public static native double nativeEqEvaluateAutoPreampDb(
            int sampleRate,
            double preampDb, boolean autoPreamp, boolean bypassed,
            boolean[] enabled, int[] types, double[] freqsHz, double[] gainsDb, double[] qs);

    public static native float[] nativeEqEvaluateResponse(
            int sampleRate,
            double preampDb, boolean autoPreamp, boolean bypassed,
            boolean[] enabled, int[] types, double[] freqsHz, double[] gainsDb, double[] qs,
            double[] evalFreqsHz);

    public static native float[] nativeEqEvaluateBandResponse(
            int sampleRate,
            boolean enabled, int type, double freqHz, double gainDb, double q,
            double[] evalFreqsHz);

    @Nullable
    public static native String nativeEqParseApo(String apoText);

    public static native String nativeEqExportApo(
            double preampDb,
            boolean[] enabled, int[] types, double[] freqsHz, double[] gainsDb, double[] qs);

    // -------------------------------------------------------------------------
    // 10-Band Zero-Allocation Spectrum Analyzer
    // -------------------------------------------------------------------------

    public static native long nativeSpectrumCreate(int sampleRate);

    public static native void nativeSpectrumDestroy(long handle);

    public static native void nativeSpectrumConfigure(long handle, int sampleRate);

    public static native void nativeSpectrumReset(long handle);

    public static native void nativeSpectrumSetActive(long handle, boolean active);

    public static native void nativeSpectrumSetGlobalActive(boolean active);

    public static native boolean nativeSpectrumIsGlobalActive();

    public static native boolean nativeSpectrumProcessDirect(
            long handle,
            ByteBuffer input, int inPos, int inLenBytes,
            int channels, boolean isFloat, float[] outBands);

    public static native boolean nativeSpectrumProcessBytes(
            long handle,
            byte[] input, int inLenBytes,
            int channels, boolean isFloat, float[] outBands);

    // -------------------------------------------------------------------------
    // Dual-Deck Rust Audio Engine (AAudio + Symphonia + 64-bit DSP + AutoMix)
    // -------------------------------------------------------------------------

    public static native long nativeEngineCreate();

    public static native void nativeEngineDestroy(long handle);

    public static native boolean nativeEngineIsAAudioSupported();

    public static native boolean nativeEngineStartOutput(long handle, int sampleRate, int deviceId);

    public static native void nativeEnginePauseOutput(long handle);

    public static native boolean nativeEngineRouteDevice(long handle, int sampleRate, int deviceId);

    public static native void nativeEngineSetMasterPlaying(long handle, boolean playing);

    public static native void nativeEngineSetActiveDeck(long handle, int deck, boolean playImmediately);

    public static native boolean nativeEngineLoadFd(
            long handle, int deck, int fd, String extHint, boolean autoPlay);

    public static native boolean nativeEngineLoadPath(
            long handle, int deck, String path, String extHint, boolean autoPlay);

    public static native void nativeEngineOpenPipe(
            long handle, int deck, String extHint, boolean autoPlay);

    public static native void nativeEnginePushPipeBytes(
            long handle, int deck, byte[] bytes, int len);

    public static native void nativeEngineFinishPipe(long handle, int deck);

    public static native void nativeEngineOpenPcmFeeder(
            long handle, int deck, int sampleRate, int channels, long durationMs, boolean autoPlay);

    public static native int nativeEnginePushPcmDirect(
            long handle, int deck, ByteBuffer buf, int pos, int lenBytes, int channels, boolean isFloat);

    public static native int nativeEnginePushPcmBytes(
            long handle, int deck, byte[] bytes, int lenBytes, int channels, boolean isFloat);

    public static native void nativeEngineSetPcmEos(long handle, int deck, boolean eos);

    public static native void nativeEngineFlushPcm(long handle, int deck, long newPosMs);

    public static native void nativeEngineSeekDeck(long handle, int deck, long posMs);

    public static native void nativeEngineSetDeckPlaying(long handle, int deck, boolean playing);

    public static native void nativeEngineStopDeck(long handle, int deck);

    public static native int nativeEngineDeckFreeFrames(long handle, int deck);

    public static native long nativeEngineDeckBufferedMs(long handle, int deck);

    public static native long nativeEngineDeckPositionMs(long handle, int deck);

    public static native long nativeEngineDeckDurationMs(long handle, int deck);

    public static native boolean nativeEngineDeckIsEnded(long handle, int deck);

    public static native boolean nativeEngineDeckIsFailed(long handle, int deck);

    public static native void nativeEngineDeckBeatInfo(long handle, int deck, double[] out6);

    public static native void nativeEngineSetMixConfig(long handle, int mode, long windowMs);

    public static native boolean nativeEngineTriggerMix(long handle, int targetDeck, long cueMsOverride);

    public static native void nativeEngineApplyHeadphoneEq(
            long handle,
            double preampDb, boolean autoPreamp, boolean bypassed,
            boolean[] enabled, int[] types, double[] freqsHz, double[] gainsDb, double[] qs);

    public static native void nativeEngineApplyUserPeq(
            long handle,
            double preampDb, boolean autoPreamp, boolean bypassed,
            boolean[] enabled, int[] types, double[] freqsHz, double[] gainsDb, double[] qs);

    public static native void nativeEngineSetBs2b(long handle, int mode);

    public static native void nativeEngineSetLufs(long handle, boolean enabled, double targetLufs);

    public static native boolean nativeEngineLoadIrWav(long handle, byte[] wavBytes);

    public static native void nativeEngineSetIrParams(long handle, boolean enabled, double wetMix);

    public static native void nativeEngineClearIr(long handle);

    public static native void nativeEngineSetSpatial(
            long handle, float amount, float bass, float wide, boolean enabled);

    public static native void nativeEngineSetVolumeBalance(long handle, float volume, float balance);

    public static native void nativeEngineCopySpectrum(long handle, float[] outBands);

    public static native void nativeEnginePollStatus(
            long handle, long[] outLongs14, double[] outDoubles4);

    // -------------------------------------------------------------------------
    // Native Lofty Hi-Res Audio Tag, Property & Artwork Scanner
    // -------------------------------------------------------------------------

    @Nullable
    public static native String nativeScanLibraryFolder(String folderPath);

    @Nullable
    public static native String nativeInspectAudioFile(String filePath);

    @Nullable
    public static native byte[] nativeExtractAudioArtwork(String filePath);

    // -------------------------------------------------------------------------
    // Native Master DSP Chain (Media3 AudioTrack parity: BS2B + IR + LUFS)
    // -------------------------------------------------------------------------

    public static native long nativeMasterCreate(int sampleRate, int channels);

    public static native void nativeMasterDestroy(long handle);

    public static native void nativeMasterConfigure(long handle, int sampleRate, int channels);

    public static native void nativeMasterReset(long handle);

    public static native void nativeMasterSetBs2b(long handle, int mode);

    public static native void nativeMasterSetLufs(long handle, boolean enabled, double targetLufs);

    public static native boolean nativeMasterLoadIrWav(long handle, byte[] wavBytes);

    public static native void nativeMasterSetIrParams(long handle, boolean enabled, double wetMix);

    public static native void nativeMasterClearIr(long handle);

    public static native int nativeMasterProcessDirect(
            long handle,
            ByteBuffer input, int inPos, int inLenBytes,
            ByteBuffer output, int outPos, int outCapBytes,
            boolean isFloat);

    public static native int nativeMasterProcessBytes(
            long handle,
            byte[] input, int inLenBytes,
            byte[] output,
            boolean isFloat);
}
