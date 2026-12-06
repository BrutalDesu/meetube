package com.newtube.mobile.addons;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;
import java.util.UUID;

/**
 * Serializable JSON manifest schema for external Hi-Res music addons (OpenSubsonic / Subsonic or
 * configurable community REST/JSON endpoints).
 */
public final class AddonManifest {
    public static final String TYPE_OPENSUBSONIC = "opensubsonic";
    public static final String TYPE_REST_JSON = "rest_json";

    public final String id;
    public final String name;
    public final String version;
    public final String type;
    public final String baseUrl;
    public final boolean enabled;
    public final int priority;
    public final String username;
    public final String secret;
    public final boolean legacyAuth;
    public final AddonModels.AddonCapabilities capabilities;

    // Optional REST/JSON manifest templates
    public final String pingPath;
    public final String searchPath;
    public final String resolvePath;
    public final String albumPath;
    public final String playlistPath;
    public final String authHeaderName;
    public final String authHeaderPrefix;
    public final String itemsField;

    public AddonManifest(
            @NonNull String id,
            @NonNull String name,
            @NonNull String version,
            @NonNull String type,
            @NonNull String baseUrl,
            boolean enabled,
            int priority,
            @Nullable String username,
            @Nullable String secret,
            boolean legacyAuth,
            @NonNull AddonModels.AddonCapabilities capabilities,
            @Nullable String pingPath,
            @Nullable String searchPath,
            @Nullable String resolvePath,
            @Nullable String albumPath,
            @Nullable String playlistPath,
            @Nullable String authHeaderName,
            @Nullable String authHeaderPrefix,
            @Nullable String itemsField) {
        this.id = id;
        this.name = name;
        this.version = version;
        this.type = normalizeType(type);
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.enabled = enabled;
        this.priority = priority;
        this.username = username != null ? username : "";
        this.secret = secret != null ? secret : "";
        this.legacyAuth = legacyAuth;
        this.capabilities = capabilities;
        this.pingPath = nonEmpty(pingPath, "/health");
        this.searchPath = nonEmpty(searchPath, "/search?q={query}&limit={limit}");
        this.resolvePath = nonEmpty(resolvePath, "/tracks/{id}/stream");
        this.albumPath = nonEmpty(albumPath, "/albums/{id}");
        this.playlistPath = nonEmpty(playlistPath, "/playlists/{id}");
        this.authHeaderName = nonEmpty(authHeaderName, "Authorization");
        this.authHeaderPrefix = authHeaderPrefix != null ? authHeaderPrefix : "Bearer ";
        this.itemsField = nonEmpty(itemsField, "tracks");
    }

    public static AddonManifest openSubsonicTemplate(
            @NonNull String name,
            @NonNull String baseUrl,
            @NonNull String username,
            @NonNull String password) {
        return new AddonManifest(
                slugify(name),
                name.trim(),
                "1.0.0",
                TYPE_OPENSUBSONIC,
                baseUrl,
                true,
                0,
                username.trim(),
                password,
                false,
                new AddonModels.AddonCapabilities(true, true, true, true, true),
                null, null, null, null, null, null, null, null);
    }

    public static AddonManifest restJsonTemplate(
            @NonNull String name,
            @NonNull String baseUrl,
            @Nullable String bearerToken) {
        return new AddonManifest(
                slugify(name),
                name.trim(),
                "1.0.0",
                TYPE_REST_JSON,
                baseUrl,
                true,
                0,
                "",
                bearerToken != null ? bearerToken.trim() : "",
                false,
                new AddonModels.AddonCapabilities(true, true, true, true, true),
                "/health",
                "/search?q={query}&limit={limit}",
                "/tracks/{id}/stream",
                "/albums/{id}",
                "/playlists/{id}",
                "Authorization",
                "Bearer ",
                "tracks");
    }

    public AddonManifest withEnabled(boolean nextEnabled) {
        return new AddonManifest(id, name, version, type, baseUrl, nextEnabled, priority,
                username, secret, legacyAuth, capabilities,
                pingPath, searchPath, resolvePath, albumPath, playlistPath,
                authHeaderName, authHeaderPrefix, itemsField);
    }

    public AddonManifest withPriority(int nextPriority) {
        return new AddonManifest(id, name, version, type, baseUrl, enabled, nextPriority,
                username, secret, legacyAuth, capabilities,
                pingPath, searchPath, resolvePath, albumPath, playlistPath,
                authHeaderName, authHeaderPrefix, itemsField);
    }

    public AddonManifest withConfig(
            @NonNull String nextName,
            @NonNull String nextBaseUrl,
            @Nullable String nextUsername,
            @Nullable String nextSecret,
            boolean nextLegacyAuth) {
        return new AddonManifest(id, nextName.trim(), version, type, nextBaseUrl, enabled, priority,
                nextUsername, nextSecret, nextLegacyAuth, capabilities,
                pingPath, searchPath, resolvePath, albumPath, playlistPath,
                authHeaderName, authHeaderPrefix, itemsField);
    }

    @NonNull
    public static AddonManifest fromJson(@NonNull String rawJson) throws JSONException {
        return fromJson(new JSONObject(rawJson));
    }

    @NonNull
    public static AddonManifest fromJson(@NonNull JSONObject obj) throws JSONException {
        String name = obj.optString("name", "").trim();
        String baseUrl = obj.optString("baseUrl", obj.optString("url", "")).trim();
        if (name.isEmpty()) {
            throw new JSONException("Addon manifest missing required 'name'");
        }
        if (baseUrl.isEmpty()) {
            throw new JSONException("Addon manifest missing required 'baseUrl'");
        }
        String id = obj.optString("id", "").trim();
        if (id.isEmpty()) {
            id = slugify(name);
        }
        String version = obj.optString("version", "1.0.0").trim();
        String type = obj.optString("type", obj.optString("protocol", TYPE_OPENSUBSONIC)).trim();
        boolean enabled = obj.optBoolean("enabled", true);
        int priority = obj.optInt("priority", 0);
        String username = obj.optString("username", obj.optString("user", ""));
        String secret = obj.optString("secret", obj.optString("token", obj.optString("password", "")));
        boolean legacyAuth = obj.optBoolean("legacyAuth", false);

        JSONObject capsObj = obj.optJSONObject("capabilities");
        AddonModels.AddonCapabilities caps = capsObj != null
                ? new AddonModels.AddonCapabilities(
                        capsObj.optBoolean("search", true),
                        capsObj.optBoolean("albums", true),
                        capsObj.optBoolean("playlists", true),
                        capsObj.optBoolean("lossless", true),
                        capsObj.optBoolean("hiRes", true))
                : new AddonModels.AddonCapabilities(true, true, true, true, true);

        JSONObject endpoints = obj.optJSONObject("endpoints");
        String pingPath = endpoints != null ? endpoints.optString("ping", null) : obj.optString("pingPath", null);
        String searchPath = endpoints != null ? endpoints.optString("search", null) : obj.optString("searchPath", null);
        String resolvePath = endpoints != null ? endpoints.optString("resolve", null) : obj.optString("resolvePath", null);
        String albumPath = endpoints != null ? endpoints.optString("album", null) : obj.optString("albumPath", null);
        String playlistPath = endpoints != null ? endpoints.optString("playlist", null) : obj.optString("playlistPath", null);

        JSONObject authObj = obj.optJSONObject("auth");
        String headerName = authObj != null ? authObj.optString("header", null) : obj.optString("authHeaderName", null);
        String headerPrefix = authObj != null ? authObj.optString("prefix", null) : obj.optString("authHeaderPrefix", null);
        String itemsField = obj.optString("itemsField", null);

        return new AddonManifest(
                id, name, version, type, baseUrl, enabled, priority,
                username, secret, legacyAuth, caps,
                pingPath, searchPath, resolvePath, albumPath, playlistPath,
                headerName, headerPrefix, itemsField);
    }

    @NonNull
    public JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("id", id);
        obj.put("name", name);
        obj.put("version", version);
        obj.put("type", type);
        obj.put("baseUrl", baseUrl);
        obj.put("enabled", enabled);
        obj.put("priority", priority);
        obj.put("username", username);
        obj.put("secret", secret);
        obj.put("legacyAuth", legacyAuth);

        JSONObject caps = new JSONObject();
        caps.put("search", capabilities.search);
        caps.put("albums", capabilities.albums);
        caps.put("playlists", capabilities.playlists);
        caps.put("lossless", capabilities.lossless);
        caps.put("hiRes", capabilities.hiRes);
        obj.put("capabilities", caps);

        if (TYPE_REST_JSON.equals(type)) {
            JSONObject endpoints = new JSONObject();
            endpoints.put("ping", pingPath);
            endpoints.put("search", searchPath);
            endpoints.put("resolve", resolvePath);
            endpoints.put("album", albumPath);
            endpoints.put("playlist", playlistPath);
            obj.put("endpoints", endpoints);

            JSONObject auth = new JSONObject();
            auth.put("header", authHeaderName);
            auth.put("prefix", authHeaderPrefix);
            obj.put("auth", auth);
            obj.put("itemsField", itemsField);
        }
        return obj;
    }

    @NonNull
    private static String normalizeType(@Nullable String raw) {
        if (raw == null) return TYPE_OPENSUBSONIC;
        String lower = raw.trim().toLowerCase(Locale.US);
        if ("rest".equals(lower) || "rest_json".equals(lower) || "custom_rest".equals(lower)) {
            return TYPE_REST_JSON;
        }
        return TYPE_OPENSUBSONIC;
    }

    @NonNull
    private static String trimTrailingSlash(@NonNull String url) {
        String s = url.trim();
        while (s.endsWith("/") && s.length() > 1) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    @NonNull
    private static String nonEmpty(@Nullable String val, @NonNull String fallback) {
        return val != null && !val.trim().isEmpty() ? val.trim() : fallback;
    }

    @NonNull
    public static String slugify(@NonNull String input) {
        String clean = input.trim().toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_");
        clean = clean.replaceAll("^_+|_+$", "");
        if (clean.isEmpty()) {
            return "addon_" + UUID.randomUUID().toString().substring(0, 8);
        }
        return clean;
    }
}
