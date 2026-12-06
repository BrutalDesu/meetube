package com.newtube.mobile.addons;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.MimeTypes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Core domain models for external modular Hi-Res music addons.
 */
public final class AddonModels {
    public static final String URI_PREFIX = "addon://";

    private AddonModels() {
    }

    public static final class AddonCapabilities {
        public final boolean search;
        public final boolean albums;
        public final boolean playlists;
        public final boolean lossless;
        public final boolean hiRes;

        public AddonCapabilities(
                boolean search,
                boolean albums,
                boolean playlists,
                boolean lossless,
                boolean hiRes) {
            this.search = search;
            this.albums = albums;
            this.playlists = playlists;
            this.lossless = lossless;
            this.hiRes = hiRes;
        }
    }

    public static final class AddonTrack {
        public final String providerId;
        public final String trackId;
        public final String title;
        public final String artist;
        @Nullable public final String album;
        @Nullable public final String albumId;
        @Nullable public final String artistId;
        public final long durationMs;
        @Nullable public final String artUrl;
        @Nullable public final String qualityLabel;
        @Nullable public final String codec;
        public final int sampleRateHz;
        public final int bitDepth;
        public final int bitrateKbps;
        @Nullable public final String streamUrl;

        public AddonTrack(
                @NonNull String providerId,
                @NonNull String trackId,
                @NonNull String title,
                @NonNull String artist,
                @Nullable String album,
                @Nullable String albumId,
                @Nullable String artistId,
                long durationMs,
                @Nullable String artUrl,
                @Nullable String qualityLabel,
                @Nullable String codec,
                int sampleRateHz,
                int bitDepth,
                int bitrateKbps,
                @Nullable String streamUrl) {
            this.providerId = providerId;
            this.trackId = trackId;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.albumId = albumId;
            this.artistId = artistId;
            this.durationMs = durationMs;
            this.artUrl = artUrl;
            this.qualityLabel = qualityLabel;
            this.codec = codec;
            this.sampleRateHz = sampleRateHz;
            this.bitDepth = bitDepth;
            this.bitrateKbps = bitrateKbps;
            this.streamUrl = streamUrl;
        }

        @NonNull
        public String addonUri() {
            return makeAddonUri(providerId, trackId);
        }

        @NonNull
        public String effectiveQualityLabel() {
            if (qualityLabel != null && !qualityLabel.trim().isEmpty()) {
                return qualityLabel.trim();
            }
            return formatQualityBadge(codec, sampleRateHz, bitDepth, bitrateKbps);
        }
    }

    public static final class AddonCollection {
        public enum Kind {
            ALBUM, PLAYLIST, ARTIST
        }

        public final String providerId;
        public final String collectionId;
        public final Kind kind;
        public final String title;
        @Nullable public final String subtitle;
        @Nullable public final String artUrl;
        public final List<AddonTrack> tracks;

        public AddonCollection(
                @NonNull String providerId,
                @NonNull String collectionId,
                @NonNull Kind kind,
                @NonNull String title,
                @Nullable String subtitle,
                @Nullable String artUrl,
                @NonNull List<AddonTrack> tracks) {
            this.providerId = providerId;
            this.collectionId = collectionId;
            this.kind = kind;
            this.title = title;
            this.subtitle = subtitle;
            this.artUrl = artUrl;
            this.tracks = Collections.unmodifiableList(new ArrayList<>(tracks));
        }
    }

    public static final class StreamResolution {
        public final String url;
        public final Map<String, String> headers;
        @Nullable public final String mimeType;
        @Nullable public final String codecLabel;
        public final int sampleRateHz;
        public final int bitDepth;
        public final long expiresAtEpochMs;

        public StreamResolution(
                @NonNull String url,
                @Nullable Map<String, String> headers,
                @Nullable String mimeType,
                @Nullable String codecLabel,
                int sampleRateHz,
                int bitDepth,
                long expiresAtEpochMs) {
            this.url = url;
            this.headers = headers != null
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(headers))
                    : Collections.emptyMap();
            this.mimeType = mimeType;
            this.codecLabel = codecLabel;
            this.sampleRateHz = sampleRateHz;
            this.bitDepth = bitDepth;
            this.expiresAtEpochMs = expiresAtEpochMs;
        }
    }

    public static final class ParsedAddonUri {
        public final String providerId;
        public final String trackId;

        ParsedAddonUri(String providerId, String trackId) {
            this.providerId = providerId;
            this.trackId = trackId;
        }
    }

    public static boolean isAddonUri(@Nullable String uri) {
        return uri != null && uri.startsWith(URI_PREFIX) && parseAddonUri(uri) != null;
    }

    @NonNull
    public static String makeAddonUri(@NonNull String providerId, @NonNull String trackId) {
        return URI_PREFIX + Uri.encode(providerId) + "/" + Uri.encode(trackId);
    }

    @Nullable
    public static ParsedAddonUri parseAddonUri(@Nullable String uri) {
        if (uri == null || !uri.startsWith(URI_PREFIX)) {
            return null;
        }
        int start = URI_PREFIX.length();
        int slash = uri.indexOf('/', start);
        if (slash <= start || slash + 1 >= uri.length()) {
            return null;
        }
        String providerId = Uri.decode(uri.substring(start, slash));
        String trackId = Uri.decode(uri.substring(slash + 1));
        if (providerId.isEmpty() || trackId.isEmpty()) {
            return null;
        }
        return new ParsedAddonUri(providerId, trackId);
    }

    @Nullable
    public static String formatDuration(long durationMs) {
        if (durationMs <= 0) {
            return null;
        }
        long totalSec = durationMs / 1000L;
        return String.format(Locale.US, "%d:%02d", totalSec / 60L, totalSec % 60L);
    }

    @NonNull
    public static String formatSampleRate(int rateHz) {
        if (rateHz <= 0) {
            return "";
        }
        if (rateHz % 1000 == 0) {
            return (rateHz / 1000) + " kHz";
        }
        return String.format(Locale.US, "%.1f kHz", rateHz / 1000.0);
    }

    @NonNull
    public static String formatQualityBadge(
            @Nullable String codec,
            int sampleRateHz,
            int bitDepth,
            int bitrateKbps) {
        String cleanCodec = codec != null ? codec.trim().toUpperCase(Locale.US) : "";
        StringBuilder sb = new StringBuilder();
        if (!cleanCodec.isEmpty()) {
            sb.append(cleanCodec);
        }
        if (bitDepth > 0 && sampleRateHz > 0) {
            if (sb.length() > 0) sb.append(" ");
            sb.append(bitDepth).append("-bit/").append(formatSampleRate(sampleRateHz));
        } else if (sampleRateHz > 0) {
            if (sb.length() > 0) sb.append(" ");
            sb.append(formatSampleRate(sampleRateHz));
        } else if (bitDepth > 0) {
            if (sb.length() > 0) sb.append(" ");
            sb.append(bitDepth).append("-bit");
        } else if (bitrateKbps > 0) {
            if (sb.length() > 0) sb.append(" ");
            sb.append(bitrateKbps).append(" kbps");
        } else if ("FLAC".equals(cleanCodec) || "ALAC".equals(cleanCodec)
                || "WAV".equals(cleanCodec) || "AIFF".equals(cleanCodec)) {
            sb.append(" Lossless");
        }
        return sb.toString();
    }

    @Nullable
    public static String mimeTypeForCodec(@Nullable String codec) {
        if (codec == null) {
            return null;
        }
        switch (codec.trim().toUpperCase(Locale.US)) {
            case "FLAC":
                return MimeTypes.AUDIO_FLAC;
            case "ALAC":
                return MimeTypes.AUDIO_ALAC;
            case "WAV":
            case "PCM":
                return MimeTypes.AUDIO_RAW;
            case "OPUS":
                return MimeTypes.AUDIO_OPUS;
            case "OGG":
            case "VORBIS":
                return MimeTypes.AUDIO_VORBIS;
            case "MP3":
                return MimeTypes.AUDIO_MPEG;
            case "AAC":
            case "M4A":
                return MimeTypes.AUDIO_AAC;
            default:
                return null;
        }
    }
}
