package com.newtube.mobile.ui.meetune;

import android.Manifest;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * MEETUNE(local music, issue #383): the songs already on the phone (any app's, any folder the system
 * indexes), read from MediaStore. A song's id is {@code local:<MediaStore id>}: MeeTune.offline plays
 * it from its file, so it works in a queue, a phone playlist and History like any song, with no network.
 */
final class MeeTuneLocal {
    /** The Library's Phone music card and page. */
    static final String PAGE = "meetune:local";
    private static final String PREFIX = "local:";
    private static final String PREF_EXCLUDED_FOLDERS = "local_excluded_folders";
    static final int REQUEST = 383;

    private MeeTuneLocal() {
    }

    static boolean is(@Nullable String videoId) {
        return videoId != null && videoId.startsWith(PREFIX);
    }

    /** The file of a {@code local:} song. */
    static String uri(String videoId) {
        return ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                Long.parseLong(videoId.substring(PREFIX.length()))).toString();
    }

    static String permission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_AUDIO : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    static boolean allowed(Context context) {
        return context.checkSelfPermission(permission()) == PackageManager.PERMISSION_GRANTED;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("meetune", Context.MODE_PRIVATE);
    }

    static Set<String> excludedFolders(Context context) {
        Set<String> stored = prefs(context).getStringSet(PREF_EXCLUDED_FOLDERS, null);
        return stored != null ? new HashSet<>(stored) : new HashSet<>();
    }

    static void setExcludedFolders(Context context, Set<String> folders) {
        prefs(context).edit()
                .putStringSet(PREF_EXCLUDED_FOLDERS, new HashSet<>(folders))
                .apply();
    }

    static String shortFolderName(String folder) {
        String primaryPrefix = "/storage/emulated/0/";
        if (folder.startsWith(primaryPrefix) && folder.length() > primaryPrefix.length()) {
            return folder.substring(primaryPrefix.length());
        }
        return folder.startsWith("/") && folder.length() > 1 ? folder.substring(1) : folder;
    }

    @SuppressWarnings("deprecation")
    private static String[] songProjection() {
        if (Build.VERSION.SDK_INT >= 29) {
            return new String[] {
                    MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.DURATION,
                    MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.RELATIVE_PATH
            };
        }
        return new String[] {
                MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.DATA
        };
    }

    @Nullable
    static String folderOf(@Nullable String data, @Nullable String relativePath) {
        if (data != null && !data.isEmpty()) {
            int slash = data.lastIndexOf('/');
            if (slash > 0) return data.substring(0, slash);
        }
        if (relativePath != null && !relativePath.isEmpty()) {
            String clean = relativePath.trim();
            while (clean.endsWith("/") && clean.length() > 1) {
                clean = clean.substring(0, clean.length() - 1);
            }
            while (clean.startsWith("/")) {
                clean = clean.substring(1);
            }
            if (!clean.isEmpty()) return "/" + clean;
        }
        return null;
    }

    /**
     * All indexed audio folders on the device plus any excluded folders so users can toggle
     * exclusion cleanly in settings (#428). Off the main thread.
     */
    @SuppressWarnings("deprecation")
    static List<String> folders(Context context) {
        Set<String> found = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        found.addAll(excludedFolders(context));
        if (allowed(context)) {
            String[] cols = Build.VERSION.SDK_INT >= 29
                    ? new String[] {MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.RELATIVE_PATH}
                    : new String[] {MediaStore.Audio.Media.DATA};
            try (Cursor c = context.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols,
                    MediaStore.Audio.Media.IS_MUSIC + " != 0", null, null)) {
                while (c != null && c.moveToNext()) {
                    String data = c.getString(0);
                    String rel = cols.length > 1 ? c.getString(1) : null;
                    String folder = folderOf(data, rel);
                    if (folder != null) found.add(folder);
                }
            } catch (RuntimeException e) {
                android.util.Log.w("MeeTuneLocal", "folder query failed: " + e);
            }
        }
        return new ArrayList<>(found);
    }

    /** Every song on the phone (excluding user-excluded folders), A to Z; empty without the permission. Off the main thread. */
    static List<MusicApi.Shelf> songs(Context context) {
        MusicApi.Shelf shelf = new MusicApi.Shelf();
        if (allowed(context)) {
            Set<String> excluded = excludedFolders(context);
            String[] columns = songProjection();
            try (Cursor c = context.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, columns,
                    MediaStore.Audio.Media.IS_MUSIC + " != 0", null, MediaStore.Audio.Media.TITLE + " COLLATE NOCASE")) {
                while (c != null && c.moveToNext()) {
                    String data = c.getString(6);
                    String rel = columns.length > 7 ? c.getString(7) : null;
                    String folder = folderOf(data, rel);
                    if (folder != null && excluded.contains(folder)) continue;
                    MusicApi.Item item = new MusicApi.Item();
                    item.kind = MusicApi.SONG;
                    item.videoId = PREFIX + c.getLong(0);
                    item.title = c.getString(1);
                    String artist = c.getString(2);
                    item.artist = artist == null || MediaStore.UNKNOWN_STRING.equals(artist) ? null : artist;
                    item.subtitle = item.artist;
                    item.album = c.getString(3);
                    item.art = ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), c.getLong(4)).toString();
                    long ms = c.getLong(5);
                    item.duration = ms > 0 ? String.format(Locale.ROOT, "%d:%02d", ms / 60000, ms / 1000 % 60) : null;
                    shelf.items.add(item);
                }
            } catch (RuntimeException e) {
                android.util.Log.w("MeeTuneLocal", "query failed: " + e);
            }
        }
        List<MusicApi.Shelf> shelves = new ArrayList<>();
        if (!shelf.items.isEmpty()) shelves.add(shelf);
        return shelves;
    }

    /** Searches on-device indexed tracks across title, artist, and album. Off the main thread. */
    static List<MusicApi.Shelf> search(Context context, String query) {
        List<MusicApi.Shelf> all = songs(context);
        if (all.isEmpty()) {
            return all;
        }
        String needle = query.trim().toLowerCase(Locale.ROOT);
        MusicApi.Shelf hits = new MusicApi.Shelf();
        hits.title = context.getString(com.liskovsoft.smartyoutubetv2.tv.R.string.meetune_local);
        for (MusicApi.Item item : all.get(0).items) {
            if (containsIgnoreCase(item.title, needle)
                    || containsIgnoreCase(item.artist, needle)
                    || containsIgnoreCase(item.album, needle)) {
                hits.items.add(item);
            }
        }
        List<MusicApi.Shelf> out = new ArrayList<>();
        if (!hits.items.isEmpty()) {
            out.add(hits);
        }
        return out;
    }

    private static boolean containsIgnoreCase(@Nullable String text, String needleLower) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(needleLower);
    }
}
