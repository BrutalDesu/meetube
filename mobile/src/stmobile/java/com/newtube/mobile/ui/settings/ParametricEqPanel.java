package com.newtube.mobile.ui.settings;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.newtube.mobile.player.AudioPathMonitor;
import com.newtube.mobile.player.HeadphoneEq;
import com.newtube.mobile.player.ParametricEq;
import com.newtube.mobile.ui.common.GlassDrawable;
import com.newtube.mobile.ui.common.GlassSlider;
import com.newtube.mobile.ui.common.GlassSwitch;
import com.newtube.mobile.ui.common.Haptics;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Reusable studio Parametric EQ console backing both {@link EqualizerSheet} and MeeTune Settings.
 */
public final class ParametricEqPanel {
    private static final int FREQ_STEPS = 400;
    private static final int GAIN_STEPS = 300; // -15.0 .. +15.0 dB in 0.1 dB steps
    private static final int Q_STEPS = 400;    // 0.1 .. 18.0 log scale
    private static final int PREAMP_STEPS = 72; // -24.0 .. +12.0 dB in 0.5 dB steps

    private final Context mContext;
    private final LayoutInflater mInflater;
    private final View mRoot;
    @Nullable private final Runnable mOnStateChanged;

    private final GlassSwitch mEnabledSwitch;
    private final TextView mAudioPathBadge;
    private final Runnable mPathListener = this::updateAudioPathBadge;
    private final TextView mStatusLine;
    private final TextView mAutoEqSummary;
    private final LinearLayout mPresetsRow;
    private final ParametricEqGraphView mGraph;
    private final LinearLayout mBandStrip;
    private final TextView mSelectedTitle;
    private final GlassSwitch mBandEnabled;
    private final View mRemoveBand;
    private final LinearLayout mFilterTypes;
    private final GlassSlider mFreqSlider;
    private final TextView mFreqValue;
    private final GlassSlider mGainSlider;
    private final TextView mGainValue;
    private final GlassSlider mQSlider;
    private final TextView mQValue;
    private final GlassSwitch mAutoPreampSwitch;
    private final GlassSlider mPreampSlider;
    private final TextView mPreampValue;

    private ParametricEq.Profile mProfile;
    private String mPresetName;
    private int mSelectedBand = 0;
    private boolean mBinding;

    public ParametricEqPanel(Context context, @Nullable ViewGroup parent, @Nullable Runnable onStateChanged) {
        mContext = context;
        mInflater = LayoutInflater.from(context);
        mOnStateChanged = onStateChanged;
        mRoot = mInflater.inflate(R.layout.panel_parametric_eq, parent, false);

        mProfile = ParametricEq.current(context);
        mPresetName = ParametricEq.activePresetName(context);

        mEnabledSwitch = mRoot.findViewById(R.id.peq_enabled_switch);
        mAudioPathBadge = mRoot.findViewById(R.id.peq_audio_path_badge);
        if (mAudioPathBadge != null) {
            GlassDrawable.applyPage(mAudioPathBadge, null, 0);
            mAudioPathBadge.setTextColor(GlassDrawable.pageInk(context));
            updateAudioPathBadge();
            mRoot.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    AudioPathMonitor.addListener(mPathListener);
                    updateAudioPathBadge();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    AudioPathMonitor.removeListener(mPathListener);
                }
            });
        }
        mStatusLine = mRoot.findViewById(R.id.peq_status_line);
        mAutoEqSummary = mRoot.findViewById(R.id.peq_autoeq_summary);
        mPresetsRow = mRoot.findViewById(R.id.peq_presets_row);
        mGraph = mRoot.findViewById(R.id.peq_graph);
        mBandStrip = mRoot.findViewById(R.id.peq_band_strip);
        mSelectedTitle = mRoot.findViewById(R.id.peq_selected_title);
        mBandEnabled = mRoot.findViewById(R.id.peq_band_enabled);
        mRemoveBand = mRoot.findViewById(R.id.peq_remove_band);
        mFilterTypes = mRoot.findViewById(R.id.peq_filter_types);
        mFreqSlider = mRoot.findViewById(R.id.peq_freq_slider);
        mFreqValue = mRoot.findViewById(R.id.peq_freq_value);
        mGainSlider = mRoot.findViewById(R.id.peq_gain_slider);
        mGainValue = mRoot.findViewById(R.id.peq_gain_value);
        mQSlider = mRoot.findViewById(R.id.peq_q_slider);
        mQValue = mRoot.findViewById(R.id.peq_q_value);
        mAutoPreampSwitch = mRoot.findViewById(R.id.peq_auto_preamp_switch);
        mPreampSlider = mRoot.findViewById(R.id.peq_preamp_slider);
        mPreampValue = mRoot.findViewById(R.id.peq_preamp_value);

        setupControls();
        renderAll();
    }

    public View getRoot() {
        return mRoot;
    }

    public void resetToFlat() {
        mProfile = ParametricEq.applyBuiltinPreset(mContext, "Flat");
        mPresetName = "Flat";
        mSelectedBand = 0;
        renderAll();
        notifyExternal();
    }

    private void setupControls() {
        mRoot.findViewById(R.id.peq_enabled_row).setOnClickListener(v -> mEnabledSwitch.toggle());
        mEnabledSwitch.setOnCheckedChangeListener((btn, on) -> {
            if (mBinding) return;
            mProfile.bypassed = !on;
            ParametricEq.setBypassed(mContext, mProfile.bypassed);
            renderAll();
            notifyExternal();
        });

        mRoot.findViewById(R.id.peq_autoeq_row).setOnClickListener(v ->
                HeadphonePicker.show(mContext, () -> {
                    renderAutoEq();
                    notifyExternal();
                }));

        mRoot.findViewById(R.id.peq_save_preset).setOnClickListener(v -> showSavePresetDialog());
        mRoot.findViewById(R.id.peq_import_apo).setOnClickListener(v -> showImportApoDialog());
        mRoot.findViewById(R.id.peq_export_apo).setOnClickListener(v -> showExportApoDialog());

        mGraph.setListener(new ParametricEqGraphView.Listener() {
            @Override
            public void onBandSelected(int index) {
                mSelectedBand = index;
                renderBandStrip();
                renderInspector();
            }

            @Override
            public void onBandDragged(int index, double freqHz, double gainDb, boolean finished) {
                if (index < 0 || index >= mProfile.bands.size()) return;
                mSelectedBand = index;
                ParametricEq.Band b = mProfile.bands.get(index);
                b.freqHz = freqHz;
                if (b.type.hasGain) {
                    b.gainDb = gainDb;
                }
                if (!b.enabled) {
                    b.enabled = true;
                }
                commitCustomEdit(finished);
            }

            @Override
            public void onBandDoubleTapped(int index) {
                if (index < 0 || index >= mProfile.bands.size()) return;
                mSelectedBand = index;
                ParametricEq.Band b = mProfile.bands.get(index);
                if (b.type.hasGain) {
                    b.gainDb = 0.0;
                } else {
                    b.enabled = !b.enabled;
                }
                commitCustomEdit(true);
            }
        });

        mBandEnabled.setOnCheckedChangeListener((btn, on) -> {
            if (mBinding || mSelectedBand >= mProfile.bands.size()) return;
            mProfile.bands.get(mSelectedBand).enabled = on;
            commitCustomEdit(true);
        });

        mRemoveBand.setOnClickListener(v -> {
            if (mProfile.bands.size() <= 1 || mSelectedBand >= mProfile.bands.size()) return;
            mProfile.bands.remove(mSelectedBand);
            if (mSelectedBand >= mProfile.bands.size()) {
                mSelectedBand = mProfile.bands.size() - 1;
            }
            Haptics.tick(v);
            commitCustomEdit(true);
        });

        mFreqSlider.setMax(FREQ_STEPS);
        mFreqSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser || mBinding || mSelectedBand >= mProfile.bands.size()) return;
                mProfile.bands.get(mSelectedBand).freqHz = progressToFreq(progress);
                commitCustomEdit(false);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { commitCustomEdit(true); }
        });

        mGainSlider.setMax(GAIN_STEPS);
        mGainSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser || mBinding || mSelectedBand >= mProfile.bands.size()) return;
                mProfile.bands.get(mSelectedBand).gainDb = ParametricEq.MIN_GAIN_DB + progress * 0.1;
                commitCustomEdit(false);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { commitCustomEdit(true); }
        });

        mQSlider.setMax(Q_STEPS);
        mQSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser || mBinding || mSelectedBand >= mProfile.bands.size()) return;
                mProfile.bands.get(mSelectedBand).q = progressToQ(progress);
                commitCustomEdit(false);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { commitCustomEdit(true); }
        });

        mRoot.findViewById(R.id.peq_auto_preamp_row).setOnClickListener(v -> mAutoPreampSwitch.toggle());
        mAutoPreampSwitch.setOnCheckedChangeListener((btn, on) -> {
            if (mBinding) return;
            mProfile.autoPreamp = on;
            commitCustomEdit(true);
        });

        mPreampSlider.setMax(PREAMP_STEPS);
        mPreampSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser || mBinding) return;
                mProfile.preampDb = ParametricEq.MIN_PREAMP_DB + progress * 0.5;
                commitCustomEdit(false);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { commitCustomEdit(true); }
        });

        mFreqValue.setOnClickListener(v -> showNumericInputDialog(
                mContext.getString(R.string.peq_frequency) + " (Hz)",
                String.format(Locale.US, "%.1f", mProfile.bands.get(mSelectedBand).freqHz),
                ParametricEq.MIN_FREQ_HZ, ParametricEq.MAX_FREQ_HZ,
                val -> {
                    mProfile.bands.get(mSelectedBand).freqHz = val;
                    commitCustomEdit(true);
                }));

        mGainValue.setOnClickListener(v -> {
            if (mSelectedBand < mProfile.bands.size() && !mProfile.bands.get(mSelectedBand).type.hasGain) return;
            showNumericInputDialog(
                    mContext.getString(R.string.peq_gain) + " (dB)",
                    String.format(Locale.US, "%.1f", mProfile.bands.get(mSelectedBand).gainDb),
                    ParametricEq.MIN_GAIN_DB, ParametricEq.MAX_GAIN_DB,
                    val -> {
                        mProfile.bands.get(mSelectedBand).gainDb = val;
                        commitCustomEdit(true);
                    });
        });

        mQValue.setOnClickListener(v -> showNumericInputDialog(
                mContext.getString(R.string.peq_q_factor),
                String.format(Locale.US, "%.2f", mProfile.bands.get(mSelectedBand).q),
                ParametricEq.MIN_Q, ParametricEq.MAX_Q,
                val -> {
                    mProfile.bands.get(mSelectedBand).q = val;
                    commitCustomEdit(true);
                }));

        mPreampValue.setOnClickListener(v -> showNumericInputDialog(
                mContext.getString(R.string.peq_preamp) + " (dB)",
                String.format(Locale.US, "%.1f", mProfile.preampDb),
                ParametricEq.MIN_PREAMP_DB, ParametricEq.MAX_PREAMP_DB,
                val -> {
                    mProfile.preampDb = val;
                    commitCustomEdit(true);
                }));
    }

    private void commitCustomEdit(boolean refreshPresetChips) {
        mPresetName = "Custom";
        ParametricEq.applyLive(mContext, mProfile, mPresetName);
        if (refreshPresetChips) {
            renderPresets();
            renderBandStrip();
        }
        mGraph.setProfile(mProfile, mSelectedBand);
        renderInspector();
        renderHeadroom();
        notifyExternal();
    }

    private void renderAll() {
        mBinding = true;
        try {
            mEnabledSwitch.setChecked(!mProfile.bypassed);
            mAutoPreampSwitch.setChecked(mProfile.autoPreamp);
        } finally {
            mBinding = false;
        }
        renderAutoEq();
        renderPresets();
        mGraph.setProfile(mProfile, mSelectedBand);
        renderBandStrip();
        renderInspector();
        renderHeadroom();
        updateAudioPathBadge();
    }

    private void updateAudioPathBadge() {
        if (mAudioPathBadge != null) {
            mAudioPathBadge.setText(AudioPathMonitor.badge());
        }
    }

    private void renderAutoEq() {
        String name = HeadphoneEq.name(mContext);
        mAutoEqSummary.setText(name.isEmpty()
                ? mContext.getString(R.string.mobile_settings_autoeq_summary)
                : name);
    }

    private void renderHeadroom() {
        double effDb = ParametricEq.effectivePreampDb(mProfile, 48_000);
        mBinding = true;
        try {
            mPreampSlider.setProgress((int) Math.round((mProfile.preampDb - ParametricEq.MIN_PREAMP_DB) / 0.5));
            mPreampValue.setText(String.format(Locale.US, "%+.1f dB", mProfile.preampDb));
        } finally {
            mBinding = false;
        }
        if (mProfile.bypassed) {
            mStatusLine.setText(mContext.getString(R.string.mobile_settings_off));
        } else if (mProfile.autoPreamp && Math.abs(effDb - mProfile.preampDb) > 0.05) {
            mStatusLine.setText(String.format(Locale.US, "%s • Auto-preamp %+.1f dB",
                    mPresetName, effDb - mProfile.preampDb));
        } else {
            mStatusLine.setText(String.format(Locale.US, "%s • %d bands",
                    mPresetName, mProfile.bands.size()));
        }
    }

    private void renderPresets() {
        mPresetsRow.removeAllViews();
        for (String name : ParametricEq.BUILTIN_PRESET_NAMES) {
            addPresetChip(name, false);
        }
        for (ParametricEq.CustomPreset cp : ParametricEq.customPresets(mContext)) {
            addPresetChip(cp.name, true);
        }
    }

    private void addPresetChip(String label, boolean isCustom) {
        TextView chip = makePillChip(label, label.equals(mPresetName), mPresetsRow);
        chip.setOnClickListener(v -> {
            if (isCustom && label.equals(mPresetName)) {
                showManageCustomPresetDialog(label);
                return;
            }
            if (isCustom) {
                for (ParametricEq.CustomPreset cp : ParametricEq.customPresets(mContext)) {
                    if (cp.name.equals(label)) {
                        mProfile = cp.profile.copy();
                        mProfile.bypassed = false;
                        mPresetName = cp.name;
                        ParametricEq.applyLive(mContext, mProfile, mPresetName);
                        break;
                    }
                }
            } else {
                mProfile = ParametricEq.applyBuiltinPreset(mContext, label);
                mPresetName = label;
            }
            mSelectedBand = 0;
            Haptics.click(v);
            renderAll();
            notifyExternal();
        });
        if (isCustom) {
            chip.setOnLongClickListener(v -> {
                showManageCustomPresetDialog(label);
                return true;
            });
        }
        mPresetsRow.addView(chip);
    }

    private void renderBandStrip() {
        mBandStrip.removeAllViews();
        TextView addBtn = makePillChip("+ " + mContext.getString(R.string.peq_add_band), false, mBandStrip);
        addBtn.setEnabled(mProfile.bands.size() < ParametricEq.MAX_BANDS);
        addBtn.setAlpha(addBtn.isEnabled() ? 1f : 0.4f);
        addBtn.setOnClickListener(v -> {
            addNewBand();
            Haptics.tick(v);
        });
        mBandStrip.addView(addBtn);

        for (int i = 0; i < mProfile.bands.size(); i++) {
            final int idx = i;
            ParametricEq.Band b = mProfile.bands.get(i);
            String label = (i + 1) + " • " + shortFreq(b.freqHz);
            TextView pill = makePillChip(label, i == mSelectedBand, mBandStrip);
            if (!b.enabled && i != mSelectedBand) {
                pill.setAlpha(0.45f);
            }
            pill.setOnClickListener(v -> {
                mSelectedBand = idx;
                Haptics.tick(v);
                mGraph.setProfile(mProfile, mSelectedBand);
                renderBandStrip();
                renderInspector();
            });
            mBandStrip.addView(pill);
        }
    }

    private void renderInspector() {
        if (mProfile.bands.isEmpty()) return;
        if (mSelectedBand >= mProfile.bands.size()) {
            mSelectedBand = mProfile.bands.size() - 1;
        }
        ParametricEq.Band band = mProfile.bands.get(mSelectedBand);
        mBinding = true;
        try {
            mSelectedTitle.setText(String.format(Locale.US, "Band %d • %s",
                    mSelectedBand + 1, band.type.displayName));
            mBandEnabled.setChecked(band.enabled);
            mRemoveBand.setEnabled(mProfile.bands.size() > 1);
            mRemoveBand.setAlpha(mProfile.bands.size() > 1 ? 1f : 0.4f);

            mFreqSlider.setProgress(freqToProgress(band.freqHz));
            mFreqValue.setText(fullFreq(band.freqHz));

            mGainSlider.setEnabled(band.type.hasGain);
            mGainSlider.setAlpha(band.type.hasGain ? 1f : 0.35f);
            mGainValue.setAlpha(band.type.hasGain ? 1f : 0.35f);
            mGainSlider.setProgress((int) Math.round((band.gainDb - ParametricEq.MIN_GAIN_DB) / 0.1));
            mGainValue.setText(band.type.hasGain
                    ? String.format(Locale.US, "%+.1f dB", band.gainDb)
                    : "—");

            mQSlider.setProgress(qToProgress(band.q));
            mQValue.setText(String.format(Locale.US, "%.2f", band.q));
        } finally {
            mBinding = false;
        }

        mFilterTypes.removeAllViews();
        for (ParametricEq.FilterType ft : ParametricEq.FilterType.values()) {
            TextView chip = makePillChip(ft.displayName, ft == band.type, mFilterTypes);
            chip.setOnClickListener(v -> {
                band.type = ft;
                Haptics.tick(v);
                commitCustomEdit(true);
            });
            mFilterTypes.addView(chip);
        }
    }

    private void addNewBand() {
        if (mProfile.bands.size() >= ParametricEq.MAX_BANDS) return;
        List<Double> sorted = new ArrayList<>(mProfile.bands.size());
        for (ParametricEq.Band b : mProfile.bands) sorted.add(b.freqHz);
        Collections.sort(sorted);

        double bestFreq = 1000.0;
        double maxGap = -1.0;
        for (int i = 1; i < sorted.size(); i++) {
            double ratio = Math.log(sorted.get(i) / sorted.get(i - 1));
            if (ratio > maxGap) {
                maxGap = ratio;
                bestFreq = Math.sqrt(sorted.get(i - 1) * sorted.get(i));
            }
        }
        mProfile.bands.add(new ParametricEq.Band(true, ParametricEq.FilterType.PEAKING, bestFreq, 0.0, 1.41));
        mSelectedBand = mProfile.bands.size() - 1;
        commitCustomEdit(true);
    }

    private TextView makePillChip(String label, boolean selected, ViewGroup parent) {
        TextView chip = (TextView) mInflater.inflate(R.layout.mobile_search_chip, parent, false);
        float dp = mContext.getResources().getDisplayMetrics().density;
        ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) chip.getLayoutParams();
        lp.setMarginEnd(Math.round(8 * dp));
        chip.setElevation(0f);
        chip.setText(label);
        chip.setSelected(selected);
        if (selected) {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(18 * dp);
            bg.setColor(GlassDrawable.pickedPill(mContext));
            chip.setBackground(bg);
            chip.setTextColor(GlassDrawable.pickedInk(mContext));
        } else {
            GlassDrawable.applyPage(chip, null, 0);
            chip.setTextColor(GlassDrawable.pageInk(mContext));
        }
        return chip;
    }

    // -------------------------------------------------------------------------
    // Dialogs: Numeric Precision Entry, Custom Presets CRUD, EqualizerAPO Import/Export
    // -------------------------------------------------------------------------

    private interface DoubleConsumer {
        void accept(double value);
    }

    private void showNumericInputDialog(String title, String initial, double min, double max, DoubleConsumer onAccept) {
        EditText input = new EditText(mContext);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED);
        input.setText(initial);
        input.selectAll();
        int pad = Math.round(20 * mContext.getResources().getDisplayMetrics().density);
        LinearLayout wrap = new LinearLayout(mContext);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new MaterialAlertDialogBuilder(mContext, R.style.MobileAlertDialog)
                .setTitle(title)
                .setView(wrap)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    try {
                        double val = Double.parseDouble(input.getText().toString().trim().replace(',', '.'));
                        if (Double.isFinite(val)) {
                            onAccept.accept(Math.max(min, Math.min(max, val)));
                        }
                    } catch (NumberFormatException ignored) {
                    }
                })
                .show();
    }

    private void showSavePresetDialog() {
        EditText input = new EditText(mContext);
        input.setHint(R.string.peq_preset_name_hint);
        if (!"Custom".equals(mPresetName) && !ParametricEq.BUILTIN_PRESET_NAMES.contains(mPresetName)) {
            input.setText(mPresetName);
            input.selectAll();
        }
        int pad = Math.round(20 * mContext.getResources().getDisplayMetrics().density);
        LinearLayout wrap = new LinearLayout(mContext);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new MaterialAlertDialogBuilder(mContext, R.style.MobileAlertDialog)
                .setTitle(R.string.peq_save_preset)
                .setView(wrap)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!name.isEmpty()) {
                        mPresetName = name;
                        ParametricEq.saveCustomPreset(mContext, name, mProfile);
                        renderAll();
                        notifyExternal();
                        Toast.makeText(mContext, mContext.getString(R.string.peq_saved_preset, name), Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    private void showManageCustomPresetDialog(String presetName) {
        String[] actions = {
                mContext.getString(R.string.peq_rename_preset),
                mContext.getString(R.string.peq_delete_preset)
        };
        new MaterialAlertDialogBuilder(mContext, R.style.MobileAlertDialog)
                .setTitle(presetName)
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        EditText input = new EditText(mContext);
                        input.setText(presetName);
                        input.selectAll();
                        int pad = Math.round(20 * mContext.getResources().getDisplayMetrics().density);
                        LinearLayout wrap = new LinearLayout(mContext);
                        wrap.setPadding(pad, pad / 2, pad, 0);
                        wrap.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                        new MaterialAlertDialogBuilder(mContext, R.style.MobileAlertDialog)
                                .setTitle(R.string.peq_rename_preset)
                                .setView(wrap)
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(android.R.string.ok, (d2, w2) -> {
                                    String next = input.getText().toString().trim();
                                    if (!next.isEmpty()) {
                                        ParametricEq.renameCustomPreset(mContext, presetName, next);
                                        if (presetName.equals(mPresetName)) mPresetName = next;
                                        renderAll();
                                        notifyExternal();
                                    }
                                })
                                .show();
                    } else {
                        ParametricEq.deleteCustomPreset(mContext, presetName);
                        mPresetName = ParametricEq.activePresetName(mContext);
                        renderAll();
                        notifyExternal();
                    }
                })
                .show();
    }

    private void showImportApoDialog() {
        EditText input = new EditText(mContext);
        input.setMinLines(6);
        input.setMaxLines(12);
        input.setHint("Preamp: -4.0 dB\nFilter 1: ON PK Fc 100 Hz Gain 4.0 dB Q 1.2");
        CharSequence clip = readClipboardText();
        if (clip != null && (clip.toString().contains("Filter") || clip.toString().contains("Preamp"))) {
            input.setText(clip);
        }
        int pad = Math.round(20 * mContext.getResources().getDisplayMetrics().density);
        LinearLayout wrap = new LinearLayout(mContext);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(mContext, R.style.MobileAlertDialog)
                .setTitle(R.string.peq_import_apo)
                .setView(wrap)
                .setNeutralButton(R.string.peq_paste_clipboard, null)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    ParametricEq.Profile parsed = ParametricEq.parseApo(input.getText().toString());
                    if (parsed == null) {
                        Toast.makeText(mContext, R.string.peq_import_invalid, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    mProfile = parsed;
                    mPresetName = "APO Import";
                    mSelectedBand = 0;
                    ParametricEq.applyLive(mContext, mProfile, mPresetName);
                    renderAll();
                    notifyExternal();
                    Toast.makeText(mContext,
                            mContext.getString(R.string.peq_import_applied, parsed.bands.size()),
                            Toast.LENGTH_SHORT).show();
                })
                .create();
        dialog.show();
        android.widget.Button pasteBtn = dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL);
        if (pasteBtn != null) {
            pasteBtn.setOnClickListener(v -> {
                CharSequence pasted = readClipboardText();
                if (pasted != null) {
                    input.setText(pasted);
                    input.setSelection(input.getText().length());
                }
            });
        }
    }

    private void showExportApoDialog() {
        String exported = ParametricEq.exportApo(mProfile);
        EditText preview = new EditText(mContext);
        preview.setMinLines(6);
        preview.setMaxLines(12);
        preview.setText(exported);
        preview.setKeyListener(null);
        int pad = Math.round(20 * mContext.getResources().getDisplayMetrics().density);
        LinearLayout wrap = new LinearLayout(mContext);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(preview, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new MaterialAlertDialogBuilder(mContext, R.style.MobileAlertDialog)
                .setTitle(R.string.peq_export_apo)
                .setView(wrap)
                .setNeutralButton(R.string.peq_copy, (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) mContext.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("EqualizerAPO Parametric EQ", exported));
                        Toast.makeText(mContext, R.string.peq_copied, Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(R.string.peq_share, (d, w) -> {
                    Intent send = new Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, "MeeTube_EQ_" + mPresetName + ".txt")
                            .putExtra(Intent.EXTRA_TEXT, exported);
                    mContext.startActivity(Intent.createChooser(send, mContext.getString(R.string.peq_export_apo)));
                })
                .setPositiveButton(R.string.peq_save_file, (d, w) -> saveApoToDownloads(exported))
                .show();
    }

    private void saveApoToDownloads(String content) {
        String cleanPreset = mPresetName.replaceAll("[^a-zA-Z0-9._-]+", "_");
        String fileName = "MeeTube_EQ_" + (cleanPreset.isEmpty() ? "Custom" : cleanPreset) + ".txt";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = mContext.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri != null) {
                try (OutputStream out = mContext.getContentResolver().openOutputStream(uri)) {
                    if (out != null) {
                        out.write(content.getBytes(StandardCharsets.UTF_8));
                        Toast.makeText(mContext, mContext.getString(R.string.peq_exported_saved, fileName), Toast.LENGTH_SHORT).show();
                        return;
                    }
                } catch (IOException ignored) {
                }
            }
        }
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, fileName)
                .putExtra(Intent.EXTRA_TEXT, content);
        mContext.startActivity(Intent.createChooser(send, fileName));
    }

    @Nullable
    private CharSequence readClipboardText() {
        ClipboardManager cm = (ClipboardManager) mContext.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) {
            return null;
        }
        return cm.getPrimaryClip().getItemAt(0).coerceToText(mContext);
    }

    // -------------------------------------------------------------------------
    // Math & formatting helpers
    // -------------------------------------------------------------------------

    private static int freqToProgress(double freqHz) {
        double norm = Math.log(Math.max(ParametricEq.MIN_FREQ_HZ, freqHz) / ParametricEq.MIN_FREQ_HZ)
                / Math.log(ParametricEq.MAX_FREQ_HZ / ParametricEq.MIN_FREQ_HZ);
        return (int) Math.max(0, Math.min(FREQ_STEPS, Math.round(norm * FREQ_STEPS)));
    }

    private static double progressToFreq(int progress) {
        double norm = Math.max(0.0, Math.min(1.0, progress / (double) FREQ_STEPS));
        return ParametricEq.MIN_FREQ_HZ * Math.pow(ParametricEq.MAX_FREQ_HZ / ParametricEq.MIN_FREQ_HZ, norm);
    }

    private static int qToProgress(double q) {
        double norm = Math.log(Math.max(ParametricEq.MIN_Q, q) / ParametricEq.MIN_Q)
                / Math.log(ParametricEq.MAX_Q / ParametricEq.MIN_Q);
        return (int) Math.max(0, Math.min(Q_STEPS, Math.round(norm * Q_STEPS)));
    }

    private static double progressToQ(int progress) {
        double norm = Math.max(0.0, Math.min(1.0, progress / (double) Q_STEPS));
        return ParametricEq.MIN_Q * Math.pow(ParametricEq.MAX_Q / ParametricEq.MIN_Q, norm);
    }

    private static String shortFreq(double hz) {
        if (hz >= 1000.0) {
            double k = hz / 1000.0;
            return k >= 10.0 ? String.format(Locale.US, "%.0fk", k) : String.format(Locale.US, "%.1fk", k);
        }
        return String.format(Locale.US, "%.0f", hz);
    }

    private static String fullFreq(double hz) {
        if (hz >= 1000.0) {
            return String.format(Locale.US, "%.2f kHz", hz / 1000.0);
        }
        return String.format(Locale.US, "%.0f Hz", hz);
    }

    private void notifyExternal() {
        if (mOnStateChanged != null) {
            mOnStateChanged.run();
        }
    }
}
