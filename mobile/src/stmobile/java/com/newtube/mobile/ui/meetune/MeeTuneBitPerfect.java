package com.newtube.mobile.ui.meetune;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioMixerAttributes;
import android.os.Build;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.RequiresApi;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.newtube.mobile.player.AudioPathMonitor;

import java.util.Locale;

/**
 * External USB DAC Hi-Res controller (Android 14+ / API 34+):
 * <ul>
 *   <li><b>Preferred USB Mixer (High Sample Rate)</b>: negotiates the USB DAC's matching
 *       high-rate/float/24-bit default mixer ({@code MIXER_BEHAVIOR_DEFAULT}) while keeping
 *       in-app 64-bit Rust EQ/DSP active.</li>
 *   <li><b>USB Bit-Perfect Mode</b>: negotiates {@code MIXER_BEHAVIOR_BIT_PERFECT} directly to the
 *       USB DAC, bypassing Android software volume and disabling all in-app DSP/EQ while active.</li>
 * </ul>
 */
public final class MeeTuneBitPerfect {
    private static final String TAG = "MeeTuneBitPerfect";
    private static final String KEY_BIT_PERFECT = "bit_perfect";
    private static final String KEY_USB_HIGH_MIXER = "usb_preferred_mixer";
    private static volatile @Nullable AudioAttributes sMediaAttributes;
    @Nullable
    private static AudioDeviceInfo sRequested;
    private static volatile boolean sBitPerfectEngaged;

    private MeeTuneBitPerfect() {
    }

    private static AudioAttributes mediaAttributes() {
        AudioAttributes cached = sMediaAttributes;
        if (cached == null) {
            cached = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build();
            sMediaAttributes = cached;
        }
        return cached;
    }

    public static boolean supported() {
        return Build.VERSION.SDK_INT >= 34;
    }

    public static boolean isEnabled(@Nullable Context context) {
        return context != null && supported() && MeeTune.prefs(context).getBoolean(KEY_BIT_PERFECT, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        MeeTune.prefs(context).edit().putBoolean(KEY_BIT_PERFECT, enabled).apply();
        if (enabled && supported()) {
            // Mutually exclusive: engaging Bit-Perfect disables the mixer-resampled USB high-rate mode.
            MeeTune.prefs(context).edit().putBoolean(KEY_USB_HIGH_MIXER, false).apply();
        }
        if (!enabled) {
            sBitPerfectEngaged = false;
            if (supported()) {
                clear(context);
            }
        }
    }

    public static boolean isPreferredMixerEnabled(@Nullable Context context) {
        return context != null
                && supported()
                && !isEnabled(context)
                && MeeTune.prefs(context).getBoolean(KEY_USB_HIGH_MIXER, false);
    }

    public static void setPreferredMixerEnabled(Context context, boolean enabled) {
        MeeTune.prefs(context).edit().putBoolean(KEY_USB_HIGH_MIXER, enabled).apply();
        if (enabled && supported()) {
            setEnabled(context, false);
        } else if (!enabled && supported() && !isEnabled(context)) {
            clear(context);
        }
    }

    /** True only while Bit-Perfect mixer behavior is actively engaged on an attached USB DAC. */
    public static boolean isBitPerfectBypassActive() {
        return sBitPerfectEngaged && sRequested != null;
    }

    /** Explicit warning required before enabling USB Bit-Perfect Mode (software volume & DSP bypassed). */
    public static void confirmBitPerfect(Context context, Runnable onConfirmed) {
        new MaterialAlertDialogBuilder(context, R.style.MobileAlertDialog)
                .setTitle(R.string.mobile_usb_bit_perfect_warning_title)
                .setMessage(R.string.mobile_usb_bit_perfect_warning_body)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.mobile_usb_bit_perfect_enable, (d, w) -> {
                    setEnabled(context, true);
                    onConfirmed.run();
                })
                .show();
    }

    /** Returns the connected USB audio output device, or null if none is plugged in. */
    @Nullable
    public static AudioDeviceInfo connectedUsbDac(Context context) {
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) return null;
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int type = device.getType();
            if (type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET) {
                return device;
            }
        }
        return null;
    }

    /** Human-readable status of the plugged-in USB DAC and its max supported sample rate. */
    public static String connectedUsbDacSummary(Context context) {
        AudioDeviceInfo dac = connectedUsbDac(context);
        if (dac == null) {
            return context.getString(R.string.mobile_usb_dac_none);
        }
        String name = dac.getProductName() != null ? dac.getProductName().toString().trim() : "USB Audio DAC";
        if (name.isEmpty()) name = "USB Audio DAC";
        int maxRate = 0;
        for (int rate : dac.getSampleRates()) {
            if (rate > maxRate) maxRate = rate;
        }
        if (maxRate > 0) {
            String rateLabel = maxRate % 1000 == 0
                    ? (maxRate / 1000) + " kHz"
                    : String.format(Locale.US, "%.1f kHz", maxRate / 1000.0);
            return context.getString(R.string.mobile_usb_dac_connected_rate, name, rateLabel);
        }
        return name;
    }

    /** Wraps the Media3 AudioSink to negotiate USB DAC mixer attributes and publish live path stats. */
    @OptIn(markerClass = UnstableApi.class)
    public static AudioSink wrap(Context context, AudioSink sink) {
        Context app = context.getApplicationContext();
        return new ForwardingAudioSink(sink) {
            @Override
            public void configure(Format inputFormat, int specifiedBufferSize, @Nullable int[] outputChannels)
                    throws ConfigurationException {
                boolean bitPerfect = false;
                boolean usbHighRate = false;
                AudioDeviceInfo dac = connectedUsbDac(app);
                if (supported()) {
                    try {
                        int mode = request(app, inputFormat, dac);
                        bitPerfect = mode == 2;
                        usbHighRate = mode == 1;
                    } catch (RuntimeException e) {
                        Log.w(TAG, "USB DAC mixer negotiation failed: " + e);
                    }
                }
                AudioPathMonitor.onSinkConfigured(
                        inputFormat.sampleRate,
                        inputFormat.pcmEncoding,
                        dac != null && dac.getProductName() != null ? dac.getProductName().toString() : null,
                        usbHighRate,
                        bitPerfect);
                super.configure(inputFormat, specifiedBufferSize, outputChannels);
            }
        };
    }

    /**
     * Requests mixer attributes on {@code dac}. Returns 2 if BIT_PERFECT was applied,
     * 1 if Preferred USB Hi-Res mixer was applied, 0 otherwise.
     */
    @OptIn(markerClass = UnstableApi.class)
    @RequiresApi(34)
    private static synchronized int request(Context context, Format format, @Nullable AudioDeviceInfo dac) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (audio == null || dac == null || !MimeTypes.AUDIO_RAW.equals(format.sampleMimeType)) {
            sBitPerfectEngaged = false;
            clear(context);
            return 0;
        }

        boolean wantBitPerfect = isEnabled(context);
        boolean wantPreferredMixer = !wantBitPerfect && isPreferredMixerEnabled(context);
        if (!wantBitPerfect && !wantPreferredMixer) {
            sBitPerfectEngaged = false;
            clear(context);
            return 0;
        }

        int mask = format.channelCount == 1 ? AudioFormat.CHANNEL_OUT_MONO
                : format.channelCount == 2 ? AudioFormat.CHANNEL_OUT_STEREO : 0;

        if (wantBitPerfect) {
            AudioMixerAttributes match = null;
            for (AudioMixerAttributes mixer : audio.getSupportedMixerAttributes(dac)) {
                AudioFormat f = mixer.getFormat();
                if (mixer.getMixerBehavior() == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
                        && f.getEncoding() == format.pcmEncoding
                        && f.getSampleRate() == format.sampleRate
                        && (mask == 0 || f.getChannelMask() == mask)) {
                    match = mixer;
                    break;
                }
            }
            if (match != null && audio.setPreferredMixerAttributes(mediaAttributes(), dac, match)) {
                sRequested = dac;
                sBitPerfectEngaged = true;
                Log.i(TAG, "bit-perfect " + format.sampleRate + "Hz enc=" + format.pcmEncoding + " -> " + dac.getProductName());
                return 2;
            }
            sBitPerfectEngaged = false;
            clear(context);
            return 0;
        }

        // Preferred USB Mixer (High Sample Rate): keep Android DSP/Float path active at best matching rate
        sBitPerfectEngaged = false;
        AudioMixerAttributes best = null;
        int bestScore = Integer.MIN_VALUE;
        for (AudioMixerAttributes mixer : audio.getSupportedMixerAttributes(dac)) {
            if (mixer.getMixerBehavior() != AudioMixerAttributes.MIXER_BEHAVIOR_DEFAULT) {
                continue;
            }
            AudioFormat f = mixer.getFormat();
            if (mask != 0 && f.getChannelMask() != mask) {
                continue;
            }
            int score = 0;
            if (f.getSampleRate() == format.sampleRate) score += 10_000;
            else if (f.getSampleRate() >= format.sampleRate) score += 5_000 - (f.getSampleRate() - format.sampleRate) / 100;
            else score += f.getSampleRate() / 100;

            int enc = f.getEncoding();
            if (enc == AudioFormat.ENCODING_PCM_FLOAT) score += 400;
            else if (enc == AudioFormat.ENCODING_PCM_32BIT) score += 300;
            else if (enc == AudioFormat.ENCODING_PCM_24BIT_PACKED) score += 200;
            else if (enc == AudioFormat.ENCODING_PCM_16BIT) score += 100;

            if (score > bestScore) {
                bestScore = score;
                best = mixer;
            }
        }
        if (best != null && audio.setPreferredMixerAttributes(mediaAttributes(), dac, best)) {
            sRequested = dac;
            Log.i(TAG, "preferred USB mixer " + best.getFormat().getSampleRate() + "Hz enc="
                    + best.getFormat().getEncoding() + " -> " + dac.getProductName());
            return 1;
        }
        clear(context);
        return 0;
    }

    @RequiresApi(34)
    private static synchronized void clear(Context context) {
        if (sRequested != null) {
            try {
                AudioManager audio = context.getSystemService(AudioManager.class);
                if (audio != null) {
                    audio.clearPreferredMixerAttributes(mediaAttributes(), sRequested);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "clear failed: " + e);
            }
            sRequested = null;
        }
    }
}
