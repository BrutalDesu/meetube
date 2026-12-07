package com.newtube.mobile.ui.meetune;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Pure playlist ordering/filtering shared by rendering and tests; rendered lists are always re-sorted, never network-refetched. */
final class PlaylistOrder {
    static final int DEFAULT = 0;
    static final int TITLE = 1;       // Title A-Z
    static final int ARTIST = 2;
    static final int ADDED = 3;       // Recently added
    static final int REVERSE = 4;     // Reverse order

    private PlaylistOrder() {
    }

    static List<MusicApi.Item> shown(List<MusicApi.Item> source, int sort, @Nullable String query) {
        String find = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<MusicApi.Item> songs = new ArrayList<>();
        for (MusicApi.Item item : source) {
            if (item == null) continue;
            if (find.isEmpty() || has(item.title, find) || has(artist(item), find) || has(item.subtitle, find)) songs.add(item);
        }
        Comparator<MusicApi.Item> byTitle = (a, b) -> String.CASE_INSENSITIVE_ORDER.compare(nonNull(a.title), nonNull(b.title));
        Comparator<MusicApi.Item> byArtist = (a, b) -> String.CASE_INSENSITIVE_ORDER.compare(artist(a), artist(b));
        if (sort == TITLE) {
            songs.sort(byTitle.thenComparing(byArtist));
        } else if (sort == ARTIST) {
            songs.sort(byArtist.thenComparing(byTitle));
        } else if (sort == ADDED) {
            boolean dates = false;
            for (MusicApi.Item item : songs) if (item.addedAtMs > 0) dates = true;
            if (dates) {
                songs.sort((a, b) -> Long.compare(b.addedAtMs, a.addedAtMs)); // stable ties retain playlist order
            } else {
                Collections.reverse(songs); // local/remote lists append new additions at the end; otherwise recently added = reverse insertion
            }
        } else if (sort == REVERSE) {
            Collections.reverse(songs);
        }
        return songs;
    }

    /** Remaining playable songs after {@code picked}, preserving supplied active order; no Downloads/radio padding. */
    static List<MusicApi.Item> remaining(List<MusicApi.Item> ordered, MusicApi.Item picked) {
        List<MusicApi.Item> out = new ArrayList<>();
        boolean after = false;
        for (MusicApi.Item song : ordered) {
            if (song == picked || (song.videoId != null && picked.videoId != null && song.videoId.equals(picked.videoId))) {
                after = true;
                continue;
            }
            if (after && song.playable()) out.add(song);
        }
        return out;
    }

    static String artist(MusicApi.Item item) {
        if (item.artist != null && !item.artist.trim().isEmpty()) return item.artist.trim();
        String fromSubtitle = MeeTune.artist(item.subtitle);
        return fromSubtitle != null ? fromSubtitle.trim() : "";
    }

    private static boolean has(@Nullable String text, String find) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(find);
    }

    private static String nonNull(@Nullable String value) {
        return value == null ? "" : value;
    }
}
