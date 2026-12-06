package com.newtube.mobile.addons;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.net.Uri;

import androidx.media3.common.MimeTypes;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.File;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class AddonArchitectureTest {
    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void manifestRoundtripAndTemplatesPreserveAllFields() throws Exception {
        String raw = "{"
                + "\"id\":\"lossless_hub\","
                + "\"name\":\"Lossless Hub\","
                + "\"version\":\"1.2.0\","
                + "\"type\":\"rest_json\","
                + "\"baseUrl\":\"https://hires.example.com/\","
                + "\"enabled\":true,"
                + "\"priority\":2,"
                + "\"secret\":\"tok_abc123\","
                + "\"capabilities\":{\"search\":true,\"albums\":true,\"playlists\":false,\"lossless\":true,\"hiRes\":true},"
                + "\"endpoints\":{\"ping\":\"/ping\",\"search\":\"/v1/search?q={query}\",\"resolve\":\"/v1/stream/{id}\"},"
                + "\"auth\":{\"header\":\"X-Api-Key\",\"prefix\":\"Key \"},"
                + "\"itemsField\":\"results\""
                + "}";
        AddonManifest parsed = AddonManifest.fromJson(raw);
        assertEquals("lossless_hub", parsed.id);
        assertEquals("Lossless Hub", parsed.name);
        assertEquals(AddonManifest.TYPE_REST_JSON, parsed.type);
        assertEquals("https://hires.example.com", parsed.baseUrl);
        assertEquals("X-Api-Key", parsed.authHeaderName);
        assertEquals("Key ", parsed.authHeaderPrefix);
        assertEquals("results", parsed.itemsField);
        assertFalse(parsed.capabilities.playlists);
        assertTrue(parsed.capabilities.hiRes);

        AddonManifest roundtrip = AddonManifest.fromJson(parsed.toJson().toString());
        assertEquals(parsed.id, roundtrip.id);
        assertEquals(parsed.baseUrl, roundtrip.baseUrl);
        assertEquals(parsed.searchPath, roundtrip.searchPath);
        assertEquals(parsed.authHeaderName, roundtrip.authHeaderName);
    }

    @Test(expected = JSONException.class)
    public void manifestRejectsMissingBaseUrl() throws Exception {
        AddonManifest.fromJson("{\"name\":\"Broken\"}");
    }

    @Test
    public void registryPersistsReordersTogglesAndRemovesAddons() throws Exception {
        File store = new File(tempFolder.getRoot(), "addons.json");
        AddonRegistry reg1 = new AddonRegistry(store);
        reg1.installOrUpdate(AddonManifest.openSubsonicTemplate("Navidrome Alpha", "https://alpha.local", "u1", "p1"));
        reg1.installOrUpdate(AddonManifest.restJsonTemplate("Rest Beta", "https://beta.local", "bearer_xyz"));

        assertEquals(2, reg1.listAll().size());
        assertEquals("Navidrome Alpha", reg1.listAll().get(0).name);
        assertEquals("Rest Beta", reg1.listAll().get(1).name);

        reg1.moveUp("rest_beta");
        reg1.setEnabled("navidrome_alpha", false);

        AddonRegistry reg2 = new AddonRegistry(store);
        List<AddonManifest> reloaded = reg2.listAll();
        assertEquals(2, reloaded.size());
        assertEquals("Rest Beta", reloaded.get(0).name);
        assertEquals(0, reloaded.get(0).priority);
        assertTrue(reloaded.get(0).enabled);
        assertEquals("Navidrome Alpha", reloaded.get(1).name);
        assertFalse(reloaded.get(1).enabled);

        List<MusicAddonProvider> enabled = reg2.enabledProviders();
        assertEquals(1, enabled.size());
        assertEquals("rest_beta", enabled.get(0).id());

        assertTrue(reg2.remove("navidrome_alpha"));
        assertEquals(1, new AddonRegistry(store).listAll().size());
    }

    @Test
    public void openSubsonicParsesHiResFlacAndBuildsAuthenticatedRawUrls() throws Exception {
        AddonManifest manifest = AddonManifest.openSubsonicTemplate(
                "Studio Navidrome", "https://music.internal:4533/", "brutal", "supersecret");
        OpenSubsonicAddonProvider provider = new OpenSubsonicAddonProvider(manifest);

        String searchJson = "{"
                + "\"subsonic-response\":{"
                + "  \"status\":\"ok\","
                + "  \"version\":\"1.16.1\","
                + "  \"searchResult3\":{"
                + "    \"song\":[{"
                + "      \"id\":\"tr-901\","
                + "      \"title\":\"Contact\","
                + "      \"artist\":\"Daft Punk\","
                + "      \"album\":\"Random Access Memories\","
                + "      \"albumId\":\"al-10\","
                + "      \"duration\":381,"
                + "      \"coverArt\":\"cov-901\","
                + "      \"suffix\":\"flac\","
                + "      \"bitRate\":4608,"
                + "      \"samplingRate\":88200,"
                + "      \"bitDepth\":24"
                + "    }]"
                + "  }"
                + "}}";
        List<AddonModels.AddonTrack> tracks = provider.parseSearchResponse(new JSONObject(searchJson));
        assertEquals(1, tracks.size());
        AddonModels.AddonTrack track = tracks.get(0);
        assertEquals("tr-901", track.trackId);
        assertEquals("FLAC", track.codec);
        assertEquals(88200, track.sampleRateHz);
        assertEquals(24, track.bitDepth);
        assertEquals("FLAC 24-bit/88.2 kHz", track.effectiveQualityLabel());
        assertNotNull(track.artUrl);
        assertTrue(track.artUrl.contains("getCoverArt.view"));

        AddonModels.StreamResolution res = provider.resolveStream(track);
        assertNotNull(res);
        assertEquals(MimeTypes.AUDIO_FLAC, res.mimeType);
        Uri parsed = Uri.parse(res.url);
        assertEquals("/rest/stream.view", parsed.getPath());
        assertEquals("raw", parsed.getQueryParameter("format"));
        assertEquals("tr-901", parsed.getQueryParameter("id"));
        assertEquals("brutal", parsed.getQueryParameter("u"));
        String salt = parsed.getQueryParameter("s");
        String token = parsed.getQueryParameter("t");
        assertNotNull(salt);
        assertEquals(OpenSubsonicAddonProvider.md5Hex("supersecret" + salt), token);
    }

    @Test
    public void restJsonProviderResolvesTemplatesAndCustomAuthHeaders() throws Exception {
        AddonManifest manifest = AddonManifest.restJsonTemplate(
                "HiRes Gate", "https://cdn.example.org/api", "secret_token_99");
        RestJsonAddonProvider provider = new RestJsonAddonProvider(manifest);

        String built = provider.buildUrl(manifest.searchPath, "miles davis", null, 25);
        assertTrue(built.startsWith("https://cdn.example.org/api/search?q=miles"));

        String tracksPayload = "{\"tracks\":[{"
                + "\"id\":\"trk/42\","
                + "\"title\":\"So What\","
                + "\"artist\":\"Miles Davis\","
                + "\"album\":\"Kind of Blue\","
                + "\"durationMs\":562000,"
                + "\"codec\":\"FLAC\","
                + "\"sampleRateHz\":192000,"
                + "\"bitDepth\":24"
                + "}]}";
        List<AddonModels.AddonTrack> tracks = provider.parseTrackList(tracksPayload);
        assertEquals(1, tracks.size());
        assertEquals("FLAC 24-bit/192 kHz", tracks.get(0).effectiveQualityLabel());

        AddonModels.ParsedAddonUri uri = AddonModels.parseAddonUri(tracks.get(0).addonUri());
        assertNotNull(uri);
        assertEquals("hires_gate", uri.providerId);
        assertEquals("trk/42", uri.trackId);

        String resolvePayload = "{"
                + "\"url\":\"https://cdn.example.org/flacs/42.flac\","
                + "\"headers\":{\"X-Edge-Node\":\"eu-1\"},"
                + "\"codec\":\"FLAC\","
                + "\"sampleRateHz\":192000,"
                + "\"bitDepth\":24"
                + "}";
        AddonModels.StreamResolution res = provider.parseStreamResolution(new JSONObject(resolvePayload));
        assertEquals("https://cdn.example.org/flacs/42.flac", res.url);
        assertEquals("Bearer secret_token_99", res.headers.get("Authorization"));
        assertEquals("eu-1", res.headers.get("X-Edge-Node"));
        assertEquals(MimeTypes.AUDIO_FLAC, res.mimeType);
        assertEquals(192000, res.sampleRateHz);
        assertEquals(24, res.bitDepth);
        assertNull(AddonModels.parseAddonUri("not-an-addon-uri"));
    }
}
