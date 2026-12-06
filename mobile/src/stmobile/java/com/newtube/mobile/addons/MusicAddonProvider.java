package com.newtube.mobile.addons;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * Contract implemented by external modular music catalog and lossless/Hi-Res stream providers.
 */
public interface MusicAddonProvider {
    @NonNull
    AddonManifest manifest();

    @NonNull
    default String id() {
        return manifest().id;
    }

    @NonNull
    default String name() {
        return manifest().name;
    }

    @NonNull
    default AddonModels.AddonCapabilities capabilities() {
        return manifest().capabilities;
    }

    boolean testConnection() throws IOException;

    @NonNull
    List<AddonModels.AddonTrack> search(@NonNull String query, int limit) throws IOException;

    @Nullable
    AddonModels.AddonCollection getAlbum(@NonNull String albumId) throws IOException;

    @Nullable
    AddonModels.AddonCollection getPlaylist(@NonNull String playlistId) throws IOException;

    @Nullable
    AddonModels.StreamResolution resolveStream(@NonNull AddonModels.AddonTrack track) throws IOException;

    @Nullable
    AddonModels.StreamResolution resolveStream(@NonNull String trackId) throws IOException;
}
