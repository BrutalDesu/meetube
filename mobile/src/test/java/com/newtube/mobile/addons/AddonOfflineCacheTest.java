package com.newtube.mobile.addons;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import com.newtube.mobile.dsp.MeetubeNative;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;

/**
 * Verifies {@link AddonOfflineCache} persistence, registry resolution priority,
 * and native Rust Lofty audio folder scanning via {@link MeetubeNative}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class AddonOfflineCacheTest {
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        AddonOfflineCache.clearAll(context);
    }

    @Test
    public void offlineCachePersistsResolvesListsAndRemovesTracksAndLyrics() throws Exception {
        String providerId = "navidrome_test";
        String trackId = "tr_991";
        String addonUri = AddonModels.makeAddonUri(providerId, trackId);
        String key = sha256Prefix16(addonUri);

        File cacheDir = AddonOfflineCache.cacheDir(context);
        assertTrue(cacheDir.mkdirs() || cacheDir.isDirectory());

        byte[] audioPayload = new byte[2048];
        File audioFile = new File(cacheDir, key + ".flac");
        try (FileOutputStream fos = new FileOutputStream(audioFile)) {
            fos.write(audioPayload);
        }

        String lrcContent = "[00:05.00] First offline verse\n[00:12.50] Hi-Res chorus line\n";
        File lrcFile = new File(cacheDir, key + ".lrc");
        try (FileOutputStream fos = new FileOutputStream(lrcFile)) {
            fos.write(lrcContent.getBytes(StandardCharsets.UTF_8));
        }

        JSONObject meta = new JSONObject();
        meta.put("providerId", providerId);
        meta.put("trackId", trackId);
        meta.put("title", "Studio Master");
        meta.put("artist", "Reference Trio");
        meta.put("album", "Direct Session");
        meta.put("albumId", "al_42");
        meta.put("artistId", "ar_7");
        meta.put("durationMs", 240_000L);
        meta.put("qualityLabel", "24-bit / 96 kHz FLAC");
        meta.put("codec", "FLAC");
        meta.put("mimeType", "audio/flac");
        meta.put("sampleRateHz", 96_000);
        meta.put("bitDepth", 24);
        meta.put("bitrateKbps", 2800);
        meta.put("fileName", key + ".flac");
        File metaFile = new File(cacheDir, key + ".json");
        try (FileOutputStream fos = new FileOutputStream(metaFile)) {
            fos.write(meta.toString(2).getBytes(StandardCharsets.UTF_8));
        }

        assertTrue(AddonOfflineCache.isCached(context, addonUri));
        assertEquals(1, AddonOfflineCache.cachedCount(context));
        assertTrue(AddonOfflineCache.totalBytes(context) > 2048L);
        assertEquals(lrcContent, AddonOfflineCache.readCachedLyricsLrc(context, addonUri));

        AddonModels.StreamResolution resolved =
                AddonOfflineCache.resolveCachedStream(context.getFilesDir(), addonUri);
        assertNotNull(resolved);
        assertTrue(resolved.url.startsWith("file://"));
        assertTrue(resolved.url.endsWith(key + ".flac"));
        assertEquals("FLAC", resolved.codecLabel);
        assertEquals(96_000, resolved.sampleRateHz);
        assertEquals(24, resolved.bitDepth);

        List<AddonModels.AddonTrack> listed = AddonOfflineCache.listCachedTracks(context);
        assertEquals(1, listed.size());
        assertEquals("Studio Master", listed.get(0).title);
        assertEquals("al_42", listed.get(0).albumId);

        assertTrue(AddonOfflineCache.removeCachedTrack(context, addonUri));
        assertFalse(AddonOfflineCache.isCached(context, addonUri));
        assertEquals(0, AddonOfflineCache.cachedCount(context));
        assertNull(AddonOfflineCache.readCachedLyricsLrc(context, addonUri));
        assertNull(AddonOfflineCache.resolveCachedStream(context.getFilesDir(), addonUri));
    }

    @Test
    public void nativeRustScannerInspectsAndListsLocalWavFolder() throws Exception {
        assertTrue("MeetubeNative should be available in JVM tests", MeetubeNative.isAvailable());
        File musicDir = new File(context.getFilesDir(), "scan_test_dir");
        File subDir = new File(musicDir, "disc1");
        assertTrue(subDir.mkdirs() || subDir.isDirectory());

        File wav = new File(subDir, "hires_tone.wav");
        try (FileOutputStream fos = new FileOutputStream(wav)) {
            fos.write(makeMinimalWav48kStereo(48_000));
        }

        String inspectedRaw = MeetubeNative.nativeInspectAudioFile(wav.getAbsolutePath());
        assertNotNull(inspectedRaw);
        JSONObject obj = new JSONObject(inspectedRaw);
        assertEquals("WAV", obj.optString("codec"));
        assertEquals(48_000, obj.optInt("sampleRate"));
        assertEquals(2, obj.optInt("channels"));

        String folderRaw = MeetubeNative.nativeScanLibraryFolder(musicDir.getAbsolutePath());
        assertNotNull(folderRaw);
        JSONArray arr = new JSONArray(folderRaw);
        assertEquals(1, arr.length());
        assertEquals("WAV", arr.getJSONObject(0).optString("codec"));

        wav.delete();
        subDir.delete();
        musicDir.delete();
    }

    private static byte[] makeMinimalWav48kStereo(int frames) throws Exception {
        int dataBytes = frames * 4;
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + dataBytes);
        out.write("RIFF".getBytes(StandardCharsets.US_ASCII));
        writeLeInt(out, 36 + dataBytes);
        out.write("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        writeLeInt(out, 16);
        writeLeShort(out, 1);
        writeLeShort(out, 2);
        writeLeInt(out, 48_000);
        writeLeInt(out, 48_000 * 4);
        writeLeShort(out, 4);
        writeLeShort(out, 16);
        out.write("data".getBytes(StandardCharsets.US_ASCII));
        writeLeInt(out, dataBytes);
        out.write(new byte[dataBytes]);
        return out.toByteArray();
    }

    private static void writeLeInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
    }

    private static void writeLeShort(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }

    private static String sha256Prefix16(String input) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] dig = md.digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 16; i++) {
            sb.append(String.format(Locale.US, "%02x", dig[i]));
        }
        return sb.toString();
    }
}
