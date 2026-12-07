# TuneDAC

**TuneDAC** is an Android **YouTube + Hi-Res Music** client built on a native **Rust audio engine**. **TuneDAC Music** adds DJ Auto-Mix, lossless external sources, synced lyrics, 64-bit parametric sound, and hi-res output while keeping clean video playback.

[Download the latest release](https://github.com/BrutalDesu/tunedac/releases/latest) · [Source code](https://github.com/BrutalDesu/tunedac) · [Changelog](CHANGELOG.md)

TuneDAC is **unaffiliated with YouTube, Google, SmartTube, NewTube, or MeeTube** and is not endorsed by their developers. YouTube and Android are trademarks of Google LLC.

---

## What TuneDAC adds

### Audio, DSP & Hi-Res output

- **Dual-Deck Rust `AAudio` + `Symphonia` engine** (`libmeetube_dsp.so`): lock-free decks, resampling, track switching, silence trimming, seek-safe anchoring, and native decoding.
- **64-bit (`f64`) Parametric EQ**, **up to 32 bands**, RBJ biquads, Peaking / Low Shelf / High Shelf / Low Pass / High Pass / Notch, built-in + custom presets, **Auto-Preamp**, soft limiter, and **EqualizerAPO `.txt` import/export**.
- **AutoEq index search**, headphone correction, **Auto-Preamp**, and rate-correct filter reconfiguration on actual HAL output rate.
- **DJ Auto-Mix**: beat matching, **3-band EQ bass-swap crossfades**, **Mix Next**, smooth + gapless modes, silence trimming.
- **BS2B headphone crossfeed**; **partitioned FFT `.wav` impulse-response convolver**; **MIT KEMAR HRTF Spatializer**; **True-Peak BS.1770 LUFS normalization**.
- **NFFT=6144 Karaoke STFT** for vocal removal.
- **32-bit Float PCM**; 16-bit PCM input + output conversion; anti-aliased **Catmull-Rom cubic resampling**; correct 22.05 / 44.1 / 48 kHz source → HAL rate paths.
- **Hi-Res 48 kHz+ output**, **Android 14+ external USB DAC preferred mixer**, **Bit-Perfect USB DAC** mode, output-device routing, and a live **Audio Output & Signal Path** sheet (`SOURCE STREAM`, `AAudio Float32`, `64-bit f64 Core`, `Auto-Mix`, EQ status, routing).

### Music add-ons & library

- **External Hi-Res Music Add-ons**: **OpenSubsonic / Navidrome / Jellyfin**, **custom REST/JSON manifests**, lossless streams, per-add-on enable/priority, and **offline add-on cache**.
- **Fast Rust `lofty` local library scanner**; downloaded + local songs; FLAC / WAV / MP3 / Ogg / AAC / ALAC / M4A + other formats supported by the enabled Symphonia decoders.
- **`LRCLIB` synced lyrics fallback**; embedded / cached / external `.lrc`; timed lyrics.
- **Discord Presence** optional add-on; **Android Auto**; playlists, queue, shuffle/repeat, karaoke, spatial controls, sleep timer, song metadata, cover art.

### Video, inherited features & UI

- **Ad-free YouTube + YouTube Music in one app**: tap the **TuneDAC** brand pill to switch between video mode and **TuneDAC Music**; long-press for greetings.
- **Media3 `1.11.1` video tuning**: **`SurfaceView` default**, hardware-first `MediaCodecSelector`, async codec queueing, instant scrubbing, preloading, hardware rendering (`[HW]`), **Stats for Nerds**, `[HW] SurfaceView` output, smooth track changes.
- **SponsorBlock**, **Return YouTube Dislike**, **DeArrow**, background play, **Picture-in-Picture**, synced lyrics, **4K downloads**, speed + volume, captions, chapters, comments, playlists, subscriptions, Android Auto, tablet + phone layouts.
- **TuneDAC DAC Dial Play** branding, icon picker, splash, widgets, notifications; dark / light + customization; no old MeeTube logos.
- **Update checks + GitHub Releases**, in-app update feed, translations, settings backup/restore.

---

## Download

Releases are published as **signed R8 Release APKs** at [BrutalDesu/tunedac releases](https://github.com/BrutalDesu/tunedac/releases/latest).

| ABI | Asset | Notes |
| :-- | :-- | :-- |
| `arm64-v8a` | `TuneDAC_<version>_arm64-v8a.apk` | **Recommended** for most modern 64-bit phones + tablets |
| `armeabi-v7a` | `TuneDAC_<version>_armeabi-v7a.apk` | 32-bit ARM devices |
| `x86` | `TuneDAC_<version>_x86.apk` | 32-bit x86 devices; x86_64 can use **universal** + ARM translation if needed |
| `universal` | `TuneDAC_<version>_universal.apk` | **Not sure which ABI?** Includes arm64 + ARM32; other devices may need checking |

**Requires Android 7.0+ (API 24).** Native libraries are **16 KB page aligned** for Android 15/16+ (`zipalign -P 16`, `0x4000` `PT_LOAD`); APKs are built with `zipalign`, `apksigner`, **R8 shrinking + optimization**, and resource shrinking. Check the matching `tunedac.json` updater manifest on each tagged release. Release artifacts and source are publicly reproducible through GitHub Actions.

---

## Build from source

### Prerequisites

- **JDK 17** (CI uses JDK 21; local verified builds use JDK 17 + Android 16 tablet; recent JDK supported by your Android Gradle Plugin setup)
- **Rust + Cargo**
- **Android SDK** + **Android NDK `28.0.13004108`** (Rust Android targets + NDK toolchains)
- Android SDK platform + build-tools; `ANDROID_HOME` / `ANDROID_SDK_ROOT`, `ANDROID_NDK_HOME`
- Git

```bash
git clone --recurse-submodules https://github.com/BrutalDesu/tunedac.git
cd tunedac

# Native Rust DSP regressions
cargo test --locked --manifest-path rust/meetube_dsp/Cargo.toml

# Android debug
./gradlew :mobile:assembleStmobileDebug

# Android signed/native R8 Release (keystore.properties or release signing env configured; see build.gradle)
./gradlew :mobile:assembleStmobileRelease

# Lint + translation checks
./gradlew :mobile:lintStmobileDebug -PtranslationLint
```

On Windows use `.\gradlew.bat`. Debug APKs are emitted under `mobile/build/outputs/apk/stmobile/debug/`; renamed Release APKs are emitted under `mobile/build/outputs/renamed_apks/stmobileRelease/`.

### Tagged releases

Push an annotated **`vX.Y.Z`** tag on verified `main`; `.github/workflows/build-release.yml` runs Rust tests, Android lint + targeted tests, builds all Release + Debug APK splits + universal, verifies artifacts, and publishes **`TuneDAC_X.Y.Z_*.apk`** plus **`tunedac.json`** to a GitHub Release. Signing secrets (`SIGNING_KEY`, `KEY_STORE_PASSWORD`, `ALIAS`, `KEY_PASSWORD`) must be repository secrets; **never commit keystore files or passwords**.

---

## Credits & upstream attribution

TuneDAC is a fork of **[MeeTube](https://github.com/yashoncode/meetube)** (`© 2026-present yashoncode`), licensed under **GNU GPLv3**. Intentional upstream credit does not imply affiliation or endorsement.

MeeTube in turn started from code by:

- **[SmartTube](https://github.com/yuliskov/SmartTube)** by **`@yuliskov`**
- **[NewTube](https://github.com/aleixrodriala/newtube)** by **`@aleixrodriala`**

Code originating from **SmartTube** and **NewTube** retains its **MIT License** notice, `© 2020-present yuliskov`, reproduced in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).

- **[AutoEq](https://github.com/jaakkopasanen/AutoEq)** by **`@jaakkopasanen`** — headphone correction profiles / AutoEq index support
- **MIT KEMAR HRTF measurements**, Bill Gardner + Keith Martin, MIT Media Laboratory; see third-party notices
- Other bundled components + services are attributed in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md); **SponsorBlock**, **DeArrow**, **Return YouTube Dislike**, **LRCLIB**, **OpenSubsonic**, **Jellyfin**, **Navidrome** remain separate projects/services

---

## License

**GNU General Public License v3.0.** TuneDAC is a fork of MeeTube; modifications are copyright their contributors. Source must remain available under GPLv3; original copyright + license notices must be preserved; changes should be documented; no additional restrictions may be imposed. See [`LICENSE`](LICENSE).

TuneDAC itself says nothing about malicious changes; upstream attribution does not permit removing GPLv3. Third-party components retain their own licenses + notices in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md); this document does not modify `LICENSE`, `THIRD_PARTY_NOTICES.md`, or `.reuse`. **No legal affiliation with YouTube, Google, SmartTube, NewTube, MeeTube, SponsorBlock, DeArrow, Return YouTube Dislike, or other third parties is claimed.**
