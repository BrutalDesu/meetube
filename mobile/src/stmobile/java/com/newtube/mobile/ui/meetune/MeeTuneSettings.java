package com.newtube.mobile.ui.meetune;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.RectF;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.audiofx.AudioEffect;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.dynamicanimation.animation.FloatValueHolder;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.newtube.mobile.ui.common.AccentCard;
import com.newtube.mobile.ui.common.GlassChipTrack;
import com.newtube.mobile.ui.common.GlassSlider;
import com.newtube.mobile.ui.common.Haptics;
import com.newtube.mobile.ui.settings.Tiles;
import com.newtube.mobile.ui.common.MobileSnackbar;
import com.newtube.mobile.ui.common.Motion;
import com.newtube.mobile.ui.common.NavLens;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * MEETUNE: MeeTune's settings and its Equalizer ({@link MeeTuneEq}), as pages of MeeTune's own screen,
 * drawn in MeeTube's settings look: the same row, header and note layouts on the same glass cards.
 * A page is one view that builds itself again when a value changes what it shows.
 */
final class MeeTuneSettings {
    static final int SETTINGS = 1;
    static final int EQUALIZER = 2;
    static final int CUSTOMIZE = 3;
    // The top page's sections, each its own page like MeeTube's settings.
    static final int SOUND = 4;
    static final int STREAMING = 6;
    static final int CANVAS = 7;
    static final int HISTORY = 8;
    static final int LIBRARY = 9;
    static final int DOWNLOADS = 10;
    static final int CAR = 11;
    static final int ADD_ONS = 12;
    static final int WIDGETS = 13;

    interface Host {
        /** Pushes the page {@code which}. */
        void open(int which);
    }

    private final Activity mActivity;
    private final Host mHost;
    private final int mWhich;
    private final LayoutInflater mInflater;
    private final LinearLayout mRoot;

    private MeeTuneSettings(Activity activity, int which, Host host) {
        mActivity = activity;
        mWhich = which;
        mHost = host;
        mInflater = LayoutInflater.from(activity);
        mRoot = new LinearLayout(activity);
        mRoot.setOrientation(LinearLayout.VERTICAL);
        mRoot.setPadding(0, 0, 0, dp(24));
    }

    static View page(Activity activity, int which, Host host) {
        MeeTuneSettings page = new MeeTuneSettings(activity, which, host);
        page.build();
        return page.mRoot;
    }

    static String title(Context context, int which) {
        switch (which) {
            case EQUALIZER: return context.getString(R.string.meetune_eq);
            case CUSTOMIZE: return context.getString(R.string.meetune_set_customize);
            case SOUND: return context.getString(R.string.meetune_set_sound_playback);
            case STREAMING: return context.getString(R.string.meetune_set_stream);
            case CANVAS: return context.getString(R.string.meetune_set_canvas);
            case HISTORY: return context.getString(R.string.meetune_history);
            case LIBRARY: return context.getString(R.string.meetune_set_library);
            case DOWNLOADS: return context.getString(R.string.header_downloads);
            case CAR: return context.getString(R.string.meetune_set_car);
            case ADD_ONS: return context.getString(R.string.meetune_set_addons);
            case WIDGETS: return context.getString(R.string.meetune_set_widgets);
            default: return context.getString(R.string.meetune_settings);
        }
    }

    void rebuild() {
        mRoot.removeAllViews();
        build();
    }

    private void build() {
        switch (mWhich) {
            case EQUALIZER: equalizer(); break;
            case CUSTOMIZE: customize(); break;
            case SOUND: sound(); break;
            case STREAMING: streaming(); break;
            case CANVAS: canvas(); break;
            case HISTORY: history(); break;
            case LIBRARY: library(); break;
            case DOWNLOADS: downloads(); break;
            case CAR: car(); break;
            case ADD_ONS: addOns(); break;
            case WIDGETS: widgets(); break;
            default: settings(); break;
        }
    }

    // ------------------------------------------------------------------------------ pages

    /** The top page, like MeeTube's: a row per section (names only), each opening its own page. */
    private void settings() {
        // Accounts live in Home's corner menu.
        header(R.string.mobile_settings_group_app);
        LinearLayout card = card();
        section(card, R.drawable.ic_settings_customize, CUSTOMIZE);
        section(card, R.drawable.ic_meetune_history, HISTORY);
        if (mActivity instanceof MeeTuneActivity) section(card, R.drawable.ic_settings_backup, LIBRARY);
        section(card, R.drawable.ic_nav_downloads_outline, DOWNLOADS);
        section(card, R.drawable.ic_settings_customize, WIDGETS);

        header(R.string.meetune_set_group_music);
        card = card();
        section(card, R.drawable.ic_settings_audio, SOUND);
        section(card, R.drawable.ic_settings_quality, STREAMING);
        section(card, R.drawable.ic_meetune_video, CANVAS);

        header(R.string.mobile_settings_group_other);
        card = card();
        section(card, R.drawable.ic_mobile_car, CAR);
        section(card, R.drawable.ic_meetune_addon, ADD_ONS);

        // The way back to MeeTube, as MeeTube's settings end with "MeeTune →".
        mRoot.addView(MeeTune.switchLink(mActivity, getString(R.string.meetune_link_meetube),
                v -> MeeTune.leave(mActivity)));
    }

    /**
     * MEETUNE(widgets): how see-through MeeTune's widgets are, on the real pill over a wallpaper-like
     * backdrop that follows the slider; saved (and the placed widgets redrawn) on release.
     */
    private void widgets() {
        header(R.string.mobile_settings_widget_glass);
        LinearLayout card = card();
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        TextView value = text(17, R.color.mobile_color_on_surface_secondary);
        card.addView(value);
        android.widget.FrameLayout preview = new android.widget.FrameLayout(mActivity);
        android.graphics.drawable.GradientDrawable wallpaper = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                new int[] {0xFF0B2A5B, 0xFF2F6FB5, 0xFF8FC3E8, 0xFFE07A5F});
        wallpaper.setCornerRadius(dp(20));
        preview.setBackground(wallpaper);
        preview.setClipToOutline(true);
        preview.setPadding(dp(14), dp(14), dp(14), dp(14));
        View pill = mInflater.inflate(R.layout.widget_meetune_pill, preview, false);
        org.json.JSONObject saved = MeeTune.resumeState(mActivity);
        ((TextView) pill.findViewById(R.id.mt_widget_title)).setText(saved != null ? saved.optString("t")
                : getString(R.string.meetune_name));
        ((android.widget.ImageView) pill.findViewById(R.id.mt_widget_art)).setImageResource(R.drawable.bg_meetune_widget_art);
        ((android.widget.ImageView) pill.findViewById(R.id.mt_widget_shuffle)).setColorFilter(
                androidx.core.content.ContextCompat.getColor(mActivity, MeeTune.shuffle(mActivity)
                        ? R.color.mobile_color_link : R.color.mobile_color_on_surface));
        android.widget.ImageView glass = pill.findViewById(R.id.mt_widget_glass);
        preview.addView(pill, new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)));
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        previewParams.topMargin = dp(8);
        card.addView(preview, previewParams);
        GlassSlider slider = new GlassSlider(mActivity);
        slider.setMax(100);
        slider.setProgress(MeeTuneWidget.glass(mActivity));
        slider.setContentDescription(getString(R.string.mobile_settings_widget_glass));
        LinearLayout.LayoutParams sliderParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        sliderParams.topMargin = dp(6);
        card.addView(slider, sliderParams);
        // Shown as transparency: 100% solid reads 0%.
        Runnable show = () -> {
            value.setText(String.format(Locale.US, "%d%%", 100 - slider.getProgress()));
            glass.setImageAlpha(Math.round(slider.getProgress() * 2.55f));
        };
        show.run();
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                if (progress % 5 == 0) Haptics.tick(s);
                show.run();
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                MeeTuneWidget.setGlass(mActivity, s.getProgress());
            }
        });
        note(R.string.meetune_widgets_note);
    }

    private void section(LinearLayout card, int icon, int which) {
        if (card.getChildCount() > 0) card.addView(divider());
        row(card, icon, title(mActivity, which), null, null, true, v -> mHost.open(which));
    }

    /** Sound, then Playback (crossfade, Automix, volume), then Karaoke when the phone can run it. */
    private void sound() {
        header(R.string.meetune_eq_sound);
        LinearLayout card = card();
        row(card, R.drawable.ic_player_equalizer, getString(R.string.meetune_eq), summary(), null, true,
                v -> mHost.open(EQUALIZER));
        // MEETUNE(issue #262): Spatial sound, for headphones.
        String[] spatial = {getString(R.string.mobile_menu_off), getString(R.string.meetune_spatial_light),
                getString(R.string.meetune_spatial_strong), getString(R.string.meetune_spatial_cinema),
                getString(R.string.meetune_spatial_wide)};
        String[] spatialNotes = {getString(R.string.meetune_spatial_off_summary), getString(R.string.meetune_spatial_light_summary),
                getString(R.string.meetune_spatial_strong_summary), getString(R.string.meetune_spatial_cinema_summary),
                getString(R.string.meetune_spatial_wide_summary)};
        int spatialLevel = MeeTuneSpatial.level(mActivity);
        card.addView(divider());
        row(card, R.drawable.ic_player_volume_up, getString(R.string.meetune_spatial), spatial[spatialLevel], null, true,
                v -> choose(getString(R.string.meetune_spatial), spatial, spatialNotes, spatialLevel,
                        picked -> MeeTuneSpatial.setLevel(mActivity, picked)));
        // MEETUNE(issue #262): Head tracking, by the phone's own spatial audio (Android 13+).
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            card.addView(divider());
            tip(card, R.drawable.ic_player_headphones, getString(R.string.meetune_head_tracking),
                    getString(MeeTuneSpatial.systemSpatializes(mActivity, 48_000)
                            ? R.string.meetune_head_tracking_summary : R.string.meetune_head_tracking_summary_none),
                    MeeTuneSpatial.headTracking(mActivity), false,
                    v -> MeeTuneSpatial.setHeadTracking(mActivity, !MeeTuneSpatial.headTracking(mActivity)));
        }
        // MeeTube's headphone correction (AutoEq): one pick for both, it already runs on songs.
        card.addView(divider());
        String headphone = com.newtube.mobile.player.HeadphoneEq.name(mActivity);
        if (headphone.isEmpty()) {
            tip(card, R.drawable.ic_player_headphones, getString(R.string.mobile_settings_autoeq),
                    getString(R.string.mobile_settings_autoeq_summary), null, true,
                    v -> com.newtube.mobile.ui.settings.HeadphonePicker.show(mActivity, this::rebuild));
        } else {
            row(card, R.drawable.ic_player_headphones, getString(R.string.mobile_settings_autoeq), headphone, null, true,
                    v -> com.newtube.mobile.ui.settings.HeadphonePicker.show(mActivity, this::rebuild));
        }
        // No Dolby row (like Prism): YouTube Music songs are stereo only, so the phone's own Dolby engine
        // does it, on the session AudioEffects announces. MeeTube's Dolby-track switch stays in its video settings.
        card.addView(divider());
        boolean bitPerfectOn = MeeTuneBitPerfect.isEnabled(mActivity);
        boolean rustEngineSup = com.newtube.mobile.dsp.RustAudioEngine.isEngineSupported();
        View rustRow = tip(card, R.drawable.ic_mobile_tune, getString(R.string.meetune_rust_engine),
                getString(R.string.meetune_rust_engine_summary),
                MeeTune.rustAudioEngine(mActivity) && rustEngineSup && !bitPerfectOn, false,
                v -> {
                    boolean next = !MeeTune.rustAudioEngine(mActivity);
                    MeeTune.setRustAudioEngine(mActivity, next);
                    if (!next) {
                        com.newtube.mobile.dsp.RustAudioEngine.get().stopDirect();
                    }
                    rebuild();
                });
        if (bitPerfectOn || !rustEngineSup) {
            rustRow.setEnabled(false);
            rustRow.setClickable(false);
            rustRow.setAlpha(0.38f);
            rustRow.findViewById(R.id.settings_row_switch).setEnabled(false);
        }
        card.addView(divider());
        View floatRow = tip(card, R.drawable.ic_mobile_tune, getString(R.string.mobile_settings_hires_float),
                getString(R.string.mobile_settings_hires_float_summary),
                com.newtube.mobile.player.AudioPreferences.isFloatOutputEnabled(mActivity) && !bitPerfectOn, false,
                v -> com.newtube.mobile.player.AudioPreferences.setFloatOutputEnabled(mActivity,
                        !com.newtube.mobile.player.AudioPreferences.isFloatOutputEnabled(mActivity)));
        if (bitPerfectOn) {
            floatRow.setEnabled(false);
            floatRow.setClickable(false);
            floatRow.setAlpha(0.38f);
            floatRow.findViewById(R.id.settings_row_switch).setEnabled(false);
        }
        // Connected external USB DAC status (tap to refresh)
        card.addView(divider());
        row(card, R.drawable.ic_player_headphones, getString(R.string.mobile_settings_usb_dac_status),
                MeeTuneBitPerfect.connectedUsbDacSummary(mActivity), null, false, v -> rebuild());
        // Preferred USB DAC mixer (high sample rate with Rust DSP intact) & Bit-perfect USB DAC (Android 14+ only)
        boolean usbMixerSupported = MeeTuneBitPerfect.supported();
        card.addView(divider());
        View prefMixer = tip(card, R.drawable.ic_player_headphones,
                getString(R.string.mobile_settings_usb_preferred_mixer),
                getString(usbMixerSupported ? R.string.mobile_settings_usb_preferred_mixer_summary
                        : R.string.mobile_settings_usb_preferred_mixer_none),
                MeeTuneBitPerfect.isPreferredMixerEnabled(mActivity), false,
                v -> {
                    MeeTuneBitPerfect.setPreferredMixerEnabled(mActivity,
                            !MeeTuneBitPerfect.isPreferredMixerEnabled(mActivity));
                    rebuild();
                });
        if (!usbMixerSupported) {
            prefMixer.setEnabled(false);
            prefMixer.setClickable(false);
            prefMixer.setAlpha(0.38f);
            prefMixer.findViewById(R.id.settings_row_switch).setEnabled(false);
        }
        card.addView(divider());
        boolean bitPerfect = MeeTuneBitPerfect.supported();
        View usb = tip(card, R.drawable.ic_player_headphones, getString(R.string.meetune_bit_perfect),
                getString(bitPerfect ? R.string.meetune_bit_perfect_summary : R.string.meetune_bit_perfect_summary_none),
                bitPerfectOn, false,
                v -> {
                    if (MeeTuneBitPerfect.isEnabled(mActivity)) {
                        MeeTuneBitPerfect.setEnabled(mActivity, false);
                        rebuild();
                    } else {
                        CompoundButton sw = v.findViewById(R.id.settings_row_switch);
                        if (sw != null) sw.setChecked(false);
                        MeeTuneBitPerfect.confirmBitPerfect(mActivity, this::rebuild);
                    }
                });
        if (!bitPerfect) {
            usb.setEnabled(false);
            usb.setClickable(false);
            usb.setAlpha(0.38f);
            usb.findViewById(R.id.settings_row_switch).setEnabled(false);
        }
        // Loudness: songs levelled by YouTube's value, or left as recorded. Applies from the next song.
        card.addView(divider());
        tip(card, R.drawable.ic_player_volume_up, getString(R.string.meetune_loudness),
                getString(R.string.meetune_loudness_summary), MeeTune.loudness(mActivity), false,
                v -> MeeTune.setLoudness(mActivity, !MeeTune.loudness(mActivity)));

        // Audiophile Rust DSP Stages & Per-Device Auto-Profiles (Step 3)
        LinearLayout audiophileCard = card();
        String[] bs2bLabels = {
                getString(R.string.meetune_bs2b_off),
                getString(R.string.meetune_bs2b_chumoy),
                getString(R.string.meetune_bs2b_meier)
        };
        String[] bs2bNotes = {
                getString(R.string.meetune_bs2b_off_summary),
                getString(R.string.meetune_bs2b_chumoy_summary),
                getString(R.string.meetune_bs2b_meier_summary)
        };
        int curBs2b = MeeTune.bs2bMode(mActivity);
        row(audiophileCard, R.drawable.ic_player_headphones, getString(R.string.meetune_bs2b),
                bs2bLabels[curBs2b], null, true,
                v -> choose(getString(R.string.meetune_bs2b), bs2bLabels, bs2bNotes, curBs2b, picked -> {
                    MeeTune.setBs2bMode(mActivity, picked);
                    rebuild();
                }));

        audiophileCard.addView(divider());
        tip(audiophileCard, R.drawable.ic_player_volume_up, getString(R.string.meetune_lufs_norm),
                getString(R.string.meetune_lufs_norm_summary), MeeTune.lufsEnabled(mActivity), false,
                v -> {
                    MeeTune.setLufsEnabled(mActivity, !MeeTune.lufsEnabled(mActivity));
                    rebuild();
                });
        if (MeeTune.lufsEnabled(mActivity)) {
            audiophileCard.addView(divider());
            String[] lufsLevels = {"-14 LUFS", "-16 LUFS", "-18 LUFS"};
            float[] lufsVals = {-14.0f, -16.0f, -18.0f};
            float curLufs = MeeTune.lufsTarget(mActivity);
            int curIdx = Math.abs(curLufs + 14f) < 1f ? 0 : (Math.abs(curLufs + 18f) < 1f ? 2 : 1);
            row(audiophileCard, R.drawable.ic_mobile_tune, getString(R.string.meetune_lufs_target),
                    lufsLevels[curIdx], null, true,
                    v -> choose(getString(R.string.meetune_lufs_target), lufsLevels, null, curIdx, picked -> {
                        MeeTune.setLufsTarget(mActivity, lufsVals[picked]);
                        rebuild();
                    }));
        }

        // Partitioned FFT Impulse Response Convolver (.wav)
        audiophileCard.addView(divider());
        String irName = MeeTune.irFileName(mActivity);
        row(audiophileCard, R.drawable.ic_player_equalizer, getString(R.string.meetune_ir_convolver),
                irName.isEmpty() ? getString(R.string.meetune_ir_none)
                        : mActivity.getString(R.string.meetune_ir_loaded, irName),
                null, mActivity instanceof MeeTuneActivity, v -> {
                    if (mActivity instanceof MeeTuneActivity) {
                        ((MeeTuneActivity) mActivity).pickIrWav(this::rebuild);
                    } else {
                        MobileSnackbar.show(mActivity, R.string.meetune_ir_none);
                    }
                });
        if (!irName.isEmpty()) {
            audiophileCard.addView(divider());
            tip(audiophileCard, R.drawable.ic_mobile_tune, getString(R.string.meetune_ir_enabled),
                    getString(R.string.meetune_ir_enabled_summary), MeeTune.irEnabled(mActivity), false,
                    v -> {
                        MeeTune.setIrEnabled(mActivity, !MeeTune.irEnabled(mActivity));
                        rebuild();
                    });
            audiophileCard.addView(divider());
            LinearLayout wetRow = new LinearLayout(mActivity);
            wetRow.setOrientation(LinearLayout.VERTICAL);
            wetRow.setPadding(dp(20), dp(10), dp(20), dp(12));
            TextView wetLabel = text(14, R.color.mobile_color_on_surface_secondary);
            wetRow.addView(wetLabel);
            GlassSlider wetSlider = new GlassSlider(mActivity);
            wetSlider.setMax(100);
            int curWet = Math.round(MeeTune.irWetMix(mActivity) * 100f);
            wetSlider.setProgress(curWet);
            wetLabel.setText(getString(R.string.meetune_ir_wet) + ": " + curWet + "%");
            wetSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                    if (!fromUser) return;
                    wetLabel.setText(getString(R.string.meetune_ir_wet) + ": " + progress + "%");
                    MeeTune.setIrWetMix(mActivity, progress / 100f);
                }
                @Override public void onStartTrackingTouch(SeekBar s) { }
                @Override public void onStopTrackingTouch(SeekBar s) { }
            });
            wetRow.addView(wetSlider);
            audiophileCard.addView(wetRow);
            audiophileCard.addView(divider());
            row(audiophileCard, R.drawable.ic_meetune_delete, getString(R.string.meetune_ir_clear),
                    irName, null, false, v -> {
                        MeeTune.clearIrWav(mActivity);
                        rebuild();
                    });
        }

        // Per-Device Auto-Profile Switching
        audiophileCard.addView(divider());
        tip(audiophileCard, R.drawable.ic_player_headphones, getString(R.string.meetune_device_profile),
                getString(R.string.meetune_device_profile_summary),
                com.newtube.mobile.dsp.DeviceAudioProfileManager.isEnabled(mActivity), false,
                v -> {
                    boolean next = !com.newtube.mobile.dsp.DeviceAudioProfileManager.isEnabled(mActivity);
                    com.newtube.mobile.dsp.DeviceAudioProfileManager.setEnabled(mActivity, next);
                    rebuild();
                });
        audiophileCard.addView(divider());
        row(audiophileCard, R.drawable.ic_mobile_tune, getString(R.string.meetune_device_active),
                com.newtube.mobile.dsp.DeviceAudioProfileManager.getActiveDeviceLabel(),
                null, false, v -> rebuild());

        header(R.string.meetune_set_playback);
        LinearLayout playback = card();
        tip(playback, R.drawable.ic_player_volume_up, getString(R.string.meetune_smooth_switch),
                getString(R.string.meetune_smooth_switch_summary), MeeTune.smoothSwitch(mActivity), false,
                v -> MeeTune.setSmoothSwitch(mActivity, !MeeTune.smoothSwitch(mActivity)));
        crossfade();
        karaoke();
    }

    /** A ceiling per network: Wi-Fi, and mobile data (any metered network, a hotspot too). */
    private void streaming() {
        String[] streams = {getString(R.string.meetune_stream_high), getString(R.string.meetune_stream_normal),
                getString(R.string.meetune_stream_low)};
        String[] streamNotes = {getString(R.string.meetune_stream_high_summary),
                getString(R.string.meetune_stream_normal_summary), getString(R.string.meetune_stream_low_summary)};
        LinearLayout card = card();
        int stream = MeeTune.streamQuality(mActivity);
        row(card, R.drawable.ic_mobile_tune, getString(R.string.meetune_stream_wifi), streams[stream], null, true,
                v -> choose(getString(R.string.meetune_set_stream_wifi), streams, streamNotes, stream, picked -> {
                    MeeTune.setStreamQuality(mActivity, picked);
                    com.newtube.mobile.ui.playback.MiniPlayerBridge.applyMusicQuality(); // the playing song too
                }));
        int mobileStream = MeeTune.mobileStreamQuality(mActivity);
        card.addView(divider());
        row(card, R.drawable.ic_mobile_tune, getString(R.string.meetune_stream_mobile), streams[mobileStream], null, true,
                v -> choose(getString(R.string.meetune_set_stream_mobile), streams, streamNotes, mobileStream, picked -> {
                    MeeTune.setMobileStreamQuality(mActivity, picked);
                    com.newtube.mobile.ui.playback.MiniPlayerBridge.applyMusicQuality();
                }));
        note(R.string.meetune_stream_note);
    }

    /** Issue #305: History shared with YouTube Music (both ways) while signed in, or kept on the phone. */
    private void history() {
        LinearLayout card = card();
        tip(card, R.drawable.ic_meetune_history, getString(R.string.meetune_history_sync),
                getString(R.string.meetune_history_sync_summary), MeeTune.historySync(mActivity), false,
                v -> MeeTune.setHistorySync(mActivity, !MeeTune.historySync(mActivity)));
    }

    /** The library on this phone (no account): out to a file and back. */
    private void library() {
        if (!(mActivity instanceof MeeTuneActivity)) return;
        MeeTuneActivity screen = (MeeTuneActivity) mActivity;
        LinearLayout card = card();
        tip(card, R.drawable.ic_meetune_share, getString(R.string.meetune_export),
                getString(R.string.meetune_export_summary), null, true, v -> screen.exportLibrary());
        card.addView(divider());
        tip(card, R.drawable.ic_meetune_download, getString(R.string.meetune_import),
                getString(R.string.meetune_import_summary), null, true, v -> screen.importLibrary());
        card.addView(divider());
        tip(card, R.drawable.ic_menu_folder, getString(R.string.meetune_excluded_folders),
                excludedFoldersSummary(), null, true, v -> pickExcludedFolders(screen));
        note(R.string.meetune_library_note);
    }

    private String excludedFoldersSummary() {
        int n = MeeTuneLocal.excludedFolders(mActivity).size();
        return n == 0
                ? getString(R.string.meetune_excluded_folders_none)
                : mActivity.getResources().getQuantityString(R.plurals.meetune_excluded_folders_count, n, n);
    }

    private void pickExcludedFolders(MeeTuneActivity screen) {
        if (!MeeTuneLocal.allowed(mActivity)) {
            MobileSnackbar.show(mActivity, mActivity.getString(R.string.meetune_excluded_folders_permission));
            return;
        }
        MeeTune.run(mActivity, () -> MeeTuneLocal.folders(mActivity), (folders, error) -> {
            if (folders == null || folders.isEmpty()) {
                MobileSnackbar.show(mActivity, mActivity.getString(R.string.meetune_excluded_folders_empty));
                return;
            }
            Set<String> excluded = new HashSet<>(MeeTuneLocal.excludedFolders(mActivity));
            CharSequence[] labels = new CharSequence[folders.size()];
            boolean[] checked = new boolean[folders.size()];
            for (int i = 0; i < folders.size(); i++) {
                String path = folders.get(i);
                labels[i] = MeeTuneLocal.shortFolderName(path);
                checked[i] = excluded.contains(path);
            }
            new MaterialAlertDialogBuilder(mActivity, R.style.MobileAlertDialog_GlassCheck)
                    .setTitle(R.string.meetune_excluded_folders)
                    .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> {
                        if (isChecked) excluded.add(folders.get(which));
                        else excluded.remove(folders.get(which));
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok, (d, w) -> {
                        MeeTuneLocal.setExcludedFolders(mActivity, excluded);
                        rebuild();
                    })
                    .show();
        });
    }

    /** MeeTube's download folder for music and its download qualities; a song's own default. */
    private void downloads() {
        LinearLayout card = card();
        if (com.newtube.mobile.downloads.DownloadFolder.isSupported()) {
            row(card, R.drawable.ic_watch_download, getString(R.string.mobile_download_folder_audio),
                    com.newtube.mobile.downloads.DownloadFolder.label(mActivity, true).toString(), null, true, v -> {
                        android.app.Dialog dialog = com.newtube.mobile.downloads.DownloadFolder.showOptions(mActivity, true);
                        if (dialog != null) dialog.setOnDismissListener(d -> mRoot.postDelayed(this::rebuild, 300));
                    });
            card.addView(divider());
        }
        // Songs download as sound only: the two AAC qualities YouTube has for a song.
        int[] values = {com.newtube.mobile.downloads.AutoDownload.AUDIO, com.newtube.mobile.downloads.DownloadPicker.AUDIO_LOW};
        String[] qualityLabels = {getString(R.string.meetune_stream_high), getString(R.string.meetune_stream_low)};
        String[] qualityNotes = {getString(R.string.meetune_download_high_summary), getString(R.string.meetune_download_low_summary)};
        int quality = MeeTune.downloadQuality(mActivity) == values[1] ? 1 : 0;
        row(card, R.drawable.ic_mobile_tune, getString(R.string.mobile_settings_download_quality), qualityLabels[quality],
                null, true, v -> choose(getString(R.string.mobile_settings_download_quality), qualityLabels, qualityNotes,
                        quality, picked -> MeeTune.setDownloadQuality(mActivity, values[picked])));
        card.addView(divider());
        tip(card, R.drawable.ic_meetune_lyrics, getString(R.string.meetune_download_lyrics),
                getString(R.string.meetune_download_lyrics_summary), MeeTune.downloadLyrics(mActivity), false,
                v -> MeeTune.setDownloadLyrics(mActivity, !MeeTune.downloadLyrics(mActivity)));
        card.addView(divider());
        int addonCached = com.newtube.mobile.addons.AddonOfflineCache.cachedCount(mActivity);
        double addonMb = com.newtube.mobile.addons.AddonOfflineCache.totalBytes(mActivity) / (1024.0 * 1024.0);
        row(card, R.drawable.ic_meetune_addon, getString(R.string.meetune_addon_offline_cache),
                addonCached == 0 ? getString(R.string.meetune_addon_offline_cache_empty)
                        : mActivity.getString(R.string.meetune_addon_offline_cache_summary, addonCached, addonMb),
                null, true, v -> mHost.open(ADD_ONS));
        note(R.string.meetune_downloads_note);
    }

    /** Android Auto's own settings; where it's only the system stub (not set up), its Play Store page. */
    private void openAndroidAuto() {
        String aa = "com.google.android.projection.gearhead";
        Intent[] tries = {
                new Intent(Intent.ACTION_APPLICATION_PREFERENCES).setPackage(aa),
                new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=" + aa)),
                new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/apps/details?id=" + aa))};
        for (Intent intent : tries) {
            try {
                mActivity.startActivity(intent);
                return;
            } catch (android.content.ActivityNotFoundException ignored) {
            }
        }
    }

    /** MEETUBE(android auto, issue #253): how MeeTune plays in the car. */
    private void car() {
        // Sideloaded apps only show in Android Auto once its developer setting "Unknown sources" is on.
        tip(card(), R.drawable.ic_mobile_car, getString(R.string.meetune_car_show),
                getString(R.string.meetune_car_show_summary), null, true, v -> openAndroidAuto());
        LinearLayout card = card();
        tip(card, R.drawable.ic_meetune_autoplay, getString(R.string.meetune_car_autoplay),
                getString(R.string.meetune_car_autoplay_summary), CarMusic.autoplay(mActivity), false,
                v -> CarMusic.setAutoplay(mActivity, !CarMusic.autoplay(mActivity)));
        card.addView(divider());
        tip(card, R.drawable.ic_meetune_lyrics, getString(R.string.meetune_car_lyrics),
                getString(R.string.meetune_car_lyrics_summary), CarMusic.lyrics(mActivity), false,
                v -> CarMusic.setLyrics(mActivity, !CarMusic.lyrics(mActivity)));
        note(R.string.meetune_car_note);
    }

    /** The player's canvas: its sources, and when music-video loops may be fetched (Spotify's is an add-on). */
    private void canvas() {
        LinearLayout card = card();
        tip(card, R.drawable.ic_meetune_album, getString(R.string.meetune_canvas_covers),
                getString(R.string.meetune_canvas_covers_summary), MeeTuneCanvas.covers(mActivity), false,
                v -> MeeTuneCanvas.setCovers(mActivity, !MeeTuneCanvas.covers(mActivity)));
        card.addView(divider());
        boolean loops = MeeTuneCanvas.videoLoops(mActivity);
        tip(card, R.drawable.ic_meetune_video, getString(R.string.meetune_canvas_video),
                getString(R.string.meetune_canvas_video_summary), loops, false, v -> {
                    MeeTuneCanvas.setVideoLoops(mActivity, !loops);
                    rebuild(); // its two rows below come and go with it
                });
        if (loops) {
            card.addView(divider());
            tip(card, R.drawable.ic_mobile_tune, getString(R.string.meetune_canvas_mobile),
                    getString(R.string.meetune_canvas_mobile_summary), MeeTuneCanvas.loopsOnMobile(mActivity), false,
                    v -> MeeTuneCanvas.setLoopsOnMobile(mActivity, !MeeTuneCanvas.loopsOnMobile(mActivity)));
            card.addView(divider());
            tip(card, R.drawable.ic_mobile_tune, getString(R.string.meetune_canvas_light),
                    getString(R.string.meetune_canvas_light_summary), MeeTuneCanvas.lighter(mActivity), false,
                    v -> MeeTuneCanvas.setLighter(mActivity, !MeeTuneCanvas.lighter(mActivity)));
        }
        card.addView(divider());
        String[] strengths = {getString(R.string.meetune_pulse_soft), getString(R.string.meetune_pulse_medium),
                getString(R.string.meetune_pulse_strong)};
        int strength = MeeTune.pulseStrength(mActivity);
        row(card, R.drawable.ic_meetune_pulse, getString(R.string.meetune_pulse_strength), strengths[strength], null, true,
                v -> choose(getString(R.string.meetune_pulse_strength), strengths, null, strength,
                        picked -> MeeTune.setPulseStrength(mActivity, picked)));
        card.addView(divider());
        String[] speeds = {getString(R.string.meetune_ambient_instant), getString(R.string.meetune_ambient_fast),
                getString(R.string.meetune_ambient_normal), getString(R.string.meetune_ambient_slow)};
        int speed = MeeTune.ambientSpeed(mActivity);
        row(card, R.drawable.ic_meetune_ambient, getString(R.string.meetune_ambient_speed), speeds[speed], null, true,
                v -> choose(getString(R.string.meetune_ambient_speed), speeds, null, speed,
                        picked -> MeeTune.setAmbientSpeed(mActivity, picked)));
        note(R.string.meetune_canvas_note);
    }

    /** Optional services and downloads for MeeTune. */
    private void addOns() {
        AddonSettingsUi.render(this, mActivity);
        header(R.string.meetune_set_addons);
        LinearLayout card = card();
        boolean signedIn = MeeTuneSpotify.signedIn();
        row(card, R.drawable.ic_meetune_addon, getString(R.string.meetune_spotify),
                getString(signedIn ? R.string.meetune_spotify_linked : R.string.meetune_spotify_not_linked), null, !signedIn, v -> {
                    if (signedIn) {
                        MeeTuneSpotify.signOut();
                        MeeTuneCanvas.setSpotifyFirst(mActivity, false);
                        rebuild();
                    } else {
                        MeeTuneSpotify.signIn(mActivity, this::rebuild);
                    }
                });
        card.addView(divider());
        boolean spotifyOn = MeeTuneCanvas.spotifyFirst(mActivity) && signedIn;
        tip(card, R.drawable.ic_meetune_video, getString(R.string.meetune_canvas_spotify),
                getString(R.string.meetune_canvas_spotify_summary), spotifyOn, false, v -> {
                    if (spotifyOn) {
                        MeeTuneCanvas.setSpotifyFirst(mActivity, false);
                    } else if (signedIn) {
                        MeeTuneCanvas.setSpotifyFirst(mActivity, true);
                    } else { // on once signed in; backed out of, the switch goes back off
                        MeeTuneSpotify.signIn(mActivity, () -> {
                            MeeTuneCanvas.setSpotifyFirst(mActivity, MeeTuneSpotify.signedIn());
                            rebuild();
                        });
                    }
                });
        card.addView(divider());
        tip(card, R.drawable.ic_player_queue, getString(R.string.meetune_spotify_import),
                getString(R.string.meetune_spotify_import_summary), null, true, v -> MeeTuneLibrary.importSpotify(mActivity));
        card.addView(divider());
        // MEETUNE(discord): the same Settings page as MeeTube's; songs show as "Listening to MeeTune".
        tip(card, R.drawable.ic_meetune_addon, getString(R.string.discord_status), getString(R.string.discord_show_music_summary),
                null, true, v -> mActivity.startActivity(com.newtube.mobile.ui.settings.MobileSettingsActivity.intent(mActivity,
                        com.newtube.mobile.ui.settings.SettingsPages.DISCORD)));
        note(R.string.meetune_addons_note);
    }

    private void karaoke() {
        if (KaraokePack.abi(mActivity) == null) return;
        header(R.string.meetune_karaoke_beta);
        LinearLayout card = card();
        TextView value = new TextView(mActivity);
        View item = tip(card, R.drawable.ic_mobile_mic, getString(R.string.meetune_karaoke_model),
                getString(R.string.meetune_karaoke_model_hint), null, false, v -> {
                    switch (KaraokePack.state(mActivity)) {
                        case NOT_DOWNLOADED:
                            MeeTuneSongMenu.downloadKaraoke(mActivity, false);
                            break;
                        case DOWNLOADING:
                            MobileSnackbar.show(mActivity, R.string.meetune_karaoke_still_downloading);
                            break;
                    }
                });
        // Keep the current value in the usual summary position, with the expandable hint below it.
        TextView hint = item.findViewById(R.id.settings_row_summary);
        LinearLayout labels = (LinearLayout) hint.getParent();
        value.setTextColor(hint.getTextColors());
        value.setTextSize(TypedValue.COMPLEX_UNIT_PX, hint.getTextSize());
        labels.addView(value, labels.indexOfChild(hint),
                new LinearLayout.LayoutParams((LinearLayout.LayoutParams) hint.getLayoutParams()));
        ImageView delete = item.findViewById(R.id.settings_row_chevron);
        delete.setImageResource(R.drawable.ic_meetune_delete);
        delete.setContentDescription(getString(R.string.meetune_karaoke_delete_label));
        delete.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        delete.getLayoutParams().width = delete.getLayoutParams().height = dp(48);
        delete.setPadding(dp(14), dp(14), dp(14), dp(14));
        delete.setOnClickListener(v -> MeeTuneSongMenu.glassConfirm(mActivity, null,
                getString(R.string.meetune_karaoke_delete_message), android.R.string.cancel, R.string.mobile_comments_delete,
                () -> KaraokePack.WORKER.execute(() -> {
                    if (!KaraokePack.delete(mActivity)) karaokeError(R.string.meetune_karaoke_delete_failed);
                })));
        observeKaraoke(item, () -> refreshKaraokeValue(value, delete));
        note(R.string.meetune_karaoke_note);
    }

    private void observeKaraoke(View target, Runnable refresh) {
        target.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
                KaraokePack.addListener(refresh);
                refresh.run();
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                KaraokePack.removeListener(refresh);
            }
        });
        if (target.isAttachedToWindow()) {
            KaraokePack.addListener(refresh);
            refresh.run();
        }
    }

    private void refreshKaraokeValue(TextView value, View delete) {
        // The transfer may have started in the player or on a previous visit to settings.
        KaraokePack.State state = KaraokePack.state(mActivity);
        delete.setVisibility(state == KaraokePack.State.READY ? View.VISIBLE : View.GONE);
        switch (state) {
            case DOWNLOADING:
                value.setText(mActivity.getString(R.string.meetune_downloading, KaraokePack.percent()));
                break;
            case READY:
                value.setText(R.string.meetune_karaoke_downloaded);
                break;
            case NOT_DOWNLOADED:
                value.setText(mActivity.getString(R.string.meetune_karaoke_not_downloaded,
                        MeeTuneSongMenu.karaokeMb(mActivity)));
                break;
        }
    }

    private void karaokeError(int error) {
        mActivity.runOnUiThread(() -> {
            if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
            MobileSnackbar.show(mActivity, error);
        });
    }

    // ------------------------------------------------------------------------------ hints

    /** The last group header added: a note under its group puts its i there. */
    @Nullable
    private TextView mLastHeader;

    /** A row whose summary explains it (not a value): the explanation waits behind a small i after its name. */
    View tip(LinearLayout card, int icon, String title, String hint, @Nullable Boolean checked,
                     boolean chevron, View.OnClickListener onClick) {
        View row = row(card, icon, title, hint, checked, chevron, onClick);
        View summary = row.findViewById(R.id.settings_row_summary);
        summary.setVisibility(View.GONE);
        TextView name = row.findViewById(R.id.settings_row_title);
        name.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        withInfo(name, summary, Gravity.CENTER_VERTICAL, 0);
        return row;
    }

    /**
     * Puts {@code label} in a line with a small i after it; the i opens and closes {@code hint}. The label
     * keeps its place in its parent.
     */
    private void withInfo(TextView label, View hint, int gravity, int bottomMargin) {
        ViewGroup parent = (ViewGroup) label.getParent();
        int index = parent.indexOfChild(label);
        ViewGroup.LayoutParams old = label.getLayoutParams();
        parent.removeView(label);
        LinearLayout line = new LinearLayout(mActivity);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(gravity);
        // Weighted in a line that wraps its content: the label only ever shrinks (wrapping to two lines) when
        // the name is too long, so the i keeps its whole size right after the text.
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        line.addView(label, labelLp);
        ImageView info = new ImageView(mActivity);
        info.setImageResource(R.drawable.ic_meetune_info);
        info.setContentDescription(getString(R.string.meetune_hints));
        info.setPadding(dp(5), dp(5), dp(5), dp(5));
        info.setMinimumWidth(dp(26));
        tintInfo(mActivity, info, false);
        glow(info, false, false);
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(dp(26), dp(26));
        infoLp.setMarginStart(dp(4));
        infoLp.bottomMargin = bottomMargin;
        line.addView(info, infoLp);
        info.setOnClickListener(v -> toggleHint(info, hint));
        parent.addView(line, index, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        if (old instanceof LinearLayout.LayoutParams && ((LinearLayout.LayoutParams) old).weight > 0) {
            // the label filled its row (Volume: the face and the % at the end): a spacer keeps them there
            parent.addView(new View(mActivity), index + 1, new LinearLayout.LayoutParams(0, 1, ((LinearLayout.LayoutParams) old).weight));
        }
    }

    /** The i in the accent while its hint shows, plain otherwise. */
    static void tintInfo(Activity a, ImageView info, boolean on) {
        TypedValue accent = new TypedValue();
        a.getTheme().resolveAttribute(android.R.attr.colorAccent, accent, true);
        info.setImageTintList(android.content.res.ColorStateList.valueOf(on ? accent.data
                : ContextCompat.getColor(a, R.color.mobile_color_on_surface_secondary)));
    }

    /**
     * The i's glass glow: a soft accent light inside a faint glass ring, in place of a press ripple.
     * {@code pulse} (a tap) flares it and lets it fade out.
     */
    static void glow(ImageView info, boolean on, boolean pulse) {
        android.content.Context c = info.getContext();
        android.graphics.drawable.GradientDrawable glow;
        if (info.getBackground() instanceof android.graphics.drawable.GradientDrawable) {
            glow = (android.graphics.drawable.GradientDrawable) info.getBackground();
        } else {
            TypedValue accent = new TypedValue();
            c.getTheme().resolveAttribute(android.R.attr.colorAccent, accent, true);
            int a = accent.data & 0xFFFFFF;
            float density = c.getResources().getDisplayMetrics().density;
            glow = new android.graphics.drawable.GradientDrawable();
            glow.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            glow.setGradientType(android.graphics.drawable.GradientDrawable.RADIAL_GRADIENT);
            glow.setGradientRadius(13 * density);
            glow.setColors(new int[] {0x66000000 | a, 0x2E000000 | a, 0x00000000 | a}); // fades to nothing: no edge to cut
            glow.setAlpha(0);
            info.setBackground(glow);
        }
        Object old = info.getTag(R.id.settings_row_icon);
        if (old instanceof android.animation.ValueAnimator) {
            ((android.animation.ValueAnimator) old).cancel();
        }
        int rest = 0; // a flash on tap only: the open i shows by its colour
        if (!pulse) {
            glow.setAlpha(rest);
            return;
        }
        android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofInt(glow.getAlpha(), 255, rest);
        anim.setDuration(620);
        anim.setInterpolator(new android.view.animation.DecelerateInterpolator());
        anim.addUpdateListener(v -> glow.setAlpha((int) v.getAnimatedValue()));
        info.setTag(R.id.settings_row_icon, anim);
        anim.start();
    }

    /**
     * One hint in or out: the i spins over and takes the accent, its card makes room smoothly and the
     * hint drops in from just above (out: it fades up, then the card closes).
     */
    private void toggleHint(ImageView info, View hint) {
        boolean on = hint.getVisibility() != View.VISIBLE;
        Haptics.click(info);
        info.animate().rotationBy(on ? 360f : -360f).scaleX(on ? 1.15f : 1f).scaleY(on ? 1.15f : 1f).setDuration(480)
                .setInterpolator(new android.view.animation.OvershootInterpolator(1.6f)).start();
        tintInfo(mActivity, info, on);
        glow(info, on, true);
        android.transition.ChangeBounds bounds = new android.transition.ChangeBounds();
        bounds.setDuration(300);
        bounds.setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f));
        if (on) {
            android.transition.TransitionManager.beginDelayedTransition(mRoot, bounds);
            hint.setVisibility(View.VISIBLE);
            hint.setAlpha(0f);
            hint.setTranslationY(-dp(10));
            hint.animate().alpha(1f).translationY(0f).setStartDelay(90).setDuration(300)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        } else {
            hint.animate().alpha(0f).translationY(-dp(6)).setStartDelay(0).setDuration(140).withEndAction(() -> {
                android.transition.TransitionManager.beginDelayedTransition(mRoot, bounds);
                hint.setVisibility(View.GONE);
                hint.setTranslationY(0f);
            }).start();
        }
    }

    /** MeeTube's choice sheet (its settings' radio list in the frosted bottom sheet); a pick rebuilds the page. */
    private void choose(String title, String[] labels, @Nullable String[] notes, int current,
                        java.util.function.IntConsumer onPick) {
        com.google.android.material.bottomsheet.BottomSheetDialog sheet = Haptics.watch(
                new com.google.android.material.bottomsheet.BottomSheetDialog(mActivity));
        View content = mInflater.inflate(R.layout.sheet_mobile_speed, null);
        ((TextView) content.findViewById(R.id.speed_sheet_title)).setText(title);
        content.findViewById(R.id.speed_sheet_more).setVisibility(View.GONE);
        ViewGroup list = content.findViewById(R.id.speed_sheet_list);
        for (int i = 0; i < labels.length; i++) {
            View view = mInflater.inflate(R.layout.item_mobile_settings_choice, list, false);
            ((android.widget.RadioButton) view.findViewById(R.id.settings_choice_radio)).setChecked(i == current);
            ((TextView) view.findViewById(R.id.settings_choice_label)).setText(labels[i]);
            TextView description = view.findViewById(R.id.settings_choice_description);
            description.setText(notes != null ? notes[i] : null);
            description.setVisibility(notes != null ? View.VISIBLE : View.GONE);
            view.findViewById(R.id.settings_choice_icon).setVisibility(View.GONE);
            int which = i;
            view.setOnClickListener(v -> {
                sheet.dismiss();
                if (which == current) return;
                onPick.accept(which);
                rebuild();
            });
            list.addView(view);
        }
        sheet.setContentView(content);
        sheet.getBehavior().setSkipCollapsed(true);
        sheet.getBehavior().setState(com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED);
        sheet.show();
    }

    private void customize() {
        LinearLayout card = card();
        pictured(Tiles.BRAND_NAME, row(card, 0, getString(R.string.meetune_set_brand_name), getString(R.string.meetune_set_brand_name_summary),
                MeeTune.brandName(mActivity), false, v -> MeeTune.setBrandName(mActivity, !MeeTune.brandName(mActivity))),
                () -> MeeTune.brandName(mActivity));
        row(card, R.drawable.ic_menu_edit, getString(R.string.mobile_settings_brand_label),
                com.newtube.mobile.ui.common.BrandLabel.summary(mActivity, MeeTune.brandLabel(mActivity)), null, true,
                v -> com.newtube.mobile.ui.common.BrandLabel.ask(mActivity, MeeTune.brandLabel(mActivity),
                        getString(R.string.meetune_name), label -> {
                            MeeTune.setBrandLabel(mActivity, label);
                            rebuild();
                        }));
        card.addView(com.newtube.mobile.ui.common.BrandLabel.preview(mActivity, "meetune",
                MeeTune.brandLabel(mActivity), R.drawable.ic_tunedac_mark));
        row(card, R.drawable.ic_settings_font, getString(R.string.mobile_settings_brand_font),
                com.newtube.mobile.ui.common.BrandLabel.fontName(mActivity, "meetune"), null, true,
                v -> com.newtube.mobile.ui.common.BrandLabel.askFont(mActivity, "meetune", this::rebuild));
        row(card, R.drawable.ic_settings_font, getString(R.string.mobile_settings_brand_opacity),
                com.newtube.mobile.ui.common.BrandLabel.opacityName(mActivity, "meetune"), null, true,
                v -> com.newtube.mobile.ui.common.BrandLabel.askOpacity(mActivity, "meetune", this::rebuild));
        // MeeTube's own Search glow and Typing glow (Settings > Effects there): the same switches.
        pictured(Tiles.SEARCH_GLOW, row(card, 0, getString(R.string.mobile_settings_search_glow), getString(R.string.mobile_settings_search_glow_summary),
                com.newtube.mobile.ui.search.SiriGlow.enabled(mActivity), false,
                v -> com.newtube.mobile.ui.search.SiriGlow.setEnabled(mActivity,
                        !com.newtube.mobile.ui.search.SiriGlow.enabled(mActivity))),
                () -> com.newtube.mobile.ui.search.SiriGlow.enabled(mActivity));
        pictured(Tiles.TYPING_GLOW, row(card, 0, getString(R.string.mobile_settings_typing_glow), getString(R.string.mobile_settings_typing_glow_summary),
                com.newtube.mobile.ui.search.GlowEditText.enabled(mActivity), false,
                v -> com.newtube.mobile.ui.search.GlowEditText.setEnabled(mActivity,
                        !com.newtube.mobile.ui.search.GlowEditText.enabled(mActivity))),
                () -> com.newtube.mobile.ui.search.GlowEditText.enabled(mActivity));
        // MEETUNE(issue #264): Home's "Listen again" as Speed dial; off keeps Home as it was.
        pictured(Tiles.MT_SPEED_DIAL, row(card, 0, getString(R.string.meetune_speed_dial), getString(R.string.meetune_speed_dial_summary),
                MeeTune.speedDial(mActivity), false, v -> MeeTune.setSpeedDial(mActivity, !MeeTune.speedDial(mActivity))),
                () -> MeeTune.speedDial(mActivity));
        // MEETUNE(issue #378): MeeTune's own icon on the home screen.
        tip(card, 0, getString(R.string.meetune_home_shortcut),
                getString(R.string.meetune_home_shortcut_summary), null, true, v -> MeeTune.pinShortcut(mActivity));
        pictured(Tiles.MT_COVER_GLOW, row(card, 0, getString(R.string.meetune_cover_glow), getString(R.string.meetune_cover_glow_summary),
                MeeTune.coverGlow(mActivity), false, v -> MeeTune.setCoverGlow(mActivity, !MeeTune.coverGlow(mActivity))),
                () -> MeeTune.coverGlow(mActivity));
        pictured(Tiles.MT_COMMENTS, row(card, 0, getString(R.string.meetune_player_comments), getString(R.string.meetune_player_comments_summary),
                MeeTune.playerComments(mActivity), false,
                v -> MeeTune.setPlayerComments(mActivity, !MeeTune.playerComments(mActivity))),
                () -> MeeTune.playerComments(mActivity));
        // The bottom row's buttons, a switch each; the picture lights the one it is.
        int[] buttonTitles = {R.string.meetune_button_mode, R.string.meetune_button_lyrics, R.string.meetune_button_cast,
                R.string.meetune_button_queue, R.string.meetune_button_comments};
        for (int i = 0; i < MeeTune.PLAYER_BUTTONS.length; i++) {
            String name = MeeTune.PLAYER_BUTTONS[i];
            pictured(Tiles.MT_BUTTON_MODE + i, row(card, 0, getString(buttonTitles[i]),
                    i == 4 ? getString(R.string.meetune_player_comments_button_summary) : getString(R.string.meetune_button_summary),
                    MeeTune.playerButton(mActivity, name), false,
                    v -> MeeTune.setPlayerButton(mActivity, name, !MeeTune.playerButton(mActivity, name))),
                    () -> MeeTune.playerButton(mActivity, name));
        }
        pictured(Tiles.MT_BEST_PART, row(card, 0, getString(R.string.meetune_best_part_pill), getString(R.string.meetune_best_part_pill_summary),
                MeeTune.bestPart(mActivity), false, v -> MeeTune.setBestPart(mActivity, !MeeTune.bestPart(mActivity))),
                () -> MeeTune.bestPart(mActivity));
        // MEETUNE(issue #402): the player's volume and audio quality pill, off for good.
        pictured(Tiles.MT_VOLUME, row(card, 0, getString(R.string.meetune_player_volume), getString(R.string.meetune_player_volume_summary),
                MeeTune.playerVolume(mActivity), false, v -> MeeTune.setPlayerVolume(mActivity, !MeeTune.playerVolume(mActivity))),
                () -> MeeTune.playerVolume(mActivity));
        pictured(Tiles.MT_FORMAT, row(card, 0, getString(R.string.meetune_player_format), getString(R.string.meetune_player_format_summary),
                MeeTune.playerFormat(mActivity), false, v -> MeeTune.setPlayerFormat(mActivity, !MeeTune.playerFormat(mActivity))),
                () -> MeeTune.playerFormat(mActivity));
        pictured(Tiles.MT_MINI_LIKE, row(card, 0, getString(R.string.meetune_mini_like), getString(R.string.meetune_mini_like_summary),
                MeeTune.miniLike(mActivity), false, v -> MeeTune.setMiniLike(mActivity, !MeeTune.miniLike(mActivity))),
                () -> MeeTune.miniLike(mActivity));
        // MeeTube's High performance mode (one setting for both): the display's top refresh rate.
        pictured(Tiles.MT_HIGH_REFRESH, row(card, 0, getString(R.string.mobile_settings_high_refresh),
                mActivity.getString(R.string.mobile_settings_high_refresh_summary,
                        com.newtube.mobile.ui.common.HighRefresh.topRate(mActivity)),
                com.newtube.mobile.ui.common.HighRefresh.isEnabled(mActivity), false, v -> {
                    com.newtube.mobile.ui.common.HighRefresh.setEnabled(mActivity,
                            !com.newtube.mobile.ui.common.HighRefresh.isEnabled(mActivity));
                    com.newtube.mobile.ui.common.HighRefresh.apply(mActivity);
                }), () -> com.newtube.mobile.ui.common.HighRefresh.isEnabled(mActivity));
        if (com.newtube.mobile.ui.common.AppFont.isSupported()) {
            header(R.string.mobile_settings_font);
            fonts();
        }
    }

    /** MEETUBE(font): the app's font, MeeTube's setting too (AppFont); it lands after a restart. */
    private void fonts() {
        String[] fonts = {com.newtube.mobile.ui.common.AppFont.SYSTEM,
                com.newtube.mobile.ui.common.AppFont.GOOGLE_SANS, com.newtube.mobile.ui.common.AppFont.MINECRAFT,
                com.newtube.mobile.ui.common.AppFont.VAZIRMATN, com.newtube.mobile.ui.common.AppFont.CUSTOM};
        String customName = com.newtube.mobile.ui.common.AppFont.customName(mActivity);
        FrameLayout frame = new FrameLayout(mActivity);
        frame.setPadding(dp(14), dp(4), dp(14), dp(8));
        frame.setClipToPadding(false);
        GlassChipTrack track = new GlassChipTrack(mActivity);
        track.setGlassSource(null);
        track.setChips(Arrays.asList(getString(R.string.mobile_theme_system), "Google Sans",
                "Minecraft", "Vazirmatn", customName != null ? customName : getString(R.string.mobile_settings_font_file)));
        track.setSelected(Math.max(0, Arrays.asList(fonts).indexOf(com.newtube.mobile.ui.common.AppFont.current(mActivity))));
        track.setOnPicked(index -> {
            if (fonts[index].equals(com.newtube.mobile.ui.common.AppFont.current(mActivity))) {
                return;
            }
            Haptics.click(track);
            if (com.newtube.mobile.ui.common.AppFont.CUSTOM.equals(fonts[index])) {
                // The file picker sets the font and offers the restart itself; until then the pill stays put.
                track.setSelected(Math.max(0, Arrays.asList(fonts).indexOf(com.newtube.mobile.ui.common.AppFont.current(mActivity))));
                com.newtube.mobile.ui.common.AppFont.set(mActivity, fonts[index]);
                return;
            }
            com.newtube.mobile.ui.common.AppFont.set(mActivity, fonts[index]);
            android.content.Context app = mActivity.getApplicationContext();
            MobileSnackbar.show(mActivity, getString(R.string.mobile_settings_restart_needed),
                    getString(R.string.mobile_settings_restart),
                    () -> com.liskovsoft.smartyoutubetv2.common.utils.Utils.restartTheApp(app));
        });
        frame.addView(track, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        mRoot.addView(frame);
    }

    /** "Off" or active Parametric EQ preset name. */
    private String summary() {
        return com.newtube.mobile.player.ParametricEq.summary(mActivity).toString();
    }

    private void equalizer() {
        LinearLayout eqCard = card();
        eqCard.setPadding(0, dp(8), 0, dp(8));
        com.newtube.mobile.ui.settings.ParametricEqPanel panel =
                new com.newtube.mobile.ui.settings.ParametricEqPanel(mActivity, eqCard, null);
        eqCard.addView(panel.getRoot());

        header(R.string.meetune_eq_balance);
        balance();
        note(R.string.meetune_eq_balance_note);

        LinearLayout card = card();
        row(card, R.drawable.ic_player_equalizer, getString(R.string.meetune_eq_system),
                getString(R.string.meetune_eq_system_summary), null, true, v -> {
                    try {
                        mActivity.startActivity(new Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)
                                .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, mActivity.getPackageName())
                                .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC));
                    } catch (RuntimeException e) {
                        MobileSnackbar.show(mActivity, R.string.meetune_eq_system_none);
                    }
                });
        note(R.string.meetune_eq_system_note);
    }

    // ------------------------------------------------------------------------------ controls

    /** MEETUNE: Mix mode (Smart DJ Mix, Smooth Crossfade, Gapless) and 4s..16s window slider. */
    private void crossfade() {
        String[] modeLabels = {
                getString(R.string.meetune_mix_mode_gapless),
                getString(R.string.meetune_mix_mode_smooth),
                getString(R.string.meetune_mix_mode_dj)
        };
        String[] modeNotes = {
                getString(R.string.meetune_mix_mode_gapless_summary),
                getString(R.string.meetune_mix_mode_smooth_summary),
                getString(R.string.meetune_mix_mode_dj_summary)
        };
        int curMode = MeeTune.mixMode(mActivity);
        LinearLayout modeCard = card();
        row(modeCard, R.drawable.ic_badge_mix, getString(R.string.meetune_mix_mode),
                modeLabels[curMode], null, true,
                v -> choose(getString(R.string.meetune_mix_mode), modeLabels, modeNotes, curMode, picked -> {
                    MeeTune.setMixMode(mActivity, picked);
                    rebuild();
                }));
        if (com.newtube.mobile.dsp.RustAudioEngine.get().isAnyRustActive()) {
            modeCard.addView(divider());
            tip(modeCard, R.drawable.ic_meetune_forward, getString(R.string.meetune_mix_next_now),
                    getString(R.string.meetune_mix_next_summary), null, true, v -> {
                        boolean ok = com.newtube.mobile.dsp.RustAudioEngine.get().triggerMix(
                                com.newtube.mobile.dsp.RustAudioEngine.get().getStandbyDeck(), -1);
                        if (!ok) {
                            MobileSnackbar.show(mActivity, R.string.meetune_mix_next_summary);
                        }
                    });
        }

        LinearLayout card = card();
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout top = new LinearLayout(mActivity);
        top.setPadding(dp(8), 0, dp(8), 0);
        TextView title = text(17, R.color.mobile_color_on_surface);
        title.setText(R.string.meetune_mix_window);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView value = text(17, R.color.mobile_color_on_surface_secondary);
        top.addView(value);
        card.addView(top);
        CrossfadeFace face = new CrossfadeFace(mActivity);
        LinearLayout.LayoutParams faceParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        faceParams.setMargins(dp(8), dp(12), dp(8), 0);
        card.addView(face, faceParams);
        GlassSlider slider = new GlassSlider(mActivity);
        // 0 = Gapless Off, 1..13 -> 4 s .. 16 s configurable window
        slider.setMax(13);
        int curSec = MeeTune.crossfadeSeconds(mActivity);
        int initProg = curSec >= 4 ? Math.min(13, curSec - 3) : 0;
        slider.setProgress(initProg);
        slider.setContentDescription(getString(R.string.meetune_mix_window));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(6);
        card.addView(slider, params);
        java.util.function.IntUnaryOperator progToSec = p -> p <= 0 ? 0 : Math.min(16, p + 3);
        Runnable show = () -> {
            int s = progToSec.applyAsInt(slider.getProgress());
            value.setText(s == 0 ? getString(R.string.meetune_crossfade_off)
                    : mActivity.getString(R.string.meetune_crossfade_seconds, s));
        };
        show.run();
        face.set(Math.min(12, progToSec.applyAsInt(initProg)), false);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                Haptics.tick(s);
                show.run();
                int sec = progToSec.applyAsInt(progress);
                face.set(Math.min(12, sec), true);
                MeeTune.setCrossfadeSeconds(mActivity, sec);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                face.release();
                rebuild();
            }
        });
        note(R.string.meetune_crossfade_note);
        volume();
    }

    /** MEETUNE(issue #272): songs' own volume, 10% to 200%; over 100% the volume boost. */
    private void volume() {
        LinearLayout card = card();
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout top = new LinearLayout(mActivity);
        top.setPadding(dp(8), 0, dp(8), 0);
        TextView title = text(17, R.color.mobile_color_on_surface);
        title.setText(R.string.meetune_volume);
        mLastHeader = title; // its note goes behind an i beside it, not on the Playback header
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        com.newtube.mobile.ui.common.VolumeFace face = com.newtube.mobile.ui.common.VolumeFace.create(mActivity);
        top.addView(face);
        TextView value = text(17, R.color.mobile_color_on_surface_secondary);
        top.addView(value);
        top.setGravity(android.view.Gravity.CENTER_VERTICAL);
        card.addView(top);
        GlassSlider slider = new GlassSlider(mActivity);
        slider.setMax(38); // (p + 2) * 5 percent: 10..200
        slider.setProgress(Math.max(0, Math.min(38, Math.round(MeeTune.volume(mActivity) * 20) - 2)));
        slider.setContentDescription(getString(R.string.meetune_volume));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(6);
        card.addView(slider, params);
        Runnable show = () -> value.setText((slider.getProgress() + 2) * 5 + "%");
        show.run();
        face.set((slider.getProgress() + 2) * 5, false);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                Haptics.tick(s);
                show.run();
                face.set((progress + 2) * 5, true);
                float volume = (progress + 2) * 0.05f;
                MeeTune.setVolume(mActivity, volume);
                if (MeeTune.isMusic(com.newtube.mobile.ui.playback.MiniPlayerBridge.getVideo())) {
                    com.newtube.mobile.player.AudioEffects.applyPlayerVolume(volume); // live, to judge by ear
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                face.release();
            }
        });
        note(R.string.meetune_volume_note);
    }

    private void balance() {
        LinearLayout card = card();
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout labels = new LinearLayout(mActivity);
        labels.setPadding(dp(8), 0, dp(8), 0);
        TextView left = text(17, R.color.mobile_color_on_surface);
        left.setText(R.string.meetune_eq_left);
        TextView value = text(17, R.color.mobile_color_on_surface_secondary);
        value.setGravity(Gravity.CENTER);
        TextView right = text(17, R.color.mobile_color_on_surface);
        right.setText(R.string.meetune_eq_right);
        labels.addView(left);
        labels.addView(value, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        labels.addView(right);
        card.addView(labels);

        GlassSlider slider = new GlassSlider(mActivity);
        slider.setMax(200);
        slider.setProgress(Math.round((MeeTuneEq.balance(mActivity) + 1) * 100));
        slider.setContentDescription(getString(R.string.meetune_eq_balance));
        LinearLayout.LayoutParams sliderParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        sliderParams.topMargin = dp(6);
        card.addView(slider, sliderParams);
        Runnable show = () -> value.setText(String.format(Locale.US, "%.2f", (slider.getProgress() - 100) / 100f));
        show.run();
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                if (progress != 100 && Math.abs(progress - 100) <= 3) { // the centre holds the thumb a little
                    s.setProgress(100);
                    Haptics.tick(s);
                }
                show.run();
                MeeTuneEq.setBalance(mActivity, (s.getProgress() - 100) / 100f);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
    }

    // ------------------------------------------------------------------------------ MeeTube's settings look

    /** A run of rows on MeeTube's settings glass card, inset and rounded as its cards are. */
    LinearLayout card() {
        LinearLayout card = new LinearLayout(mActivity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(new AccentCard(mActivity));
        card.setPadding(0, dp(6), 0, dp(6));
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(26));
            }
        });
        card.setClipToOutline(true); // the rows' press ripple stays inside the rounded corners
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(14), dp(6), dp(14), dp(6));
        mRoot.addView(card, params);
        return card;
    }

    /**
     * MEETUNE(customize): a switch row with a little picture of what it does in front, as MeeTube's
     * Customization (Tiles): in colour when on, grey when off, and it flips with the switch.
     */
    private void pictured(int picture, View row, java.util.function.BooleanSupplier on) {
        ImageView icon = row.findViewById(R.id.settings_row_icon);
        Tiles.preview(icon, picture, on.getAsBoolean());
        row.setTag(R.id.settings_row_icon, (Runnable) () -> Tiles.flip(icon, on.getAsBoolean()));
    }

    /** A settings row: icon, title, summary, then a switch ({@code checked} not null) or a chevron. */
    View row(LinearLayout card, int icon, String title, @Nullable String summary, @Nullable Boolean checked,
                     boolean chevron, View.OnClickListener onClick) {
        View row = mInflater.inflate(R.layout.item_mobile_settings_row, card, false);
        ImageView iconView = row.findViewById(R.id.settings_row_icon);
        if (icon != 0) {
            iconView.setImageResource(icon);
            iconView.setVisibility(View.VISIBLE);
        }
        ((TextView) row.findViewById(R.id.settings_row_title)).setText(title);
        TextView summaryView = row.findViewById(R.id.settings_row_summary);
        summaryView.setText(summary);
        summaryView.setVisibility(summary != null ? View.VISIBLE : View.GONE);
        row.findViewById(R.id.settings_row_chevron).setVisibility(chevron ? View.VISIBLE : View.GONE);
        CompoundButton toggle = row.findViewById(R.id.settings_row_switch);
        if (checked != null) {
            toggle.setVisibility(View.VISIBLE);
            toggle.setChecked(checked);
        }
        row.setOnClickListener(v -> {
            Haptics.click(v);
            if (checked != null) {
                toggle.toggle();
            }
            onClick.onClick(v);
            if (row.getTag(R.id.settings_row_icon) instanceof Runnable) {
                ((Runnable) row.getTag(R.id.settings_row_icon)).run(); // pictured(): its picture flips too
            }
        });
        card.addView(row);
        return row;
    }

    void header(int text) {
        TextView header = (TextView) mInflater.inflate(R.layout.item_mobile_settings_header, mRoot, false);
        header.setText(text);
        mRoot.addView(header);
        mLastHeader = header;
    }

    void note(int text) {
        TextView note = (TextView) mInflater.inflate(R.layout.item_mobile_settings_note, mRoot, false);
        note.setText(text);
        mRoot.addView(note);
        // Volume's note waits behind an i beside its name; a section page's notes show as they are.
        if (mWhich != EQUALIZER && mLastHeader != null) {
            note.setVisibility(View.GONE);
            boolean groupHeader = mLastHeader.getId() == R.id.settings_header_title;
            withInfo(mLastHeader, note, groupHeader ? Gravity.BOTTOM : Gravity.CENTER_VERTICAL, groupHeader ? dp(4) : 0);
            mLastHeader = null; // one note per header
        }
    }

    View divider() {
        View line = new View(mActivity);
        line.setBackgroundColor(ContextCompat.getColor(mActivity, R.color.mobile_color_divider));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
        params.setMarginStart(dp(20));
        line.setLayoutParams(params);
        return line;
    }

    private TextView text(int sp, int color) {
        TextView text = new TextView(mActivity);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        text.setTextColor(ContextCompat.getColor(mActivity, color));
        return text;
    }

    private int selectable() {
        TypedValue value = new TypedValue();
        mActivity.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, value, true);
        return value.resourceId;
    }

    private String getString(int res) {
        return mActivity.getString(res);
    }

    private int dp(float dp) {
        return Math.round(dp * mActivity.getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------------------------------ views

    /**
     * MEETUNE: the crossfade, drawn. Two songs as waveforms, the one ending in the theme's ink and
     * the next in the accent; over the crossfade the first fades out as the second fades in (equal
     * power, as the player blends them), a stretch that springs wider with the seconds (12 s: half
     * the width). Off, they meet edge to edge at a seam. While the slider is dragged both play.
     */
    private static final class CrossfadeFace extends View {
        private static final float MAX_SHARE = 0.5f;
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int mInk;
        private final int mAccent;
        private final float mDp;
        private final boolean mMotion;
        private final FloatValueHolder mShare = new FloatValueHolder(0f);
        private final SpringAnimation mSpring;
        /** How much the bars play, 0..1, eased toward 1 while dragged and back to 0 after. */
        private float mEnergy;
        private boolean mPlaying;
        private boolean mRunning;
        private boolean mPlaced;

        CrossfadeFace(Context context) {
            super(context);
            mDp = context.getResources().getDisplayMetrics().density;
            mInk = ContextCompat.getColor(context, R.color.mobile_color_on_surface);
            TypedValue accent = new TypedValue();
            mAccent = context.getTheme().resolveAttribute(R.attr.meetubeAccent, accent, true) ? accent.data : mInk;
            mMotion = ValueAnimator.areAnimatorsEnabled() && !NavLens.lowEnd(context);
            mPaint.setStrokeCap(Paint.Cap.ROUND);
            mSpring = new SpringAnimation(mShare);
            mSpring.setSpring(new SpringForce(0f).setStiffness(SpringForce.STIFFNESS_LOW).setDampingRatio(0.55f));
            mSpring.setMinimumVisibleChange(0.001f);
            mSpring.addUpdateListener((a, value, velocity) -> invalidate());
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); // the slider speaks the seconds
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(getDefaultSize(0, widthMeasureSpec), Math.round(56 * mDp));
        }

        /** The crossfade now, 0..12 s; {@code fromUser} springs there and plays, otherwise set at once. */
        void set(int seconds, boolean fromUser) {
            float share = seconds / 12f;
            if (!fromUser || !mPlaced || !mMotion) {
                mPlaced = true;
                mSpring.cancel();
                mShare.setValue(share);
                invalidate();
                return;
            }
            mSpring.animateToFinalPosition(share);
            mPlaying = true;
            if (!mRunning) {
                mRunning = true;
                postOnAnimation(mFrame);
            }
        }

        void release() {
            mPlaying = false;
        }

        private final Runnable mFrame = new Runnable() {
            @Override
            public void run() {
                mEnergy += ((mPlaying ? 1f : 0f) - mEnergy) * 0.12f;
                invalidate();
                if ((mPlaying || mEnergy > 0.01f) && isAttachedToWindow()) {
                    postOnAnimation(this);
                } else {
                    mEnergy = 0f;
                    mRunning = false;
                }
            }
        };

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            removeCallbacks(mFrame);
            mSpring.cancel();
            mRunning = false;
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            float w = getWidth();
            float cy = getHeight() / 2f;
            float half = cy - 2 * mDp;
            float step = 5 * mDp;
            float overlap = w * MAX_SHARE * Math.max(0f, mShare.getValue());
            float start = (w - overlap) / 2f;
            float time = SystemClock.uptimeMillis() / 1000f;
            mPaint.setStrokeWidth(2.6f * mDp);
            int bars = (int) (w / step);
            for (int i = 0; i < bars; i++) {
                for (int song = 0; song < 2; song++) {
                    float x = (i + 0.25f + 0.5f * song) * step; // the two songs' bars interleave
                    float f = overlap < 1f ? (x < w / 2f ? 0f : 1f) : Math.max(0f, Math.min(1f, (x - start) / overlap));
                    float gain = (float) (song == 0 ? Math.cos(f * Math.PI / 2) : Math.sin(f * Math.PI / 2));
                    if (gain < 0.03f) continue;
                    // A music-like waveform: a slow phrase plus a fixed per-bar grain; dancing while dragged.
                    double grain = Math.abs(Math.sin(i * 12.9898 + song * 78.233) * 43758.5453) % 1;
                    float amp = (float) (0.42 + 0.3 * Math.sin(i * 0.33 + song * 2.1) + 0.28 * grain);
                    amp *= 1f - 0.4f * mEnergy + 0.4f * mEnergy * (float) (0.5 + 0.5 * Math.sin(time * 11 + i * 0.9 + song * 3));
                    float h = Math.max(1.3f * mDp, half * gain * amp);
                    mPaint.setColor(song == 0 ? mInk : mAccent);
                    mPaint.setAlpha(Math.round(255 * (0.3f + 0.7f * gain)));
                    canvas.drawLine(x, cy - h, x, cy + h, mPaint);
                }
            }
            float seam = 1f - Math.min(1f, overlap / (8 * mDp)); // Off: a seam where the songs meet
            if (seam > 0f) {
                mPaint.setStrokeWidth(1.2f * mDp);
                mPaint.setColor(mInk);
                mPaint.setAlpha(Math.round(120 * seam));
                canvas.drawLine(w / 2f, 0, w / 2f, getHeight(), mPaint);
            }
        }
    }
}
