package com.newtube.mobile.player;

import android.content.Context;
import android.content.Intent;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.LoudnessEnhancer;

import androidx.annotation.Nullable;

import com.liskovsoft.sharedutils.mylogger.Log;
import com.newtube.mobile.ui.meetune.MeeTuneBitPerfect;

import java.util.function.Consumer;

/**
 * Optional volume boost ({@link LoudnessEnhancer}) and Dolby/system effect session broadcast for
 * the player's audio session.
 *
 * <p>Whenever the 64-bit native Rust EQ pipeline ({@link ParametricEq} or {@link HeadphoneEq}) is
 * active, legacy Android {@link LoudnessEnhancer} and Dolby/OEM broadcast session hooks are
 * automatically bypassed and detached so the Rust EQ + Auto-Preamp + C1 Soft Limiter remain the
 * single clean gain and dynamics stage without redundant system DSP overhead.
 */
public final class AudioEffects {
    private static final String TAG = AudioEffects.class.getSimpleName();
    @Nullable private static AudioEffects sCurrent;

    interface SystemDspBridge {
        @Nullable EnhancerHandle createEnhancer(int sessionId);
        void sendEffectBroadcast(Context context, String action, int sessionId);
    }

    interface EnhancerHandle {
        void setTargetGain(int gainMb);
        void setEnabled(boolean enabled);
        void release();
    }

    private static final SystemDspBridge DEFAULT_BRIDGE = new SystemDspBridge() {
        @Override
        public @Nullable EnhancerHandle createEnhancer(int sessionId) {
            try {
                LoudnessEnhancer enhancer = new LoudnessEnhancer(sessionId);
                return new EnhancerHandle() {
                    @Override public void setTargetGain(int gainMb) { enhancer.setTargetGain(gainMb); }
                    @Override public void setEnabled(boolean enabled) { enhancer.setEnabled(enabled); }
                    @Override public void release() { enhancer.release(); }
                };
            } catch (RuntimeException e) {
                Log.w(TAG, "Volume boost unavailable: " + e);
                return null;
            }
        }

        @Override
        public void sendEffectBroadcast(Context context, String action, int sessionId) {
            try {
                context.sendBroadcast(new Intent(action)
                        .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
                        .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.getPackageName())
                        .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC));
            } catch (RuntimeException e) {
                Log.w(TAG, "Can't announce audio session: " + e);
            }
        }
    };

    private final Context mContext;
    private final Consumer<Float> mSetPlayerVolume;
    private final SystemDspBridge mBridge;
    @Nullable private EnhancerHandle mEnhancer;
    private int mSessionId;
    private int mAnnouncedSessionId;
    private float mVolume = 1f;

    AudioEffects(Context context, Consumer<Float> setPlayerVolume) {
        this(context, setPlayerVolume, DEFAULT_BRIDGE);
    }

    AudioEffects(Context context, Consumer<Float> setPlayerVolume, SystemDspBridge bridge) {
        mContext = context.getApplicationContext();
        mSetPlayerVolume = setPlayerVolume;
        mBridge = bridge;
        sCurrent = this;
    }

    /** True when Rust Parametric EQ or Headphone EQ is running in the sink. */
    public static boolean isRustEqActive(Context context) {
        return ParametricEq.isActive(context) || HeadphoneEq.isActive(context);
    }

    private static boolean shouldBypassSystemDsp(Context context) {
        return isRustEqActive(context) || MeeTuneBitPerfect.isBitPerfectBypassActive();
    }

    void attach(int sessionId) {
        if (mSessionId == sessionId) {
            syncSystemDsp();
            return;
        }
        releaseEffects();
        closeAnnouncedSession();
        mSessionId = sessionId;
        if (sessionId <= 0) {
            return; // Never attach effects to the deprecated global output session (0).
        }
        syncSystemDsp();
    }

    void setVolume(float volume) {
        mVolume = volume;
        if (shouldBypassSystemDsp(mContext)) {
            releaseEffects();
            return;
        }
        if (mEnhancer == null && mSessionId > 0) {
            mEnhancer = mBridge.createEnhancer(mSessionId);
        }
        if (mEnhancer != null) {
            try {
                boolean boost = volume > 1f;
                // MEETUBE(issue #272): +10 dB per doubling (200% = +10 dB).
                mEnhancer.setTargetGain(boost ? boostMb(volume) : 0);
                mEnhancer.setEnabled(boost);
            } catch (RuntimeException e) {
                Log.w(TAG, "Can't apply volume boost: " + e);
            }
        }
    }

    boolean isEnhancerAttached() {
        return mEnhancer != null;
    }

    int getAnnouncedSessionId() {
        return mAnnouncedSessionId;
    }

    private void syncSystemDsp() {
        if (mSessionId <= 0) {
            releaseEffects();
            closeAnnouncedSession();
            return;
        }
        if (shouldBypassSystemDsp(mContext)) {
            releaseEffects();
            closeAnnouncedSession();
            return;
        }
        if (mAnnouncedSessionId != mSessionId) {
            closeAnnouncedSession();
            mAnnouncedSessionId = mSessionId;
            mBridge.sendEffectBroadcast(
                    mContext, AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION, mSessionId);
        }
        setVolume(mVolume);
    }

    private void closeAnnouncedSession() {
        if (mAnnouncedSessionId > 0) {
            mBridge.sendEffectBroadcast(
                    mContext, AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION, mAnnouncedSessionId);
            mAnnouncedSessionId = 0;
        }
    }

    private static int boostMb(float volume) {
        return volume > 1f ? (int) Math.round(1000 * Math.log(volume) / Math.log(2)) : 0;
    }

    /** Volume boost on the crossfade tail's own session (skipped whenever Rust EQ pipeline is active). */
    static void attachTail(Context context, androidx.media3.exoplayer.ExoPlayer tail) {
        AudioEffects current = sCurrent;
        int sessionId = tail.getAudioSessionId();
        if (current == null || sessionId <= 0 || current.mVolume <= 1f || shouldBypassSystemDsp(context)) {
            return;
        }
        LoudnessEnhancer enhancer = null;
        try {
            enhancer = new LoudnessEnhancer(sessionId);
            enhancer.setTargetGain(boostMb(current.mVolume));
            enhancer.setEnabled(true);
        } catch (RuntimeException e) {
            Log.w(TAG, "Tail volume boost unavailable: " + e);
        }
        LoudnessEnhancer boost = enhancer;
        if (boost == null) return;
        tail.addAnalyticsListener(new androidx.media3.exoplayer.analytics.AnalyticsListener() {
            @Override
            public void onPlayerReleased(@androidx.annotation.NonNull EventTime eventTime) {
                try {
                    boost.release();
                } catch (RuntimeException e) {
                    Log.w(TAG, "Can't release tail volume boost: " + e);
                }
            }
        });
    }

    /** The volume row also updates media3's base volume, including values below 100%. */
    public static void applyPlayerVolume(float volume) {
        AudioEffects current = sCurrent;
        if (current != null) {
            current.mSetPlayerVolume.accept(volume);
            com.newtube.mobile.dsp.RustAudioEngine.get().syncVolumeBalance(current.mContext);
        }
    }

    public static void reapplyEqualizer() {
        ParametricEq.notifyChanged();
        AudioEffects current = sCurrent;
        if (current != null) {
            current.syncSystemDsp();
            com.newtube.mobile.dsp.RustAudioEngine.get().syncDsp(current.mContext);
            com.newtube.mobile.dsp.DeviceAudioProfileManager.saveActiveDeviceSnapshot(current.mContext);
        }
    }

    void release() {
        if (sCurrent == this) {
            sCurrent = null;
        }
        releaseEffects();
        closeAnnouncedSession();
        mSessionId = 0;
    }

    static int tailSessionId(Context context) {
        AudioEffects current = sCurrent;
        if (current == null || current.mVolume > 1f || shouldBypassSystemDsp(context)) {
            return 0;
        }
        return current.mSessionId;
    }

    private void releaseEffects() {
        if (mEnhancer != null) {
            try {
                mEnhancer.release();
            } catch (RuntimeException e) {
                Log.w(TAG, "Can't release volume boost: " + e);
            }
            mEnhancer = null;
        }
    }
}
