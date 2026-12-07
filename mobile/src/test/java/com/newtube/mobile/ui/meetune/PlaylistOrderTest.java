package com.newtube.mobile.ui.meetune;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class PlaylistOrderTest {
    @Test
    public void searchMatchesTitleOrArtistAndDefaultKeepsOriginalOrder() {
        List<MusicApi.Item> songs = Arrays.asList(song("1", "Alpha", "Zed", 1), song("2", "Beta", "Ann", 2),
                song("3", "Gamma", "Ann", 3));
        assertEquals(Arrays.asList("1", "2", "3"), ids(PlaylistOrder.shown(songs, PlaylistOrder.DEFAULT, "")));
        assertEquals(Arrays.asList("1"), ids(PlaylistOrder.shown(songs, PlaylistOrder.DEFAULT, "alpha")));
        assertEquals(Arrays.asList("2", "3"), ids(PlaylistOrder.shown(songs, PlaylistOrder.DEFAULT, "ann")));
        assertEquals(Arrays.asList("1"), ids(PlaylistOrder.shown(songs, PlaylistOrder.DEFAULT, "zed")));
    }

    @Test
    public void titleArtistRecentlyAddedAndReverseSorts() {
        List<MusicApi.Item> songs = Arrays.asList(song("1", "Beta", "Zed", 30), song("2", "alpha", "Ann", 10),
                song("3", "Gamma", "Ann", 20));
        assertEquals(Arrays.asList("2", "1", "3"), ids(PlaylistOrder.shown(songs, PlaylistOrder.TITLE, "")));
        assertEquals(Arrays.asList("2", "3", "1"), ids(PlaylistOrder.shown(songs, PlaylistOrder.ARTIST, "")));
        assertEquals(Arrays.asList("1", "3", "2"), ids(PlaylistOrder.shown(songs, PlaylistOrder.ADDED, "")));
        assertEquals(Arrays.asList("3", "2", "1"), ids(PlaylistOrder.shown(songs, PlaylistOrder.REVERSE, "")));
    }

    @Test
    public void recentlyAddedFallsBackToReverseInsertionWhenNoDatesExist() {
        List<MusicApi.Item> songs = Arrays.asList(song("1", "One", "A", 0), song("2", "Two", "B", 0));
        assertEquals(Arrays.asList("2", "1"), ids(PlaylistOrder.shown(songs, PlaylistOrder.ADDED, "")));
    }

    @Test
    public void filteringAndSortingDefineExactlyWhatRemainingQueues() {
        List<MusicApi.Item> ordered = PlaylistOrder.shown(Arrays.asList(song("1", "Beta", "Ann", 0),
                song("2", "Alpha", "Zed", 0), song("3", "Gamma", "Ann", 0)), PlaylistOrder.TITLE, "");
        MusicApi.Item middle = ordered.get(1);
        List<String> orderedIds = ids(ordered);
        List<String> remaining = ids(PlaylistOrder.remaining(ordered, middle));
        assertEquals(orderedIds.subList(2, orderedIds.size()), remaining); // no reorder, no songs before picked, no radio padding
    }

    private static MusicApi.Item song(String id, String title, String artist, long addedAtMs) {
        MusicApi.Item item = new MusicApi.Item();
        item.kind = MusicApi.SONG;
        item.videoId = id;
        item.title = title;
        item.artist = artist;
        item.subtitle = artist;
        item.addedAtMs = addedAtMs;
        return item;
    }

    private static List<String> ids(List<MusicApi.Item> items) {
        List<String> ids = new ArrayList<>();
        for (MusicApi.Item item : items) ids.add(item.videoId);
        return ids;
    }
}
