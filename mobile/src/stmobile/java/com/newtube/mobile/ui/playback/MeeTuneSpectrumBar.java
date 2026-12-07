package com.newtube.mobile.ui.playback;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.newtube.mobile.ui.meetune.MeeTuneEq;

/** Optional lightweight 10-band bar. No blur, glow, animation between songs, or work while hidden/inactive. */
public final class MeeTuneSpectrumBar extends View implements Runnable {
    private static final long TICK_MS = 100; // 10 Hz visual refresh; audio DSP spectrum itself remains unchanged
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] mBands = new float[MeeTuneEq.BANDS];
    private boolean mRunning;

    public MeeTuneSpectrumBar(Context context) {
        this(context, null);
    }

    public MeeTuneSpectrumBar(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        mPaint.setColor(0x38FFFFFF); // flat muted bar; no glow / blur / shadow
        mPaint.setStyle(Paint.Style.FILL);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setRunning(boolean on) {
        on = on && isShown() && com.newtube.mobile.dsp.DspLifecycle.isUiActive()
                && com.newtube.mobile.dsp.MeetubeNative.isAvailable(); // optional libmeetube_dsp.so; no substitute fake bars
        if (on == mRunning) return;
        mRunning = on;
        removeCallbacks(this);
        if (on) post(this); else clear();
    }

    void stop() {
        mRunning = false;
        removeCallbacks(this);
        clear();
    }

    @Override
    public void run() {
        if (!mRunning) return;
        if (!isShown() || !com.newtube.mobile.dsp.DspLifecycle.isUiActive()) { // screen off / hidden / backgrounded: no sampling
            mRunning = false;
            clear();
            return;
        }
        MeeTuneEq.bands(mBands);
        invalidate();
        if (mRunning && isShown() && com.newtube.mobile.dsp.DspLifecycle.isUiActive()) postDelayed(this, TICK_MS); else clear();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || !mRunning) return;
        int count = Math.min(MeeTuneEq.BANDS, mBands.length);
        float gap = Math.max(1f, w * .01f);
        float barW = (w - gap * (count - 1)) / (float) count;
        float base = h * .92f;
        float maxH = h * .82f;
        for (int i = 0; i < count; i++) {
            float value = Math.max(0f, Math.min(1f, mBands[i]));
            float top = base - maxH * value;
            float left = i * (barW + gap);
            canvas.drawRect(left, top, left + barW, base, mPaint); // sharp flat rectangles, no shadow/glow
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE && mRunning) stop();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE && mRunning) stop();
    }

    private void clear() {
        java.util.Arrays.fill(mBands, 0f);
        invalidate();
    }
}
