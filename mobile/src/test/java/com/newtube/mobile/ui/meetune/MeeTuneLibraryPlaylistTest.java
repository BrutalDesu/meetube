package com.newtube.mobile.ui.meetune;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.List;

/** Local playlist persistence + synced pinning; no account is required. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class MeeTuneLibraryPlaylistTest {
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("meetune", Context.MODE_PRIVATE).edit().clear().apply();
    }

    @Test
    public void localPlaylistSongsPersistAddRemoveAndRecentlyAddedOrder() {
        String playlist = MeeTuneLibrary.create(context, "Road");
        MusicApi.Item first = song("one", "First", "Ann");
        MusicApi.Item second = song("two", "Second", "Zed");
        assertEquals(1, MeeTuneLibrary.add(context, playlist, java.util.Arrays.asList(first)));
        assertEquals(1, MeeTuneLibrary.add(context, playlist, java.util.Arrays.asList(second)));
        assertEquals(0, MeeTuneLibrary.add(context, playlist, java.util.Arrays.asList(second))); // no duplicate

        List<MusicApi.Item> loaded = MeeTuneLibrary.songs(context, playlist).get(0).items; // re-reads phone storage
        assertEquals(2, loaded.size());
        assertEquals("one", loaded.get(0).videoId);
        assertEquals("two", loaded.get(1).videoId);
        assertTrue(loaded.get(1).addedAtMs >= loaded.get(0).addedAtMs);
        assertEquals("two", PlaylistOrder.shown(loaded, PlaylistOrder.ADDED, "").get(0).videoId);

        MeeTuneLibrary.remove(context, playlist, "one");
        loaded = MeeTuneLibrary.songs(context, playlist).get(0).items;
        assertEquals(1, loaded.size());
        assertEquals("two", loaded.get(0).videoId);
    }

    @Test
    public void pinToTopPersistsAcrossReloadAndSortsPinnedBeforeRecent() {
        String a = MeeTuneLibrary.create(context, "A");
        String b = MeeTuneLibrary.create(context, "B");
        MusicApi.Item song = song("one", "Song", "Artist");
        MeeTuneLibrary.add(context, a, java.util.Arrays.asList(song));
        MeeTuneLibrary.add(context, b, java.util.Arrays.asList(song));
        MeeTuneLibrary.setPinned(context, a, true);
        assertTrue(MeeTuneLibrary.isPinned(context, a));
        assertFalse(MeeTuneLibrary.isPinned(context, b));

        List<MusicApi.Item> cards = new java.util.ArrayList<>();
        for (MusicApi.Item item : MeeTuneLibrary.shelf(context).items) {
            if (MeeTuneLibrary.isPlaylist(item.browseId)) cards.add(item);
        }
        int pinnedAt = -1, otherAt = -1;
        for (int i = 0; i < cards.size(); i++) {
            if (a.equals(cards.get(i).browseId)) pinnedAt = i;
            if (b.equals(cards.get(i).browseId)) otherAt = i;
        }
        assertTrue(pinnedAt >= 0 && otherAt >= 0 && pinnedAt < otherAt);
    }

    @Test
    public void remotePlaylistCanBePinnedOnPhoneWithoutChangingItsBrowseId() {
        String id = "VLPLexample";
        MusicApi.Item head = new MusicApi.Item();
        head.title = "Saved";
        head.artist = "Owner";
        head.browseId = id;
        MeeTuneLibrary.setPinned(context, id, head, true); // explicit overload
        assertTrue(MeeTuneLibrary.isPinned(context, id));
        boolean found = false;
        for (MusicApi.Item item : MeeTuneLibrary.shelf(context).items) {
            if (id.equals(item.browseId)) { found = true; assertEquals("Saved", item.title); }
        }
        assertTrue(found);
        MeeTuneLibrary.setPinned(context, id, false);
        assertFalse(MeeTuneLibrary.isPinned(context, id));
    }

    private static MusicApi.Item song(String id, String title, String artist) {
        MusicApi.Item item = new MusicApi.Item();
        item.kind = MusicApi.SONG;
        item.videoId = id;
        item.title = title;
        item.artist = artist;
        item.subtitle = artist;
        return item;
    }
}
