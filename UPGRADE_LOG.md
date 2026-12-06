# MeeTube Upgrade Log

Branch: `feat/pr-rollup-rust-eq`  
Upstream: `https://github.com/yashoncode/meetube.git`  
Fork (`origin`): `https://github.com/BrutalDesu/meetube.git`

## 1. Discovered Stack & Codebase Audit

- **Application**: MeeTube (`io.yash.meetube`), a phone-only Android fork of SmartTube (Java/Kotlin sources under `com.newtube.mobile.*` and `com.liskovsoft.*`), single product flavor `stmobile`.
- **Build Toolchain**: Android Gradle Plugin `9.2.1`, Gradle `9.6.1`, Java 17 source/target compatibility, Kotlin `2.3.21`, `compileSdk 37`, `targetSdk 37`, `minSdk 24`.
- **Media & Network Stack**: `androidx.media3:1.10.1` (ExoPlayer, DASH, HLS, Cronet embedded leaf transport + OkHttp fallback, Jellyfin FFmpeg audio decoder `1.9.0+1`, `media3-session` Android Auto `CarMediaService`, `sabr-media3`).
- **Submodules**: `MediaServiceCore` (`youtubeapi`, `mediaserviceinterfaces`, `sharedutils`), `SharedModules` (`sharedutils`, `appupdatechecker2`, `j2v8`).
- **Existing Audio & EQ Pipeline**:
  - `Media3PlayerInitializer.PrerollRenderersFactory.buildAudioSink()` builds `DefaultAudioSink` with audio offload disabled so decoded PCM flows through 5 chained Java `AudioProcessor` stages:
    1. `HeadphoneEq`: Java AutoEq `ParametricEQ.txt` parser and unsmoothed `f64` biquad loop (no soft limiter, no auto-preamp, no custom band UI).
    2. `MeeTuneKaraoke`: Java `KaraokeEngine` (`NFFT=6144` mixed-radix STFT/ISTFT + model inference).
    3. `MeeTuneEq`: Java 7-band fixed-frequency biquad EQ (`[60, 150, 400, 1000, 2500, 6000, 14000]` Hz) active only for MeeTune songs + 10-band RMS spectrum meter for `MeeTunePulse`.
    4. `MeeTuneSpatial`: Java 160-tap MIT KEMAR HRTF FIR convolution + early reflections + wide crossfeed + peak limiter + 5.1 upmix.
    5. `BassSwap`: Java 24 dB/oct Butterworth high-pass crossover for Automix.
  - `AudioEffects` + `EqualizerSheet` + `AudioPreferences`: wraps Android's device `android.media.audiofx.Equalizer` (device-dependent 5 fixed bands, coarse millibel steps, OEM hardware variance) and `LoudnessEnhancer`.
- **Selected Rust Integration Boundary**:
  - Native Android JNI (`cdylib` crate compiled via Android NDK for `arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`) with batch-buffer processing over `DirectByteBuffer` / primitive buffer copies (zero per-sample JNI bridging).
- **Verified CPU/IO Hot Paths Targeted for Rust Migration**:
  1. Unified 64-bit Parametric EQ DSP engine (RBJ biquads, parameter smoothing, auto-preamp, soft-clipping limiter, click-free bypass, 10-band spectrum analysis, EqualizerAPO `.txt` parsing/export, composite frequency response curve evaluation).
  2. `MeeTuneSpatial` stereo spatialization + 160-tap HRTF FIR convolution + room reflections + soft limiter.
  3. `KaraokeEngine` 6144-point mixed-radix STFT/ISTFT overlap-add transform.
  4. `MeeTuneBeats` onset detection + autocorrelation tempo/phase/beat-grid analysis.
  5. `HeadphonePicker` AutoEq `INDEX.md` (~9,000 profiles) parsing & multi-word search indexing.

## 2. Open Pull Requests Triage

### Merged PRs
- **Main repo PR `#422`** (`Fix Web account Google sign-in: avoid HTTP 400 on regions rejected by YouTube (#399)`): Merged commit `ebc3eaa1`. Caches rejected `gl` region codes (`WebSession` / `OkHttp` retry fallback) so Google Web sign-in does not fail with HTTP 400 in unsupported region variants. Verified `:youtubeapi:testDebugUnitTest --tests com.liskovsoft.youtubeapi.web.WebSessionTest`.
- **Submodule `MediaServiceCore` PR `#1`**: Integrated commit `71fb6b3e` (underlying submodule counterpart for `#422`).
- **Submodule `SharedModules`**: 0 open PRs.

### Skipped PRs
- None (only 1 open PR in main repo and 1 in `MediaServiceCore`).

## 3. Open Issues Triage (35 Open Issues Audited)

### Resolved Issues
- **`#412`** (`Shortcut to MeeTune settings directly from top right icon on MeeTune`): Updated `MeeTuneActivity` (`GreetingOverlay` action) so the top-right MeeTune settings affordance navigates directly to `MeeTuneSettings.SETTINGS` while keeping profile switching on the account avatar button.
- **`#414`** (`Can't dismiss lyrics with back button in MeeTune`): Unified back handling in `MeeTunePlayerSkin` (`mSubpageBack` + `handleBack()`) and wired `MobilePlaybackActivity.handleBack()` so system back gesture/button cleanly dismisses Lyrics, Queue, Full Player overlay, and Games back to `NORMAL` mode.
- **`#427`** (`Channel avatars in Home tab are pixelated`): Added `ChannelAvatars.highRes(url)` upgrading `=s<size>` and `/s<size>` Google/YouTube avatar parameters `< 176` px to `176` px across `ChannelAvatars` (`put`, `get`, `avatarIfMatch`), `VideoCardAdapter`, and `MobilePlaybackActivity.setChannelIcon()`. Verified with `ChannelAvatarsTest`.
- **`#405`** (`Skip button in player UI overlaps with time stamps`): Adjusted `MobilePlaybackActivity.applySeekBarLayout()` so `mSkipSegmentPill` anchors cleanly at `right + dp(12)` above the bottom player controls instead of being shoved toward center by `pillsWidth`.
- **`#425`** (`Open links directly via search box`): Added `MobileSearchActivity.parseYouTubeSearchUrl()` and `tryOpenDirectUrl()` supporting `youtube.com`, `youtu.be`, `m.youtube.com`, `music.youtube.com`, and `vnd.youtube://` URLs for videos (with timestamp), playlists, and channels via `IntentExtractor` & `MeeTune.openLink`. Verified with `MobileSearchSubmitTest`.
- **`#428`** (`Include/exclude option for Local music folders in MeeTune`): Extended `MeeTuneLocal` to extract folder paths (`DATA` and `RELATIVE_PATH`), persist excluded folders (`local_excluded_folders` in `"meetune"` prefs), filter them out of Phone music queries, and added a themed multi-choice folder picker (`MobileAlertDialog_GlassCheck`) under `MeeTuneSettings` Library.
- **`#424`** (`Not all playlists/albums load in MeeTune Library`): Added `MeeTuneActivity.mergeLibraryPlaylistsAndAlbums()` calling `MusicApi.browse` on `FEmusic_liked_playlists` and `FEmusic_liked_albums` with deduplication by item ID, plus `MusicApi.restOfLibrary()` and `walk()` support for `gridContinuation`, `musicShelfContinuation`, and `appendContinuationItemsAction` pagination.
- **`#351`** (`YouTube brand accounts / sub-channels fail to load subscriptions, history, and library data`):
  - `MediaServiceCore` commit `ac9a8341` (branch `fix/brand-accounts` pushed to `BrutalDesu/MediaServiceCore` fork and linked in `.gitmodules`): added `accountStateToken.obfuscatedGaiaId` fallback in `AccountInt` with empty-list guard and called `syncWithRetrofit()` synchronously in `YouTubeSignInService.selectAccount()` to prevent stale headers / UI-thread network calls.
  - Main repo: attached `X-Goog-Pageid` in `MusicApi.signed()` (with safe one-shot fallback retry without `Pageid` on HTTP 400/403 across mismatched Web vs TV sessions) and exposed `AccountsSheet.show(...)` inside `MeeTuneActivity.showAccountMenu()`.

### Skipped Issues (Out-of-Scope, By Design, Upstream Duplicate, or Device/Hardware Specific)
- **Hardware / Device-Specific / Insufficient Diagnostic**: `#364` (head-unit MCU hardware volume limitation on Allwinner unit), `#357` (Xiaomi HyperOS freeform window bug lacking local repro), `#431` (intermittent HyperOS mini-player flicker pending user logs), `#426` (non-actionable screenshot without repro steps).
- **By Design / External Service Policy**: `#408` (YouTube TV client API cannot fetch Inbox Notifications; requires Web sign-in by design), `#302` (SoundCloud API blocked pending written licensing agreement), `#113` (external Weblate crowdsourcing project).
- **Out-of-Scope Large Feature / Rewrite Proposals**: `#198` (iOS/Windows port), `#301` (multi-phase Smart Offline download scheduler architecture), `#307` (pitch-shifting speed/reverb effects outside parametric EQ scope), `#423` & `#407` (broad Shorts player rewrite / scroll refactor), `#432`, `#429`, `#430`, `#417`, `#416`, `#415`, `#411`, `#410`, `#403`, `#389`, `#366`, `#362`, `#356`, `#260`, `#52` (broad feature/redesign requests outside scope or superseded by parametric EQ & rollup roadmap).

## 4. Rust Performance Migration

### Integration Boundary & Build Pipeline
- Created Cargo workspace crate [`rust/meetube_dsp`](rust/meetube_dsp/Cargo.toml) (`crate-type = ["cdylib", "rlib"]`, `opt-level = 3`, thin LTO, symbol stripping, `jni = "0.21"`).
- Exposed a clean batch-processing JNI bridge (`com.newtube.mobile.dsp.MeetubeNative`, compiled into `libmeetube_dsp.so`):
  - **Audio/DSP paths**: operate over direct `ByteBuffer` slices (`GetDirectBufferAddress` zero-copy in Media3 ExoPlayer sinks) or reusable batch primitive buffers (`float[]` / `byte[]`) — zero per-sample JNI bridging.
  - **Gradle Integration** (`mobile/build.gradle`): added `BuildRustDspHostTask` (compiling host `.dll`/`.so` for JVM unit tests via `java.library.path`) and `BuildRustDspAndroidTask` (cross-compiling `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` via NDK clang with API 24 minimum and 16 KB ELF page alignment `-Wl,-z,max-page-size=16384` on NDK r27+ into `build/generated/rustJniLibs`).

### Migrated Genuine Hot Paths
1. **`MeeTuneSpatial` (`src/spatial.rs` + `src/hrtf_tables.rs`)**:
   - Migrated real-time stereo widening, Wide crossfeed delay line, 160-tap MIT KEMAR HRTF FIR convolution (`44.1 kHz` and `48 kHz` tables embedded natively), Cinema bass filter, 4-tap early reflections room, 5.1 Surround upmix, dynamic hold/release peak limiter, and soft clipper with pre-allocated scratch buffers.
   - Verified via `MeeTuneSpatialTest` against Rust DLL (pass).
2. **`KaraokeEngine` (`src/stft.rs`)**:
   - Migrated the `NFFT = 6144` mixed-radix-3 × radix-2 FFT and full 256-frame × 2-channel STFT analysis (`nativeKaraokeAnalyzeChunk`) and conjugate-symmetric ISTFT + Hann synthesis overlap-add (`nativeKaraokeSynthesizeChunk`) using `OnceLock` precomputed twiddle/window/norm tables.
   - Verified via `KaraokeEngineTest` & `MeeTuneKaraokeTest` against Rust DLL (pass).
3. **`MeeTuneBeats` (`src/beats.rs`)**:
   - Migrated sample-by-sample I16 downmixing/onset energy tracking (`nativeBeatsFeedI16Direct` directly over `TapSink` buffers) and the full autocorrelation tempo, parabolic refinement, phase scan, linear-regression beat fit, kick bar alignment, and beat power solver (`nativeBeatsAnalyze`).
   - Verified via `MeeTuneBeatsTest` against Rust DLL (pass).
4. **`HeadphonePicker` AutoEq Index (`src/autoeq.rs`)**:
   - Migrated `INDEX.md` (~9,000 markdown profile lines) parsing from Java `Pattern`/`Matcher` into zero-regex Rust byte scanning (`nativeAutoEqCreate`) plus native multi-word search filtering (`nativeAutoEqFilter`).
   - Verified via `AutoEqNativeTest` against Rust DLL (pass).

## 5. Full Parametric EQ Engine (Rust + UI)

_Pending implementation..._
