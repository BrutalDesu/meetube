package com.newtube.mobile.ui.playback;

import android.widget.ImageView;

import com.newtube.mobile.ui.meetune.MeeTuneEq;

/**
 * A cover-only song's ambient: the blurred cover behind the player breathes with the bass. Uses pure
 * GPU-composited scale transforms on a hardware layer so the full-screen backdrop never re-uploads
 * or recompiles color-filter shaders every frame.
 */
final class MeeTunePulse implements Runnable {
    private static final float REST_SCALE = 1.3f;
    private static final long TICK_MS = 120L;
    private final ImageView mBg;
    private final float[] mBands = new float[MeeTuneEq.BANDS];
    private float mAverage, mPulse, mStrength = 0.5f;
    private boolean mRunning;

    MeeTunePulse(ImageView bg) {
        mBg = bg;
        mBg.setColorFilter(null);
    }

    void setRunning(boolean on) {
        if (on && !com.newtube.mobile.ui.common.VisualEffectsStyle.isLegacyGlassGlow(mBg.getContext())) on = false; // Legacy only
        if (on == mRunning) return;
        mRunning = on;
        mBg.removeCallbacks(this);
        if (on) {
            mStrength = new float[] {0.5f, 0.75f, 1f}[Math.max(0, Math.min(2,
                    com.newtube.mobile.ui.meetune.MeeTune.pulseStrength(mBg.getContext())))];
            if (mBg.getLayerType() != android.view.View.LAYER_TYPE_HARDWARE) {
                mBg.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null);
            }
            mBg.postDelayed(this, TICK_MS);
        } else {
            mPulse = 0f;
            mBg.setScaleX(REST_SCALE);
            mBg.setScaleY(REST_SCALE);
            if (mBg.getLayerType() != android.view.View.LAYER_TYPE_NONE) {
                mBg.setLayerType(android.view.View.LAYER_TYPE_NONE, null);
            }
        }
    }

    @Override
    public void run() {
        if (mRunning && !com.newtube.mobile.dsp.DspLifecycle.isUiActive()) {
            mRunning = false;
        }
        float target = 0f;
        if (mRunning) {
            MeeTuneEq.bands(mBands);
            float bass = (mBands[0] + mBands[1] + mBands[2]) / 3f;
            mAverage += (bass - mAverage) * 0.04f; // against the song's own recent bass: a kick stands out
            if (mAverage > 1e-5f) target = Math.max(0f, Math.min(1f, (bass / mAverage - 0.85f) * 1.4f));
        }
        mPulse += (target - mPulse) * (target > mPulse ? 0.55f : 0.14f); // quick up, smooth ease down
        if (mPulse < 0.005f) {
            mPulse = 0f;
        }
        if (mPulse > 0f) {
            float scale = REST_SCALE * (1f + 0.10f * mStrength * mPulse);
            if (Math.abs(mBg.getScaleX() - scale) >= 0.006f) {
                mBg.setScaleX(scale);
                mBg.setScaleY(scale);
            }
        } else if (Math.abs(mBg.getScaleX() - REST_SCALE) >= 0.002f) {
            mBg.setScaleX(REST_SCALE);
            mBg.setScaleY(REST_SCALE);
        }
        if ((mRunning || mPulse > 0f) && com.newtube.mobile.dsp.DspLifecycle.isUiActive()) {
            mBg.postDelayed(this, TICK_MS);
        } else if (mBg.getLayerType() != android.view.View.LAYER_TYPE_NONE) {
            mBg.setLayerType(android.view.View.LAYER_TYPE_NONE, null);
        }
    }
}
