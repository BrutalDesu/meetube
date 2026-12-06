package com.newtube.mobile.player;

import android.content.Context;
import android.content.Intent;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.LoudnessEnhancer;

import androidx.annotation.Nullable;

import com.liskovsoft.sharedutils.mylogger.Log;

import java.util.function.Consumer;

/**
 * Optional volume boost ({@link LoudnessEnhancer}) and Dolby/system effect session broadcast for
 * the player's audio session. Hardware-independent Parametric EQ runs natively in the audio sink via
 * {@link ParametricEq}.
 */
public final class AudioEffects {
    private static final String TAG = AudioEffects.class.getSimpleName();
    @Nullable private static AudioEffects sCurrent;

    private final Context mContext;
    private final Consumer<Float> mSetPlayerVolume;
    @Nullable private LoudnessEnhancer mEnhancer;
    private int mSessionId;
    private float mVolume = 1f;

    AudioEffects(Context context, Consumer<Float> setPlayerVolume) {
        mContext = context.getApplicationContext();
        mSetPlayerVolume = setPlayerVolume;
        sCurrent = this;
    }

    void attach(int sessionId) {
        if (mSessionId == sessionId) {
            return;
        }
        releaseEffects();
        announce(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION, mSessionId);
        mSessionId = sessionId;
        if (sessionId <= 0) {
            return; // Never attach effects to the deprecated global output session (0).
        }
        announce(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION, sessionId);
        try {
            mEnhancer = new LoudnessEnhancer(sessionId);
        } catch (RuntimeException e) {
            Log.w(TAG, "Volume boost unavailable: " + e);
        }
        setVolume(mVolume);
    }

    void setVolume(float volume) {
        mVolume = volume;
        if (mEnhancer != null) {
            try {
                boolean boost = volume > 1f
                        && !com.newtube.mobile.ui.meetune.MeeTuneBitPerfect.isBitPerfectBypassActive();
                // MEETUBE(issue #272): +10 dB per doubling (200% = +10 dB).
                mEnhancer.setTargetGain(boost ? boostMb(volume) : 0);
                mEnhancer.setEnabled(boost);
            } catch (RuntimeException e) {
                Log.w(TAG, "Can't apply volume boost: " + e);
            }
        }
    }

    private static int boostMb(float volume) {
        return volume > 1f ? (int) Math.round(1000 * Math.log(volume) / Math.log(2)) : 0;
    }

    /** Volume boost on the crossfade tail's own session (Parametric EQ already runs in the sink). */
    static void attachTail(Context context, androidx.media3.exoplayer.ExoPlayer tail) {
        AudioEffects current = sCurrent;
        int sessionId = tail.getAudioSessionId();
        if (current == null || sessionId <= 0 || current.mVolume <= 1f) {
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
        }
    }

    public static void reapplyEqualizer() {
        ParametricEq.notifyChanged();
    }

    void release() {
        if (sCurrent == this) {
            sCurrent = null;
        }
        releaseEffects();
        announce(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION, mSessionId);
        mSessionId = 0;
    }

    /**
     * MEETUBE(dolby-session): tells the phone's own effect engines (Dolby Atmos / Dolby Audio, Wavelet,
     * OEM sound modes) about the main player's session.
     */
    private void announce(String action, int sessionId) {
        if (sessionId <= 0) {
            return;
        }
        try {
            mContext.sendBroadcast(new Intent(action)
                    .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
                    .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, mContext.getPackageName())
                    .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC));
        } catch (RuntimeException e) {
            Log.w(TAG, "Can't announce audio session: " + e);
        }
    }

    static int tailSessionId(Context context) {
        AudioEffects current = sCurrent;
        if (current == null || current.mVolume > 1f) {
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
