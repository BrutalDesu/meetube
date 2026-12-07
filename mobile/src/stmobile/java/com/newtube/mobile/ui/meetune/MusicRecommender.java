package com.newtube.mobile.ui.meetune;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Local listening taste model and queue/shelf diversifier for MeeTune.
 * Tracks completed listens, likes, and early skips in {@code meetune_taste} to select
 * varied recommendation seeds, fuse multi-seed Personalized ("Picked for you") shelves,
 * deduplicate clean/video song twins, and space consecutive same-artist tracks cleanly.
 */
final class MusicRecommender {
    private static final String PREFS = "meetune_taste";
    private static final String KEY_STATE = "taste_v1";

    static final long COMPLETED_MS = 45_000L;
    static final long SKIPPED_MS = 30_000L;

    private static final float SCORE_START = 0.5f;
    private static final float SCORE_COMPLETE = 3.0f;
    private static final float ARTIST_COMPLETE = 2.5f;
    private static final float SCORE_SKIP = -2.5f;
    private static final float ARTIST_SKIP = -0.8f;
    private static final float SCORE_LIKE = 4.5f;
    private static final float ARTIST_LIKE = 3.0f;
    private static final float MIN_SCORE = -12f;
    private static final float MAX_SCORE = 40f;
    private static final double HALF_LIFE_MS = 30.0 * 24.0 * 60.0 * 60.0 * 1000.0;
    private static final int MAX_SONGS = 120;
    private static final int MAX_ARTISTS = 60;
    private static final int ARTIST_LOOKAHEAD = 5;

    private MusicRecommender() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String normalizeTitle(@Nullable String title) {
        if (title == null) return "";
        String stripped = title.replaceAll("\\s*[(\\[][^)\\]]*[)\\]]", " ");
        int dash = stripped.indexOf(" - ");
        if (dash > 0 && dash + 3 < stripped.length()) {
            stripped = stripped.substring(dash + 3);
        }
        return stripped.toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    static String primaryArtist(@Nullable String raw) {
        if (raw == null) return "";
        String base = raw.trim();
        int bullet = base.indexOf(" • ");
        if (bullet > 0) base = base.substring(0, bullet);
        String[] splits = {" feat. ", " ft. ", " featuring ", ", ", " & ", " x "};
        String lower = base.toLowerCase(Locale.ROOT);
        int earliest = base.length();
        for (String sep : splits) {
            int idx = lower.indexOf(sep);
            if (idx > 0 && idx < earliest) earliest = idx;
        }
        return base.substring(0, earliest).toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .trim();
    }

    static synchronized void recordStart(@NonNull Context context, @NonNull String videoId,
                                         @Nullable String title, @Nullable String artist, @Nullable String art) {
        if (videoId.isEmpty() || isLocalOrAddon(videoId)) return;
        JSONObject state = loadState(context);
        JSONObject songs = optMap(state, "songs");
        long now = System.currentTimeMillis();
        JSONObject entry = songs.optJSONObject(videoId);
        if (entry == null) entry = new JSONObject();
        try {
            entry.put("v", videoId);
            if (title != null && !title.isEmpty()) entry.put("t", title);
            if (artist != null && !artist.isEmpty()) entry.put("a", artist);
            if (art != null && !art.isEmpty()) entry.put("art", art);
            float prev = (float) entry.optDouble("s", 0.0);
            entry.put("s", clampScore(prev + SCORE_START));
            entry.put("n", entry.optInt("n", 0) + 1);
            entry.put("at", now);
            songs.put(videoId, entry);
            trimMap(songs, MAX_SONGS);
            saveState(context, state);
        } catch (JSONException ignored) {
        }
    }

    static synchronized void recordCompletion(@NonNull Context context, @NonNull String videoId,
                                              @Nullable String title, @Nullable String artist, long heardMs) {
        if (videoId.isEmpty() || heardMs < COMPLETED_MS || isLocalOrAddon(videoId)) return;
        JSONObject state = loadState(context);
        JSONObject songs = optMap(state, "songs");
        JSONObject artists = optMap(state, "artists");
        long now = System.currentTimeMillis();
        try {
            JSONObject entry = songs.optJSONObject(videoId);
            if (entry == null) entry = new JSONObject().put("v", videoId);
            if (title != null && !title.isEmpty()) entry.put("t", title);
            if (artist != null && !artist.isEmpty()) entry.put("a", artist);
            float prev = (float) entry.optDouble("s", 0.0);
            entry.put("s", clampScore(prev + SCORE_COMPLETE));
            entry.put("at", now);
            songs.put(videoId, entry);

            bumpArtist(artists, artist, ARTIST_COMPLETE, now);
            trimMap(songs, MAX_SONGS);
            trimMap(artists, MAX_ARTISTS);
            saveState(context, state);
        } catch (JSONException ignored) {
        }
    }

    static synchronized void recordSkip(@NonNull Context context, @NonNull String videoId,
                                        @Nullable String artist) {
        if (videoId.isEmpty() || isLocalOrAddon(videoId)) return;
        JSONObject state = loadState(context);
        JSONObject songs = optMap(state, "songs");
        JSONObject artists = optMap(state, "artists");
        long now = System.currentTimeMillis();
        try {
            JSONObject entry = songs.optJSONObject(videoId);
            if (entry == null) entry = new JSONObject().put("v", videoId);
            float prev = (float) entry.optDouble("s", 0.0);
            entry.put("s", clampScore(prev + SCORE_SKIP));
            entry.put("at", now);
            songs.put(videoId, entry);

            String effectiveArtist = artist != null && !artist.isEmpty() ? artist : entry.optString("a", "");
            bumpArtist(artists, effectiveArtist, ARTIST_SKIP, now);
            saveState(context, state);
        } catch (JSONException ignored) {
        }
    }

    static synchronized void recordLike(@NonNull Context context, @NonNull String videoId,
                                        @Nullable String title, @Nullable String artist,
                                        @Nullable String art, boolean liked) {
        if (videoId.isEmpty() || isLocalOrAddon(videoId)) return;
        JSONObject state = loadState(context);
        JSONObject songs = optMap(state, "songs");
        JSONObject artists = optMap(state, "artists");
        long now = System.currentTimeMillis();
        try {
            JSONObject entry = songs.optJSONObject(videoId);
            if (entry == null) entry = new JSONObject().put("v", videoId);
            if (title != null && !title.isEmpty()) entry.put("t", title);
            if (artist != null && !artist.isEmpty()) entry.put("a", artist);
            if (art != null && !art.isEmpty()) entry.put("art", art);
            float prev = (float) entry.optDouble("s", 0.0);
            entry.put("s", clampScore(prev + (liked ? SCORE_LIKE : -SCORE_LIKE * 0.7f)));
            entry.put("at", now);
            songs.put(videoId, entry);

            String effectiveArtist = artist != null && !artist.isEmpty() ? artist : entry.optString("a", "");
            bumpArtist(artists, effectiveArtist, liked ? ARTIST_LIKE : -ARTIST_LIKE * 0.7f, now);
            trimMap(songs, MAX_SONGS);
            trimMap(artists, MAX_ARTISTS);
            saveState(context, state);
        } catch (JSONException ignored) {
        }
    }

    static synchronized float artistScore(@NonNull Context context, @Nullable String artist) {
        String key = primaryArtist(artist);
        if (key.isEmpty()) return 0f;
        JSONObject state = loadState(context);
        JSONObject artists = state.optJSONObject("artists");
        JSONObject a = artists != null ? artists.optJSONObject(key) : null;
        return a != null ? (float) a.optDouble("s", 0.0) : 0f;
    }

    /**
     * Ranks candidate recommendation seeds combining explicit taste signals (completed listens,
     * likes, artist affinity) with chronological history while keeping each picked seed distinct
     * by primary artist and filtering out recently skipped tracks.
     */
    static synchronized List<MusicApi.Item> selectSeeds(
            @NonNull Context context,
            @Nullable List<MusicApi.Item> history,
            @Nullable Set<String> skipIds,
            int maxSeeds) {
        if (maxSeeds <= 0) return Collections.emptyList();
        JSONObject state = loadState(context);
        JSONObject songs = state.optJSONObject("songs");
        JSONObject artists = state.optJSONObject("artists");
        long now = System.currentTimeMillis();

        Map<String, Candidate> byId = new HashMap<>();
        if (songs != null) {
            for (Iterator<String> it = songs.keys(); it.hasNext(); ) {
                String id = it.next();
                JSONObject o = songs.optJSONObject(id);
                if (o == null || isLocalOrAddon(id)) continue;
                if (skipIds != null && skipIds.contains(id)) continue;
                float rawScore = (float) o.optDouble("s", 0.0);
                if (rawScore <= -1.0f) continue; // skip disfavored tracks
                String title = o.optString("t", "");
                if (title.isEmpty()) continue;
                MusicApi.Item item = new MusicApi.Item();
                item.kind = MusicApi.SONG;
                item.videoId = id;
                item.title = title;
                item.artist = o.optString("a", "");
                item.subtitle = item.artist;
                item.art = o.optString("art", null);
                double decay = decayFactor(now, o.optLong("at", now));
                float aBoost = artistAffinity(artists, item.artist);
                double weight = (rawScore + 0.5f * Math.max(0f, aBoost)) * decay;
                byId.put(id, new Candidate(item, weight));
            }
        }

        if (history != null) {
            for (int i = 0; i < history.size() && i < 25; i++) {
                MusicApi.Item h = history.get(i);
                if (h == null || h.videoId == null || h.title == null || isLocalOrAddon(h.videoId)) continue;
                if (skipIds != null && skipIds.contains(h.videoId)) continue;
                JSONObject existingTaste = songs != null ? songs.optJSONObject(h.videoId) : null;
                if (existingTaste != null && existingTaste.optDouble("s", 0.0) <= -1.0) continue;
                double historyRecency = Math.max(0.4, 2.2 - i * 0.1);
                float aBoost = artistAffinity(artists, h.artist != null ? h.artist : h.subtitle);
                Candidate c = byId.get(h.videoId);
                if (c != null) {
                    c.score += historyRecency;
                } else {
                    byId.put(h.videoId, new Candidate(h, historyRecency + 0.35 * Math.max(0f, aBoost)));
                }
            }
        }

        List<Candidate> ranked = new ArrayList<>(byId.values());
        Collections.sort(ranked, (a, b) -> Double.compare(b.score, a.score));

        List<MusicApi.Item> picked = new ArrayList<>();
        Set<String> seenArtists = new HashSet<>();
        Set<String> seenTitles = new HashSet<>();
        for (Candidate c : ranked) {
            String artistKey = primaryArtist(c.item.artist != null ? c.item.artist : c.item.subtitle);
            String titleKey = normalizeTitle(c.item.title);
            if (!artistKey.isEmpty() && !seenArtists.add(artistKey)) continue;
            if (!titleKey.isEmpty() && !seenTitles.add(titleKey)) continue;
            picked.add(c.item);
            if (picked.size() >= maxSeeds) break;
        }
        return picked;
    }

    /**
     * Interleaves candidate songs from multiple seed radio pools, strips normalized-title twins
     * and excluded IDs, and enforces consecutive-artist diversity so personalized mixes stay varied.
     */
    static List<MusicApi.Item> buildPickedForYou(
            @NonNull List<List<MusicApi.Item>> radioPools,
            @Nullable Set<String> excludeIds,
            int limit) {
        if (radioPools.isEmpty() || limit <= 0) return Collections.emptyList();
        List<MusicApi.Item> interleaved = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        if (excludeIds != null) seenIds.addAll(excludeIds);
        Set<String> seenTitles = new HashSet<>();

        int maxLen = 0;
        for (List<MusicApi.Item> pool : radioPools) {
            if (pool != null && pool.size() > maxLen) maxLen = pool.size();
        }
        for (int idx = 0; idx < maxLen; idx++) {
            for (List<MusicApi.Item> pool : radioPools) {
                if (pool == null || idx >= pool.size()) continue;
                MusicApi.Item item = pool.get(idx);
                if (!acceptCandidate(item, seenIds, seenTitles)) continue;
                interleaved.add(item);
            }
        }
        return diversifyByArtist(interleaved, null, limit);
    }

    /**
     * Filters out excluded IDs and normalized title twins while spacing consecutive tracks by
     * primary artist using a bounded lookahead window.
     */
    static List<MusicApi.Item> diversifyAndDedupe(
            @Nullable List<MusicApi.Item> raw,
            @Nullable String anchorTitle,
            @Nullable String anchorArtist,
            @Nullable Set<String> excludeIds,
            int limit) {
        if (raw == null || raw.isEmpty() || limit <= 0) return Collections.emptyList();
        Set<String> seenIds = new HashSet<>();
        if (excludeIds != null) seenIds.addAll(excludeIds);
        Set<String> seenTitles = new HashSet<>();
        String normAnchor = normalizeTitle(anchorTitle);
        if (!normAnchor.isEmpty()) seenTitles.add(normAnchor);

        List<MusicApi.Item> unique = new ArrayList<>();
        for (MusicApi.Item item : raw) {
            if (acceptCandidate(item, seenIds, seenTitles)) {
                unique.add(item);
            }
        }
        return diversifyByArtist(unique, primaryArtist(anchorArtist), limit);
    }

    private static List<MusicApi.Item> diversifyByArtist(
            List<MusicApi.Item> pool,
            @Nullable String initialArtist,
            int limit) {
        List<MusicApi.Item> remaining = new ArrayList<>(pool);
        List<MusicApi.Item> out = new ArrayList<>(Math.min(limit, remaining.size()));
        String prevArtist = initialArtist == null ? "" : initialArtist;
        while (!remaining.isEmpty() && out.size() < limit) {
            int pickIdx = 0;
            if (!prevArtist.isEmpty()) {
                int scan = Math.min(remaining.size(), ARTIST_LOOKAHEAD);
                for (int i = 0; i < scan; i++) {
                    String a = itemArtist(remaining.get(i));
                    if (a.isEmpty() || !a.equals(prevArtist)) {
                        pickIdx = i;
                        break;
                    }
                }
            }
            MusicApi.Item chosen = remaining.remove(pickIdx);
            out.add(chosen);
            String chosenArtist = itemArtist(chosen);
            if (!chosenArtist.isEmpty()) prevArtist = chosenArtist;
        }
        return out;
    }

    private static boolean acceptCandidate(@Nullable MusicApi.Item item, Set<String> seenIds, Set<String> seenTitles) {
        if (item == null || item.videoId == null || item.videoId.isEmpty()) return false;
        if (!seenIds.add(item.videoId)) return false;
        String norm = normalizeTitle(item.title);
        if (!norm.isEmpty() && !seenTitles.add(norm)) return false;
        return true;
    }

    private static String itemArtist(MusicApi.Item item) {
        return primaryArtist(item.artist != null && !item.artist.isEmpty() ? item.artist : item.subtitle);
    }

    private static void bumpArtist(JSONObject artists, @Nullable String rawArtist, float delta, long now)
            throws JSONException {
        String key = primaryArtist(rawArtist);
        if (key.isEmpty()) return;
        JSONObject a = artists.optJSONObject(key);
        if (a == null) a = new JSONObject().put("n", rawArtist);
        float prev = (float) a.optDouble("s", 0.0);
        a.put("s", clampScore(prev + delta));
        a.put("at", now);
        artists.put(key, a);
    }

    private static float artistAffinity(@Nullable JSONObject artists, @Nullable String rawArtist) {
        if (artists == null) return 0f;
        String key = primaryArtist(rawArtist);
        if (key.isEmpty()) return 0f;
        JSONObject a = artists.optJSONObject(key);
        return a != null ? (float) a.optDouble("s", 0.0) : 0f;
    }

    private static double decayFactor(long now, long at) {
        long age = Math.max(0L, now - at);
        return Math.pow(0.5, age / HALF_LIFE_MS);
    }

    private static float clampScore(float score) {
        return Math.max(MIN_SCORE, Math.min(MAX_SCORE, score));
    }

    private static boolean isLocalOrAddon(String videoId) {
        return MeeTuneLocal.is(videoId) || com.newtube.mobile.addons.AddonModels.isAddonUri(videoId);
    }

    private static JSONObject loadState(Context context) {
        try {
            return new JSONObject(prefs(context).getString(KEY_STATE, "{}"));
        } catch (JSONException ignored) {
            return new JSONObject();
        }
    }

    private static void saveState(Context context, JSONObject state) {
        prefs(context).edit().putString(KEY_STATE, state.toString()).apply();
    }

    private static JSONObject optMap(JSONObject root, String key) {
        JSONObject obj = root.optJSONObject(key);
        if (obj == null) {
            obj = new JSONObject();
            try {
                root.put(key, obj);
            } catch (JSONException ignored) {
            }
        }
        return obj;
    }

    private static void trimMap(JSONObject map, int maxEntries) {
        if (map.length() <= maxEntries) return;
        List<String> keys = new ArrayList<>();
        for (Iterator<String> it = map.keys(); it.hasNext(); ) keys.add(it.next());
        Collections.sort(keys, (k1, k2) -> {
            JSONObject o1 = map.optJSONObject(k1);
            JSONObject o2 = map.optJSONObject(k2);
            double s1 = (o1 != null ? o1.optDouble("s", 0.0) : 0.0)
                    + (o1 != null ? o1.optLong("at", 0L) / 1e12 : 0.0);
            double s2 = (o2 != null ? o2.optDouble("s", 0.0) : 0.0)
                    + (o2 != null ? o2.optLong("at", 0L) / 1e12 : 0.0);
            return Double.compare(s1, s2);
        });
        int drop = map.length() - maxEntries;
        for (int i = 0; i < drop; i++) map.remove(keys.get(i));
    }

    private static final class Candidate {
        final MusicApi.Item item;
        double score;

        Candidate(MusicApi.Item item, double score) {
            this.item = item;
            this.score = score;
        }
    }
}
