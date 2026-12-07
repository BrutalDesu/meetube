package com.newtube.mobile.dsp;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.webkit.MimeTypeMap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.sharedutils.okhttp.OkHttpManager;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.newtube.mobile.addons.AddonModels;
import com.newtube.mobile.addons.AddonRegistry;
import com.newtube.mobile.player.AudioPathMonitor;
import com.newtube.mobile.player.HeadphoneEq;
import com.newtube.mobile.player.ParametricEq;
import com.newtube.mobile.ui.meetune.MeeTune;
import com.newtube.mobile.ui.meetune.MeeTuneBitPerfect;
import com.newtube.mobile.ui.meetune.MeeTuneEq;
import com.newtube.mobile.ui.meetune.MeeTuneSpatial;

import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Coordinates the native Dual-Deck Rust Audio Engine ({@code libmeetube_dsp.so} over NDK AAudio
 * float32 + Symphonia lossless/compressed decoders) for MeeTune audio-only playback, DJ Auto-Mix,
 * and unified 64-bit audiophile DSP processing.
 */
public final class RustAudioEngine implements RustFeederAudioSink.FeederEngine {
    private static final String TAG = "RustAudioEngine";
    private static final long ACTIVE_POLL_MS = 100L;
    private static final long IDLE_POLL_MS = 250L;

    public static final int MIX_MODE_GAPLESS = 0;
    public static final int MIX_MODE_SMOOTH_CROSSFADE = 1;
    public static final int MIX_MODE_SMART_DJ = 2;

    public static final int BS2B_OFF = 0;
    public static final int BS2B_CHU_MOY = 1;
    public static final int BS2B_JAN_MEIER = 2;

    public interface DirectListener {
        void onDirectPlayingChanged(boolean playing);
        void onDirectPrepared(long durationMs);
        void onDirectEnded();
        void onDirectError(String reason);
        void onAutoMixHandoff(int newActiveDeck);
        void onMixStateChanged(MixSnapshot snapshot);
    }

    public static final class MixSnapshot {
        public final int activeDeck;
        public final boolean isPlaying;
        public final boolean mixActive;
        public final boolean beatmatched;
        public final double matchedBpm;
        public final float mixProgress;
        public final int mixMode;
        public final long handoffSeq;
        public final int sampleRateHz;
        public final int deckSampleRateHz;
        public final int deckBits;
        public final String deckCodec;
        public final long positionMs;
        public final long durationMs;
        public final long bufferedMs;
        public final double lufsDb;
        public final double lufsGainDb;
        public final boolean aaudioOpen;

        MixSnapshot(long[] l, double[] d) {
            this.activeDeck = (int) l[0];
            this.isPlaying = l[1] != 0;
            this.mixActive = l[2] != 0;
            this.beatmatched = l[3] != 0;
            this.mixMode = (int) l[4];
            this.handoffSeq = l[5];
            this.sampleRateHz = (int) l[6];
            this.positionMs = l[7];
            this.durationMs = l[8];
            this.bufferedMs = l[9];
            this.deckSampleRateHz = (int) l[10];
            this.deckBits = (int) l[11];
            this.deckCodec = codecName((int) l[12]);
            this.aaudioOpen = l[13] != 0;
            this.matchedBpm = d[0];
            this.mixProgress = (float) d[1];
            this.lufsDb = d[2];
            this.lufsGainDb = d[3];
        }

        private static String codecName(int code) {
            switch (code) {
                case 1: return "FLAC";
                case 2: return "WAV";
                case 3: return "MP3";
                case 4: return "AAC";
                case 5: return "ALAC";
                case 6: return "Vorbis";
                case 7: return "Opus";
                default: return "PCM";
            }
        }
    }

    private static final RustAudioEngine INSTANCE = new RustAudioEngine();

    public static RustAudioEngine get() {
        return INSTANCE;
    }

    private static final ExecutorService STREAM_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "RustAddonStream");
        t.setDaemon(true);
        return t;
    });

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<DirectListener> mListeners = new CopyOnWriteArrayList<>();
    private final Object mLock = new Object();

    private long mHandle;
    private boolean mInitialized;
    private volatile boolean mDirectActive;
    private volatile boolean mFeederActive;
    private volatile int mFeederDeckMask;
    private volatile boolean mDirectPreparedNotified;
    private volatile boolean mDirectPlaying;
    private volatile int mActiveDeck = 0;
    private volatile int mPreferredRateHz = 48_000;
    private volatile int mPreferredDeviceId = 0;
    private volatile long mLastHandoffSeq = 0;
    private volatile long mDirectFallbackDurationMs = 0;
    @Nullable private volatile String mDirectHintCodec;
    private volatile int mDirectHintRateHz;
    private volatile int mDirectHintBits;
    @Nullable private Context mAppContext;
    @Nullable private Future<?>[] mPipeFutures = new Future<?>[2];

    private final long[] mStatusLongs = new long[14];
    private final double[] mStatusDoubles = new double[4];
    private final float[] mSpectrumTmp = new float[MeeTuneEq.BANDS];
    private final double[] mBeatTmp = new double[6];
    private boolean mPolling;

    private final Runnable mPollTask = new Runnable() {
        @Override
        public void run() {
            if (!mPolling) {
                return;
            }
            pollInternal();
            if (mPolling) {
                long interval = MeeTuneEq.isSpectrumActive() ? ACTIVE_POLL_MS : IDLE_POLL_MS;
                mMain.postDelayed(this, interval);
            }
        }
    };

    private RustAudioEngine() {
    }

    public static boolean isEngineSupported() {
        return MeetubeNative.isAvailable() && MeetubeNative.nativeEngineIsAAudioSupported();
    }

    public static boolean shouldUseDirectRust(@Nullable Context context, @Nullable Video video, @Nullable String uriOrId) {
        if (context == null || video == null || !MeetubeNative.isAvailable()) {
            return false;
        }
        if (!MeeTune.rustAudioEngine(context) || !MeeTune.isMusic(video) || MeeTune.isVideoSong(video)) {
            return false;
        }
        if (MeeTuneBitPerfect.isEnabled(context)) {
            return false;
        }
        if (video.isLocal()) {
            return true;
        }
        return AddonModels.isAddonUri(video.videoId) || AddonModels.isAddonUri(uriOrId);
    }

    public static boolean shouldUseForYouTube(@Nullable Context context, @Nullable Video video, boolean hasVideoTrack) {
        if (context == null || video == null || !isEngineSupported()) {
            return false;
        }
        if (!MeeTune.rustAudioEngine(context) || !MeeTune.isMusic(video) || MeeTune.isVideoSong(video) || hasVideoTrack) {
            return false;
        }
        return !MeeTuneBitPerfect.isEnabled(context) && !get().isDirectActive();
    }

    public long ensureHandle(@Nullable Context context) {
        if (context != null) {
            mAppContext = context.getApplicationContext();
        }
        synchronized (mLock) {
            if (mHandle == 0 && MeetubeNative.isAvailable()) {
                mHandle = MeetubeNative.nativeEngineCreate();
                mInitialized = true;
                if (mAppContext != null) {
                    syncDspInternal(mAppContext);
                }
            }
            return mHandle;
        }
    }

    public void addListener(@NonNull DirectListener listener) {
        mListeners.addIfAbsent(listener);
    }

    public void removeListener(@NonNull DirectListener listener) {
        mListeners.remove(listener);
    }

    public boolean isDirectActive() {
        return mDirectActive;
    }

    public boolean isDirectPlaying() {
        return mDirectActive && mDirectPlaying;
    }

    public boolean isAnyRustActive() {
        return mDirectActive || mFeederActive;
    }

    public int getActiveDeck() {
        return mActiveDeck;
    }

    public int getStandbyDeck() {
        return 1 - (mActiveDeck & 1);
    }

    public void setFeederDeckActive(int deck, boolean active) {
        int bit = 1 << (deck & 1);
        if (active) {
            mFeederDeckMask |= bit;
        } else {
            mFeederDeckMask &= ~bit;
        }
        boolean any = mFeederDeckMask != 0;
        mFeederActive = any;
        if (any) {
            ensurePolling(true);
        } else if (!mDirectActive) {
            ensurePolling(false);
            AudioPathMonitor.clearRustEngineStatus();
        }
    }

    public void setFeederActive(boolean active) {
        mFeederDeckMask = active ? (1 << (mActiveDeck & 1)) : 0;
        mFeederActive = active;
        if (active) {
            ensurePolling(true);
        } else if (!mDirectActive) {
            ensurePolling(false);
            AudioPathMonitor.clearRustEngineStatus();
        }
    }

    public void routeAudioDevice(int preferredRateHz, int deviceId) {
        mPreferredRateHz = preferredRateHz > 0 ? preferredRateHz : 48_000;
        mPreferredDeviceId = Math.max(0, deviceId);
        long h = ensureHandle(mAppContext);
        if (h != 0 && isAnyRustActive()) {
            MeetubeNative.nativeEngineRouteDevice(h, mPreferredRateHz, mPreferredDeviceId);
        }
    }

    public boolean openDirect(@NonNull Context context, int deck, @NonNull String uriOrAddon,
                              long expectedDurationMs, boolean autoPlay) {
        long h = ensureHandle(context);
        if (h == 0) {
            return false;
        }
        cancelPipeFuture(deck);

        if (autoPlay) {
            mActiveDeck = deck & 1;
            mDirectActive = true;
            mFeederActive = false;
            mDirectPlaying = true;
            mDirectPreparedNotified = false;
            mDirectFallbackDurationMs = Math.max(0L, expectedDurationMs);
            mDirectHintCodec = null;
            mDirectHintRateHz = 0;
            mDirectHintBits = 0;
        }

        boolean startedOk;
        if (AddonModels.isAddonUri(uriOrAddon)) {
            startedOk = openAddonIntoDeck(context, h, deck & 1, uriOrAddon, autoPlay);
        } else {
            startedOk = openLocalIntoDeck(context, h, deck & 1, uriOrAddon, autoPlay);
        }

        if (!startedOk) {
            if (autoPlay) {
                mDirectActive = false;
                mDirectPlaying = false;
                AudioPathMonitor.clearRustEngineStatus();
            }
            return false;
        }

        if (autoPlay) {
            syncDsp(context);
            MeetubeNative.nativeEngineStartOutput(h, mPreferredRateHz, mPreferredDeviceId);
            MeetubeNative.nativeEngineSetMasterPlaying(h, true);
            ensurePolling(true);
            for (DirectListener l : mListeners) {
                l.onDirectPlayingChanged(true);
            }
        }
        return true;
    }

    private boolean openLocalIntoDeck(@NonNull Context context, long h, int deck,
                                      @NonNull String uriOrPath, boolean autoPlay) {
        String ext = extensionHint(uriOrPath, null);
        if (uriOrPath.startsWith("content://")) {
            ParcelFileDescriptor pfd = null;
            try {
                pfd = context.getContentResolver().openFileDescriptor(Uri.parse(uriOrPath), "r");
                if (pfd == null) {
                    return false;
                }
                int fd = pfd.detachFd();
                pfd = null;
                boolean loaded = MeetubeNative.nativeEngineLoadFd(h, deck, fd, ext, autoPlay);
                if (!loaded) {
                    try {
                        ParcelFileDescriptor.adoptFd(fd).close();
                    } catch (Throwable ignored) {
                    }
                }
                return loaded;
            } catch (Throwable e) {
                Log.w(TAG, "openLocalIntoDeck fd failed: " + e.getMessage());
                if (pfd != null) {
                    try {
                        pfd.close();
                    } catch (Throwable ignored) {
                    }
                }
                return false;
            }
        }
        String path = uriOrPath.startsWith("file://") ? Uri.parse(uriOrPath).getPath() : uriOrPath;
        if (path == null || path.isEmpty()) {
            return false;
        }
        return MeetubeNative.nativeEngineLoadPath(h, deck, path, ext, autoPlay);
    }

    private boolean openAddonIntoDeck(@NonNull Context context, long h, int deck,
                                      @NonNull String addonUri, boolean autoPlay) {
        MeetubeNative.nativeEngineOpenPipe(h, deck, "", autoPlay);
        Future<?> future = STREAM_EXECUTOR.submit(() -> {
            try {
                AddonModels.StreamResolution res = AddonRegistry.instance(context).resolveTrackStream(addonUri);
                if (res == null || res.url.isEmpty()) {
                    MeetubeNative.nativeEngineFinishPipe(h, deck);
                    return;
                }
                if (deck == mActiveDeck) {
                    mDirectHintCodec = res.codecLabel;
                    mDirectHintRateHz = res.sampleRateHz;
                    mDirectHintBits = res.bitDepth;
                    if (res.codecLabel != null && !res.codecLabel.isEmpty()) {
                        AudioPathMonitor.setAddonStreamHint(res.codecLabel, res.sampleRateHz, res.bitDepth);
                    }
                }
                File offlineFile = null;
                if (res.url.startsWith("file://")) {
                    String p = Uri.parse(res.url).getPath();
                    if (p != null) offlineFile = new File(p);
                } else if (res.url.startsWith("/")) {
                    offlineFile = new File(res.url);
                }
                if (offlineFile != null && offlineFile.isFile()) {
                    String ext = extensionHint(offlineFile.getName(), res.mimeType);
                    MeetubeNative.nativeEngineLoadPath(h, deck, offlineFile.getAbsolutePath(), ext, autoPlay);
                    return;
                }
                String ext = extensionHint(res.url, res.mimeType);
                MeetubeNative.nativeEngineOpenPipe(h, deck, ext, autoPlay);

                OkHttpClient client = OkHttpManager.instance().getClient();
                Request.Builder rb = new Request.Builder().url(res.url);
                for (String k : res.headers.keySet()) {
                    String val = res.headers.get(k);
                    if (val != null) rb.header(k, val);
                }
                try (Response resp = client.newCall(rb.build()).execute()) {
                    ResponseBody body = resp.body();
                    if (!resp.isSuccessful() || body == null) {
                        MeetubeNative.nativeEngineFinishPipe(h, deck);
                        return;
                    }
                    try (InputStream is = body.byteStream()) {
                        byte[] buf = new byte[16384];
                        int n;
                        while (!Thread.currentThread().isInterrupted() && (n = is.read(buf)) >= 0) {
                            if (n > 0) {
                                MeetubeNative.nativeEnginePushPipeBytes(h, deck, buf, n);
                            }
                        }
                    }
                }
                MeetubeNative.nativeEngineFinishPipe(h, deck);
            } catch (Throwable e) {
                Log.w(TAG, "Addon stream failed: " + e.getMessage());
                MeetubeNative.nativeEngineFinishPipe(h, deck);
            }
        });
        synchronized (mLock) {
            mPipeFutures[deck] = future;
        }
        return true;
    }

    private void cancelPipeFuture(int deck) {
        synchronized (mLock) {
            int idx = deck & 1;
            if (mPipeFutures[idx] != null) {
                mPipeFutures[idx].cancel(true);
                mPipeFutures[idx] = null;
            }
        }
    }

    public void setPlayWhenReady(boolean play) {
        mDirectPlaying = play;
        long h = ensureHandle(mAppContext);
        if (h != 0) {
            MeetubeNative.nativeEngineSetMasterPlaying(h, play);
            MeetubeNative.nativeEngineSetDeckPlaying(h, mActiveDeck, play);
        }
        if (mDirectActive) {
            for (DirectListener l : mListeners) {
                l.onDirectPlayingChanged(play);
            }
        }
    }

    public void seekTo(long posMs) {
        long h = ensureHandle(mAppContext);
        if (h != 0) {
            MeetubeNative.nativeEngineSeekDeck(h, mActiveDeck, Math.max(0L, posMs));
        }
    }

    public long getPositionMs() {
        long h = ensureHandle(mAppContext);
        if (h == 0) {
            return 0L;
        }
        return MeetubeNative.nativeEngineDeckPositionMs(h, mActiveDeck);
    }

    public long getDurationMs() {
        long h = ensureHandle(mAppContext);
        if (h == 0) {
            return mDirectFallbackDurationMs;
        }
        long dur = MeetubeNative.nativeEngineDeckDurationMs(h, mActiveDeck);
        return dur > 0 ? dur : mDirectFallbackDurationMs;
    }

    public long getBufferedMs() {
        long h = ensureHandle(mAppContext);
        return h != 0 ? MeetubeNative.nativeEngineDeckBufferedMs(h, mActiveDeck) : 0L;
    }

    public void stopDirect() {
        boolean wasActive = mDirectActive;
        mDirectActive = false;
        mDirectPlaying = false;
        cancelPipeFuture(0);
        cancelPipeFuture(1);
        long h = mHandle;
        if (h != 0) {
            MeetubeNative.nativeEnginePauseOutput(h);
            MeetubeNative.nativeEngineStopDeck(h, 0);
            MeetubeNative.nativeEngineStopDeck(h, 1);
        }
        if (!mFeederActive) {
            ensurePolling(false);
            AudioPathMonitor.clearRustEngineStatus();
        }
        if (wasActive) {
            for (DirectListener l : mListeners) {
                l.onDirectPlayingChanged(false);
            }
        }
    }

    // -------------------------------------------------------------------------
    // PCM Feeder Bridge for ExoPlayer YouTube/YT Music DASH (Step 1)
    // -------------------------------------------------------------------------

    public void openPcmFeeder(int deck, int sampleRate, int channels, long durationMs, boolean autoPlay) {
        long h = ensureHandle(mAppContext);
        if (h == 0) return;
        cancelPipeFuture(deck);
        mFeederDeckMask |= (1 << (deck & 1));
        mFeederActive = true;
        if (autoPlay) {
            mActiveDeck = deck & 1;
            mDirectActive = false;
        }
        MeetubeNative.nativeEngineOpenPcmFeeder(h, deck & 1, sampleRate, channels, Math.max(0L, durationMs), autoPlay);
        if (mAppContext != null) {
            syncDsp(mAppContext);
        }
        MeetubeNative.nativeEngineStartOutput(h, mPreferredRateHz, mPreferredDeviceId);
        MeetubeNative.nativeEngineSetMasterPlaying(h, true);
        ensurePolling(true);
    }

    public int pushPcm(int deck, ByteBuffer buf, int channels, boolean isFloat) {
        long h = mHandle;
        if (h == 0 || !buf.hasRemaining()) return 0;
        int len = buf.remaining();
        if (buf.isDirect()) {
            return MeetubeNative.nativeEnginePushPcmDirect(h, deck & 1, buf, buf.position(), len, channels, isFloat);
        }
        byte[] arr = new byte[len];
        int pos = buf.position();
        buf.duplicate().get(arr, 0, len);
        buf.position(pos);
        return MeetubeNative.nativeEnginePushPcmBytes(h, deck & 1, arr, len, channels, isFloat);
    }

    public int deckFreeFrames(int deck) {
        return mHandle != 0 ? MeetubeNative.nativeEngineDeckFreeFrames(mHandle, deck & 1) : 0;
    }

    public long deckBufferedMs(int deck) {
        return mHandle != 0 ? MeetubeNative.nativeEngineDeckBufferedMs(mHandle, deck & 1) : 0L;
    }

    public long deckPositionMs(int deck) {
        return mHandle != 0 ? MeetubeNative.nativeEngineDeckPositionMs(mHandle, deck & 1) : 0L;
    }

    public void flushPcmFeeder(int deck, long newPosMs) {
        if (mHandle != 0) {
            MeetubeNative.nativeEngineFlushPcm(mHandle, deck & 1, Math.max(0L, newPosMs));
        }
    }

    public void setPcmEos(int deck, boolean eos) {
        if (mHandle != 0) {
            MeetubeNative.nativeEngineSetPcmEos(mHandle, deck & 1, eos);
        }
    }

    public boolean isDeckEnded(int deck) {
        return mHandle != 0 && MeetubeNative.nativeEngineDeckIsEnded(mHandle, deck & 1);
    }

    public void setMasterPlaying(boolean play) {
        long h = ensureHandle(mAppContext);
        if (h != 0) {
            MeetubeNative.nativeEngineSetMasterPlaying(h, play);
        }
    }

    public void setDeckPlaying(int deck, boolean playing) {
        long h = mHandle;
        if (h == 0) return;
        int d = deck & 1;
        MeetubeNative.nativeEngineSetDeckPlaying(h, d, playing);
        if (mDirectActive) return;
        if (playing) {
            if (d == mActiveDeck) {
                MeetubeNative.nativeEngineSetMasterPlaying(h, true);
            }
            return;
        }
        // Only pause the shared AAudio master output if native confirms this exact deck is active and NOT mid-crossfade.
        synchronized (mStatusLongs) {
            MeetubeNative.nativeEnginePollStatus(h, mStatusLongs, mStatusDoubles);
            int nativeActive = ((int) mStatusLongs[0]) & 1;
            boolean mixActive = mStatusLongs[1] != 0;
            mActiveDeck = nativeActive;
            if (!mixActive && d == nativeActive) {
                MeetubeNative.nativeEngineSetMasterPlaying(h, false);
            }
        }
    }

    public void promoteHandoff(int newActiveDeck) {
        int d = newActiveDeck & 1;
        mActiveDeck = d;
        mDirectActive = false;
        mFeederDeckMask |= (1 << d);
        mFeederActive = true;
        long h = ensureHandle(mAppContext);
        if (h != 0) {
            MeetubeNative.nativeEngineSetDeckPlaying(h, d, true);
            MeetubeNative.nativeEngineSetMasterPlaying(h, true);
            MeetubeNative.nativeEngineStartOutput(h, mPreferredRateHz, mPreferredDeviceId);
        }
        ensurePolling(true);
    }

    // -------------------------------------------------------------------------
    // AutoMix & Audiophile DSP Controls (Steps 1, 2, 3)
    // -------------------------------------------------------------------------

    public void setMixConfig(int mode, long windowMs) {
        long h = ensureHandle(mAppContext);
        if (h != 0) {
            MeetubeNative.nativeEngineSetMixConfig(h, mode, windowMs);
        }
    }

    public boolean triggerMix(int targetDeck, long cueMsOverride) {
        long h = ensureHandle(mAppContext);
        return h != 0 && MeetubeNative.nativeEngineTriggerMix(h, targetDeck & 1, cueMsOverride);
    }

    @Nullable
    public double[] getDeckBeatInfo(int deck) {
        long h = mHandle;
        if (h == 0) return null;
        MeetubeNative.nativeEngineDeckBeatInfo(h, deck & 1, mBeatTmp);
        return mBeatTmp.clone();
    }

    public void syncDsp(@Nullable Context context) {
        if (context == null) return;
        mAppContext = context.getApplicationContext();
        long h = mHandle;
        if (h != 0) {
            syncDspInternal(mAppContext);
        }
    }

    public void syncVolumeBalance(@Nullable Context context) {
        if (context == null || mHandle == 0) return;
        boolean bitPerfect = MeeTuneBitPerfect.isBitPerfectBypassActive();
        float vol = MeeTune.volume(context);
        float bal = bitPerfect ? 0f : MeeTuneEq.balance(context);
        MeetubeNative.nativeEngineSetVolumeBalance(mHandle, vol, bal);
    }

    public void setBs2bMode(int mode) {
        long h = ensureHandle(mAppContext);
        if (h != 0) {
            MeetubeNative.nativeEngineSetBs2b(h, mode);
        }
    }

    public void setLufsConfig(boolean enabled, double targetLufs) {
        long h = ensureHandle(mAppContext);
        if (h != 0) {
            MeetubeNative.nativeEngineSetLufs(h, enabled, targetLufs);
        }
    }

    public boolean loadIrWav(@NonNull byte[] wavBytes) {
        long h = ensureHandle(mAppContext);
        return h != 0 && MeetubeNative.nativeEngineLoadIrWav(h, wavBytes);
    }

    public void setIrParams(boolean enabled, double wetMix) {
        long h = ensureHandle(mAppContext);
        if (h != 0) {
            MeetubeNative.nativeEngineSetIrParams(h, enabled, wetMix);
        }
    }

    public void clearIr() {
        if (mHandle != 0) {
            MeetubeNative.nativeEngineClearIr(mHandle);
        }
    }

    public void pollSpectrumForUi() {
        long h = mHandle;
        if (h != 0 && isAnyRustActive() && MeeTuneEq.isSpectrumActive()) {
            MeetubeNative.nativeEngineCopySpectrum(h, mSpectrumTmp);
            MeeTuneEq.updateExternalSpectrum(mSpectrumTmp);
        }
    }

    @Nullable
    public MixSnapshot getMixSnapshot() {
        long h = mHandle;
        if (h == 0) return null;
        synchronized (mStatusLongs) {
            MeetubeNative.nativeEnginePollStatus(h, mStatusLongs, mStatusDoubles);
            mActiveDeck = ((int) mStatusLongs[0]) & 1;
            return new MixSnapshot(mStatusLongs, mStatusDoubles);
        }
    }

    private void syncDspInternal(@NonNull Context context) {
        long h = mHandle;
        if (h == 0) return;

        // 1. Headphone EQ (AutoEq)
        ParametricEq.Profile hp = HeadphoneEq.activeProfile(context);
        if (hp != null && !MeeTuneBitPerfect.isBitPerfectBypassActive()) {
            pushProfile(h, true, hp);
        } else {
            MeetubeNative.nativeEngineApplyHeadphoneEq(
                    h, 0.0, false, true, new boolean[0], new int[0], new double[0], new double[0], new double[0]);
        }

        // 2. Parametric EQ (User)
        ParametricEq.Profile userPeq = ParametricEq.current(context);
        if (MeeTuneBitPerfect.isBitPerfectBypassActive()) {
            userPeq.bypassed = true;
        }
        pushProfile(h, false, userPeq);

        // 3. BS2B Headphone Crossfeed
        boolean bitPerfect = MeeTuneBitPerfect.isBitPerfectBypassActive();
        MeetubeNative.nativeEngineSetBs2b(h, bitPerfect ? BS2B_OFF : MeeTune.bs2bMode(context));

        // 4. Impulse Response Convolver (.wav)
        if (!MeeTune.loadSavedIrIfAny(context, h)) {
            MeetubeNative.nativeEngineSetIrParams(h, false, MeeTune.irWetMix(context));
        } else {
            MeetubeNative.nativeEngineSetIrParams(h, MeeTune.irEnabled(context) && !bitPerfect, MeeTune.irWetMix(context));
        }

        // 5. Spatializer
        float amt = MeeTuneSpatial.currentAmount(context);
        float bass = MeeTuneSpatial.currentBass(context);
        float wide = MeeTuneSpatial.isWideEnabled(context) ? 1.0f : 0.0f;
        boolean spOn = (amt > 0f || wide > 0f) && !bitPerfect;
        MeetubeNative.nativeEngineSetSpatial(h, amt, bass, wide, spOn);

        // 6. True-Peak BS.1770 LUFS Normalizer
        MeetubeNative.nativeEngineSetLufs(h, MeeTune.lufsEnabled(context) && !bitPerfect, MeeTune.lufsTarget(context));

        // 7. Volume & Balance
        syncVolumeBalance(context);
    }

    private static void pushProfile(long handle, boolean headphone, ParametricEq.Profile profile) {
        int n = profile.bands.size();
        boolean[] en = new boolean[n];
        int[] ty = new int[n];
        double[] freqs = new double[n];
        double[] gains = new double[n];
        double[] qs = new double[n];
        for (int i = 0; i < n; i++) {
            ParametricEq.Band b = profile.bands.get(i);
            en[i] = b.enabled;
            ty[i] = b.type.code;
            freqs[i] = b.freqHz;
            gains[i] = b.gainDb;
            qs[i] = b.q;
        }
        if (headphone) {
            MeetubeNative.nativeEngineApplyHeadphoneEq(
                    handle, profile.preampDb, profile.autoPreamp, profile.bypassed, en, ty, freqs, gains, qs);
        } else {
            MeetubeNative.nativeEngineApplyUserPeq(
                    handle, profile.preampDb, profile.autoPreamp, profile.bypassed, en, ty, freqs, gains, qs);
        }
    }

    private void ensurePolling(boolean enable) {
        mMain.post(() -> {
            if (enable && !mPolling) {
                mPolling = true;
                mMain.post(mPollTask);
            } else if (!enable && mPolling) {
                mPolling = false;
                mMain.removeCallbacks(mPollTask);
            }
        });
    }

    private void pollInternal() {
        long h = mHandle;
        if (h == 0) return;

        MixSnapshot snap = getMixSnapshot();
        if (snap == null) return;

        pollSpectrumForUi();

        if (isAnyRustActive()) {
            String codec = (mDirectHintCodec != null && !mDirectHintCodec.isEmpty())
                    ? mDirectHintCodec : snap.deckCodec;
            int deckRate = mDirectHintRateHz > 0 ? mDirectHintRateHz : snap.deckSampleRateHz;
            int bits = mDirectHintBits > 0 ? mDirectHintBits : snap.deckBits;
            AudioPathMonitor.setRustEngineStatus(true, snap.sampleRateHz, codec, deckRate, bits);
        }

        if (snap.handoffSeq != mLastHandoffSeq) {
            mLastHandoffSeq = snap.handoffSeq;
            mActiveDeck = snap.activeDeck;
            for (DirectListener l : mListeners) {
                l.onAutoMixHandoff(snap.activeDeck);
            }
        }

        for (DirectListener l : mListeners) {
            l.onMixStateChanged(snap);
        }

        if (mDirectActive) {
            if (!mDirectPreparedNotified && (snap.durationMs > 0 || MeetubeNative.nativeEngineDeckBufferedMs(h, mActiveDeck) > 0)) {
                mDirectPreparedNotified = true;
                for (DirectListener l : mListeners) {
                    l.onDirectPrepared(snap.durationMs > 0 ? snap.durationMs : mDirectFallbackDurationMs);
                }
            }
            if (MeetubeNative.nativeEngineDeckIsFailed(h, mActiveDeck)) {
                mDirectActive = false;
                mDirectPlaying = false;
                for (DirectListener l : mListeners) {
                    l.onDirectError("Rust decoder failed to open stream");
                }
                return;
            }
            if (!snap.mixActive && MeetubeNative.nativeEngineDeckIsEnded(h, mActiveDeck)) {
                mDirectActive = false;
                mDirectPlaying = false;
                for (DirectListener l : mListeners) {
                    l.onDirectEnded();
                }
            }
        }
    }

    private static String extensionHint(@NonNull String urlOrPath, @Nullable String mime) {
        if (mime != null) {
            String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime.toLowerCase(Locale.US));
            if (ext != null && !ext.isEmpty()) return ext;
            if (mime.contains("flac")) return "flac";
            if (mime.contains("mp4") || mime.contains("aac")) return "m4a";
            if (mime.contains("mpeg")) return "mp3";
            if (mime.contains("ogg")) return "ogg";
            if (mime.contains("wav")) return "wav";
        }
        String clean = urlOrPath.split("[?#]")[0];
        int dot = clean.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < clean.length()) {
            return clean.substring(dot + 1).toLowerCase(Locale.US);
        }
        return "";
    }
}
