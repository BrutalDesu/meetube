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

## 9. TuneDAC Rebrand & Custom "DAC Dial Play" Adaptive Icon

- **Application ID & Side-by-Side Coexistence**:
  - Updated `stmobile` `applicationId` to `"io.brutal.tunedac"` in [`mobile/build.gradle`](mobile/build.gradle) (with `-PsideBySide` opt-in for `.debug` suffix so both Debug and Release TuneDAC builds install as `io.brutal.tunedac` alongside upstream `io.yash.meetube`).
  - Updated APK output naming to `TuneDAC_${versionName}_${nameTag}${abiTag}.apk` in [`mobile/build.gradle`](mobile/build.gradle), [`tools/update_manifest.py`](tools/update_manifest.py), [`tools/telegram_beta.py`](tools/telegram_beta.py), and [`.github/workflows/build-release.yml`](.github/workflows/build-release.yml).
  - Replaced hardcoded `io.yash.meetube` broadcast/shortcut action strings in `AppShortcuts.java`, `MeeTuneWidget.java`, and `NowPlayingWidget.java` with `BuildConfig.APPLICATION_ID` and verified merged manifest provider authorities (`io.brutal.tunedac.carart`, `io.brutal.tunedac.androidx-startup`, `io.brutal.tunedac.update_provider`).
  - Kept internal Java/Kotlin namespaces (`com.newtube.*`, `com.liskovsoft.*`, `io.yash.meetube.discord.Presence`) unchanged for clean future upstream merges.
- **Custom Vector Adaptive Icon ("DAC Dial Play")**:
  - Designed `108dp x 108dp` adaptive vector layers strictly inside the `66dp x 66dp` (`[21..87]`) safe zone: matte charcoal `#0E0E12` rotary bezel background (`ic_launcher_background.xml`), brushed gunmetal dial ring with Hi-Res gold `#F5B841` arc + crimson `#FF2A3C` -> `#F5B841` rounded Play triangle + EQ wave foreground (`ic_launcher_foreground.xml`), and flat Material You monochrome layer (`ic_launcher_monochrome.xml`).
  - Wired `<foreground>`, `<background>`, and `<monochrome>` in both `mipmap-anydpi-v26/ic_launcher.xml` and `ic_launcher_round.xml`, updated `app_icon*.xml`, removed conflicting legacy launcher assets, and generated pre-API 26 fallback density PNGs (`mdpi`..`xxxhdpi`) and `drawable-nodpi/ic_meetube_mark_default.png`.

## 10. Hi-Res Audio Pipeline & USB DAC Control

- **32-bit Float PCM DSP Pipeline**:
  - Added [`AudioPreferences.isFloatOutputEnabled`](mobile/src/stmobile/java/com/newtube/mobile/player/AudioPreferences.java) (default `true`) and wired `DefaultAudioSink.Builder.setEnableFloatOutput(...)` in [`Media3PlayerInitializer.java`](mobile/src/stmobile/java/com/newtube/mobile/player/Media3PlayerInitializer.java) so decoded Hi-Res streams remain in 32-bit float through Media3's `AudioProcessor` chain into the 64-bit Rust DSP engine (`44.1 / 48 / 88.2 / 96 / 192 kHz` verified in `ParametricEqTest`).
- **External USB DAC Modes (`API 34+`)**:
  - Upgraded [`MeeTuneBitPerfect.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MeeTuneBitPerfect.java) with USB DAC device inspection (`connectedUsbDacSummary`), **Preferred USB DAC mixer** (`MIXER_BEHAVIOR_DEFAULT` at best matching DAC rate with Rust DSP active), and **USB Bit-Perfect mode** (`MIXER_BEHAVIOR_BIT_PERFECT` with an explicit confirmation warning dialog and full bypass across `HeadphoneEq`/`ParametricEq`, `MeeTuneEq`, `MeeTuneSpatial`, `MeeTuneKaraoke`, `BassSwap`, and `AudioEffects` loudness boost).
  - Lazily initialized `AudioAttributes` in `MeeTuneBitPerfect.mediaAttributes()` so pure-JVM unit tests (`MeeTuneSpatialTest`) do not invoke unmocked Android builders during `<clinit>`.
- **Live Audio Path Telemetry & Settings UI**:
  - Added [`AudioPathMonitor.java`](mobile/src/stmobile/java/com/newtube/mobile/player/AudioPathMonitor.java) fed by `Media3PlayerController.onAudioInputFormatChanged`, `MeeTuneBitPerfect.wrap(...)`, and external addon stream hints, displayed live on the `peq_audio_path_badge` pill in [`ParametricEqPanel.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/settings/ParametricEqPanel.java).
  - Exposed Hi-Res Float PCM, External USB DAC status, Preferred USB DAC mixer, and USB Bit-Perfect mode inside both [`PlayerPages.audio`](mobile/src/stmobile/java/com/newtube/mobile/ui/settings/PlayerPages.java) and [`MeeTuneSettings.sound`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MeeTuneSettings.java).

## 11. Modular External Hi-Res Music Addon Framework

- **Provider & Registry Architecture (`com.newtube.mobile.addons`)**:
  - Added `AddonModels`, `AddonManifest`, `MusicAddonProvider`, `OpenSubsonicAddonProvider` (salted MD5 `t=md5(secret+salt)` authentication, `ping.view`, `search3.view`, `getAlbum.view`, `getPlaylist.view`, `getSong.view`, raw `stream.view?format=raw`), `RestJsonAddonProvider` (configurable endpoint templates & Bearer/custom header injection), and persistent `AddonRegistry` (`files/tunedac_addons.json`, enable/disable, priority ordering, URL/JSON installation).
- **Direct Media3 Playback & MeeTune Integration**:
  - Routed `addon://` URIs in `MeeTune.offline(...)`, `Media3PlayerController.openUrlList(...)` (`openMediaSourceOffMain` off-main resolution), and `Media3SourceFactory.fromAddonUri(...)` with per-stream HTTP headers, `AudioPathMonitor.setAddonStreamHint(...)`, and `MeeTuneAdapter` `meetune_quality_badge` rendering (e.g., `FLAC 24-bit/88.2 kHz`).
  - Integrated a dynamic **Search Source Switcher** (`YouTube` | `Local` | enabled addons + `MeeTuneLocal.search`) into [`MeeTuneActivity.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MeeTuneActivity.java) and a full Add-on Manager UI ([`AddonSettingsUi.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/AddonSettingsUi.java)) inside MeeTune Settings -> Add-ons.

## 12. Post-Final-Edit Test & TuneDAC Hardware Verification

- **Rust & JVM Test Suites**:
  - `cargo test --locked --manifest-path rust/meetube_dsp/Cargo.toml`: **10 passed, 0 failed**.
  - `:common:testDebugUnitTest`: **46 suites, 340 tests passed, 0 skipped, 0 failed**.
  - `:youtubeapi:testDebugUnitTest` (`WebSessionTest` 8/8, `JsonPathTreeReuseTest` 7/7, `JsonPathAdapterEquivalenceTest` 5 passed / 1 upstream `@Ignore` skipped): **20 passed, 1 skipped, 0 failed**.
  - `:mobile:testStmobileDebugUnitTest` (targeted suites): **6 suites, 22 tests passed, 0 skipped, 0 failed** (`AddonArchitectureTest` 5, `ParametricEqTest` 6 including `44.1..192 kHz` float PCM & badge formatting, `MeeTuneSpatialTest` 7, `HeadphoneEqTest` 2, `AutoEqNativeTest` 1, `MusicLinkTest` 1).
  - `:mobile:lintStmobileDebug -PtranslationLint` & `:mobile:assembleStmobileDebug`: **passed**; `.github/workflows/build-release.yml` YAML validated via `yaml.safe_load`.
- **Live Tablet Verification (`W8J7XOX8YH9PLZFE`, OnePlus Pad `OPD2203`, `arm64-v8a`, Android 16)**:
  - Installed `mobile-stmobile-arm64-v8a-debug.apk` cleanly as `io.brutal.tunedac` (`versionCode=30700`, `versionName=3.7.0 Fuego`) side-by-side next to `io.yash.meetube`; verified merged `io.brutal.tunedac.*` `ContentProvider` authorities.
  - Verified `/proc/<pid>/maps` (`PID 3927` & playback `PID 7478`) loaded `libmeetube_dsp.so` (`r--p`, `r-xp`, `rw-p`) cleanly with zero `UnsatisfiedLinkError`, zero `dlopen` errors, zero 16 KB page-size warnings, zero `FATAL EXCEPTION`, and active `48000 Hz` `AUDIO_FORMAT_PCM_FLOAT` output in `AudioFlinger`.
  - Exercised Equalizer live audio path badge (`Opus • 48 kHz • 16-bit → Rust DSP`, `64-bit Float → Rust DSP (Standby)`, `Bass Boost • Auto-preamp -6.5 dB`), `Audio preferences` Hi-Res & USB DAC settings, `MeeTune settings` -> `Sound and playback` + `Bit-perfect USB DAC` warning dialog, `Add-ons` OpenSubsonic persistence (`tunedac_addons.json`) -> dynamic Search Source Switcher (`YouTube | Local | DemoFLAC`), and fixed `MeeTuneActivity.render` so Settings screens never display the Search empty overlay.

## 13. UI/DSP Performance Optimization, Cargo Release Tuning & R8 Full Mode

### 1. Performance Mode (Solid UI) & Cold-Start Lazy Initialization (`39876b99`)
- Added [`PerformanceMode.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/common/PerformanceMode.java) (`performance_mode_solid_ui`, default `true` ON) with switches exposed in **General → Performance**, **Customization → Effects and feedback**, and **MeeTune Settings → Customize**.
- When enabled, bypasses GPU `RenderEffect` blurs, `RuntimeShader` / `RenderNode` passes, `PixelCopy` + `HandlerThread` sheet backdrops, 128×128 grain/noise bitmaps, `BlurMaskFilter` halos, ambient background/playlist/nav/cover glows, frost transitions, and pulsing `ColorMatrixColorFilter` passes across `Glass`, `GlassSource`, `GlassView`, `GlassDrawable`, `SheetGlass`, `FocusTimer`, `Motion`, `FrostTransition`, `AmbientGlow`, `PlaylistBackdrop`, `NavBloom`, `CoverGlow`, `RgbGlow`, `VideoCardAdapter`, `MeeTuneActivity`, and `MeeTunePlayerSkin`, substituting lightweight flat translucent dark surfaces.
- Cold-start optimization in [`MobileMainApplication.java`](mobile/src/stmobile/java/com/newtube/mobile/MobileMainApplication.java) and [`GreetingOverlay.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/browse/GreetingOverlay.java): initializes `PerformanceMode` & `DspLifecycle` early, defers `DiagnosticLog.start`, `UpdateNotifyWorker.schedule`, and `NewUploadsWorker.schedule` past first frame (`4_000 ms`) onto daemon threads, and lazily inflates `item_mobile_greet_stats`, `item_mobile_greet_focus`, and greeting options on first `show()`. Confirmed upstream optional components (`GamesPage` `ViewStub`, `AskSheet` lazy OkHttp, widget `hasWidgets()` guards) preserved intact.

### 2. Native Rust 10-Band Spectrum Analyzer, Idle DSP Gating & Clean Signal Path (`9d08b44e`)
- Added [`spectrum.rs`](rust/meetube_dsp/src/spectrum.rs): zero-allocation 10-band 64-bit RBJ constant-0dB-peak bandpass spectrum analyzer (`60 Hz..10 kHz`) replacing the per-buffer Java biquad loops and per-frame heap allocations in [`MeeTuneEq.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MeeTuneEq.java), bridged via zero-allocation direct `ByteBuffer` and reusable scratch-buffer batch JNI (`nativeSpectrumProcessDirect`, `nativeSpectrumProcessBytes` writing into a single 10-float `mSpectrumOut`).
- Added strict idle DSP gating across [`DspLifecycle.java`](mobile/src/stmobile/java/com/newtube/mobile/dsp/DspLifecycle.java), [`MeeTuneEq.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MeeTuneEq.java), [`MeeTunePulse.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTunePulse.java), [`MeeTunePlayerSkin.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTunePlayerSkin.java), [`MeeTuneBeats.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTuneBeats.java), [`MeeTuneCrossfade.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTuneCrossfade.java), `beats.rs`, and `spectrum.rs`: tracks `ActivityLifecycleCallbacks` (`onActivityStarted`/`onActivityStopped`), `ACTION_SCREEN_OFF`/`ACTION_SCREEN_ON`, `PowerManager.isInteractive()`, and visualizer visibility so spectrum analysis and Automix beat probing execute zero CPU work when backgrounded, screen-off, or hidden.
- Updated [`AudioEffects.java`](mobile/src/stmobile/java/com/newtube/mobile/player/AudioEffects.java), [`ParametricEq.java`](mobile/src/stmobile/java/com/newtube/mobile/player/ParametricEq.java), and [`HeadphoneEq.java`](mobile/src/stmobile/java/com/newtube/mobile/player/HeadphoneEq.java) so enabling either 64-bit Rust EQ pipeline (`AudioEffects.isRustEqActive`) automatically detaches/releases Android `LoudnessEnhancer` (including crossfade tail enhancers) and sends `ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION` / skips Dolby broadcast session hooks, restoring them dynamically when bypassed.

### 3. Cargo Release Tuning & R8 Full Mode (`005381b2`)
- Tuned [`rust/meetube_dsp/Cargo.toml`](rust/meetube_dsp/Cargo.toml) `[profile.release]` (`opt-level = 3`, `lto = "fat"`, `codegen-units = 1`, `panic = "abort"`, `strip = true`) while preserving Android 15/16 **16 KB (`0x4000`)** ELF `PT_LOAD` page alignment (`-Wl,-z,max-page-size=16384`) for `arm64-v8a` and `x86_64`.
- Enabled R8 (`minifyEnabled true`, `shrinkResources true`, `proguard-android-optimize.txt`, `android.enableR8.fullMode=true`) in [`mobile/build.gradle`](mobile/build.gradle) and [`gradle.properties`](gradle.properties), updated `benchmark` (`shrinkResources false`) and `registerEmbeddedArtProfile` (`minify${cap}WithR8` for `release`), and added complete [`mobile/proguard-rules.pro`](mobile/proguard-rules.pro) `-keep` rules for `MeetubeNative`, `DspLifecycle`, Media3 custom `AudioProcessor` stages, `com.newtube.mobile.addons.**`, `MediaServiceCore` / `@JsonPath` / `@SerializedName` / `@JavascriptInterface`, `J2V8`, and `sabr-media3` protobuf models.

### 4. Before vs. After Binary Metrics
- **`libmeetube_dsp.so` (`[profile.release]` thin-LTO baseline → `lto = "fat"` + `strip = true` + new `spectrum.rs` + 9 JNI symbols)**:
  - `arm64-v8a`: `572,352` → `583,520` bytes (`PT_LOAD` alignment `0x4000` verified)
  - `armeabi-v7a`: `422,364` → `429,724` bytes (`PT_LOAD` alignment `0x1000`)
  - `x86`: `614,500` → `627,360` bytes (`PT_LOAD` alignment `0x1000`)
  - `x86_64`: `627,608` → `638,600` bytes (`PT_LOAD` alignment `0x4000` verified)
- **Release APKs (`mobile-stmobile-*-release-unsigned.apk` / `TuneDAC_3.7.0_*.apk`, R8 Full Mode + `shrinkResources true`)**:
  - `arm64-v8a`: `36,856,523` bytes (`35.15 MB`) → **`26,865,970` bytes (`25.62 MB`)** (`-9.99 MB` / `-27.1%`)
  - `armeabi-v7a`: `34,805,103` bytes (`33.19 MB`) → **`24,812,986` bytes (`23.66 MB`)** (`-9.99 MB` / `-28.7%`)
  - `universal`: `49,323,745` bytes (`47.04 MB`) → **`39,337,152` bytes (`37.51 MB`)** (`-9.99 MB` / `-20.2%`)
  - `x86`: `37,306,111` bytes (`35.58 MB`) → **`27,315,390` bytes (`26.05 MB`)** (`-9.99 MB` / `-26.8%`)

### 5. Final Verification Results (Post-Final Code Edit)
- `cargo test --locked --manifest-path rust/meetube_dsp/Cargo.toml`: **12 passed, 0 failed, 0 ignored** (including new `spectrum_silent_input_is_zero_and_sine_sweep_peaks_expected_bands` and `spectrum_and_beats_idle_gating_short_circuits_completely`).
- `:common:testDebugUnitTest`: **46 suites, 340 tests passed, 0 skipped, 0 failed**.
- `:youtubeapi:testDebugUnitTest --tests "*WebSessionTest*" --tests "*JsonPath*"`: **3 suites, 21 tests total (20 passed, 1 pre-existing `@Ignore` skipped, 0 failed)**.
- `:mobile:testStmobileDebugUnitTest` (13 targeted suites: `ParametricEqTest`, `HeadphoneEqTest`, `MeeTuneSpectrumIdleTest`, `AudioEffectsBypassTest`, `MeeTuneBeatsTest`, `MeeTuneSpatialTest`, `KaraokeEngineTest`, `MeeTuneKaraokeTest`, `AutoEqNativeTest`, `AddonArchitectureTest`, `ChannelAvatarsTest`, `MobileSearchSubmitTest`, `MusicLinkTest`): **13 suites, 59 tests passed, 0 skipped, 0 failed**.
- `:mobile:lintStmobileDebug -PtranslationLint`, `:mobile:assembleStmobileDebug`, and `:mobile:assembleStmobileRelease`: **passed** (with DEX verification confirming `MeetubeNative`, JNI entrypoints, `DspLifecycle`, `ParametricEq`, and addon providers intact in R8 Release output).
- **Live Tablet Verification (`W8J7XOX8YH9PLZFE`, `OPD2203`, `arm64-v8a`, Android 16)**:
  - Installed `mobile-stmobile-arm64-v8a-debug.apk` as `io.brutal.tunedac`; verified cold start, lazy `GreetingOverlay` inflation in `dumpsys activity top`, `Performance Mode (Solid UI & Reduce Blurs)` switch checked `true` by default in `General → Performance`, live video playback with `AUDIO_FORMAT_PCM_FLOAT` (`48000 Hz`) in `AudioFlinger`, `MeeTuneActivity` navigation, `/proc/<pid>/maps` (`PID 17036` & `PID 19621`) confirming `/data/app/.../lib/arm64/libmeetube_dsp.so` loaded cleanly with zero `FATAL EXCEPTION`, `UnsatisfiedLinkError`, `dlopen`, or 16 KB alignment warnings, and background Home transition (`input keyevent 3`).

## 14. Dual-Deck Rust Audio Engine, Beatmatched DJ Auto-Mix, Audiophile DSP, Media3 1.11.1 & Offline Addon Cache

### 1. Manual Blur & UI Controls Restored (`0b383e84`)
- Removed the temporary Performance Mode toggle so all upstream manual UI/blur controls remain under explicit user control (`MeeTunePlayerSkin`, `MeeTuneSettings`, appearance sheets), while retaining native Rust spectrum analysis (`spectrum.rs`) and idle DSP gating (`DspLifecycle`).

### 2. Real Dual-Deck Rust Audio Engine (`AAudio` Float32 + `Symphonia`) (`b91d34c6`)
- Expanded `rust/meetube_dsp` (`libmeetube_dsp.so`) into a real-time dual-deck native playback engine (`engine.rs`, `DualDeckEngine`, `EngineCore`):
  - **Native `AAudio` Output (`aaudio.rs`)**: Dynamic `dlopen("libaaudio.so")` FFI driving `AAUDIO_FORMAT_PCM_FLOAT` with low-latency performance mode and automatic stream recovery across headphone/USB DAC hotplug disconnects (`AAUDIO_ERROR_DISCONNECTED`).
  - **Lock-Free SPSC Ring Buffers & Fractional Varispeed Resampling (`ringbuf.rs`)**: Zero-heap-allocation real-time audio callback (`render_block_f32_internal`) mixing `DeckA` and `DeckB` in `f64`.
  - **Pure Rust Decoder & DASH Feeder (`symphonia_decoder.rs`)**: Native `symphonia` (`0.5.4`) decoding for local files (`local:`) and external HTTP/offline `addon://` Hi-Res streams (`FLAC`, `WAV`, `MP3`, `Ogg/Vorbis`, `ALAC/AAC`), plus YouTube DASH float-PCM feeding via [`RustFeederAudioSink.java`](mobile/src/stmobile/java/com/newtube/mobile/player/RustFeederAudioSink.java) bridged through [`RustAudioEngine.java`](mobile/src/stmobile/java/com/newtube/mobile/dsp/RustAudioEngine.java).
  - **Pipeline Integration**: Wired `MeeTune.rustAudioEngine` (default `true`), `MeeTuneSettings` toggle (`Rust Native Audio Engine (AAudio)`), `AudioPathMonitor` (`Rust Engine • AAudio Float`), `Media3PlayerInitializer`, `Media3PlayerController`, `MobilePlaybackService`, `MeeTuneEq`, `MeeTuneSpatial`, `HeadphoneEq`, and `AudioEffects` (preserving API 34+ USB Bit-Perfect `AudioTrack` fallback and synced Media3 video playback).

### 3. Beatmatched DJ Auto-Mix Mode & Standby Pre-Buffering (`115a82d9`)
- Added [`automix.rs`](rust/meetube_dsp/src/automix.rs) implementing a 64-bit 4th-order Linkwitz-Riley 3-band DJ isolator (`ThreeBandCrossover`, `250 Hz` / `3500 Hz`), beat-grid tempo matching (`plan_beatmatch`, ±8% pitch-safe varispeed cap, automatic fallback to `SmoothCrossfade` on incompatible tempos), bar-boundary bass swap (`MixProgress`), and leading/trailing dead-silence trimming.
- Updated `MeeTune` (`MIX_MODE_GAPLESS = 0`, `MIX_MODE_SMOOTH = 1`, `MIX_MODE_SMART_DJ = 2`, `mixWindowSeconds` `4..16` s), [`MeeTuneSettings.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MeeTuneSettings.java) (Mix Mode chooser dialog, 4–16 s Mix window slider, `Mix Next` trigger), [`meetune_player.xml`](mobile/src/stmobile/res/layout/meetune_player.xml) (`meetune_player_automix_bar`, `meetune_player_automix_badge`, `meetune_player_mix_next`), [`MeeTunePlayerSkin.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTunePlayerSkin.java), [`MeeTuneCrossfade.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTuneCrossfade.java) (standby deck ~20s pre-buffering and Rust handoff adoption), and `Media3PlayerController` (`adoptRustStandbyHandoff`).

### 4. Audiophile Rust DSP Stages & Per-Device Auto-Profiles (`46c0e3d2`)
- Extended the `f64` master DSP chain inside `MasterDspState`:
  1. **Headphone EQ (AutoEq)** (`eq.rs`, `step_frame` / `process_sample_f64_raw`).
  2. **User 10-Band Parametric EQ** (`eq.rs`).
  3. **BS2B Headphone Crossfeed (`bs2b.rs`)**: `Off`, `Chu Moy` (`700 Hz`, `4.5 dB`), and `Jan Meier` (`650 Hz`, `9.5 dB`) bilinear filters with unity mono DC sum.
  4. **Partitioned Uniform Overlap-Save `.wav` IR Convolver (`convolver.rs`)**: Pre-allocated frequency delay lines supporting zero-alloc real-time convolution (`load_wav_bytes`, wet/dry mix, `clear_ir`).
  5. **MIT KEMAR HRTF Spatializer** (`spatial.rs`, `process_stereo_f64`).
  6. **ITU-R BS.1770 K-Weighted LUFS + True-Peak Normalizer (`lufs.rs`)**: `-70 dBFS` silence gating and `-1.0 dBTP` ceiling before soft limiter (`-14 / -16 / -18 LUFS` selectable targets).
- Added [`DeviceAudioProfileManager.java`](mobile/src/stmobile/java/com/newtube/mobile/dsp/DeviceAudioProfileManager.java) (`AudioDeviceCallback` routing optimal sample rates to USB DAC / Wired / Bluetooth / Built-in Speaker and auto-saving/restoring full PEQ, AutoEq, Spatial, BS2B, LUFS, and IR snapshots per device), wired in [`MobileMainApplication.java`](mobile/src/stmobile/java/com/newtube/mobile/MobileMainApplication.java) and [`MeeTuneSettings.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MeeTuneSettings.java).

### 5. Media3 `1.11.1` Upgrade, 4K/8K Video Tuning & Stats HUD (`3e8765d3`)
- Upgraded `ext.media3Version` to **`1.11.1`** across root, `mobile`, `doubletapplayerview-media3`, and `sabr-media3` (zero submodule edits), updating `SabrMediaSource.java` (`DummyTrackOutput` -> `DiscardingTrackOutput`), `RustFeederAudioSink.java` & `MeeTuneBitPerfect.java` (`ForwardingAudioSink.configure(AudioSinkConfig)`), and `Media3PreloadSampleHandoffTest.java` (`TrackSelector.init` lambda & `BaseMediaSource.prepareSource(caller, PlayerId, BandwidthMeter)`).
- Tuned [`Media3PlayerInitializer.java`](mobile/src/stmobile/java/com/newtube/mobile/player/Media3PlayerInitializer.java) (hardware-first `MediaCodecSelector` with `VideoCapabilities` check + manual 8K override preserved, `forceEnableMediaCodecAsynchronousQueueing()`, bumped `HIGH` 90 s / 256 MB and `HIGHEST` 320 MB buffer headroom).
- Tuned [`MobilePlaybackActivity.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MobilePlaybackActivity.java) (`SurfaceView` default video surface with `TextureView` fallback toggle in `PlayerPages`, `mPlayer.setScrubbingModeEnabled(true/false)` during scrub drags) and [`Media3DebugInfoManager.java`](mobile/src/stmobile/java/com/newtube/mobile/player/Media3DebugInfoManager.java) (`engine: Media3 1.11.1`, `decoder: [HW]/[SW]`, `surface`, `audio path`, `dropped/rendered`).

### 6. Native `lofty` Scanner, `LRCLIB` External Sync Lyrics & Offline Addon Cache (`f891e964`)
- Created [`scanner.rs`](rust/meetube_dsp/src/scanner.rs) (`lofty 0.26.0` recursive folder scan, single-file inspection, embedded lyrics & artwork extraction, JSON serializer) exported via JNI (`nativeScanLibraryFolder`, `nativeInspectAudioFile`, `nativeExtractAudioArtwork`) into [`MeeTuneLocal.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MeeTuneLocal.java).
- Upgraded [`Lyrics.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/Lyrics.java) (`public final class Lyrics`, exact `lrclib.net/api/get` lookup before `/api/search`, `fetchRawLrcForMetadata`, `fetchExternal` / `findExternalSync` supporting embedded `lofty` tags + cached `.lrc` + `LRCLIB` for `local:` and `addon://` tracks).
- Created [`AddonOfflineCache.java`](mobile/src/stmobile/java/com/newtube/mobile/addons/AddonOfflineCache.java) for persistent offline `addon://` Hi-Res tracks + `.json` metadata + cached `.lrc` lyrics, checked first in `AddonRegistry.resolveTrackStream(...)` and exposed in `MeeTuneSongMenu` (offline track & album downloads) and `AddonSettingsUi`.

### 7. Final Build, Native ELF 16 KB, Test & Tablet Verification (`38dd83c2`)
- **Binary Artifacts & 16 KB ELF `PT_LOAD` Alignment** (`llvm-readelf -l`, NDK `28.0.13004108`, `[profile.release]` `opt-level=3`, `lto="fat"`, `codegen-units=1`, `panic="abort"`, `strip=true`, `symphonia` + `lofty` + `rustfft` + `aaudio`):
  - `libmeetube_dsp.so`: `arm64-v8a` `3,058,632` B (`0x4000`), `x86_64` `4,317,576` B (`0x4000`), `armeabi-v7a` `2,169,008` B (`0x1000`), `x86` `3,560,296` B (`0x1000`).
  - Release APKs (R8 Full Mode + `shrinkResources true`): `TuneDAC_3.7.0_arm64-v8a.apk` `28,038,101` B (`26.74 MB`), `TuneDAC_3.7.0_armeabi-v7a.apk` `25,805,249` B, `TuneDAC_3.7.0_x86.apk` `28,569,405` B, `TuneDAC_3.7.0_universal.apk` `41,505,627` B.
- **Test & Lint Suites (Post-Final Code Edit)**:
  - `cargo test --locked --manifest-path rust/meetube_dsp/Cargo.toml`: **18 passed, 0 failed, 0 ignored**, zero compiler warnings (added `dual_deck_engine_mixes_and_completes_smooth_handoff`, `automix_crossover_unity_and_beatmatch_planning`, `lufs_normalizer_attenuates_hot_signal_and_gates_silence`, `bs2b_crossfeed_is_passive_at_dc_and_shapes_stereo`, `ir_convolver_loads_wav_respects_wet_mix_and_clear`, `scanner_reads_wav_properties_and_scans_folder_cleanly`).
  - `:common:testDebugUnitTest`: **46 suites, 340 tests passed, 0 failed, 0 skipped**.
  - `:youtubeapi:testDebugUnitTest --tests "*WebSessionTest*" --tests "*JsonPath*"`: **3 suites, 21 tests total (20 passed, 0 failed, 1 pre-existing skipped)**.
  - `:mobile:testStmobileDebugUnitTest` (16 targeted suites including new `AddonOfflineCacheTest` and `TuneDacMixAndDspTest`, plus updated `Media3PreloadSampleHandoffTest`): **16 suites, 65 tests passed, 0 failed, 0 skipped**.
  - `:mobile:lintStmobileDebug -PtranslationLint`, `:mobile:assembleStmobileDebug`, and `:mobile:assembleStmobileRelease`: **all passed**.
- **Live Tablet Verification (`W8J7XOX8YH9PLZFE`, OnePlus Pad `OPD2203`, `arm64-v8a`, Android 16)**:
  - Installed `mobile-stmobile-arm64-v8a-debug.apk` as `io.brutal.tunedac` (`PID 22179`); verified `/proc/22179/maps` loaded `/data/app/.../lib/arm64/libmeetube_dsp.so` alongside `/system/lib64/libaaudio.so`, `libaaudio_internal.so`, and `aaudio-aidl-cpp.so`.
  - Verified live Stats for Nerds video HUD (`engine: Media3 1.11.1`, `decoder: [HW] c2.mtk.vp9.decoder`, `surface: SurfaceView (HW Overlay)`, `audio path: Opus • 48 kHz • 16-bit → Rust DSP`, `dropped/rendered: 1/2427`).
  - Verified MeeTune live playback via `AudioFlinger` FastMixer (`Type=F2`, `Client=22179/10303`, `Format=00000005 AUDIO_FORMAT_PCM_FLOAT`, `SRate=48000`, `5.33 ms` mixPeriod) and `MeeTune Equalizer` badge (`OPUS • 48 kHz • 32-bit → Rust Engine • AAudio Float`), `Sound and playback` UI (all new toggles visible), switched `Mix mode` -> `Smart DJ Mix` (`8 s`), verified `Mix Next` and end-of-track automatic Smart DJ Mix transitions (`Cry For Me` -> `Run Free` -> `UNETHICAL`), with zero `FATAL EXCEPTION`, `AndroidRuntime`, `UnsatisfiedLinkError`, or `dlopen` errors.

## 15. Expressive M3 Player UI, Battery/Thermal Fixes, Universal Rust DSP & Track-Switch Sync

### 1. Universal 64-Bit Rust Master DSP & Recommendation Seeding
- Added [`RustMasterProcessor.java`](mobile/src/stmobile/java/com/newtube/mobile/dsp/RustMasterProcessor.java) and wired it into [`Media3PlayerInitializer.java`](mobile/src/stmobile/java/com/newtube/mobile/player/Media3PlayerInitializer.java) so regular YouTube playback and YouTube Music / MeeTune playback share the same native 64-bit Rust master DSP chain (AutoEq, 10-band Parametric EQ, BS2B, IR Convolver, MIT KEMAR HRTF Spatial, BS.1770 LUFS + True-Peak).
- Added [`MusicRecommender.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MusicRecommender.java) and fixed skip-vs-avoid seed weighting in [`MeeTune.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/meetune/MeeTune.java), verified with [`MusicRecommenderTest.java`](mobile/src/test/java/com/newtube/mobile/ui/meetune/MusicRecommenderTest.java) and live `Picked for you` shelf generation.

### 2. AAudio Handoff Smoothness, Track Pinning & Track-Switch Progress Desync Fix
- Bounded beat-tracker analysis with cached O(1) BPM lookup (`beats.rs`), tightened AAudio stream lifecycle reuse in `aaudio.rs` (`start()` reuses active `STARTING`/`STARTED` streams and waits briefly through `PAUSING`, eliminating `-895` `AAUDIO_ERROR_INVALID_STATE` reopen churn during `Mix Next`), enforced a 4x AAudio burst floor (>=2048 frames, `AAUDIO_PERFORMANCE_MODE_NONE`), pinned highest-bitrate music audio formats in [`Media3TrackAdapter.java`](mobile/src/stmobile/java/com/newtube/mobile/player/Media3TrackAdapter.java), and guarded [`MeeTuneCrossfade.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTuneCrossfade.java) against adopting dead/idle standby DASH players (`isRustStandbyReady`).
- Fixed the song-change progress bar jump bug in [`RustFeederAudioSink.java`](mobile/src/stmobile/java/com/newtube/mobile/dsp/RustFeederAudioSink.java), [`Media3PlayerController.java`](mobile/src/stmobile/java/com/newtube/mobile/player/Media3PlayerController.java), and [`MeeTunePlayerSkin.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTunePlayerSkin.java): stripped ExoPlayer's `outputStreamOffsetUs` (`toMediaPtsUs`) before storing `mBaseAnchorUs` and calling `flushPcmFeeder`, reset `mBaseAnchorUs`/`mFramesFed` in `flush()`/`reset()`/`handleDiscontinuity()`, returned `AudioSink.CURRENT_POSITION_NOT_SET` until the first post-flush/post-configure PCM buffer arrives, added `mTrackSwitching` clamping during manual switches, and covered the offset/flush math in [`RustFeederAudioSinkTest.java`](mobile/src/test/java/com/newtube/mobile/dsp/RustFeederAudioSinkTest.java).

### 3. Battery & Thermal Draw Loop Elimination (Android 11 / Fullscreen Player)
- Fixed the Android < 12 (`Build.VERSION.SDK_INT < 31`) infinite `OnPreDrawListener` invalidation loop in [`GlassView.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/common/GlassView.java) by guarding position/scroll tracking with `Build.VERSION.SDK_INT >= Build.VERSION_CODES.S` when `mSource.node != null`.
- Stopped occluded `MeeTunePlaying` Choreographer loops behind fullscreen [`MobilePlaybackActivity.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MobilePlaybackActivity.java) (`MeeTunePlaying.setPlayerOpen`), halted `AmbientGlow` GPU animations/readbacks in audio-only and fullscreen MeeTune views, gated hidden watch progress ticks (`1_000 ms` no-op when MeeTune overlay is shown), throttled `EqBars` (`120 ms`, removed `setShadowLayer`), bounded title marquee (`marqueeRepeatLimit="1"`), and moved [`MeeTunePulse.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTunePulse.java) to steady-layer GPU scale transforms at `120 ms` without per-frame `ColorMatrixColorFilter` re-uploads.

### 4. Material 3 Expressive Music Player UI & Consolidated Output Pill
- Redesigned [`meetune_player.xml`](mobile/src/stmobile/res/layout/meetune_player.xml), [`MeeTunePlayerSkin.java`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTunePlayerSkin.java), and [`strings_meetune.xml`](mobile/src/stmobile/res/values/strings_meetune.xml) in Material 3 Expressive styling: `"Now Playing"` header, square cover framing, connected cream-white `Share` + `Heart` action buttons, thick M3 `GlowSeek` slider with vertical pill thumb and end dot, tonal skip circles + wide white Pause/Play pill, connected tonal bottom tiles (`Queue | Lyrics | Play Mode | Cast | Comments`) with crisp circular white `⋮` More button, higher-contrast tonal `Lyrics available` hint, and a single centered Output pill opening the `Audio Output & Signal Path` sheet (featuring `Equalizer & DSP`, `Switch Output`, `Mix Next`, and `"Auto-Mix"` naming).

### 5. Live Device (`10.49.207.134:5555`, Realme 5 Pro, Android 11) & Suite Verification
- **CPU / Frame Profiling**: Reduced Home idle frame churn from `79.3%` `RenderThread` (`379 frames` in `6 s`) down to `0 frames` in `4 s`, and reduced active fullscreen MeeTune playback to `8.8%` `RenderThread` / `17.7%` `main` (`50 frames` in `4 s`, `0` slow bitmap uploads), with zero `AAudio -895` or `OpenGLRenderer` errors.
- **Live Flows Verified**: Regular YouTube playback (`T-Series Station`), mid-song seek followed by `Next` starting cleanly at `0:00` (`Pumped Up Kicks`, `CHIHIRO`), `Mix Next` 8 s Auto-Mix handoff (`sdp interlude` aligned cleanly at `0:09` post-handoff), and `Audio Output & Signal Path` sheet.
- **Post-Final Checks**:
  - `cargo test --locked --manifest-path rust/meetube_dsp/Cargo.toml`: **21 passed, 0 failed, 0 ignored**.
  - `:common:testDebugUnitTest`: **46 suites, 340 tests passed, 0 failed, 0 skipped**.
  - `:youtubeapi:testDebugUnitTest --tests "*WebSession*" --tests "*JsonPath*"`: **4 suites, 21 passed, 0 failed, 1 pre-existing skipped**.
  - `:mobile:testStmobileDebugUnitTest` (14 targeted DSP/MeeTune suites including new `RustFeederAudioSinkTest` & `MusicRecommenderTest`): **14 suites, 60 tests passed, 0 failed, 0 skipped**.
  - `:mobile:lintStmobileDebug -PtranslationLint` & `:mobile:assembleStmobileRelease`: **passed** (`arm64-v8a` `28,063,804` B, `armeabi-v7a` `25,830,808` B, `universal` `41,537,006` B, `x86` `28,595,772` B).

## 16. Live Playback Stalls, DSP Sample-Rate Integrity, Full TuneDAC Branding

### 1. Rust Feeder / Deck Silent-Stall Fixes
- Hardened [`RustFeederAudioSink.java`](mobile/src/stmobile/java/com/newtube/mobile/dsp/RustFeederAudioSink.java): complete re-init of decoded PCM sample rate, channel count, `ENCODING_PCM_16BIT` / `ENCODING_PCM_FLOAT`, track reset, anchor state, output-stream offset, flush/reset, play/pause and EOS; seek-after-flush (including timestamp 0 and initial "Best Part" jumps) always requests a clean deck flush + real first-PCM anchor; `handleBuffer` drains frames into the resolved active deck; `play()` re-asserts deck + master output; `hasPendingData` / `isEnded` reflect actual ring contents + EOS; `mNeedAnchorSync` cannot remain latched on a valid first buffer. Added an injectable `FeederEngine` boundary for regression tests (production remains `RustAudioEngine`; no class/package/SharedPreferences renames).
- Fixed [`ringbuf.rs`](rust/meetube_dsp/src/ringbuf.rs): `request_flush` captures the producer cursor and consumer flush sync no longer discards PCM written after flush; frames queued before flush are dropped. Replaced linear interpolation with bounded four-point **Catmull-Rom cubic** resampling, boundary-safe stream start/end, accurate fractional cursor, clean source-rate reset, 22.05/44.1 kHz and 48 kHz paths. Output remains finite and bounded.
- [`aaudio.rs`](rust/meetube_dsp/src/aaudio.rs): `start`, `ensure_playing`, `is_playing`, recovery-loop and `route_device` checks; **reopen/restart** on stopped/closed/disconnected, invalid-state, error-callback, XRun/underrun and track-switch restarts; preserve requested HAL rate + output device. `set_master_playing(true)` now always calls `ensure_playing`, not an `is_open`/`want_playing` short-circuit.
- [`engine.rs`](rust/meetube_dsp/src/engine.rs): actual AAudio HAL `sample_rate`, per-deck `src_sr`, master `sample_rate`, resampling, EQ, BS2B, spatializer and LUFS configuration follow render output rate; auto-preamp/headroom + soft limiter applied after master chain; output sanitized/bounded to `[-1.0, 1.0]`. Open-PCM reinit uses actual decoded `sample_rate`, `channels`, duration, source rate, ring reset and format conversion; PCM16/PCMFLOAT both accepted.

### 2. Real Sample Rate + Codec + Quality Selection
- **Actual decoded PCM output rate:** `RustFeederAudioSink` reads Media3 `AudioSink` `format.sampleRate`, not container SBR header rate; Media3 `MediaCodecAudioRenderer` passes MediaCodec output sample rate. No clamp to 8 kHz / mono on `Format.NO_VALUE`; invalid values fall back sanely. Resampler `step = source_rate / actual_aaudio_rate`; DSP coefficients are **not** computed at 22,050 Hz against 48 kHz output.
- [`eq.rs`](rust/meetube_dsp/src/eq.rs): **Auto-Preamp re-computation when actual output rate changes**, including `effective_preamp_db(output_rate)`, per-band RBJ coefficients, BS2B rate, spatializer rate, LUFS rate, spectrum/crossover rate; auto-preamp + `soft_limit` protect sub-bass on Custom EQ.
- [`AudioPathMonitor.java`](mobile/src/stmobile/java/com/newtube/mobile/player/AudioPathMonitor.java): decoded PCM no longer erases upstream source; selected Media3 `Tracks` / `Format` scan restores real `Opus`, **`AAC-LC`**, `FLAC`, `AC-3`, `Dolby Digital+`, etc.; **AAC profile** `mp4a.40.2` = AAC-LC, `mp4a.40.5` / `mp4a.40.29` = AAC-HE SBR; source `PCM` only when no upstream codec is known. Media3 controller reports `onTracksChanged`. [`MeeTunePlayerSkin`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MeeTunePlayerSkin.java) uses shared codec labels + source fallback instead of generic PCM / AAC.
- [`Media3TrackAdapter.java`](mobile/src/stmobile/java/com/newtube/mobile/player/Media3TrackAdapter.java): music **HE-AAC SBR itags `139` / `599` (incl. `-drc`, `mp4a.40.5`, `mp4a.40.29`) are last-resort**, allowed when Low/Data-Saver (`maxAudioBitrate <= 72_000`) or an explicit concrete pick; **prefer Opus `251`, then `250` / `249`, AAC-LC `141`, `140`, then `141-drc` / `140-drc`, then AAC-LC;** original/untranslated tie-break, bitrate tie-break, caps, `141` Premium preference retained. Auto restored targets no longer block steering; explicit concrete user picks win. `Media3PlayerInitializer`, `Media3SourceFactory`, `PlaybackAudioFormats`, MediaServiceCore audit; no classes/packages/prefs renamed.
- [`MobilePlaybackActivity.applyMeeTuneQuality`](mobile/src/stmobile/java/com/newtube/mobile/ui/playback/MobilePlaybackActivity.java): quality changes retain `lockTopMusicAudio` and explicit video-song exclusion.

### 3. Regression Tests
- `RustFeederAudioSinkTest`: 22050 + 44100 -> 48000 + PCM16 -> PCMFLOAT switches; Deck A; immediate seek-after-flush; flush anchor `mediaPtsUs`, renderer-offset removal, `mNeedAnchorSync`, `mFramesFed`, playing, pending, format/channels, `setOutputStreamOffsetUs`, reset/flush math; `toMediaPtsUs`, `computePositionUs`.
- `ringbuf.rs`: flush preserves post-flush PCM, drops stale PCM; Catmull-Rom cubic; **22,050 + 44,100 -> 48,000** accurate sine, no sub-bass rumble/aliasing; output bound.
- `engine.rs`: Custom EQ + resampling + BS2B/spatial/LUFS chain **22,050 + 44,100 -> 48 kHz actual HAL**; `eval_response` at 48 kHz not source; Auto-Preamp + soft limiter; bounded `[-1.0,1.0]`; actual output rate.
- `eq.rs`: Auto-Preamp recomputes at new output rate.
- `Media3TrackAdapterAudioTest`: Opus 251 / AAC-LC 140 / 141 over HE-AAC 139 / 599; HE-AAC not removed when only audio; Low/Data-Saver; Low `maxAudioBitrate=72_000`; explicit + auto selection; original-language selection unaffected.
- `AudioPathMonitorTest`: Opus / AAC-LC / FLAC / AAC-HE labels, Media3 selected tracks, PCM non-overwrite, Rust PCM non-overwrite.

### 4. TuneDAC Branding (no internal renames)
- Full audit `mobile/src` + `common/src`: drawables, mipmaps, layouts, `strings*`, Java/Kotlin references for `ic_meetube`, `ic_meetube_mark_*`, `ic_meetune`, `ic_meetune_shortcut`, `MeeTube`, `MeeTune`, `MeeTube` brand pills / splash / launcher / notification / widgets / Android Auto / update / Cast / PiP icons.
- Created crisp scalable **TuneDAC "DAC Dial Play"** `ic_tunedac_mark` (crimson + gold, dark gunmetal, rotary dial + Play; legible 24-32 dp light/dark). Video brand **TuneDAC**, Music **TuneDAC Music**; saved picks `brand_label=MeeTube` / `MeeTune` display TuneDAC / TuneDAC Music without renaming keys.
- Repointed all legacy in-app marks + icon-picker previews + app-icon aliases + widgets + shortcuts + **monochrome `ic_notification_play`**, playback notification + `AppIcon.notificationIcon`, **splash** `splash_tunedac`, `splash_play_still`, `avd_splash_*`, `windowSplashScreenAnimatedIcon`, **About / Update** `AppIcon`; replaced `ic_meetune` references. Kept `MeeTube TV` sibling name, YouTube / SmartTube / SponsorBlock / DeArrow / Return YouTube Dislike third-party names, package `com.newtube`, `io.brutal.tunedac`, class `MeeTune`, `MeeTuneActivity`, `RustAudioEngine`, prefs keys.
- User-visible `MeeTube` / `MeeTune` -> `TuneDAC` / **TuneDAC Music** in `strings_mobile`, `values-es/strings_mobile`, `strings_meetune`, `values-es/strings_meetune`; **synced EN + ES**; `MeeTuneMix` -> `TuneDAC Mix`. `meetune_name` = `TuneDAC Music`. `app_name` remains `TuneDAC`. `MeeTube TV` preserved. Discord presence + hint + source-share user agent renamed; filesystem/cache/internal names unchanged.
- Saved **app icon picks** still resolve old aliases but render TuneDAC; icon `alias`, `activity-alias`, component names, `SharedPreferences`, splash prefs unchanged.

### 5. Verification
- `cargo test --locked --manifest-path rust/meetube_dsp/Cargo.toml`: **26 passed, 0 failed**.
- `:mobile:testStmobileDebugUnitTest` targeted regression + Media3 + MeeTune + branding suites + `RustFeederAudioSink`, `AudioPathMonitor`, `Media3TrackAdapterAudio`, `ParametricEq`, `Media3SourceFactory`, `Media3PlayerInitializer`; my tests passed. Full-suite scan found **25 pre-existing failures on untouched suites** (e.g. `Media3KeepCodecBackgroundTest`, `Media3ResumeSeekTest`, `MobileThemeTest`, `PlayerTimeBarTest`, `ViewportCappedTrackSelectionTest`, `Media3LoadControl`, `Sabr`); one explicitly re-run pre-existing `ViewportCappedTrackSelectionTest.initializerSelectorUsesTheSharedCapAndLeavesTheViewportParametersAlone` still contradicts existing `clearViewportSizeConstraints()`; no new regression in targeted suites.
- `:mobile:lintStmobileDebug -PtranslationLint`, `:mobile:assembleStmobileDebug`, and Rust **Android `buildRustDspAndroid`** builds: **passed**; translation sync passed; `git diff --check`.
- Rebuild + `adb install -r`, pinned serial **`W8J7XOX8YH9PLZFE`** (`io.brutal.tunedac`, arm64-v8a Android 16): `assembleStmobileDebug`, `mobile-stmobile-arm64-v8a-debug.apk`, installed. App + brand checks verified **YouTube Home TuneDAC**, **Tap icon to switch to TuneDAC Music**, **TuneDAC Music**, brand-pill toggle back to TuneDAC, splash/launcher artwork references, no `MeeTube` / `MeeTune` on current screens, no `FATAL EXCEPTION`, `AndroidRuntime`, `UnsatisfiedLinkError`, `dlopen`. **Live audio source/Deck-A + track-switch + "Best Part" + Opus/AAC-LC + bass verification was attempted; this unattended UI run did not reach an actively playing session, so it is not claimed as an audible pass.** Unit regressions cover those paths. Screenshot pixel inspection unavailable in this environment; verification used `uiautomator` dumps + app logs.

## 17. Signed R8 v3.7.1 Release Candidate + Android 16 Release Verification

### 1. Resolved dirty files on `feat/pr-rollup-rust-eq`
- Inspected every uncommitted hunk in `CHANGELOG.md` + `mobile/build.gradle`; found only intentional TuneDAC `v3.7.1` release prep, no debug hacks, broken signing paths, stray generated changes, R8 reversions, Rust reversions, or accidental version drift.
- `CHANGELOG.md`: `MeeTube Changelog` -> `TuneDAC Changelog`; `Every MeeTube release` -> `Every TuneDAC release`; add clean **3.7.1 Pure** entry for **v3.7.1** (2026-12-07); **TuneDAC M3 Player & Rust DSP**; rename `MeeTube`/`MeeTune` rendered references to `TuneDAC`/`TuneDAC Music` inside this release; retain historical entries + third-party names; remove noisy/unrelated edits.
- `mobile/build.gradle`: keep TuneDAC `applicationId=io.brutal.tunedac`, `versionCode 30700` -> **30701**; `versionName 3.7.0 Fuego` -> **3.7.1 Pure**; output `TuneDAC_3.7.1_*.apk`; `minifyEnabled=true`; `shrinkResources=true`; R8 `proguard-android-optimize.txt` + `mobile/proguard-rules.pro`; existing external signing reads + Rust / Android build fixes intact; no keystore files/passwords added.
- Both files committed atomically in **`f84c077a`** (`release: prepare TuneDAC v3.7.1`); working tree clean after merge; pushed only **`origin`** (`BrutalDesu/meetube`), never `upstream`. Signed release secrets remain **outside repo**: keystore `$HOME\.android\tunedac-release.jks`; restricted backup `$HOME\.android\tunedac-signing-backup.txt`; external Gradle init `$HOME\.android\tunedac-release-init.gradle`. No secret value appears in repo, commit, log, or stdout.

### 2. GitHub signing + CI trigger
- Confirmed `.github/workflows/build-release.yml`: `SIGNING_KEY`, `KEY_STORE_PASSWORD`, `ALIAS`, `KEY_PASSWORD`; release keystore base64 `SIGNING_KEY`; `KEY_STORE_PASSWORD`; `ALIAS`; `KEY_PASSWORD`. Build triggers `main`, `feat/**`, `v*`, PR + dispatch; release publishing requires `v*` tag or dispatch `publish_release=true`; `main` push alone is not a release. **One `v3.7.1` annotated tag** is used; no dispatch. Verified `gh secret list` names (not values); re-set all four secrets from verified external keystore + backup with zero console echo. Secrets: `ALIAS`, `KEY_PASSWORD`, `KEY_STORE_PASSWORD`, `SIGNING_KEY`.
- Confirmed external keystore `PKCS12` key + passwords; generated value would be random 24-char alphanumeric only if creating; in this run keystore + backup already existed and were verified. `icacls` restricted to current Windows user; keystore + passwords never inside repo. `.gitmodules` `MediaServiceCore` uses `https://github.com/BrutalDesu/MediaServiceCore.git`; pinned `ac9a83417163258f4d6084fef675a388bf079ee4` reachable on BrutalDesu `fix/brand-accounts`; no 404/auth issue; no upstream push. Submodule worktrees synced; `git status` clean.

### 3. Pre-release verification
- `cargo test --locked --manifest-path rust/meetube_dsp/Cargo.toml`: **26 passed, 0 failed**.
- `:common:testDebugUnitTest`: **340 passed, 0 failed, 0 skipped**.
- `:youtubeapi:testDebugUnitTest --tests "*WebSession*" --tests "*JsonPath*"`: **22 passed, 0 failed, 1 skipped** (`*WebSession*` + `*JsonPath*`; repo CI uses `*WebSessionTest*` + `*JsonPath*`).
- `:mobile:testStmobileDebugUnitTest` requested filters `RustFeederAudioSinkTest`, `ParametricEqTest`, `HeadphoneEqTest`, `AudioPathMonitorTest`, `Media3TrackAdapterAudioTest`, `AddonArchitectureTest`, `MeeTuneSpatialTest`, `MeeTuneBeatsTest`, `AutoEqNativeTest`: **61 passed, 0 failed, 0 skipped**. `RustFeederAudioSinkTest`, `ParametricEqTest`, `HeadphoneEqTest`, `AudioPathMonitorTest`, `Media3TrackAdapterAudioTest`, `AddonArchitectureTest`, `MeeTuneSpatialTest`, `MeeTuneBeatsTest`, `AutoEqNativeTest` selected. Repo CI additionally runs `AudioEffectsBypassTest`, `MeeTuneSpectrumIdleTest`, `KaraokeEngineTest`, `MeeTuneKaraokeTest`, `AddonOfflineCacheTest`, `TuneDacMixAndDspTest`, `Media3PreloadSampleHandoffTest`, `ChannelAvatarsTest`, `MobileSearchSubmitTest`, `MusicRecommenderTest`.
- `:mobile:lintStmobileDebug -PtranslationLint`: **passed**; `:mobile:assembleStmobileRelease`: **signed R8 Release passed**; `lintVitalStmobileRelease`: **passed**. Full mobile test suite on previous feature HEAD has **25 reproduced-on-clean-HEAD pre-existing failures**; no new targeted regression. `cargo fmt --check` not required / not repo-clean baseline.
- **Full known limitation from prior audit remains**: no new unrelated failures introduced; active-audio verification separate below.

### 4. Signed artifact verification (`arm64-v8a`)
- Built with external keystore + `KS` env; signing values not echoed. **`apksigner verify --print-certs`: PASS**; signer `CN=TuneDAC, O=BrutalDesu, C=IN`; certificate SHA-256 `94cbe8cf2ba3a79a52e740fc22615f7eeb42b47f591900b8b370402d9e78a658`.
- **`zipalign -c -P 16 -v 4`: PASS `Verification successful`.** Additional `llvm-readelf -l` check `libmeetube_dsp.so`: four `PT_LOAD`, alignment **`0x4000`** (16 KB).
- **`zipalign` + signature + ELF checks are artifact checks, not runtime rendering.**
- Final `arm64-v8a` Release APK: `mobile/build/outputs/renamed_apks/stmobileRelease/TuneDAC_3.7.1_arm64-v8a.apk`; **27,337,232 bytes (26.07 MiB)**; SHA-256 `8A4CB3082196A168ACAEF11CE31214BFE9BB993D0BC37237EE156E4DD17085B8`. Other artifacts: `TuneDAC_3.7.1_armeabi-v7a.apk`, `TuneDAC_3.7.1_universal.apk`, `TuneDAC_3.7.1_x86.apk`.
- Built verified APK was tested before this docs-only `UPGRADE_LOG` update; no APK-affecting source change afterwards.

### 5. Android 16 tablet R8 Release smoke test
- `adb devices -l`; pinned **`W8J7XOX8YH9PLZFE`**, OPD2203 / API **36**, **Android 16**, **arm64-v8a**; other `10.49.207.134:5555` Wi-Fi phone untouched. `adb -s W8J7XOX8YH9PLZFE`.
- `adb -s W8J7XOX8YH9PLZFE uninstall io.brutal.tunedac` (debug removed); `adb -s W8J7XOX8YH9PLZFE install TuneDAC_3.7.1_arm64-v8a.apk`: **Success**. Launch `io.brutal.tunedac`.
- **R8 + native + crash scan:** `logcat -c`, launch + navigate; scan for `ClassNotFoundException`, `NoSuchMethodError`, `UnsatisfiedLinkError`, `MissingType`, `dlopen`, `FATAL EXCEPTION`, `AAudio`, 16 KB / alignment / page-size messages: **0 app hits**. `libmeetube_dsp.so` `dlopen` was not shown as error; **`/proc/<pid>/maps` read is `Permission denied`, and `adb root` unavailable on production tablet**. Native `UnsatisfiedLinkError` / `dlopen` absence + app native-call success is the available fallback. No missing `-keep` rule or runtime patch added because none was observed; `proguard-rules.pro` unchanged.
- **Branding/UI:** **TuneDAC** YouTube mode + **TuneDAC Music** music mode; brand-pill toggle clean; no `MeeTube` / `MeeTune` on checked screens; no legacy `ic_meetube` / `ic_meetune` logo references; repo references repointed. Android permission prompt `Allow TuneDAC...`. Verify `Sound and playback`, **TuneDAC Music Equalizer**, `Auto-preamp`, **Add-ons**, `USB DAC`, `Bit-perfect USB DAC`, `Spatial`, `Mix Next` availability scans / appropriate controls. Repo `Audio preferences`, `SOURCE STREAM`, `AAudio Float32`, `64-bit f64 Core`, `Auto-Mix`, `Equalizer & DSP`, `Mix Next`, USB / Bit-Perfect controls exist; **Output-pill -> Source Stream / AAudio / 64-bit f64 Core / Auto-Mix + actual `Equalizer & DSP` + `Mix Next` are NOT claimed verified without an active player.**
- **Audio:** appropriate navigation attempted; **no conclusive active-audio session reached**. Not claimed: Deck A `buffered_ms > 0`, `Opus` / `AAC-LC`, actual source stream rate/codec, track switching, `seek-while-paused`, `Mix Next`, `Best Part`, clean bass, aliasing, XRun recovery, SurfaceView + `[HW]`, hardware decoder, or audible output. These are not rewritten as passes; user **30-second manual ear check recommended**: Opus 251 / AAC-LC 140 or 141 song incl. `Best Part`, track switches incl. 22.05 / 44.1 kHz, paused seek, `Mix Next`, no rumble / aliasing / clipping, seek stall, `Deck A` accumulation. Prior generated verification + unit/R8 checks remain separate.
- **Screenshot pixel inspection unavailable**; checks use `uiautomator`, logcat, app logs, resource references + rendered text. Rendered output requires visual confirmation.

### 6. Merge + release pending
- Feature branch pushed; `main` merge + tag + CI + GitHub Release fields recorded in final report upon completion.

## 18. Repository rename `BrutalDesu/meetube` -> `BrutalDesu/tunedac` + Full TuneDAC README + URL Repair

### Repository + remotes + metadata
- Renamed GitHub repo **`BrutalDesu/meetube` -> `BrutalDesu/tunedac`**; old URLs redirect safely; repo rename only, no app/package/class/SharedPreferences renames; **`v3.7.1`** + original signed APKs untouched.
- `origin` -> `https://github.com/BrutalDesu/tunedac.git`; `upstream` remains `https://github.com/yashoncode/meetube.git`; **no pushes to `upstream`**; only `origin`.
- `MediaServiceCore` + `SharedModules` submodules untouched; `BrutalDesu/MediaServiceCore`, `SharedModules`, `yashoncode/meetube` intentional upstream attribution retained; `MediaServiceCore` URLs NOT renamed.
- GitHub About `description`: `TuneDAC: Android YouTube & Hi-Res Music client powered by a Dual-Deck Rust AAudio engine, 64-bit Parametric EQ, DJ Auto-Mix, and external lossless add-ons.`
- GitHub `homepageUrl=""`; removed `meetubeapps.vercel.app/`; removed `meetube` topic; topics `android`, `rust`, `audio-dsp`, `parametric-eq`, `aaudio`, `hi-res-audio`, `youtube-client`, `music-player`.

### README rewritten
- Complete clean **TuneDAC** + **TuneDAC Music** README; no upstream MeeTube title/tagline, MeeTube TV promo, `MeeTube_<version>_*.apk`, upstream Telegram, upstream Buy Me a Coffee, upstream UPI, `meetubeapps.vercel.app`, or unaffiliated MeeTube branding.
- Sections: intro + latest download + disclaimer; native Dual-Deck Rust AAudio / Symphonia `libmeetube_dsp.so`; 64-bit `f64`, up to32-band parametric EQ / RBJ, Auto-Preamp, soft limiter, presets, AutoEq, EqualizerAPO; DJ Auto-Mix + Mix Next + 3-band bass-swap; BS2B; FFT `.wav` IR convolver; MIT KEMAR HRTF spatializer; True-Peak BS.1770 LUFS; NFFT=6144 Karaoke; Hi-Res / 32-bit Float + USB DAC + Bit-Perfect + Signal Path; external OpenSubsonic / Navidrome / Jellyfin + custom add-ons + offline cache + local scanner + LRCLIB; Media3 `1.11.1`, `SurfaceView`, `[HW]`, hardware-first codecs + async queue + preloading + Stats for Nerds; inherited ad-free YouTube / Music, SponsorBlock, Return YouTube Dislike, DeArrow, background/PiP, 4K, Android Auto + tablet.
- Real `TuneDAC_<version>_arm64-v8a.apk`, `_armeabi-v7a`, `_universal`, `_x86`; Android 7.0+; 16 KB; `tunedac.json`; JDK + Cargo + NDK; commands `cargo test --locked ...`, `./gradlew :mobile:assembleStmobileDebug`, `:mobile:assembleStmobileRelease`, `:mobile:lintStmobileDebug -PtranslationLint`; clone `BrutalDesu/tunedac`.
- **GPLv3 attribution:** `TuneDAC` fork of `MeeTube` `© 2026-present yashoncode`; SmartTube `@yuliskov`; NewTube `@aleixrodriala`; AutoEq `@jaakkopasanen`; code originating SmartTube / NewTube MIT `© 2020-present yuliskov`; `LICENSE`; `THIRD_PARTY_NOTICES.md`. **No `LICENSE`, `THIRD_PARTY_NOTICES.md`, `.reuse`, or `MediaServiceCore` contents modified.**

### Active repository / updater / release URL repair (history intentionally untouched)
- Replaced `BrutalDesu/meetube` active references + `BrutalDesu/meetube.git` cloning + badges + source/license + issue + About + release/download + workflow + raw GitHub + API GitHub + release API + app updater + `GITHUB_REPOSITORY` dynamic release paths + `Lyrics` agent references with **`BrutalDesu/tunedac`**.
- `common/src/main/res/values/strings.xml`, `mobile/src/stmobile/res/values/strings_mobile.xml`, `values-zh-rTW`, `Lyrics`, `AboutPeople`, `DiscordAddon`, `KaraokePack`, `MeeTuneSpotify`, `tools/update_manifest.py`, `tools/telegram_beta.py` inspected; active downloads repointed.
- `common/src/main/res/values/update_urls.xml`: `yashoncode/meetube` updater URLs -> `BrutalDesu/tunedac`; `meetube.json` -> **`tunedac.json`**; Both `releases/latest/download/tunedac.json` + `releases/download/latest/tunedac.json` point at BrutalDesu/tunedac; stale `release.yml` comment corrected to `build-release.yml`.
- `tools/update_manifest.py`: `REPO=BrutalDesu/tunedac`; docstrings `meetube.json` -> `tunedac.json`; TuneDAC naming; URL base `https://github.com/BrutalDesu/tunedac/releases/download/<tag>`; generated APK names unchanged `TuneDAC_X.Y.Z_*`.
- `.github/workflows/build-release.yml`: inspected signing secrets + `SIGNED_RELEASE`, `base_url`, `GITHUB_REPOSITORY`, release creation + `gh release upload`, tag/dispatch rules, `tunedac.json`, release artifacts + title; release publishing already `BrutalDesu/tunedac` after rename; no secret values; `SIGNING_KEY`, `KEY_STORE_PASSWORD`, `ALIAS`, `KEY_PASSWORD`.
- `.github/workflows/build-release.yml` triggers `main`, `feat/**`, `v*`, `pull_request`, `workflow_dispatch`; one `vX.Y.Z` tag OR dispatch `publish_release=true`, not both. CI repo `BrutalDesu/tunedac`, no `BrutalDesu/meetube`, no `yashoncode/meetube` updater fallback, no `meetubeapps.vercel.app`.
- `.github/FUNDING.yml` upstream custom + Buy Me a Coffee removed (`custom: []`); `.github` issue/config links repointed + user-visible app name corrected while `MeeTube TV` sibling name preserved.
- Leave historical `CHANGELOG*`, `UPGRADE_LOG`, intentional attribution `yashoncode/meetube`, `SmartTube`, `NewTube`, `MeeTube`, `meetube` internal package names, `libmeetube_dsp.so`, `MeeTune*` class keys, `meetube_*` prefs keys + `io.brutal.tunedac` application id unchanged.

### `v3.7.1` release asset repair + freshly built artifacts pending verification
- Download `v3.7.1` `tunedac.json`, replace only `BrutalDesu/meetube` -> `BrutalDesu/tunedac`, verify `downloadUrlList*` `.apk` + `.json` URLs + version fields, re-upload **only** `tunedac.json --clobber`; no signed APK bytes rewritten.
- Rebuilt current `main` signed R8 artifacts for installation on **both** connected arm64 Android devices + separate GitHub artifact release; original `v3.7.1` remains intact. Device serials `W8J7XOX8YH9PLZFE` (Android16 tablet `OPD2203`) + `10.49.207.134:5555` (Android11 phone `Realme_5_Pro` / `RMX1971`, pinned, never other devices); app id `io.brutal.tunedac`.


## 19. TuneDAC Music — Step 1: artist/channel Songs + robust continuations

- **Renderer parity:** `MusicApi.walk` retains `musicShelfRenderer`, `musicPlaylistShelfRenderer`, `musicShelfContinuation`, `bottomEndpoint.browseEndpoint`, and `title.runs[0].navigationEndpoint.browseEndpoint`; `browseId` + `params` are preserved.
- **IDs:** `OLAK...` → `VLOLAK...`; `VLOLAK...`, `MPLAUC...`, `UC...`, album/playlist IDs are not renamed. `OLAK`, `VLOLAK`, `MPLAUC`, `UC` page browse IDs are routed through track draining when available.
- **Continuations:** shared pure `drainContinuationPages`; `appendContinuationItemsAction` on `onResponseReceivedActions` / `onResponseReceivedEndpoints`; `musicShelfContinuation` / `musicPlaylistShelfContinuation`; `continuationItemRenderer` + `nextContinuationData`; ordered append; seen-token protection; 50-page safety cap; later-page failure keeps earlier tracks. Playlist + generated artist + channel pages drain; failed/empty pages do not become broken Songs.
- **Regular UC channels:** when no YouTube Music songs exist, channel-scoped `gridVideoRenderer`, `videoRenderer`, `compactVideoRenderer`, `playlistVideoRenderer` on the returned channel page become playable `Videos`; no global-search padding. A truly empty channel stays empty.
- **Page actions:** shared page header adds **Start DJ Auto-Mix**; `MeeTuneActivity.startDj` selects `MIX_MODE_SMART_DJ` + `setMixMode` and plays in active order. **Play All** uses `playAll`; **Shuffle** shuffles the entire currently visible list. `MeeTuneActivity.open` now honors caller-provided ordered siblings, keeps remaining visible songs after the tapped track in active order, and does not replace an exhausted list with Downloads.
- **Tests:** new `MusicApiArtistSongsTest` covers renderer shapes, `bottomEndpoint`, title-run endpoint, `browseId` + `params`, `OLAK`→`VLOLAK`, `VLOLAK`, `MPLAUC`, `UC`, channel-scoped videos, empty/fallback, multi-page continuation order + token de-duplication.
- **Verification:** `:mobile:testStmobileDebugUnitTest --tests com.newtube.mobile.ui.meetune.*` passes; `git diff --check` run. No `MediaServiceCore`, `SharedModules`, `LICENSE`, `THIRD_PARTY_NOTICES.md`, `.reuse`, class/package/prefs renames. Steps 2–3 not included.

## 20. TuneDAC Music — Step 2: richer playlists + ordered playback

### Playlist Detail
- **Instant find:** title + artist + subtitle matching on every keystroke; no refetch required. Case-insensitive.
- **Sorts:** **Default**, **Title A-Z**, **Artist**, **Recently added**, **Reverse order**; stable tie-breaks. Per-page `playlist_sort_<browseId>` choice persisted in phone SharedPreferences. Search + sort + filtering are re-applied locally in active order.
- **Recently added:** local playlist `added_at` timestamps on new additions; ordered insertion/reverse fallback for existing remote/local entries without source dates. Existing local songs are not rewritten.
- **Recently added / Reverse:** separate `Reverse order` restores reverse currently matching original list, not just reverse-sorted title.
- **Playback:** Play All / Shuffle / **DJ Auto-Mix** use currently visible + sorted + filtered list. Shuffle shuffles whole list. Clicking a track uses `PlaylistOrder.remaining`: remaining currently visible playable songs after picked track, in active order; no Downloads/radio padding when list is exhausted. Step 1 `startDj` sets Smart DJ.
- **Per track:** Play Next, Add to Queue, Add to Playlist, Remove from Playlist; local removal persists. **Remote removal:** `MusicApi.removeFromPlaylist` sends YouTube Music `browse/edit_playlist` + `ACTION_REMOVE_VIDEO_BY_VIDEO_ID` + `removedVideoId`, strips leading `VL`, checks `STATUS_SUCCEEDED`, supports `VLPL`, `VLOLAK`, `VLLM`, `VL...`, verifies schema against `MediaServiceCore/youtubeapi/src/test/resources/youtube-requests.http`. `forgetPage` invalidates cached `browseId + params + signedIn` variants. Rename/delete cache invalidation repaired without changing keys. Remote removal shown only when signed in; server ownership/refusal still surfaces `meetune_playlist_refused`.
- **Pin to Top:** pinnable local + saved remote playlists/albums/generated playlists. `MeeTuneLibrary.setPinned` persists `pinned`; new `setPinned(..., head, pinned)` remembers remote pages on phone without changing `browseId`; pinned order in phone/library + Pinned filter. Page-menu + Library-card labels use **Pin to Top** / Unpin. Library refresh invalidated. No class/prefs renames.
- **Cache Offline:** `MeeTuneSongCache.fetchAll` caches currently visible list in active order; one-by-one, ordered; skips local + addon + already local; already cached chunks reused; per-song failure does not stop remaining; existing **Download** remains. Cache Offline shown for nonempty lists. `MeeTune.DOWNLOADS`, `MeeTune.CACHED`, `MeeTuneLocal.PAGE`, cached + phone + saved + addon + pinned local paths preserved.

### Library Playlists
- **Filters:** persisted `library_playlist_filter`: **All**, **Playlists**, **Local & Add-ons**, **Pinned**, **Offline**. Filtering is local/instant + title find. Playlists includes `VL`, `VLOLAK`, `VLPL`, `MPRE`, `MPLAUC`, local; saved playlists + albums + generated playlists. Local & Add-ons includes phone + Downloads + Cached + local/addon ids. Offline includes phone + local + Downloads + Cached + addon-cache availability. `MeeTuneLibrary.NEW` only appears under All.
- **Library coverage retained:** `FEmusic_library_landing`, `FEmusic_liked_playlists`, `FEmusic_liked_albums`, `VLLM`, local phone playlists, pinned + rest, Downloads/Cached/Local; signed-in account + local/offline no-account paths. No accidental `VLLM` remote removal.
- **Continuation:** `restOfLibrary` drains ordered `nextContinuationData`, `continuationItemRenderer`, `appendContinuationItemsAction` on `onResponseReceivedActions` + `onResponseReceivedEndpoints`, `continuationContents`, `musicShelfContinuation` / `musicPlaylistShelfContinuation`, renderer + shelf shapes; seen-token protection; token-only + empty pages followed; earlier pages retained on later failure; no premature empty-list return. Saved playlist + album IDs are not dropped; `mergeLibraryPlaylistsAndAlbums` deduplicates `browseId`, `VL` + `playlistId`, `videoId`, title fallback. `MusicApi.browse` restOfPlaylist handles `VL`, `MPLAUC`, `VLOLAK`, `OLAK`→`VLOLAK`, `UC`. 50-page track cap retained; library 12-page safety cap retained.

### Tests
- `PlaylistOrderTest`: title/artist find, all sorts, timestamp + reverse insertion, stable output, exactly-remaining active order + no padding.
- `MeeTuneLibraryPlaylistTest`: local create/add/no duplicate/read-back/remove, `added_at`, pinned persistence + pinned-first, remote saved pin + unpin; no account required.
- `MusicApiLibraryContinuationTest`: multi-page ordered `VL`, saved `VL`, `MPRE`; `appendContinuationItemsAction`; token-only + empty pages; `onResponseReceivedEndpoints` support; seen-token protection inherited. `MPLAUC`, `VLOLAK`, `OLAK`→`VLOLAK` normalization/routing tested in Step 1.
- `MusicApiArtistSongsTest` retained. Sync test evidence: `MeeTuneSongMenu` existing Play Next / Add Queue / Add Playlist rows; local + remote Remove wiring; cache/download wiring; `MediaServiceCore` removal schema reference; no `MediaServiceCore` test or source modified.
- **Verification:** `:mobile:testStmobileDebugUnitTest --tests com.newtube.mobile.ui.meetune.*` passes. Full repo baseline failures are not rewritten. On-device checks in final Step 3 verification. `git diff --check` run.
