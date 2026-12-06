package com.newtube.mobile.ui.settings;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.liskovsoft.smartyoutubetv2.tv.R;
import com.newtube.mobile.player.ParametricEq;
import com.newtube.mobile.ui.common.Haptics;

import java.util.Locale;

/**
 * Interactive 20 Hz - 20 kHz logarithmic Parametric EQ frequency response graph.
 *
 * <p>Evaluates composite response and individual selected-band curves natively via the Rust
 * {@link ParametricEq} evaluator and supports direct multi-node dragging on the curve.
 */
public class ParametricEqGraphView extends View {
    public interface Listener {
        void onBandSelected(int index);
        void onBandDragged(int index, double freqHz, double gainDb, boolean finished);
        void onBandDoubleTapped(int index);
    }

    private static final int SAMPLE_POINTS = 160;
    private static final double MIN_DB_PLOT = -18.0;
    private static final double MAX_DB_PLOT = 18.0;
    private static final double[] GRID_FREQS = {20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000};
    private static final String[] GRID_LABELS = {"20", "50", "100", "200", "500", "1k", "2k", "5k", "10k", "20k"};
    private static final double[] GRID_DBS = {-15, -10, -5, 0, 5, 10, 15};

    private final double[] mEvalFreqs = new double[SAMPLE_POINTS];
    private float[] mCompositeDb = new float[SAMPLE_POINTS];
    private float[] mBandDb = new float[SAMPLE_POINTS];

    private final Paint mBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mZeroPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mLabelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPreampPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBandFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCurveFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCurveStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mNodeFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mNodeRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mNodeHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mNodeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path mCompositePath = new Path();
    private final Path mCompositeFillPath = new Path();
    private final Path mBandPath = new Path();
    private final RectF mPlotRect = new RectF();

    private final float mDp;
    private final int mAccentColor;
    private final int mPrimaryInk;
    private final int mSecondaryInk;

    @Nullable private ParametricEq.Profile mProfile;
    private int mSelectedBand = 0;
    private int mDraggingBand = -1;
    private double mEffectivePreampDb = 0.0;
    @Nullable private Listener mListener;
    private final GestureDetector mGestureDetector;

    public ParametricEqGraphView(Context context) {
        this(context, null);
    }

    public ParametricEqGraphView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public ParametricEqGraphView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mDp = getResources().getDisplayMetrics().density;
        mPrimaryInk = ContextCompat.getColor(context, R.color.mobile_color_on_surface);
        mSecondaryInk = ContextCompat.getColor(context, R.color.mobile_color_on_surface_secondary);

        TypedValue tv = new TypedValue();
        mAccentColor = context.getTheme().resolveAttribute(R.attr.meetubeAccent, tv, true)
                ? tv.data
                : ContextCompat.getColor(context, R.color.mobile_color_cast_active);

        double logRatio = Math.log(ParametricEq.MAX_FREQ_HZ / ParametricEq.MIN_FREQ_HZ);
        for (int i = 0; i < SAMPLE_POINTS; i++) {
            mEvalFreqs[i] = ParametricEq.MIN_FREQ_HZ
                    * Math.exp(logRatio * i / (SAMPLE_POINTS - 1));
        }

        mBgPaint.setColor(ContextCompat.getColor(context, R.color.mobile_color_card));
        mGridPaint.setColor(ContextCompat.getColor(context, R.color.mobile_color_divider));
        mGridPaint.setStrokeWidth(1f * mDp);

        mZeroPaint.setColor(mSecondaryInk);
        mZeroPaint.setAlpha(110);
        mZeroPaint.setStrokeWidth(1.2f * mDp);

        mPreampPaint.setColor(mAccentColor);
        mPreampPaint.setAlpha(130);
        mPreampPaint.setStrokeWidth(1.2f * mDp);
        mPreampPaint.setPathEffect(new DashPathEffect(new float[] {5 * mDp, 4 * mDp}, 0));

        mLabelPaint.setColor(mSecondaryInk);
        mLabelPaint.setTextSize(10f * getResources().getDisplayMetrics().scaledDensity);

        mBandFillPaint.setColor(mAccentColor);
        mBandFillPaint.setAlpha(46);
        mBandFillPaint.setStyle(Paint.Style.FILL);

        mCurveStrokePaint.setColor(mAccentColor);
        mCurveStrokePaint.setStyle(Paint.Style.STROKE);
        mCurveStrokePaint.setStrokeCap(Paint.Cap.ROUND);
        mCurveStrokePaint.setStrokeJoin(Paint.Join.ROUND);
        mCurveStrokePaint.setStrokeWidth(2.6f * mDp);

        mCurveFillPaint.setStyle(Paint.Style.FILL);

        mNodeFillPaint.setStyle(Paint.Style.FILL);
        mNodeRingPaint.setStyle(Paint.Style.STROKE);
        mNodeRingPaint.setStrokeWidth(2f * mDp);
        mNodeHaloPaint.setStyle(Paint.Style.FILL);
        mNodeHaloPaint.setColor(mAccentColor);
        mNodeHaloPaint.setAlpha(58);

        mNodeTextPaint.setColor(0xFFFFFFFF);
        mNodeTextPaint.setTextAlign(Paint.Align.CENTER);
        mNodeTextPaint.setTextSize(10.5f * getResources().getDisplayMetrics().scaledDensity);
        mNodeTextPaint.setFakeBoldText(true);

        mGestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(@NonNull MotionEvent e) {
                int hit = findBandAt(e.getX(), e.getY());
                if (hit >= 0 && mListener != null) {
                    mSelectedBand = hit;
                    mListener.onBandDoubleTapped(hit);
                    Haptics.tick(ParametricEqGraphView.this);
                    return true;
                }
                return false;
            }
        });
    }

    public void setListener(@Nullable Listener listener) {
        mListener = listener;
    }

    public void setProfile(@Nullable ParametricEq.Profile profile, int selectedBand) {
        mProfile = profile;
        mSelectedBand = profile != null && !profile.bands.isEmpty()
                ? Math.max(0, Math.min(profile.bands.size() - 1, selectedBand))
                : 0;
        recomputeCurves();
        invalidate();
    }

    private void recomputeCurves() {
        if (mProfile == null) {
            mCompositeDb = new float[SAMPLE_POINTS];
            mBandDb = new float[SAMPLE_POINTS];
            mEffectivePreampDb = 0.0;
            return;
        }
        mCompositeDb = ParametricEq.evaluateResponseDb(mProfile, 48_000, mEvalFreqs);
        mEffectivePreampDb = ParametricEq.effectivePreampDb(mProfile, 48_000);
        if (mSelectedBand >= 0 && mSelectedBand < mProfile.bands.size()) {
            mBandDb = ParametricEq.evaluateBandResponseDb(mProfile.bands.get(mSelectedBand), 48_000, mEvalFreqs);
        } else {
            mBandDb = new float[SAMPLE_POINTS];
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float padL = 32 * mDp;
        float padR = 14 * mDp;
        float padT = 14 * mDp;
        float padB = 22 * mDp;
        mPlotRect.set(padL, padT, Math.max(padL + 1, w - padR), Math.max(padT + 1, h - padB));
        int topColor = (mAccentColor & 0x00FFFFFF) | 0x38000000;
        int bottomColor = (mAccentColor & 0x00FFFFFF) | 0x02000000;
        mCurveFillPaint.setShader(new LinearGradient(
                0, mPlotRect.top, 0, mPlotRect.bottom,
                topColor, bottomColor, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredH = Math.round(224 * mDp);
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = resolveSize(desiredH, heightMeasureSpec);
        setMeasuredDimension(w, h);
    }

    private float freqToX(double freqHz) {
        double clamped = Math.max(ParametricEq.MIN_FREQ_HZ, Math.min(ParametricEq.MAX_FREQ_HZ, freqHz));
        double norm = Math.log(clamped / ParametricEq.MIN_FREQ_HZ)
                / Math.log(ParametricEq.MAX_FREQ_HZ / ParametricEq.MIN_FREQ_HZ);
        return (float) (mPlotRect.left + norm * mPlotRect.width());
    }

    private double xToFreq(float x) {
        double norm = Math.max(0.0, Math.min(1.0, (x - mPlotRect.left) / Math.max(1f, mPlotRect.width())));
        return ParametricEq.MIN_FREQ_HZ
                * Math.pow(ParametricEq.MAX_FREQ_HZ / ParametricEq.MIN_FREQ_HZ, norm);
    }

    private float dbToY(double db) {
        double clamped = Math.max(MIN_DB_PLOT, Math.min(MAX_DB_PLOT, db));
        double norm = (MAX_DB_PLOT - clamped) / (MAX_DB_PLOT - MIN_DB_PLOT);
        return (float) (mPlotRect.top + norm * mPlotRect.height());
    }

    private double yToDb(float y) {
        double norm = (y - mPlotRect.top) / Math.max(1f, mPlotRect.height());
        double db = MAX_DB_PLOT - norm * (MAX_DB_PLOT - MIN_DB_PLOT);
        return Math.max(ParametricEq.MIN_GAIN_DB, Math.min(ParametricEq.MAX_GAIN_DB, db));
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        float radius = 16 * mDp;
        canvas.drawRoundRect(0, 0, getWidth(), getHeight(), radius, radius, mBgPaint);

        // Horizontal dB lines & left axis labels
        mLabelPaint.setTextAlign(Paint.Align.RIGHT);
        Paint.FontMetrics fm = mLabelPaint.getFontMetrics();
        float labelHalfH = (fm.ascent + fm.descent) * 0.5f;
        for (double db : GRID_DBS) {
            float y = dbToY(db);
            canvas.drawLine(mPlotRect.left, y, mPlotRect.right, y, db == 0.0 ? mZeroPaint : mGridPaint);
            if (db == 15.0 || db == 0.0 || db == -15.0) {
                String txt = db > 0 ? String.format(Locale.US, "+%.0f", db) : String.format(Locale.US, "%.0f", db);
                canvas.drawText(txt, mPlotRect.left - 5 * mDp, y - labelHalfH, mLabelPaint);
            }
        }

        // Vertical octave frequency lines & bottom labels
        mLabelPaint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < GRID_FREQS.length; i++) {
            float x = freqToX(GRID_FREQS[i]);
            canvas.drawLine(x, mPlotRect.top, x, mPlotRect.bottom, mGridPaint);
            canvas.drawText(GRID_LABELS[i], x, mPlotRect.bottom + 14 * mDp, mLabelPaint);
        }

        if (mProfile == null) return;

        float zeroY = dbToY(0.0);
        boolean bypassed = mProfile.bypassed;

        // Effective preamp ceiling indicator line
        if (!bypassed && Math.abs(mEffectivePreampDb) > 0.1) {
            float preY = dbToY(mEffectivePreampDb);
            canvas.drawLine(mPlotRect.left, preY, mPlotRect.right, preY, mPreampPaint);
        }

        // Selected band individual contribution fill
        if (!bypassed && mSelectedBand >= 0 && mSelectedBand < mProfile.bands.size()
                && mProfile.bands.get(mSelectedBand).enabled) {
            mBandPath.reset();
            for (int i = 0; i < SAMPLE_POINTS; i++) {
                float x = freqToX(mEvalFreqs[i]);
                float y = dbToY(mBandDb[i]);
                if (i == 0) {
                    mBandPath.moveTo(x, zeroY);
                    mBandPath.lineTo(x, y);
                } else {
                    mBandPath.lineTo(x, y);
                }
            }
            mBandPath.lineTo(freqToX(mEvalFreqs[SAMPLE_POINTS - 1]), zeroY);
            mBandPath.close();
            canvas.drawPath(mBandPath, mBandFillPaint);
        }

        // Composite curve path + fill
        mCompositePath.reset();
        mCompositeFillPath.reset();
        for (int i = 0; i < SAMPLE_POINTS; i++) {
            float x = freqToX(mEvalFreqs[i]);
            float y = dbToY(mCompositeDb[i]);
            if (i == 0) {
                mCompositePath.moveTo(x, y);
                mCompositeFillPath.moveTo(x, zeroY);
                mCompositeFillPath.lineTo(x, y);
            } else {
                mCompositePath.lineTo(x, y);
                mCompositeFillPath.lineTo(x, y);
            }
        }
        mCompositeFillPath.lineTo(freqToX(mEvalFreqs[SAMPLE_POINTS - 1]), zeroY);
        mCompositeFillPath.close();

        if (!bypassed) {
            canvas.drawPath(mCompositeFillPath, mCurveFillPaint);
        }
        mCurveStrokePaint.setAlpha(bypassed ? 95 : 255);
        canvas.drawPath(mCompositePath, mCurveStrokePaint);

        // Draggable band nodes
        float nodeRadius = 9f * mDp;
        float selectedRadius = 11.5f * mDp;
        Paint.FontMetrics nfm = mNodeTextPaint.getFontMetrics();
        float nHalf = (nfm.ascent + nfm.descent) * 0.5f;

        for (int i = 0; i < mProfile.bands.size(); i++) {
            ParametricEq.Band b = mProfile.bands.get(i);
            float cx = freqToX(b.freqHz);
            float cy = dbToY(b.type.hasGain ? b.gainDb : 0.0);
            boolean selected = i == mSelectedBand;
            float r = selected ? selectedRadius : nodeRadius;

            if (selected) {
                canvas.drawCircle(cx, cy, r + 6 * mDp, mNodeHaloPaint);
            }
            if (b.enabled && !bypassed) {
                mNodeFillPaint.setColor(selected ? mAccentColor : mPrimaryInk);
                mNodeFillPaint.setAlpha(selected ? 255 : 210);
                canvas.drawCircle(cx, cy, r, mNodeFillPaint);
                mNodeTextPaint.setColor(selected ? 0xFFFFFFFF : ContextCompat.getColor(getContext(), R.color.mobile_color_surface));
                canvas.drawText(String.valueOf(i + 1), cx, cy - nHalf, mNodeTextPaint);
            } else {
                mNodeRingPaint.setColor(mSecondaryInk);
                mNodeRingPaint.setAlpha(150);
                canvas.drawCircle(cx, cy, r - 1 * mDp, mNodeRingPaint);
                mNodeTextPaint.setColor(mSecondaryInk);
                canvas.drawText(String.valueOf(i + 1), cx, cy - nHalf, mNodeTextPaint);
            }
        }
    }

    private int findBandAt(float x, float y) {
        if (mProfile == null) return -1;
        float hitRadius = 30 * mDp;
        float bestDistSq = hitRadius * hitRadius;
        int bestIdx = -1;
        // Prefer currently selected band first if close
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < mProfile.bands.size(); i++) {
                if (pass == 0 && i != mSelectedBand) continue;
                if (pass == 1 && i == mSelectedBand) continue;
                ParametricEq.Band b = mProfile.bands.get(i);
                float bx = freqToX(b.freqHz);
                float by = dbToY(b.type.hasGain ? b.gainDb : 0.0);
                float dx = x - bx;
                float dy = y - by;
                float d2 = dx * dx + dy * dy;
                if (d2 <= bestDistSq) {
                    bestDistSq = d2;
                    bestIdx = i;
                }
            }
            if (bestIdx >= 0 && pass == 0) return bestIdx;
        }
        return bestIdx;
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mGestureDetector.onTouchEvent(event)) {
            return true;
        }
        if (mProfile == null || mProfile.bands.isEmpty()) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                int hit = findBandAt(event.getX(), event.getY());
                if (hit >= 0) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                    mDraggingBand = hit;
                    if (mSelectedBand != hit) {
                        mSelectedBand = hit;
                        Haptics.tick(this);
                        if (mListener != null) mListener.onBandSelected(hit);
                    }
                    invalidate();
                    return true;
                }
                return false;
            }
            case MotionEvent.ACTION_MOVE: {
                if (mDraggingBand >= 0 && mDraggingBand < mProfile.bands.size()) {
                    double freq = xToFreq(event.getX());
                    ParametricEq.Band band = mProfile.bands.get(mDraggingBand);
                    double gain = band.type.hasGain ? yToDb(event.getY()) : band.gainDb;
                    if (mListener != null) {
                        mListener.onBandDragged(mDraggingBand, freq, gain, false);
                    }
                    return true;
                }
                return false;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (mDraggingBand >= 0 && mDraggingBand < mProfile.bands.size()) {
                    double freq = xToFreq(event.getX());
                    ParametricEq.Band band = mProfile.bands.get(mDraggingBand);
                    double gain = band.type.hasGain ? yToDb(event.getY()) : band.gainDb;
                    int idx = mDraggingBand;
                    mDraggingBand = -1;
                    getParent().requestDisallowInterceptTouchEvent(false);
                    if (mListener != null) {
                        mListener.onBandDragged(idx, freq, gain, true);
                    }
                    return true;
                }
                return false;
            }
            default:
                return super.onTouchEvent(event);
        }
    }
}
