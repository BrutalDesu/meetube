package com.newtube.mobile.addons;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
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
 * OpenSubsonic / Subsonic / Navidrome / Airsonic Hi-Res provider.
 * Uses salted MD5 token authentication ({@code t=md5(password + salt)}) by default and requests raw
 * un-transcoded streams ({@code format=raw}) so FLAC / 24-bit Hi-Res files pass intact into TuneDAC.
 */
public final class OpenSubsonicAddonProvider implements MusicAddonProvider {
    private static final String API_VERSION = "1.16.1";
    private static final String CLIENT_NAME = "TuneDAC";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SALT_CHARS = "0123456789abcdef";

    private static final OkHttpClient DEFAULT_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build();

    private final AddonManifest mManifest;
    private final OkHttpClient mClient;

    public OpenSubsonicAddonProvider(@NonNull AddonManifest manifest) {
        this(manifest, DEFAULT_CLIENT);
    }

    OpenSubsonicAddonProvider(@NonNull AddonManifest manifest, @NonNull OkHttpClient client) {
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
        JSONObject root = getJson("ping.view", Collections.emptyMap());
        return isSubsonicOk(root);
    }

    @NonNull
    @Override
    public List<AddonModels.AddonTrack> search(@NonNull String query, int limit) throws IOException {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("query", query);
        params.put("songCount", String.valueOf(Math.max(1, limit)));
        params.put("albumCount", "0");
        params.put("artistCount", "0");
        JSONObject root = getJson("search3.view", params);
        return parseSearchResponse(root);
    }

    @Nullable
    @Override
    public AddonModels.AddonCollection getAlbum(@NonNull String albumId) throws IOException {
        JSONObject root = getJson("getAlbum.view", Collections.singletonMap("id", albumId));
        return parseCollectionResponse(root, AddonModels.AddonCollection.Kind.ALBUM);
    }

    @Nullable
    @Override
    public AddonModels.AddonCollection getPlaylist(@NonNull String playlistId) throws IOException {
        JSONObject root = getJson("getPlaylist.view", Collections.singletonMap("id", playlistId));
        return parseCollectionResponse(root, AddonModels.AddonCollection.Kind.PLAYLIST);
    }

    @Nullable
    @Override
    public AddonModels.StreamResolution resolveStream(@NonNull AddonModels.AddonTrack track) throws IOException {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("id", track.trackId);
        params.put("format", "raw");
        String streamUrl = buildRestUrl("stream.view", params);
        String mimeType = AddonModels.mimeTypeForCodec(track.codec);
        return new AddonModels.StreamResolution(
                streamUrl,
                Collections.emptyMap(),
                mimeType,
                track.codec,
                track.sampleRateHz,
                track.bitDepth,
                0L);
    }

    @Nullable
    @Override
    public AddonModels.StreamResolution resolveStream(@NonNull String trackId) throws IOException {
        try {
            JSONObject root = getJson("getSong.view", Collections.singletonMap("id", trackId));
            JSONObject resp = root.optJSONObject("subsonic-response");
            JSONObject song = resp != null ? resp.optJSONObject("song") : null;
            if (song != null) {
                return resolveStream(parseTrackJson(song));
            }
        } catch (IOException ignored) {
            // Fall back to direct raw stream URL if server omits getSong.view metadata
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("id", trackId);
        params.put("format", "raw");
        return new AddonModels.StreamResolution(
                buildRestUrl("stream.view", params),
                Collections.emptyMap(),
                null,
                null,
                0,
                0,
                0L);
    }

    @NonNull
    public List<AddonModels.AddonTrack> parseSearchResponse(@NonNull JSONObject root) throws IOException {
        JSONObject resp = requireOkResponse(root);
        JSONObject result3 = resp.optJSONObject("searchResult3");
        if (result3 == null) {
            return Collections.emptyList();
        }
        return parseSongArray(result3.optJSONArray("song"));
    }

    @Nullable
    public AddonModels.AddonCollection parseCollectionResponse(
            @NonNull JSONObject root,
            @NonNull AddonModels.AddonCollection.Kind kind) throws IOException {
        JSONObject resp = requireOkResponse(root);
        JSONObject obj = kind == AddonModels.AddonCollection.Kind.ALBUM
                ? resp.optJSONObject("album")
                : resp.optJSONObject("playlist");
        if (obj == null) {
            return null;
        }
        JSONArray songArray = kind == AddonModels.AddonCollection.Kind.ALBUM
                ? obj.optJSONArray("song")
                : obj.optJSONArray("entry");
        List<AddonModels.AddonTrack> tracks = parseSongArray(songArray);
        String title = obj.optString("name", obj.optString("title", ""));
        String subtitle = obj.optString("artist", obj.optString("owner", ""));
        String coverId = obj.optString("coverArt", "");
        String artUrl = !coverId.isEmpty() ? buildCoverArtUrl(coverId) : null;
        return new AddonModels.AddonCollection(
                mManifest.id,
                obj.optString("id", ""),
                kind,
                title,
                subtitle,
                artUrl,
                tracks);
    }

    @NonNull
    public AddonModels.AddonTrack parseTrackJson(@NonNull JSONObject song) {
        String id = song.optString("id", "");
        String title = song.optString("title", "Unknown Title");
        String artist = song.optString("artist", "Unknown Artist");
        String album = song.optString("album", null);
        String albumId = song.optString("albumId", null);
        String artistId = song.optString("artistId", null);
        long durationMs = Math.max(0L, song.optLong("duration", 0L)) * 1000L;
        String coverId = song.optString("coverArt", "");
        String artUrl = !coverId.isEmpty() ? buildCoverArtUrl(coverId) : null;

        String suffix = song.optString("suffix", "").trim();
        if (suffix.isEmpty()) {
            String ct = song.optString("contentType", "");
            int slash = ct.indexOf('/');
            if (slash >= 0 && slash + 1 < ct.length()) {
                suffix = ct.substring(slash + 1);
            }
        }
        String codec = suffix.isEmpty() ? null : suffix.toUpperCase(Locale.US);
        int sampleRateHz = song.optInt("samplingRate", 0);
        int bitDepth = song.optInt("bitDepth", 0);
        int bitrateKbps = song.optInt("bitRate", 0);
        String badge = AddonModels.formatQualityBadge(codec, sampleRateHz, bitDepth, bitrateKbps);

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
                null);
    }

    @NonNull
    String buildRestUrl(@NonNull String view, @NonNull Map<String, String> extraParams) {
        String base = mManifest.baseUrl.endsWith("/rest")
                ? mManifest.baseUrl + "/" + view
                : mManifest.baseUrl + "/rest/" + view;
        Uri.Builder builder = Uri.parse(base).buildUpon();
        builder.appendQueryParameter("u", mManifest.username);
        if (mManifest.legacyAuth) {
            builder.appendQueryParameter("p", "enc:" + toHex(mManifest.secret.getBytes(StandardCharsets.UTF_8)));
        } else {
            String salt = randomSalt();
            String token = md5Hex(mManifest.secret + salt);
            builder.appendQueryParameter("t", token);
            builder.appendQueryParameter("s", salt);
        }
        builder.appendQueryParameter("v", API_VERSION);
        builder.appendQueryParameter("c", CLIENT_NAME);
        builder.appendQueryParameter("f", "json");
        for (Map.Entry<String, String> entry : extraParams.entrySet()) {
            if (entry.getValue() != null) {
                builder.appendQueryParameter(entry.getKey(), entry.getValue());
            }
        }
        return builder.build().toString();
    }

    @Nullable
    private String buildCoverArtUrl(@NonNull String coverId) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("id", coverId);
        params.put("size", "544");
        return buildRestUrl("getCoverArt.view", params);
    }

    @NonNull
    private JSONObject getJson(@NonNull String view, @NonNull Map<String, String> params) throws IOException {
        String url = buildRestUrl(view, params);
        Request req = new Request.Builder().url(url).get().build();
        try (Response res = mClient.newCall(req).execute()) {
            if (!res.isSuccessful()) {
                throw new IOException("HTTP " + res.code() + " from " + mManifest.name);
            }
            ResponseBody body = res.body();
            if (body == null) {
                throw new IOException("Empty response from " + mManifest.name);
            }
            try {
                return new JSONObject(body.string());
            } catch (JSONException e) {
                throw new IOException("Invalid JSON from " + mManifest.name, e);
            }
        }
    }

    @NonNull
    private List<AddonModels.AddonTrack> parseSongArray(@Nullable JSONArray arr) {
        if (arr == null) {
            return Collections.emptyList();
        }
        List<AddonModels.AddonTrack> out = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject song = arr.optJSONObject(i);
            if (song != null && !song.optBoolean("isDir", false)) {
                out.add(parseTrackJson(song));
            }
        }
        return out;
    }

    private static boolean isSubsonicOk(@Nullable JSONObject root) {
        if (root == null) return false;
        JSONObject resp = root.optJSONObject("subsonic-response");
        return resp != null && "ok".equalsIgnoreCase(resp.optString("status"));
    }

    @NonNull
    private JSONObject requireOkResponse(@NonNull JSONObject root) throws IOException {
        JSONObject resp = root.optJSONObject("subsonic-response");
        if (resp == null) {
            throw new IOException("Missing subsonic-response envelope from " + mManifest.name);
        }
        if (!"ok".equalsIgnoreCase(resp.optString("status"))) {
            JSONObject err = resp.optJSONObject("error");
            String msg = err != null ? err.optString("message", "OpenSubsonic error") : "OpenSubsonic error";
            throw new IOException(msg);
        }
        return resp;
    }

    @NonNull
    private static String randomSalt() {
        char[] chars = new char[8];
        for (int i = 0; i < chars.length; i++) {
            chars[i] = SALT_CHARS.charAt(RANDOM.nextInt(SALT_CHARS.length()));
        }
        return new String(chars);
    }

    @NonNull
    static String md5Hex(@NonNull String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return toHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }

    @NonNull
    private static String toHex(@NonNull byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
