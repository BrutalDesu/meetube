package com.newtube.mobile.addons;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.sharedutils.okhttp.OkHttpManager;
import com.newtube.mobile.dsp.MeetubeNative;
import com.newtube.mobile.ui.playback.Lyrics;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Persistent offline Hi-Res audio cache for external music addons ({@code addon://provider/track}).
 * Stores each pinned track's compressed audio file, JSON metadata, and cached {@code .lrc} lyrics
 * together inside private app storage so offline playback runs natively via Rust Symphonia.
 */
public final class AddonOfflineCache {
    private static final String TAG = "AddonOfflineCache";
    private static final String DIR_NAME = "addon_offline";

    private static final ExecutorService DOWNLOAD_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AddonOfflineDownload");
        t.setDaemon(true);
        return t;
    });

    private AddonOfflineCache() {
    }

    @NonNull
    public static File cacheDir(@NonNull File baseDir) {
        return new File(baseDir, DIR_NAME);
    }

    @NonNull
    public static File cacheDir(@NonNull Context context) {
        return cacheDir(context.getApplicationContext().getFilesDir());
    }

    public static boolean isCached(@NonNull Context context, @Nullable String addonUri) {
        return isCached(context.getApplicationContext().getFilesDir(), addonUri);
    }

    public static boolean isCached(@NonNull File baseDir, @Nullable String addonUri) {
        return resolveCachedStream(baseDir, addonUri) != null;
    }

    @Nullable
    public static AddonModels.StreamResolution resolveCachedStream(
            @NonNull File baseDir, @Nullable String addonUri) {
        if (!AddonModels.isAddonUri(addonUri)) {
            return null;
        }
        String key = hashKey(addonUri);
        File dir = cacheDir(baseDir);
        File metaFile = new File(dir, key + ".json");
        if (!metaFile.isFile()) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(readUtf8(metaFile));
            String fileName = obj.optString("fileName", "");
            if (fileName.isEmpty()) {
                return null;
            }
            File audioFile = new File(dir, fileName);
            if (!audioFile.isFile() || audioFile.length() <= 0) {
                return null;
            }
            String codec = obj.optString("codec", "");
            int sampleRate = obj.optInt("sampleRateHz", 0);
            int bitDepth = obj.optInt("bitDepth", 0);
            String mime = obj.optString("mimeType", AddonModels.mimeTypeForCodec(codec));
            return new AddonModels.StreamResolution(
                    "file://" + audioFile.getAbsolutePath(),
                    Collections.emptyMap(),
                    mime.isEmpty() ? null : mime,
                    codec.isEmpty() ? null : codec,
                    sampleRate,
                    bitDepth,
                    Long.MAX_VALUE);
        } catch (Exception e) {
            return null;
        }
    }

    @Nullable
    public static String readCachedLyricsLrc(@NonNull Context context, @Nullable String addonUri) {
        if (!AddonModels.isAddonUri(addonUri)) {
            return null;
        }
        File lrc = new File(cacheDir(context), hashKey(addonUri) + ".lrc");
        if (!lrc.isFile() || lrc.length() <= 0) {
            return null;
        }
        try {
            return readUtf8(lrc);
        } catch (IOException e) {
            return null;
        }
    }

    public static void downloadTrackAsync(
            @NonNull Context context,
            @NonNull AddonModels.AddonTrack track,
            @Nullable Consumer<Boolean> onDone) {
        Context app = context.getApplicationContext();
        DOWNLOAD_EXECUTOR.execute(() -> {
            boolean ok = downloadTrack(app, track, OkHttpManager.instance().getClient());
            if (onDone != null) {
                onDone.accept(ok);
            }
        });
    }

    public static void downloadAlbumAsync(
            @NonNull Context context,
            @NonNull String providerId,
            @NonNull String albumId,
            @Nullable Consumer<Integer> onDone) {
        Context app = context.getApplicationContext();
        DOWNLOAD_EXECUTOR.execute(() -> {
            int saved = downloadAlbum(app, providerId, albumId, OkHttpManager.instance().getClient());
            if (onDone != null) {
                onDone.accept(saved);
            }
        });
    }

    public static int downloadAlbum(
            @NonNull Context context,
            @NonNull String providerId,
            @NonNull String albumId,
            @NonNull OkHttpClient client) {
        AddonRegistry registry = AddonRegistry.instance(context);
        MusicAddonProvider provider = registry.provider(providerId);
        if (provider == null) {
            return 0;
        }
        try {
            AddonModels.AddonCollection album = provider.getAlbum(albumId);
            if (album == null || album.tracks.isEmpty()) {
                return 0;
            }
            int saved = 0;
            for (AddonModels.AddonTrack track : album.tracks) {
                registry.cacheTrack(track);
                if (downloadTrack(context, track, client)) {
                    saved++;
                }
            }
            return saved;
        } catch (Exception e) {
            Log.w(TAG, "Album offline download failed: " + e.getMessage());
            return 0;
        }
    }

    public static boolean downloadTrack(
            @NonNull Context context,
            @NonNull AddonModels.AddonTrack track,
            @NonNull OkHttpClient client) {
        AddonRegistry registry = AddonRegistry.instance(context);
        registry.cacheTrack(track);
        try {
            MusicAddonProvider provider = registry.provider(track.providerId);
            AddonModels.StreamResolution res = provider != null
                    ? provider.resolveStream(track)
                    : registry.resolveTrackStream(track.addonUri());
            if (res == null || res.url.isEmpty()) {
                return false;
            }
            if (res.url.startsWith("file://")) {
                // Already cached
                return true;
            }

            File dir = cacheDir(context);
            if (!dir.exists() && !dir.mkdirs()) {
                return false;
            }
            String key = hashKey(track.addonUri());
            String ext = inferExtension(res.codecLabel, res.mimeType, res.url);
            String finalName = key + "." + ext;
            File tmpFile = new File(dir, finalName + ".part");
            File dstFile = new File(dir, finalName);

            Request.Builder rb = new Request.Builder().url(res.url);
            for (String hk : res.headers.keySet()) {
                String hv = res.headers.get(hk);
                if (hv != null) rb.header(hk, hv);
            }
            try (Response resp = client.newCall(rb.build()).execute()) {
                ResponseBody body = resp.body();
                if (!resp.isSuccessful() || body == null) {
                    return false;
                }
                try (InputStream in = body.byteStream();
                     FileOutputStream out = new FileOutputStream(tmpFile, false)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (n > 0) out.write(buf, 0, n);
                    }
                }
            }

            if (dstFile.exists() && !dstFile.delete()) {
                // ignore overwrite below
            }
            if (!tmpFile.renameTo(dstFile)) {
                tmpFile.delete();
                return false;
            }

            String codec = res.codecLabel != null ? res.codecLabel : track.codec;
            int rate = res.sampleRateHz > 0 ? res.sampleRateHz : track.sampleRateHz;
            int bits = res.bitDepth > 0 ? res.bitDepth : track.bitDepth;
            String embeddedLyrics = null;
            if (MeetubeNative.isAvailable()) {
                String inspected = MeetubeNative.nativeInspectAudioFile(dstFile.getAbsolutePath());
                if (inspected != null && !inspected.isEmpty()) {
                    JSONObject io = new JSONObject(inspected);
                    if (io.optInt("sampleRate", 0) > 0) rate = io.optInt("sampleRate", rate);
                    if (io.optInt("bitDepth", 0) > 0) bits = io.optInt("bitDepth", bits);
                    String c = io.optString("codec", "");
                    if (!c.isEmpty()) codec = c;
                    String el = io.optString("lyrics", "");
                    if (!el.isEmpty()) embeddedLyrics = el;
                }
            }

            // Cache synced .lrc (or plain fallback) beside the offline audio file
            String rawLrc = embeddedLyrics;
            if (rawLrc == null || rawLrc.isEmpty()) {
                int sec = (int) Math.max(0L, track.durationMs / 1000L);
                rawLrc = Lyrics.fetchRawLrcForMetadata(track.title, track.artist, track.album, sec);
            }
            if (rawLrc != null && !rawLrc.trim().isEmpty()) {
                File lrcFile = new File(dir, key + ".lrc");
                try (FileOutputStream fos = new FileOutputStream(lrcFile, false)) {
                    fos.write(rawLrc.getBytes(StandardCharsets.UTF_8));
                }
            }

            JSONObject meta = new JSONObject();
            meta.put("providerId", track.providerId);
            meta.put("trackId", track.trackId);
            meta.put("title", track.title);
            meta.put("artist", track.artist);
            meta.put("album", track.album != null ? track.album : "");
            meta.put("albumId", track.albumId != null ? track.albumId : "");
            meta.put("artistId", track.artistId != null ? track.artistId : "");
            meta.put("durationMs", track.durationMs);
            meta.put("artUrl", track.artUrl != null ? track.artUrl : "");
            meta.put("qualityLabel", track.effectiveQualityLabel());
            meta.put("codec", codec != null ? codec : "");
            meta.put("mimeType", res.mimeType != null ? res.mimeType : AddonModels.mimeTypeForCodec(codec));
            meta.put("sampleRateHz", rate);
            meta.put("bitDepth", bits);
            meta.put("bitrateKbps", track.bitrateKbps);
            meta.put("fileName", finalName);
            meta.put("cachedAtMs", System.currentTimeMillis());

            File metaFile = new File(dir, key + ".json");
            try (FileOutputStream fos = new FileOutputStream(metaFile, false)) {
                fos.write(meta.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Offline download failed for " + track.addonUri() + ": " + e.getMessage());
            return false;
        }
    }

    @NonNull
    public static List<AddonModels.AddonTrack> listCachedTracks(@NonNull Context context) {
        File dir = cacheDir(context);
        File[] files = dir.listFiles((d, name) -> name.endsWith(".json"));
        if (files == null || files.length == 0) {
            return Collections.emptyList();
        }
        List<AddonModels.AddonTrack> out = new ArrayList<>();
        for (File metaFile : files) {
            try {
                JSONObject obj = new JSONObject(readUtf8(metaFile));
                String fileName = obj.optString("fileName", "");
                if (fileName.isEmpty() || !new File(dir, fileName).isFile()) {
                    continue;
                }
                out.add(new AddonModels.AddonTrack(
                        obj.optString("providerId"),
                        obj.optString("trackId"),
                        obj.optString("title"),
                        obj.optString("artist"),
                        emptyToNull(obj.optString("album")),
                        emptyToNull(obj.optString("albumId")),
                        emptyToNull(obj.optString("artistId")),
                        obj.optLong("durationMs", 0L),
                        emptyToNull(obj.optString("artUrl")),
                        emptyToNull(obj.optString("qualityLabel")),
                        emptyToNull(obj.optString("codec")),
                        obj.optInt("sampleRateHz", 0),
                        obj.optInt("bitDepth", 0),
                        obj.optInt("bitrateKbps", 0),
                        null));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    public static boolean removeCachedTrack(@NonNull Context context, @Nullable String addonUri) {
        if (!AddonModels.isAddonUri(addonUri)) {
            return false;
        }
        String key = hashKey(addonUri);
        File dir = cacheDir(context);
        File metaFile = new File(dir, key + ".json");
        boolean deleted = false;
        if (metaFile.isFile()) {
            try {
                JSONObject obj = new JSONObject(readUtf8(metaFile));
                String fn = obj.optString("fileName", "");
                if (!fn.isEmpty()) {
                    File audio = new File(dir, fn);
                    if (audio.exists() && audio.delete()) deleted = true;
                }
            } catch (Exception ignored) {
            }
            if (metaFile.delete()) deleted = true;
        }
        File lrc = new File(dir, key + ".lrc");
        if (lrc.exists() && lrc.delete()) deleted = true;
        return deleted;
    }

    public static long clearAll(@NonNull Context context) {
        File dir = cacheDir(context);
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        long bytes = 0L;
        for (File f : files) {
            bytes += f.length();
            f.delete();
        }
        return bytes;
    }

    public static long totalBytes(@NonNull Context context) {
        File dir = cacheDir(context);
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        long bytes = 0L;
        for (File f : files) {
            if (!f.getName().endsWith(".part")) {
                bytes += f.length();
            }
        }
        return bytes;
    }

    public static int cachedCount(@NonNull Context context) {
        return listCachedTracks(context).size();
    }

    private static String inferExtension(
            @Nullable String codec, @Nullable String mime, @NonNull String url) {
        if (codec != null) {
            String c = codec.trim().toLowerCase(Locale.US);
            if (c.contains("flac")) return "flac";
            if (c.contains("wav") || c.contains("pcm")) return "wav";
            if (c.contains("alac")) return "m4a";
            if (c.contains("aac")) return "m4a";
            if (c.contains("mp3")) return "mp3";
            if (c.contains("opus")) return "opus";
            if (c.contains("vorbis") || c.contains("ogg")) return "ogg";
        }
        if (mime != null) {
            if (mime.contains("flac")) return "flac";
            if (mime.contains("mp4")) return "m4a";
            if (mime.contains("mpeg")) return "mp3";
            if (mime.contains("ogg")) return "ogg";
            if (mime.contains("wav")) return "wav";
        }
        String clean = url.split("[?#]")[0];
        int dot = clean.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < clean.length() && clean.length() - dot <= 6) {
            return clean.substring(dot + 1).toLowerCase(Locale.US);
        }
        return "audio";
    }

    private static String hashKey(@NonNull String addonUri) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(addonUri.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                sb.append(String.format(Locale.US, "%02x", dig[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(addonUri.hashCode());
        }
    }

    private static String readUtf8(@NonNull File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[(int) file.length()];
            int read = 0;
            while (read < data.length) {
                int n = in.read(data, read, data.length - read);
                if (n < 0) break;
                read += n;
            }
            return new String(data, 0, read, StandardCharsets.UTF_8);
        }
    }

    @Nullable
    private static String emptyToNull(@Nullable String s) {
        return s == null || s.isEmpty() ? null : s;
    }
}
