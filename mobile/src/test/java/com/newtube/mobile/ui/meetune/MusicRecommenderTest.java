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

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class MusicRecommenderTest {
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("meetune_taste", Context.MODE_PRIVATE).edit().clear().commit();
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

    @Test
    public void normalizesTitlesAndExtractsPrimaryArtistsConsistently() {
        assertEquals("blinding lights",
                MusicRecommender.normalizeTitle("The Weeknd - Blinding Lights (Official Video)"));
        assertEquals("blinding lights",
                MusicRecommender.normalizeTitle("Blinding Lights [Lyrics]"));
        assertEquals("daft punk",
                MusicRecommender.primaryArtist("Daft Punk feat. Julian Casablancas • Random Access Memories"));
        assertEquals("fred again",
                MusicRecommender.primaryArtist("Fred again, Baby Keem"));
    }

    @Test
    public void selectsHighAffinityDiverseSeedsWhileDemotingEarlySkips() {
        MusicRecommender.recordStart(context, "vSkip", "Skip Track", "Artist S", null);
        MusicRecommender.recordSkip(context, "vSkip", "Artist S");

        MusicRecommender.recordStart(context, "vLove", "Favorite Track", "Artist A", null);
        MusicRecommender.recordCompletion(context, "vLove", "Favorite Track", "Artist A", 120_000L);
        MusicRecommender.recordLike(context, "vLove", "Favorite Track", "Artist A", null, true);

        MusicRecommender.recordStart(context, "vAltA", "Second Song By A", "Artist A", null);
        MusicRecommender.recordCompletion(context, "vAltA", "Second Song By A", "Artist A", 90_000L);

        MusicRecommender.recordStart(context, "vLikeB", "Cool Track", "Artist B", null);
        MusicRecommender.recordCompletion(context, "vLikeB", "Cool Track", "Artist B", 95_000L);

        List<MusicApi.Item> seeds = MusicRecommender.selectSeeds(
                context,
                Collections.singletonList(song("vHist", "Recent Casual", "Artist C")),
                Collections.singleton("vSkip"),
                3);
        assertEquals(3, seeds.size());
        assertEquals("vLove", seeds.get(0).videoId);
        // Second seed cannot repeat Artist A despite vAltA having completion points.
        assertFalse("Expected distinct artist per seed",
                "Artist A".equals(seeds.get(1).artist));
        for (MusicApi.Item seed : seeds) {
            assertFalse("Skipped track should not become seed", "vSkip".equals(seed.videoId));
        }
    }

    @Test
    public void pickedForYouInterleavesPoolsDedupesTwinsAndSpacesArtists() {
        List<MusicApi.Item> pool1 = Arrays.asList(
                song("a1", "Midnight City", "M83"),
                song("a2", "Wait", "M83"),
                song("a3", "Midnight City (Official Video)", "M83"), // twin title!
                song("b1", "Genesis", "Justice")
        );
        List<MusicApi.Item> pool2 = Arrays.asList(
                song("c1", "D.A.N.C.E.", "Justice"),
                song("d1", "Resonance", "HOME"),
                song("skipMe", "Already Heard", "Other")
        );
        Set<String> exclude = new HashSet<>(Collections.singletonList("skipMe"));

        List<MusicApi.Item> picked = MusicRecommender.buildPickedForYou(
                Arrays.asList(pool1, pool2), exclude, 10);

        // Excluded song and title twin removed -> 5 unique tracks across the two pools.
        assertEquals(5, picked.size());
        for (int i = 1; i < picked.size(); i++) {
            assertFalse("Adjacent tracks should diversify artist where available",
                    MusicRecommender.primaryArtist(picked.get(i).artist)
                            .equals(MusicRecommender.primaryArtist(picked.get(i - 1).artist)));
        }
    }

    @Test
    public void selectSeeds_fallsBackToHistoryWhenTasteStoreIsEmptyAndOnlySkipsExcluded() {
        List<MusicApi.Item> history = Arrays.asList(
                song("h_skip", "Skipped Song", "Artist S"),
                song("h_ok_1", "Recent One", "Artist A"),
                song("h_ok_2", "Recent Two", "Artist B")
        );
        Set<String> skipsOnly = new HashSet<>(Collections.singletonList("h_skip"));

        List<MusicApi.Item> seeds = MusicRecommender.selectSeeds(context, history, skipsOnly, 3);

        assertEquals(2, seeds.size());
        assertEquals("h_ok_1", seeds.get(0).videoId);
        assertEquals("h_ok_2", seeds.get(1).videoId);
    }
}
