package com.newtube.mobile.addons;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Persistent local registry for installed Hi-Res external music addon manifests, ordering/priority,
 * credentials, and stream resolution cache.
 */
public final class AddonRegistry {
    private static final String TAG = "AddonRegistry";
    private static final String STORE_FILE = "tunedac_addons.json";

    private static volatile AddonRegistry sInstance;

    private final File mStoreFile;
    private final OkHttpClient mClient;
    private final List<AddonManifest> mManifests = new ArrayList<>();
    private final Map<String, AddonModels.AddonTrack> mTrackCache =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public static AddonRegistry instance(@NonNull Context context) {
        AddonRegistry current = sInstance;
        if (current == null) {
            synchronized (AddonRegistry.class) {
                current = sInstance;
                if (current == null) {
                    current = new AddonRegistry(new File(context.getApplicationContext().getFilesDir(), STORE_FILE));
                    sInstance = current;
                }
            }
        }
        return current;
    }

    public AddonRegistry(@NonNull File storeFile) {
        this(storeFile, new OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build());
    }

    AddonRegistry(@NonNull File storeFile, @NonNull OkHttpClient client) {
        mStoreFile = storeFile;
        mClient = client;
        loadLocked();
    }

    @NonNull
    public synchronized List<AddonManifest> listAll() {
        sortLocked();
        return new ArrayList<>(mManifests);
    }

    @NonNull
    public synchronized List<MusicAddonProvider> enabledProviders() {
        sortLocked();
        List<MusicAddonProvider> out = new ArrayList<>();
        for (AddonManifest m : mManifests) {
            if (m.enabled) {
                out.add(createProvider(m));
            }
        }
        return out;
    }

    @Nullable
    public synchronized AddonManifest findManifest(@NonNull String providerId) {
        for (AddonManifest m : mManifests) {
            if (m.id.equals(providerId)) {
                return m;
            }
        }
        return null;
    }

    @Nullable
    public synchronized MusicAddonProvider provider(@NonNull String providerId) {
        AddonManifest m = findManifest(providerId);
        return m != null ? createProvider(m) : null;
    }

    @NonNull
    public MusicAddonProvider createProvider(@NonNull AddonManifest manifest) {
        if (AddonManifest.TYPE_REST_JSON.equals(manifest.type)) {
            return new RestJsonAddonProvider(manifest, mClient);
        }
        return new OpenSubsonicAddonProvider(manifest, mClient);
    }

    public synchronized void installOrUpdate(@NonNull AddonManifest manifest) {
        int existingIndex = -1;
        for (int i = 0; i < mManifests.size(); i++) {
            if (mManifests.get(i).id.equals(manifest.id)) {
                existingIndex = i;
                break;
            }
        }
        AddonManifest normalized = manifest;
        if (existingIndex >= 0) {
            mManifests.set(existingIndex, normalized);
        } else {
            int nextPriority = mManifests.isEmpty() ? 0 : mManifests.get(mManifests.size() - 1).priority + 1;
            if (manifest.priority == 0 && !mManifests.isEmpty()) {
                normalized = manifest.withPriority(nextPriority);
            }
            mManifests.add(normalized);
        }
        normalizePrioritiesLocked();
        saveLocked();
    }

    @NonNull
    public AddonManifest installFromJson(@NonNull String json) throws JSONException {
        AddonManifest parsed = AddonManifest.fromJson(json);
        installOrUpdate(parsed);
        return parsed;
    }

    @NonNull
    public AddonManifest fetchAndInstallFromUrl(@NonNull String manifestUrl) throws IOException, JSONException {
        Request req = new Request.Builder().url(manifestUrl.trim()).get().build();
        try (Response res = mClient.newCall(req).execute()) {
            if (!res.isSuccessful()) {
                throw new IOException("HTTP " + res.code() + " downloading addon manifest");
            }
            ResponseBody body = res.body();
            if (body == null) {
                throw new IOException("Empty addon manifest response");
            }
            return installFromJson(body.string());
        }
    }

    public synchronized void setEnabled(@NonNull String providerId, boolean enabled) {
        for (int i = 0; i < mManifests.size(); i++) {
            AddonManifest m = mManifests.get(i);
            if (m.id.equals(providerId)) {
                mManifests.set(i, m.withEnabled(enabled));
                saveLocked();
                return;
            }
        }
    }

    public synchronized void moveUp(@NonNull String providerId) {
        sortLocked();
        for (int i = 1; i < mManifests.size(); i++) {
            if (mManifests.get(i).id.equals(providerId)) {
                Collections.swap(mManifests, i - 1, i);
                normalizePrioritiesLocked();
                saveLocked();
                return;
            }
        }
    }

    public synchronized void moveDown(@NonNull String providerId) {
        sortLocked();
        for (int i = 0; i < mManifests.size() - 1; i++) {
            if (mManifests.get(i).id.equals(providerId)) {
                Collections.swap(mManifests, i, i + 1);
                normalizePrioritiesLocked();
                saveLocked();
                return;
            }
        }
    }

    public synchronized boolean remove(@NonNull String providerId) {
        boolean removed = mManifests.removeIf(m -> m.id.equals(providerId));
        if (removed) {
            normalizePrioritiesLocked();
            saveLocked();
        }
        return removed;
    }

    public void cacheTrack(@NonNull AddonModels.AddonTrack track) {
        if (mTrackCache.size() > 500) {
            mTrackCache.clear();
        }
        mTrackCache.put(track.addonUri(), track);
    }

    @Nullable
    public AddonModels.AddonTrack cachedTrack(@NonNull String addonUri) {
        return mTrackCache.get(addonUri);
    }

    @Nullable
    public AddonModels.StreamResolution resolveTrackStream(@NonNull String addonUri) throws IOException {
        AddonModels.ParsedAddonUri parsed = AddonModels.parseAddonUri(addonUri);
        if (parsed == null) {
            return null;
        }
        File baseDir = mStoreFile.getParentFile();
        if (baseDir != null) {
            AddonModels.StreamResolution offline = AddonOfflineCache.resolveCachedStream(baseDir, addonUri);
            if (offline != null) {
                return offline;
            }
        }
        MusicAddonProvider provider = provider(parsed.providerId);
        if (provider == null) {
            throw new IOException("Addon provider not installed: " + parsed.providerId);
        }
        AddonModels.AddonTrack cached = mTrackCache.get(addonUri);
        AddonModels.StreamResolution res = cached != null
                ? provider.resolveStream(cached)
                : provider.resolveStream(parsed.trackId);
        if (res != null && cached != null && (res.codecLabel == null || res.sampleRateHz <= 0 || res.bitDepth <= 0)) {
            String codec = res.codecLabel != null ? res.codecLabel : cached.codec;
            int rate = res.sampleRateHz > 0 ? res.sampleRateHz : cached.sampleRateHz;
            int depth = res.bitDepth > 0 ? res.bitDepth : cached.bitDepth;
            String mime = res.mimeType != null ? res.mimeType : AddonModels.mimeTypeForCodec(codec);
            res = new AddonModels.StreamResolution(res.url, res.headers, mime, codec, rate, depth, res.expiresAtEpochMs);
        }
        return res;
    }

    private void sortLocked() {
        mManifests.sort(Comparator.comparingInt(m -> m.priority));
    }

    private void normalizePrioritiesLocked() {
        for (int i = 0; i < mManifests.size(); i++) {
            mManifests.set(i, mManifests.get(i).withPriority(i));
        }
    }

    private void loadLocked() {
        mManifests.clear();
        if (!mStoreFile.exists()) {
            return;
        }
        try (FileInputStream in = new FileInputStream(mStoreFile)) {
            byte[] data = new byte[(int) mStoreFile.length()];
            int read = 0;
            while (read < data.length) {
                int n = in.read(data, read, data.length - read);
                if (n < 0) break;
                read += n;
            }
            JSONArray array = new JSONArray(new String(data, 0, read, StandardCharsets.UTF_8));
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj != null) {
                    mManifests.add(AddonManifest.fromJson(obj));
                }
            }
            sortLocked();
        } catch (Exception e) {
            Log.w(TAG, "Failed to load addon registry: " + e);
        }
    }

    private void saveLocked() {
        File parent = mStoreFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        JSONArray array = new JSONArray();
        for (AddonManifest m : mManifests) {
            try {
                array.put(m.toJson());
            } catch (JSONException e) {
                Log.w(TAG, "Failed to serialize addon manifest " + m.id + ": " + e);
            }
        }
        try (FileOutputStream out = new FileOutputStream(mStoreFile, false)) {
            out.write(array.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "Failed to persist addon registry: " + e);
        }
    }
}
