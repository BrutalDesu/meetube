package com.newtube.mobile.ui.meetune;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Library Playlists / saved playlists / albums keep draining ordered continuations, not just page one. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class MusicApiLibraryContinuationTest {
    @Test
    public void allContinuationPagesIncludePlaylistsSavedPlaylistsAndAlbumsInOrder() throws Exception {
        JSONObject first = new JSONObject().put("contents", new JSONArray().put(
                new JSONObject().put("musicCarouselShelfRenderer", new JSONObject().put("title",
                        new JSONObject().put("simpleText", "Playlists")).put("contents", new JSONArray().put(
                                card("VL0", "First"))).put("continuations", new JSONArray().put(continuationData("token1"))))));
        // Put token in contents as YouTube Music also does; findContinuationToken reads either shape.
        first.getJSONArray("contents").getJSONObject(0).getJSONObject("musicCarouselShelfRenderer").getJSONArray("contents")
                .put(continuationItem("token1"));
        first.getJSONArray("contents").getJSONObject(0).getJSONObject("musicCarouselShelfRenderer").remove("continuations");

        List<MusicApi.Shelf> shelves = new ArrayList<>();
        invokeWalk(first.opt("contents"), shelves); // first page already rendered
        Method rest = MusicApi.class.getDeclaredMethod("restOfLibrary", JSONObject.class, List.class, int.class,
                Class.forName("com.newtube.mobile.ui.meetune.MusicApi$ContinuationFetcher"));
        rest.setAccessible(true);
        List<String> fetched = new ArrayList<>();
        Class<?> fetcherClass = Class.forName("com.newtube.mobile.ui.meetune.MusicApi$ContinuationFetcher");
        Object fetcher = java.lang.reflect.Proxy.newProxyInstance(fetcherClass.getClassLoader(), new Class<?>[] {fetcherClass},
                (proxy, method, args) -> {
                    String token = (String) args[0];
                    fetched.add(token);
                    if ("token1".equals(token)) return append(card("VL1", "Saved playlist"), "token2");
                    if ("token2".equals(token)) return append(card("VL2", "Saved playlist 2"), "token3");
                    if ("token3".equals(token)) return append(card("MPREalbum", "Saved album"), null); // server returns MPRE; no filter drops it
                    throw new AssertionError(token);
                });
        rest.invoke(null, first, shelves, 12, fetcher);
        List<String> ids = ids(shelves);
        assertTrue(ids.toString(), ids.contains("VL0"));
        assertTrue(ids.toString(), ids.contains("VL1"));
        assertTrue(ids.toString(), ids.contains("VL2"));
        assertTrue(ids.toString(), ids.contains("MPREalbum"));
        assertTrue(ids.indexOf("VL0") < ids.indexOf("VL1"));
        assertTrue(ids.indexOf("VL1") < ids.indexOf("VL2"));
        assertTrue(ids.indexOf("VL2") < ids.indexOf("MPREalbum"));
        assertEquals(java.util.Arrays.asList("token1", "token2", "token3"), fetched);
    }

    @Test
    public void tokenOnlyAndEmptyContinuationPagesDoNotStopLaterPages() throws Exception {
        JSONObject first = new JSONObject().put("contents", new JSONArray().put(continuationItem("token1")));
        List<MusicApi.Shelf> shelves = new ArrayList<>();
        Method rest = MusicApi.class.getDeclaredMethod("restOfLibrary", JSONObject.class, List.class, int.class,
                Class.forName("com.newtube.mobile.ui.meetune.MusicApi$ContinuationFetcher"));
        rest.setAccessible(true);
        Class<?> fetcherClass = Class.forName("com.newtube.mobile.ui.meetune.MusicApi$ContinuationFetcher");
        Object fetcher = java.lang.reflect.Proxy.newProxyInstance(fetcherClass.getClassLoader(), new Class<?>[] {fetcherClass},
                (proxy, method, args) -> {
                    if ("token1".equals(args[0])) return appendContinuationOnly("token2");
                    if ("token2".equals(args[0])) return append(card("VL1", "Last"), null);
                    throw new AssertionError(String.valueOf(args[0]));
                });
        rest.invoke(null, first, shelves, 12, fetcher);
        assertTrue(ids(shelves).contains("VL1"));
    }

    private static JSONObject appendContinuationOnly(String token) throws Exception {
        return new JSONObject().put("onResponseReceivedActions", new JSONArray().put(new JSONObject()
                .put("appendContinuationItemsAction", new JSONObject().put("continuationItems",
                        new JSONArray().put(continuationItem(token))))));
    }

    private static JSONObject append(JSONObject card, String nextToken) throws Exception {
        JSONArray items = new JSONArray().put(card);
        if (nextToken != null) items.put(continuationItem(nextToken));
        return new JSONObject().put("onResponseReceivedActions", new JSONArray().put(new JSONObject()
                .put("appendContinuationItemsAction", new JSONObject().put("continuationItems", items))));
    }

    private static JSONObject continuationData(String token) throws Exception {
        return new JSONObject().put("continuation", token);
    }

    private static JSONObject continuationItem(String token) throws Exception {
        return new JSONObject().put("continuationItemRenderer", new JSONObject().put("continuationEndpoint",
                new JSONObject().put("continuationCommand", new JSONObject().put("token", token))));
    }

    private static JSONObject card(String id, String title) throws Exception {
        return new JSONObject().put("musicTwoRowItemRenderer", new JSONObject().put("title",
                new JSONObject().put("simpleText", title)).put("navigationEndpoint", new JSONObject().put("browseEndpoint",
                        new JSONObject().put("browseId", id))));
    }

    private static void invokeWalk(Object node, List<MusicApi.Shelf> shelves) throws Exception {
        Method walk = MusicApi.class.getDeclaredMethod("walk", Object.class, List.class);
        walk.setAccessible(true);
        walk.invoke(null, node, shelves);
    }

    private static List<String> ids(List<MusicApi.Shelf> shelves) {
        List<String> ids = new ArrayList<>();
        for (MusicApi.Shelf shelf : shelves) for (MusicApi.Item item : shelf.items) if (item.browseId != null) ids.add(item.browseId);
        return ids;
    }
}
