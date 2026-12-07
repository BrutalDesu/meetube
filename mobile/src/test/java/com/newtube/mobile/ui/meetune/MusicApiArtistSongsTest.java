package com.newtube.mobile.ui.meetune;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Config;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Regression coverage for artist/channel Songs renderers and channel-scoped fallbacks. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class MusicApiArtistSongsTest {
    @Test
    public void musicShelfRendererReadsTitleEndpointAndKeepsParams() throws Exception {
        JSONObject browse = new JSONObject().put("browseId", "MPLAUC123").put("params", "songsParams");
        JSONObject run = new JSONObject().put("text", "Songs").put("navigationEndpoint",
                new JSONObject().put("browseEndpoint", browse));
        JSONObject shelf = new JSONObject()
                .put("title", new JSONObject().put("runs", new JSONArray().put(run)))
                .put("contents", new JSONArray().put(song("song1", "One")));
        JSONObject response = new JSONObject().put("contents", new JSONArray().put(
                new JSONObject().put("musicShelfRenderer", shelf)));

        MusicApi.Shelf parsed = onlyShelf(response, "musicShelfRenderer");
        assertEquals("Songs", parsed.title);
        assertEquals("MPLAUC123", parsed.moreBrowseId);
        assertEquals("songsParams", parsed.moreParams);
        assertEquals(1, parsed.items.size());
        assertEquals("song1", parsed.items.get(0).videoId);
    }

    @Test
    public void musicPlaylistShelfRendererBottomEndpointKeepsParamsAndNormalizesOlak() throws Exception {
        JSONObject bottom = new JSONObject().put("browseEndpoint", new JSONObject()
                .put("browseId", "OLAK5uy_example").put("params", "playlistParams"));
        JSONObject shelf = new JSONObject()
                .put("title", new JSONObject().put("simpleText", "Top songs"))
                .put("contents", new JSONArray().put(song("song1", "One")))
                .put("bottomEndpoint", bottom);
        JSONObject response = new JSONObject().put("contents", new JSONArray().put(
                new JSONObject().put("musicPlaylistShelfRenderer", shelf)));

        MusicApi.Shelf parsed = onlyShelf(response, "musicPlaylistShelfRenderer");
        assertEquals("VLOLAK5uy_example", parsed.moreBrowseId);
        assertEquals("playlistParams", parsed.moreParams);
    }

    @Test
    public void titleEndpointNormalizationKeepsMplaucAndVlolak() throws Exception {
        assertEquals("VLOLAK5uy_example", invokeString("normalizeBrowseId", "OLAK5uy_example"));
        assertEquals("VLOLAK5uy_example", invokeString("normalizeBrowseId", "VLOLAK5uy_example"));
        assertEquals("MPLAUC123", invokeString("normalizeBrowseId", "MPLAUC123"));
        assertEquals("UC123", invokeString("normalizeBrowseId", "UC123"));
        assertEquals("VLOLAK5uy_example", invokeString("normalizeBrowseId", "VLOLAK5uy_example"));
    }

    @Test
    public void regularChannelGridVideosBecomeChannelScopedSongs() throws Exception {
        JSONObject video = new JSONObject().put("videoId", "video1").put("title", new JSONObject().put("simpleText", "Video"))
                .put("ownerText", new JSONObject().put("runs", new JSONArray().put(new JSONObject().put("text", "Channel"))))
                .put("lengthText", new JSONObject().put("simpleText", "3:30"))
                .put("thumbnail", new JSONObject().put("thumbnails", new JSONArray().put(
                        new JSONObject().put("url", "https://example.invalid/art.jpg"))));
        JSONObject response = new JSONObject().put("contents", new JSONArray().put(
                new JSONObject().put("gridRenderer", new JSONObject().put("items", new JSONArray().put(
                        new JSONObject().put("gridVideoRenderer", video))))));

        List<MusicApi.Shelf> shelves = new ArrayList<>();
        invokeWalk(response, shelves);
        invokeChannelFallback(response, shelves, "UC123", "Channel");
        MusicApi.Shelf fallback = null;
        for (MusicApi.Shelf shelf : shelves) {
            for (MusicApi.Item item : shelf.items) {
                if (item.playable()) { fallback = shelf; break; }
            }
            if (fallback != null) break;
        }
        assertNotNull("regular channel videos must not produce an empty Songs page", fallback);
        MusicApi.Item item = null;
        for (MusicApi.Item candidate : fallback.items) if (candidate.playable()) item = candidate;
        assertNotNull(item);
        assertEquals("video1", item.videoId);
        assertEquals("Channel", item.artist);
        assertEquals("3:30", item.duration);
    }

    @Test
    public void emptyRegularChannelStaysEmptyButDoesNotBreakSongs() throws Exception {
        JSONObject response = new JSONObject().put("contents", new JSONArray());
        List<MusicApi.Shelf> shelves = new ArrayList<>();
        invokeWalk(response, shelves);
        invokeChannelFallback(response, shelves, "UC123", "Channel");
        assertTrue(shelves.isEmpty() || !hasSongs(shelves));
    }

    @Test
    public void continuationPagesDrainInOrderWithSeenTokens() throws Exception {
        JSONArray tracks = new JSONArray().put(song("song1", "One")).put(new JSONObject()
                .put("continuationItemRenderer", new JSONObject().put("continuationEndpoint",
                        new JSONObject().put("continuationCommand", new JSONObject().put("token", "token1")))));
        List<String> fetched = new ArrayList<>();
        Class<?> fetcherClass = Class.forName("com.newtube.mobile.ui.meetune.MusicApi$ContinuationFetcher");
        Object fetcher = java.lang.reflect.Proxy.newProxyInstance(fetcherClass.getClassLoader(),
                new Class<?>[] {fetcherClass}, (proxy, method, args) -> {
                    String token = (String) args[0];
                    fetched.add(token);
                    if ("token1".equals(token)) return appendContinuation(song("song2", "Two"), "token2");
                    if ("token2".equals(token)) return appendContinuation(song("song3", "Three"), null);
                    throw new AssertionError("unexpected token " + token);
                });
        Method drain = MusicApi.class.getDeclaredMethod("drainContinuationPages", JSONArray.class, String.class,
                int.class, fetcherClass);
        drain.setAccessible(true);
        drain.invoke(null, tracks, "token1", 50, fetcher);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject track = tracks.optJSONObject(i);
            if (track == null || !track.has("musicResponsiveListItemRenderer")) continue;
            ids.add(track.optString("testSongId", track.optJSONObject("musicResponsiveListItemRenderer")
                    .optJSONObject("playlistItemData").optString("videoId")));
        }
        // playlistItemData is inside musicResponsiveListItemRenderer; extract it directly.
        ids.clear();
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject track = tracks.optJSONObject(i);
            JSONObject renderer = track != null ? track.optJSONObject("musicResponsiveListItemRenderer") : null;
            if (renderer != null && renderer.optJSONObject("playlistItemData") != null) {
                ids.add(renderer.optJSONObject("playlistItemData").optString("videoId"));
            }
        }
        assertEquals(java.util.Arrays.asList("song1", "song2", "song3"), ids);
        assertEquals(java.util.Arrays.asList("token1", "token2"), fetched);
    }

    private static JSONObject appendContinuation(JSONObject track, String nextToken) throws Exception {
        JSONArray items = new JSONArray().put(track);
        if (nextToken != null) items.put(new JSONObject().put("continuationItemRenderer", new JSONObject()
                .put("continuationEndpoint", new JSONObject().put("continuationCommand",
                        new JSONObject().put("token", nextToken)))));
        return new JSONObject().put("onResponseReceivedActions", new JSONArray().put(new JSONObject()
                .put("appendContinuationItemsAction", new JSONObject().put("continuationItems", items))));
    }

    private static JSONObject song(String id, String title) throws Exception {
        JSONArray columns = new JSONArray().put(new JSONObject().put("musicResponsiveListItemFlexColumnRenderer",
                new JSONObject().put("text", new JSONObject().put("runs",
                        new JSONArray().put(new JSONObject().put("text", title))))));
        return new JSONObject().put("musicResponsiveListItemRenderer", new JSONObject()
                .put("flexColumns", columns).put("playlistItemData", new JSONObject().put("videoId", id)));
    }

    private static MusicApi.Shelf onlyShelf(JSONObject response, String rendererName) throws Exception {
        List<MusicApi.Shelf> shelves = new ArrayList<>();
        invokeWalk(response, shelves);
        for (MusicApi.Shelf shelf : shelves) {
            if (!shelf.items.isEmpty()) return shelf;
        }
        throw new AssertionError("no shelf parsed for " + rendererName + ": " + shelves.size());
    }

    private static void invokeWalk(JSONObject response, List<MusicApi.Shelf> shelves) throws Exception {
        Method walk = MusicApi.class.getDeclaredMethod("walk", Object.class, List.class);
        walk.setAccessible(true);
        walk.invoke(null, response, shelves);
    }

    private static void invokeChannelFallback(JSONObject response, List<MusicApi.Shelf> shelves,
                                              String browseId, String channelName) throws Exception {
        Method fallback = MusicApi.class.getDeclaredMethod("addChannelFallback", List.class, JSONObject.class,
                String.class, String.class);
        fallback.setAccessible(true);
        fallback.invoke(null, shelves, response, browseId, channelName);
    }

    private static boolean hasSongs(List<MusicApi.Shelf> shelves) {
        for (MusicApi.Shelf shelf : shelves) {
            for (MusicApi.Item item : shelf.items) if (item.kind == MusicApi.SONG && item.playable()) return true;
        }
        return false;
    }

    private static String invokeString(String name, String arg) throws Exception {
        Method method = MusicApi.class.getDeclaredMethod(name, String.class);
        method.setAccessible(true);
        return (String) method.invoke(null, arg);
    }
}
