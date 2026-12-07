package com.newtube.mobile.player;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;

import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Tracks the active decoded stream format and audio sink configuration so the player and equalizer
 * UI can show a live audio path badge (e.g. {@code FLAC • 96 kHz • 32-bit Float → Rust DSP}).
 */
public final class AudioPathMonitor {
    private static volatile String sSourceCodec = "";
    private static volatile int sSourceRateHz = 0;
    private static volatile int sSourceBitDepth = 0;
    private static volatile String sAddonOverrideCodec = "";
    private static volatile int sAddonOverrideRateHz = 0;
    private static volatile int sAddonOverrideBitDepth = 0;

    private static volatile int sSinkRateHz = 0;
    private static volatile int sSinkEncoding = C.ENCODING_INVALID;
    @Nullable private static volatile String sUsbDacName;
    private static volatile boolean sUsbHighRate;
    private static volatile boolean sBitPerfect;

    private static volatile boolean sRustEngineActive;
    private static volatile int sRustOutputRateHz;
    private static volatile String sRustDeckCodec = "";
    private static volatile int sRustDeckRateHz;
    private static volatile int sRustDeckBits;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    private AudioPathMonitor() {
    }

    public static void addListener(Runnable listener) {
        LISTENERS.addIfAbsent(listener);
    }

    public static void removeListener(Runnable listener) {
        LISTENERS.remove(listener);
    }

    /** Optional codec/bit-depth metadata hint supplied by an external Hi-Res addon resolver. */
    public static void setAddonStreamHint(@Nullable String codec, int sampleRateHz, int bitDepth) {
        sAddonOverrideCodec = codec != null ? codec.trim().toUpperCase(Locale.US) : "";
        sAddonOverrideRateHz = sampleRateHz;
        sAddonOverrideBitDepth = bitDepth;
        notifyListeners();
    }

    public static void clearAddonStreamHint() {
        setAddonStreamHint(null, 0, 0);
    }

    public static void setRustEngineStatus(
            boolean active, int aaudioRateHz, @Nullable String codec, int deckRateHz, int bitDepth) {
        boolean changed = sRustEngineActive != active
                || sRustOutputRateHz != aaudioRateHz
                || sRustDeckRateHz != deckRateHz
                || sRustDeckBits != bitDepth
                || !String.valueOf(sRustDeckCodec).equals(String.valueOf(codec != null ? codec : ""));
        sRustEngineActive = active;
        sRustOutputRateHz = Math.max(0, aaudioRateHz);
        sRustDeckCodec = codec != null ? codec.trim().toUpperCase(Locale.US) : "";
        sRustDeckRateHz = Math.max(0, deckRateHz);
        sRustDeckBits = Math.max(0, bitDepth);
        if (changed) {
            notifyListeners();
        }
    }

    public static void clearRustEngineStatus() {
        setRustEngineStatus(false, 0, null, 0, 0);
    }

    public static void onInputFormatChanged(@Nullable Format format) {
        if (format == null) {
            return;
        }
        String codec = formatCodecLabel(format);
        if (isPcmFormat(format)) {
            // Media3 first reports the renderer's decoded PCM input. Do not replace a known
            // upstream container codec/rate (Opus, AAC-LC, FLAC, ...) with generic PCM 48 kHz
            // merely because decoded PCM reached AudioSink. A genuinely PCM-only stream still
            // reports PCM when no upstream codec is known.
            if (sSourceCodec.isEmpty() || isGenericPcmCodec(sSourceCodec)) {
                sSourceCodec = codec;
                sSourceRateHz = Math.max(0, format.sampleRate);
                sSourceBitDepth = bitDepthOf(format.pcmEncoding);
            }
            notifyListeners();
            return;
        }
        sSourceCodec = codec;
        sSourceRateHz = Math.max(0, format.sampleRate);
        sSourceBitDepth = bitDepthOf(format.pcmEncoding);
        notifyListeners();
    }

    /**
     * Refresh source metadata from Media3's actually selected audio track. Tracks/Format retains
     * the container codec and source sample rate even when the sink receives decoded PCM 16-bit /
     * PCM float at the HAL rate. Called on every tracks change; explicit renderer format events
     * continue to refine the same selected track.
     */
    public static void onTracksChanged(@Nullable androidx.media3.common.Tracks tracks) {
        if (tracks == null) {
            return;
        }
        Format selectedAudio = null;
        for (androidx.media3.common.Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != C.TRACK_TYPE_AUDIO) {
                continue;
            }
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSelected(i)) {
                    continue;
                }
                selectedAudio = group.getTrackFormat(i);
                break;
            }
            if (selectedAudio != null) {
                break;
            }
        }
        if (selectedAudio == null) {
            return;
        }
        String codec = formatCodecLabel(selectedAudio);
        sSourceCodec = codec;
        sSourceRateHz = Math.max(0, selectedAudio.sampleRate);
        sSourceBitDepth = bitDepthOf(selectedAudio.pcmEncoding);
        notifyListeners();
    }

    public static void onSinkConfigured(
            int rateHz,
            int pcmEncoding,
            @Nullable String usbDacName,
            boolean usbHighRate,
            boolean bitPerfect) {
        sSinkRateHz = Math.max(0, rateHz);
        sSinkEncoding = pcmEncoding;
        sUsbDacName = usbDacName;
        sUsbHighRate = usbHighRate;
        sBitPerfect = bitPerfect;
        notifyListeners();
    }

    public static String badge() {
        if (sRustEngineActive && !sBitPerfect) {
            String codec = !sAddonOverrideCodec.isEmpty() ? sAddonOverrideCodec
                    : (!sRustDeckCodec.isEmpty() ? sRustDeckCodec : sSourceCodec);
            // Decoded-PCM sink reports never erase a known upstream Opus/AAC-LC/FLAC/... label.
            if (isGenericPcmCodec(codec) && !sSourceCodec.isEmpty() && !isGenericPcmCodec(sSourceCodec)) {
                codec = sSourceCodec;
            }
            int rateHz = sRustDeckRateHz > 0 ? sRustDeckRateHz
                    : (sAddonOverrideRateHz > 0 ? sAddonOverrideRateHz : sRustOutputRateHz);
            int bitDepth = sRustDeckBits > 0 ? sRustDeckBits : sAddonOverrideBitDepth;
            StringBuilder rust = new StringBuilder();
            if (!codec.isEmpty()) {
                rust.append(codec);
            }
            if (rateHz > 0) {
                if (rust.length() > 0) rust.append(" \u2022 ");
                rust.append(formatSampleRate(rateHz));
            }
            if (bitDepth > 0) {
                if (rust.length() > 0) rust.append(" \u2022 ");
                rust.append(bitDepth).append("-bit");
            }
            if (rust.length() > 0) {
                rust.append(" \u2192 ");
            }
            rust.append("Rust Engine \u2022 AAudio Float");
            if (sRustOutputRateHz > 0 && sRustOutputRateHz != rateHz) {
                rust.append(" (").append(formatSampleRate(sRustOutputRateHz)).append(")");
            }
            return rust.toString();
        }
        String codec = !sAddonOverrideCodec.isEmpty() ? sAddonOverrideCodec : sSourceCodec;
        if (isGenericPcmCodec(codec)) {
            // Never let the sink's PCM encoding hide the selected container's real codec.
            codec = !sSourceCodec.isEmpty() ? sSourceCodec : codec;
        }
        int rateHz = sSinkRateHz > 0 ? sSinkRateHz
                : (sSourceRateHz > 0 ? sSourceRateHz : sAddonOverrideRateHz);
        int bitDepth = sSinkEncoding != C.ENCODING_INVALID
                ? bitDepthOf(sSinkEncoding)
                : (sSourceBitDepth > 0 ? sSourceBitDepth : sAddonOverrideBitDepth);

        if (codec.isEmpty() && rateHz <= 0) {
            return "64-bit Float \u2192 Rust DSP (Standby)";
        }

        StringBuilder sb = new StringBuilder();
        if (!codec.isEmpty()) {
            sb.append(codec);
        }
        if (rateHz > 0) {
            if (sb.length() > 0) sb.append(" \u2022 ");
            sb.append(formatSampleRate(rateHz));
        }
        if (sBitPerfect) {
            if (sb.length() > 0) sb.append(" \u2022 ");
            if (bitDepth > 0) {
                sb.append(bitDepth).append("-bit ");
            }
            sb.append("USB Bit-Perfect (DSP bypassed)");
            return sb.toString();
        }
        if (sSinkEncoding == C.ENCODING_PCM_FLOAT) {
            sb.append(" \u2022 32-bit Float");
        } else if (bitDepth > 0) {
            sb.append(" \u2022 ").append(bitDepth).append("-bit");
        }
        sb.append(sUsbHighRate && sUsbDacName != null
                ? " \u2192 Rust DSP (USB Hi-Res)"
                : " \u2192 Rust DSP");
        return sb.toString();
    }

    private static String formatSampleRate(int rateHz) {
        if (rateHz % 1000 == 0) {
            return (rateHz / 1000) + " kHz";
        }
        return String.format(Locale.US, "%.1f kHz", rateHz / 1000.0);
    }

    /** Real upstream container/source codec currently selected, or empty. */
    public static String sourceCodec() {
        return sSourceCodec;
    }

    /** Real upstream container/source codec, never inferred from decoded PCM at the sink. */
    public static String formatCodecLabel(@Nullable Format format) {
        if (format == null) return "PCM";
        String mime = format.sampleMimeType != null ? format.sampleMimeType : format.containerMimeType;
        if (mime == null) return "PCM";
        switch (mime) {
            case MimeTypes.AUDIO_FLAC: return "FLAC";
            case MimeTypes.AUDIO_ALAC: return "ALAC";
            case MimeTypes.AUDIO_OPUS: return "Opus";
            case MimeTypes.AUDIO_AAC:
            case MimeTypes.AUDIO_MP4: return aacCodecLabel(format);
            case MimeTypes.AUDIO_MPEG: return "MP3";
            case MimeTypes.AUDIO_VORBIS: return "Vorbis";
            case MimeTypes.AUDIO_E_AC3:
            case MimeTypes.AUDIO_E_AC3_JOC: return "Dolby Digital+";
            case MimeTypes.AUDIO_AC3: return "AC-3";
            case MimeTypes.AUDIO_TRUEHD: return "TrueHD";
            case MimeTypes.AUDIO_DTS:
            case MimeTypes.AUDIO_DTS_HD: return "DTS";
            case MimeTypes.AUDIO_RAW: return "PCM";
            default:
                int slash = mime.indexOf('/');
                return (slash >= 0 ? mime.substring(slash + 1) : mime).toUpperCase(Locale.US);
        }
    }

    private static String aacCodecLabel(Format format) {
        String codecs = format.codecs == null ? "" : format.codecs.toLowerCase(Locale.US);
        String id = format.id == null ? "" : format.id;
        if (codecs.contains("mp4a.40.5") || codecs.contains("mp4a.40.29")) return "AAC-HE SBR";
        if (id.equals("139") || id.startsWith("139-") || id.equals("599") || id.startsWith("599-")) return "AAC-HE SBR";
        if (codecs.contains("mp4a.40.2")) return "AAC-LC";
        if (id.equals("140") || id.startsWith("140-") || id.equals("141") || id.startsWith("141-")) return "AAC-LC";
        if (codecs.contains("mp4a.40.1")) return "AAC-Main";
        // YouTube's MP4A AAC streams default to AAC-LC; don't infer HE-AAC merely from a low
        // source rate when profile markers are absent.
        return codecs.startsWith("mp4a") || codecs.isEmpty() ? "AAC-LC" : "AAC";
    }

    private static boolean isPcmFormat(Format format) {
        String mime = format.sampleMimeType != null ? format.sampleMimeType : format.containerMimeType;
        return MimeTypes.AUDIO_RAW.equals(mime);
    }

    private static boolean isGenericPcmCodec(@Nullable String codec) {
        if (codec == null || codec.isEmpty()) return true;
        String normalized = codec.trim().toUpperCase(Locale.US);
        return normalized.equals("PCM")
                || normalized.startsWith("PCM ")
                || normalized.startsWith("PCM·")
                || normalized.startsWith("PCM ·")
                || normalized.equals("RAW");
    }

    private static int bitDepthOf(int pcmEncoding) {
        switch (pcmEncoding) {
            case C.ENCODING_PCM_16BIT: return 16;
            case C.ENCODING_PCM_24BIT:
            case C.ENCODING_PCM_24BIT_BIG_ENDIAN: return 24;
            case C.ENCODING_PCM_32BIT:
            case C.ENCODING_PCM_32BIT_BIG_ENDIAN:
            case C.ENCODING_PCM_FLOAT: return 32;
            default: return 0;
        }
    }

    private static void notifyListeners() {
        if (LISTENERS.isEmpty()) return;
        Runnable task = () -> {
            for (Runnable r : LISTENERS) {
                r.run();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            MAIN.post(task);
        }
    }
}
