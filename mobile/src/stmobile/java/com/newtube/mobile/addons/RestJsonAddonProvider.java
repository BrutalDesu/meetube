package com.newtube.mobile.addons;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Generic configurable REST/JSON manifest provider for community-hosted Hi-Res music catalogs.
 */
public final class RestJsonAddonProvider implements MusicAddonProvider {
    private static final OkHttpClient DEFAULT_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build();

    private final AddonManifest mManifest;
    private final OkHttpClient mClient;

    public RestJsonAddonProvider(@NonNull AddonManifest manifest) {
        this(manifest, DEFAULT_CLIENT);
    }

    RestJsonAddonProvider(@NonNull AddonManifest manifest, @NonNull OkHttpClient client) {
        mManifest = manifest;
        mClient = client;
    }

    @NonNull
    @Override
    public AddonManifest manifest() {
        return mManifest;
    }

    @Override
    public boolean testConnection() throws IOException {
        String url = buildUrl(mManifest.pingPath, null, null, 0);
        Request.Builder rb = new Request.Builder().url(url).get();
        applyAuthHeaders(rb);
        try (Response res = mClient.newCall(rb.build()).execute()) {
            return res.isSuccessful();
        }
    }

    @NonNull
    @Override
    public List<AddonModels.AddonTrack> search(@NonNull String query, int limit) throws IOException {
        String url = buildUrl(mManifest.searchPath, query, null, Math.max(1, limit));
        String body = executeGet(url);
        try {
            return parseTrackList(body);
        } catch (JSONException e) {
            throw new IOException("Invalid search JSON from " + mManifest.name, e);
        }
    }

    @Nullable
    @Override
    public AddonModels.AddonCollection getAlbum(@NonNull String albumId) throws IOException {
        return fetchCollection(mManifest.albumPath, albumId, AddonModels.AddonCollection.Kind.ALBUM);
    }

    @Nullable
    @Override
    public AddonModels.AddonCollection getPlaylist(@NonNull String playlistId) throws IOException {
        return fetchCollection(mManifest.playlistPath, playlistId, AddonModels.AddonCollection.Kind.PLAYLIST);
    }

    @Nullable
    @Override
    public AddonModels.StreamResolution resolveStream(@NonNull AddonModels.AddonTrack track) throws IOException {
        if (track.streamUrl != null && !track.streamUrl.trim().isEmpty()) {
            return new AddonModels.StreamResolution(
                    track.streamUrl.trim(),
                    buildDefaultHeaders(),
                    AddonModels.mimeTypeForCodec(track.codec),
                    track.codec,
                    track.sampleRateHz,
                    track.bitDepth,
                    0L);
        }
        return resolveStream(track.trackId);
    }

    @Nullable
    @Override
    public AddonModels.StreamResolution resolveStream(@NonNull String trackId) throws IOException {
        String url = buildUrl(mManifest.resolvePath, null, trackId, 0);
        String body = executeGet(url);
        try {
            return parseStreamResolution(new JSONObject(body));
        } catch (JSONException e) {
            throw new IOException("Invalid stream resolution JSON from " + mManifest.name, e);
        }
    }

    @NonNull
    public List<AddonModels.AddonTrack> parseTrackList(@NonNull String rawJson) throws JSONException {
        Object parsed = new JSONTokener(rawJson).nextValue();
        JSONArray array = null;
        if (parsed instanceof JSONArray) {
            array = (JSONArray) parsed;
        } else if (parsed instanceof JSONObject) {
            JSONObject obj = (JSONObject) parsed;
            array = firstArray(obj, mManifest.itemsField, "tracks", "items", "results", "data", "songs");
        }
        if (array == null) {
            return Collections.emptyList();
        }
        List<AddonModels.AddonTrack> tracks = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item != null) {
                tracks.add(parseTrackJson(item));
            }
        }
        return tracks;
    }

    @NonNull
    public AddonModels.AddonTrack parseTrackJson(@NonNull JSONObject item) {
        String id = item.optString("id", item.optString("trackId", ""));
        String title = item.optString("title", item.optString("name", "Unknown Title"));
        String artist = item.optString("artist", item.optString("artistName", "Unknown Artist"));
        String album = nonEmptyOrNull(item.optString("album", item.optString("albumTitle", "")));
        String albumId = nonEmptyOrNull(item.optString("albumId", ""));
        String artistId = nonEmptyOrNull(item.optString("artistId", ""));
        long durationMs = item.has("durationMs")
                ? Math.max(0L, item.optLong("durationMs", 0L))
                : Math.max(0L, item.optLong("duration", item.optLong("durationSec", 0L))) * 1000L;
        String artUrl = nonEmptyOrNull(item.optString("artUrl", item.optString("cover", item.optString("artwork", ""))));

        String codec = nonEmptyOrNull(item.optString("codec", item.optString("format", "")));
        if (codec != null) {
            codec = codec.toUpperCase(Locale.US);
        }
        int sampleRateHz = item.optInt("sampleRateHz", item.optInt("sample_rate", item.optInt("samplingRate", 0)));
        int bitDepth = item.optInt("bitDepth", item.optInt("bit_depth", 0));
        int bitrateKbps = item.optInt("bitrateKbps", item.optInt("bitrate", 0));
        String explicitBadge = nonEmptyOrNull(item.optString("qualityLabel", item.optString("quality", "")));
        String badge = explicitBadge != null
                ? explicitBadge
                : AddonModels.formatQualityBadge(codec, sampleRateHz, bitDepth, bitrateKbps);
        String streamUrl = nonEmptyOrNull(item.optString("streamUrl", item.optString("url", "")));

        return new AddonModels.AddonTrack(
                mManifest.id,
                id,
                title,
                artist,
                album,
                albumId,
                artistId,
                durationMs,
                artUrl,
                badge,
                codec,
                sampleRateHz,
                bitDepth,
                bitrateKbps,
                streamUrl);
    }

    @NonNull
    public AddonModels.StreamResolution parseStreamResolution(@NonNull JSONObject obj) throws JSONException {
        String streamUrl = nonEmptyOrNull(obj.optString("url", obj.optString("streamUrl", "")));
        if (streamUrl == null) {
            throw new JSONException("Stream response missing url");
        }
        Map<String, String> headers = buildDefaultHeaders();
        JSONObject extraHeaders = obj.optJSONObject("headers");
        if (extraHeaders != null) {
            Iterator<String> keys = extraHeaders.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String v = extraHeaders.optString(k, null);
                if (v != null) {
                    headers.put(k, v);
                }
            }
        }
        String codec = nonEmptyOrNull(obj.optString("codec", obj.optString("format", "")));
        if (codec != null) codec = codec.toUpperCase(Locale.US);
        String mimeType = nonEmptyOrNull(obj.optString("mimeType", obj.optString("mime", "")));
        if (mimeType == null) {
            mimeType = AddonModels.mimeTypeForCodec(codec);
        }
        int sampleRateHz = obj.optInt("sampleRateHz", obj.optInt("sample_rate", 0));
        int bitDepth = obj.optInt("bitDepth", obj.optInt("bit_depth", 0));
        long expiresAt = obj.optLong("expiresAtEpochMs", 0L);

        return new AddonModels.StreamResolution(
                streamUrl,
                headers,
                mimeType,
                codec,
                sampleRateHz,
                bitDepth,
                expiresAt);
    }

    @Nullable
    private AddonModels.AddonCollection fetchCollection(
            @NonNull String pathTemplate,
            @NonNull String collectionId,
            @NonNull AddonModels.AddonCollection.Kind kind) throws IOException {
        String url = buildUrl(pathTemplate, null, collectionId, 100);
        String body = executeGet(url);
        try {
            JSONObject obj = new JSONObject(body);
            String title = obj.optString("title", obj.optString("name", collectionId));
            String subtitle = nonEmptyOrNull(obj.optString("artist", obj.optString("subtitle", "")));
            String artUrl = nonEmptyOrNull(obj.optString("artUrl", obj.optString("cover", "")));
            List<AddonModels.AddonTrack> tracks = parseTrackList(body);
            return new AddonModels.AddonCollection(mManifest.id, collectionId, kind, title, subtitle, artUrl, tracks);
        } catch (JSONException e) {
            throw new IOException("Invalid collection JSON from " + mManifest.name, e);
        }
    }

    @NonNull
    String buildUrl(
            @NonNull String pathTemplate,
            @Nullable String query,
            @Nullable String id,
            int limit) {
        String path = pathTemplate.startsWith("http://") || pathTemplate.startsWith("https://")
                ? pathTemplate
                : mManifest.baseUrl + (pathTemplate.startsWith("/") ? pathTemplate : "/" + pathTemplate);
        if (query != null) {
            path = path.replace("{query}", encodeComponent(query));
        }
        if (id != null) {
            path = path.replace("{id}", encodeComponent(id));
        }
        path = path.replace("{limit}", String.valueOf(limit));
        return path;
    }

    @NonNull
    private Map<String, String> buildDefaultHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        if (!mManifest.secret.isEmpty()) {
            headers.put(mManifest.authHeaderName, mManifest.authHeaderPrefix + mManifest.secret);
        }
        return headers;
    }

    private void applyAuthHeaders(@NonNull Request.Builder rb) {
        for (Map.Entry<String, String> e : buildDefaultHeaders().entrySet()) {
            rb.header(e.getKey(), e.getValue());
        }
    }

    @NonNull
    private String executeGet(@NonNull String url) throws IOException {
        Request.Builder rb = new Request.Builder().url(url).get();
        applyAuthHeaders(rb);
        try (Response res = mClient.newCall(rb.build()).execute()) {
            if (!res.isSuccessful()) {
                throw new IOException("HTTP " + res.code() + " from " + mManifest.name);
            }
            ResponseBody body = res.body();
            if (body == null) {
                throw new IOException("Empty response from " + mManifest.name);
            }
            return body.string();
        }
    }

    @Nullable
    private static JSONArray firstArray(@NonNull JSONObject obj, String... keys) {
        for (String key : keys) {
            if (key == null || key.isEmpty()) continue;
            JSONArray arr = obj.optJSONArray(key);
            if (arr != null) {
                return arr;
            }
        }
        return null;
    }

    @Nullable
    private static String nonEmptyOrNull(@Nullable String val) {
        if (val == null) return null;
        String trimmed = val.trim();
        return trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed) ? null : trimmed;
    }

    @NonNull
    private static String encodeComponent(@NonNull String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
