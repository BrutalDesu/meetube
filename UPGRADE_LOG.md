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

### Rust 64-Bit DSP Core ([`eq.rs`](rust/meetube_dsp/src/eq.rs))
- **Dynamic Bands & Filters**: Default 10 ISO bands (`31, 62, 125, 250, 500, 1k, 2k, 4k, 8k, 16k Hz`), dynamically add/remove up to 32 bands with individual per-band bypass.
- **RBJ Audio EQ Cookbook Biquads (`f64`)**: `Peaking` (Bell), `LowShelf`, `HighShelf`, `LowPass`, `HighPass`, and `Notch` implemented in Transposed Direct Form II with full 64-bit internal state and coefficients across `20–20,000 Hz`, `-15..+15 dB` gain, and `0.1..18.0` Q-factor.
- **Click-Free Parameter & Bypass Smoothing**: 10 ms time-constant parameter trajectory interpolation (`cur_log_freq`, `cur_gain_db`, `cur_q`, per-band wet, preamp linear gain, and global bypass wet/dry crossfade) evaluated every 16-sample sub-block so RBJ poles stay strictly inside the unit circle with zero zipper noise, clicks, or pops during live dragging.
- **Sample-Rate Agnostic & Defensive**: Supports arbitrary sample rates (44.1 kHz, 48 kHz, 96 kHz+) with Nyquist safety guards, NaN/Inf input scrubbing, subnormal flushing (`|z| < 1e-24 -> 0.0`), and unstable state reset recovery.
- **Headroom & Output Protection**:
  - Master Preamp (`-24.0 dB` to `+12.0 dB`) + **Auto-Preamp** toggle sampling peak composite positive boost across 128 log-spaced frequency points (`20 Hz–20 kHz`) to automatically attenuate headroom before filtering.
  - C1-continuous output soft-clipping limiter (`0.90 + 0.10 * tanh(10 * over)`) transparent below `0.90` and strictly bounded in `[-1.0, 1.0]` even under stacked `+15 dB` boosts.
- **EqualizerAPO `.txt` Engine**: Zero-regex Rust parser (`parse_apo_txt` / `nativeEqParseApo`) supporting `Preamp:`, `ON|OFF`, `PK/PEQ`, `LS/LSC`, `HS/HSC`, `LP/LPQ`, `HP/HPQ`, `NO/NOTCH` (with optional `Gain` on LP/HP/Notch), comments, malformed lines, plus canonical `export_apo_txt`.

### Pipeline & Studio UI Unification
- Replaced Android's device-dependent 5-band `android.media.audiofx.Equalizer` (`AudioEffects`) and 7-band fixed Java `MeeTuneEq` filters with unified Rust `ParametricEq.processor(Context)` and Rust-backed `HeadphoneEq.processor(Context)` inside `Media3PlayerInitializer.PrerollRenderersFactory.buildAudioSink()` (covering main playback and crossfade tail).
- Retained `LoudnessEnhancer` (>100% volume boost), Dolby Audio effect session broadcasts (`AudioEffects`), `MeeTuneEq` 10-band spectrum analyzer (`MeeTunePulse` glow), and Stereo Balance.
- Built custom [`ParametricEqGraphView`](mobile/src/stmobile/java/com/newtube/mobile/ui/settings/ParametricEqGraphView.java) (`20 Hz–20 kHz` log grid, real-time composite curve + active band contribution shading + Auto-Preamp hairline + draggable multi-band nodes + double-tap reset) and shared [`ParametricEqPanel`](mobile/src/stmobile/java/com/newtube/mobile/ui/settings/ParametricEqPanel.java) used in both [`EqualizerSheet`](mobile/src/stmobile/java/com/newtube/mobile/ui/settings/EqualizerSheet.java) and [`MeeTuneSettings`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MeeTuneSettings.java).
- Presets: Built-in (`Flat`, `Bass Boost`, `Vocal Clarity`, `Studio Monitor`, `V-Shape`), persistent custom preset Save/Rename/Delete CRUD, and EqualizerAPO `.txt` import (clipboard/editor) & export (copy, Downloads `.txt`, share sheet).
- Fixed Windows release build compatibility in [`mobile/build.gradle`](mobile/build.gradle) (`profgen.bat` selection on Windows).

### Step 4 Verification Results
- `cargo test`: **10/10 passed** (including RBJ center/shelf accuracy across 44.1/48/96 kHz, extreme sweep zero-NaN/Inf, stacked `+15 dB` soft-limiter bounds, click-free global bypass transition, Notch attenuation, and APO parser edge cases).
- `:mobile:testStmobileDebugUnitTest` (`ParametricEqTest`, `HeadphoneEqTest`, `MeeTuneSpatialTest`, `KaraokeEngineTest`, `MeeTuneKaraokeTest`, `MeeTuneBeatsTest`, `AutoEqNativeTest`, `ChannelAvatarsTest`, `MobileSearchSubmitTest`): **47/47 passed** with `MeetubeNative` loaded in both plain JUnit and isolated Robolectric sandboxes.
- `:mobile:lintStmobileDebug -PtranslationLint`: passed.
- `:mobile:assembleStmobileRelease` (including `lintVitalStmobileRelease`): passed across all split ABIs (`arm64-v8a`, `armeabi-v7a`, `x86`, `universal`).

## 6. Automated GitHub Actions CI & Release Workflow

- Created [`.github/workflows/build-release.yml`](.github/workflows/build-release.yml) (superseding the pre-Rust `release.yml`):
  - **Triggers**: `push` to `main` and `feat/**`, `pull_request` to `main`, version tags `v*`, and `workflow_dispatch` (with optional `publish_release` and `release_tag` inputs).
  - **Environment & Toolchains**: Recursive submodule checkout (`BrutalDesu/MediaServiceCore` included), Temurin JDK 21 with Gradle cache, Android SDK (`compileSdk 37`, `build-tools 36.0.0`, NDK `28.0.13004108`, `cmdline-tools;latest` with non-interactive license acceptance), and `dtolnay/rust-toolchain@stable` with all 4 Android targets (`aarch64-linux-android`, `armv7-linux-androideabi`, `i686-linux-android`, `x86_64-linux-android`) + `Swatinem/rust-cache@v2`.
  - **Checks**: Runs `cargo test --locked --manifest-path rust/meetube_dsp/Cargo.toml`, `:mobile:buildRustDspAndroid`, `:mobile:lintStmobileDebug -PtranslationLint`, `:common:testDebugUnitTest`, `:youtubeapi:testDebugUnitTest` (`WebSessionTest`, `JsonPath*`), and `:mobile:testStmobileDebugUnitTest` Rust DSP/EQ/issue suites.
  - **Artifacts & Release Publishing**: Builds `:mobile:assembleStmobileRelease` and `:mobile:assembleStmobileDebug` (signed when `SIGNING_KEY` / keystore secrets are provided, clean unsigned fallback on forks), uploads split + universal APKs as workflow artifacts, generates `meetube.json` via `tools/update_manifest.py` when tag matches, and publishes idempotently via `gh release create` / `gh release upload` on `v*` tags or `workflow_dispatch` with `publish_release=true`.

## 7. Final Verification Summary

- `cargo test --locked --manifest-path rust/meetube_dsp/Cargo.toml`: **10 passed, 0 failed, 0 ignored** (RBJ center/shelf accuracy at 44.1/48/96 kHz, notch attenuation & bypass crossfade, extreme Q/gain/parameter sweep stability, stacked `+15 dB` soft limiter bounds `[-1.0, 1.0]`, EqualizerAPO `.txt` parser valid/malformed inputs, HRTF spatial non-clipping, `NFFT=6144` STFT/ISTFT, 128 BPM beat tracker, AutoEq index parser).
- `:common:testDebugUnitTest`: **46 suites, 340 tests passed, 0 failed, 0 skipped**.
- `:youtubeapi:testDebugUnitTest --tests "*WebSessionTest*" --tests "*JsonPath*"`: **3 suites, 21 tests total (20 passed, 0 failed, 1 pre-existing skipped)** *(full unfiltered `:youtubeapi:testDebugUnitTest` fails on pre-existing upstream `AuthApiTest` under Robolectric on Windows)*.
- `:mobile:testStmobileDebugUnitTest` (filtered to DSP, EQ, and resolved-issue suites: `ParametricEqTest`, `HeadphoneEqTest`, `MeeTuneSpatialTest`, `KaraokeEngineTest`, `MeeTuneKaraokeTest`, `MeeTuneBeatsTest`, `AutoEqNativeTest`, `ChannelAvatarsTest`, `MobileSearchSubmitTest`): **9 suites, 47 tests passed, 0 failed, 0 skipped** *(unfiltered `:mobile:testStmobileDebugUnitTest` has 51/965 pre-existing upstream failures unrelated to this branch)*.
- `:mobile:lintStmobileDebug -PtranslationLint` and `:mobile:assembleStmobileRelease` (`lintVitalStmobileRelease`): **passed** with split/universal APKs bundling `libmeetube_dsp.so` (`arm64-v8a`, `armeabi-v7a`, `x86`, `universal`). *(Full unbaselined `:mobile:lintStmobileDebug` reports 2,222 pre-existing upstream errors outside modified files.)*
- `.github/workflows/build-release.yml` YAML syntax validated via Python `yaml.safe_load`.

## 8. On-Device Hardware Verification & CI Fixes

- **Target Device**: Android 16 tablet (`OPD2203` / `OP59BCL1`, `arm64-v8a` primary ABI, Android API 36 / 16 KB page-size runtime) via ADB (`W8J7XOX8YH9PLZFE`).
- **Package Install**: Installed `mobile/build/outputs/apk/stmobile/debug/mobile-stmobile-arm64-v8a-debug.apk` (`versionName=3.7.0 Fuego`, `versionCode=30700`, `primaryCpuAbi=arm64-v8a`, debuggable `io.yash.meetube.debug` alongside pre-existing upstream `io.yash.meetube` per `mobile/build.gradle`'s keystoreless `.debug` suffix rule).
- **Native Library & Audio Pipeline**:
  - Verified `/proc/<pid>/maps` via `run-as io.yash.meetube.debug` confirming `/data/app/.../lib/arm64/libmeetube_dsp.so` mapped cleanly into memory with zero `UnsatisfiedLinkError`, zero `dlopen` errors, and zero 16 KB alignment warnings.
  - Verified live 48 kHz `AUDIO_FORMAT_PCM_FLOAT` `AudioTrack` output (`Standby: no`, 0 underruns) across both `MobilePlaybackActivity` video playback and `MeeTuneActivity` music playback.
  - Verified live UI & JNI flows across `EqualizerSheet` (enable EQ, `Bass Boost` `-6.5 dB` Auto-preamp curve & sliders), `HeadphonePicker` (`AutoEq` zero-regex Rust filter on `"Sony XM5"`), `MobileSearchActivity`, `MeeTuneActivity`, and `MeeTuneSettings` (`MeeTune Equalizer`, `Spatial sound: Wide`, `Library on this phone -> Excluded Phone music folders`) with zero app crashes, ANRs, or audio exceptions.
- **CI & Submodule Fix**:
  - Confirmed `.gitmodules` + `BrutalDesu/MediaServiceCore` (`ac9a8341`, public repo) check out cleanly in GitHub Actions (`actions/checkout@v4` with `submodules: recursive`).
  - Fixed `android-actions/setup-android@v3` failure from run `47623192685` (`Warning: Failed to find package 'tools'`) by setting explicit `packages: platform-tools` and dynamically locating `sdkmanager` under `cmdline-tools` with `PIPESTATUS` SIGPIPE safety in [`.github/workflows/build-release.yml`](.github/workflows/build-release.yml).


