package com.newtube.mobile.dsp;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import com.newtube.mobile.ui.meetune.MeeTune;
import com.newtube.mobile.ui.meetune.MeeTuneBitPerfect;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared 64-bit native Rust Master DSP {@link AudioProcessor} (BS2B Crossfeed -> Partitioned FFT
 * IR Convolver -> ITU-R BS.1770 LUFS Normalizer -> Soft Limiter) for Media3 {@code AudioTrack}
 * playback (YouTube videos & YT Music Video Songs). Ensures identical TuneDAC Rust DSP parity
 * across YouTube and YT Music without double-processing when {@link RustAudioEngine} intercepts PCM.
 */
public final class RustMasterProcessor {
    private static final AtomicInteger VERSION = new AtomicInteger(1);
    private static final AtomicInteger IR_VERSION = new AtomicInteger(1);

    private RustMasterProcessor() {
    }

    public static void notifyChanged() {
        VERSION.incrementAndGet();
    }

    public static void notifyIrChanged() {
        IR_VERSION.incrementAndGet();
        VERSION.incrementAndGet();
    }

    public static AudioProcessor processor(@NonNull Context context) {
        return new Processor(context.getApplicationContext());
    }

    private static final class Processor extends BaseAudioProcessor {
        private final Context mContext;
        private long mHandle;
        private boolean mFloat;
        private int mAppliedVersion = -1;
        private int mAppliedIrVersion = -1;
        private byte[] mInScratch = new byte[0];
        private byte[] mOutScratch = new byte[0];

        Processor(Context context) {
            mContext = context;
        }

        @Override
        protected AudioFormat onConfigure(AudioFormat inputAudioFormat) {
            if (inputAudioFormat.channelCount < 1 || inputAudioFormat.channelCount > 8
                    || (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT
                    && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT)) {
                return AudioFormat.NOT_SET;
            }
            return inputAudioFormat;
        }

        @Override
        protected void onFlush() {
            mFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
            if (mHandle == 0 && MeetubeNative.isAvailable()) {
                mHandle = MeetubeNative.nativeMasterCreate(inputAudioFormat.sampleRate, inputAudioFormat.channelCount);
                mAppliedVersion = -1;
                mAppliedIrVersion = -1;
            } else if (mHandle != 0) {
                MeetubeNative.nativeMasterConfigure(mHandle, inputAudioFormat.sampleRate, inputAudioFormat.channelCount);
                MeetubeNative.nativeMasterReset(mHandle);
            }
            syncIfNeeded();
        }

        @Override
        protected void onReset() {
            if (mHandle != 0) {
                MeetubeNative.nativeMasterDestroy(mHandle);
                mHandle = 0;
            }
            mAppliedVersion = -1;
            mAppliedIrVersion = -1;
        }

        @Override
        public void queueInput(ByteBuffer input) {
            int size = input.remaining();
            if (size == 0) return;
            syncIfNeeded();
            ByteBuffer output = replaceOutputBuffer(size);
            if (mHandle == 0 || !MeetubeNative.isAvailable()
                    || MeeTuneBitPerfect.isBitPerfectBypassActive()) {
                output.put(input);
                output.flip();
                return;
            }
            if (input.isDirect() && output.isDirect()) {
                int written = MeetubeNative.nativeMasterProcessDirect(
                        mHandle, input, input.position(), size,
                        output, output.position(), output.capacity() - output.position(), mFloat);
                if (written >= 0) {
                    input.position(input.limit());
                    output.position(output.position() + written);
                    output.flip();
                    return;
                }
            }
            if (mInScratch.length < size) mInScratch = new byte[size];
            if (mOutScratch.length < size) mOutScratch = new byte[size];
            input.get(mInScratch, 0, size);
            int written = MeetubeNative.nativeMasterProcessBytes(mHandle, mInScratch, size, mOutScratch, mFloat);
            output.put(mOutScratch, 0, written);
            output.flip();
        }

        private void syncIfNeeded() {
            if (mHandle == 0) return;
            int irVer = IR_VERSION.get();
            if (mAppliedIrVersion != irVer) {
                mAppliedIrVersion = irVer;
                loadIrWavIfPresent();
            }
            int ver = VERSION.get();
            if (mAppliedVersion == ver) return;
            mAppliedVersion = ver;
            MeetubeNative.nativeMasterSetBs2b(mHandle, MeeTune.bs2bMode(mContext));
            MeetubeNative.nativeMasterSetLufs(mHandle, MeeTune.lufsEnabled(mContext), MeeTune.lufsTarget(mContext));
            MeetubeNative.nativeMasterSetIrParams(mHandle, MeeTune.irEnabled(mContext), MeeTune.irWetMix(mContext));
        }

        private void loadIrWavIfPresent() {
            File file = new File(mContext.getFilesDir(), "convolver/active_ir.wav");
            if (!file.isFile() || file.length() <= 44 || file.length() > 16L * 1024L * 1024L) {
                MeetubeNative.nativeMasterClearIr(mHandle);
                return;
            }
            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] data = new byte[(int) file.length()];
                int off = 0;
                while (off < data.length) {
                    int r = fis.read(data, off, data.length - off);
                    if (r < 0) break;
                    off += r;
                }
                MeetubeNative.nativeMasterLoadIrWav(mHandle, data);
            } catch (Throwable ignored) {
            }
        }
    }
}
