<h1 align="center">
  <img alt="Icon" width="75" src="img/icons/web/icon-192.png">
  <br>
  TarnDSP
  <br>
</h1>
<h4 align="center">A faster, cleaner, system-wide JamesDSP fork for non-rooted Android devices (Android 10–16)</h4>

<p align="center">
  <img alt="Android 10-16" src="https://img.shields.io/badge/Android-10--16%20(arm64)-3ddc84">
  <img alt="16 KB aligned" src="https://img.shields.io/badge/16%20KB%20Pages-Aligned-4c8bf5">
  <img alt="APK Size" src="https://img.shields.io/badge/APK-~12%20MB-6d8b74">
  <img alt="Updates" src="https://img.shields.io/badge/Updates-GitHub%20Releases-8b5cf6">
  <img alt="License" src="https://img.shields.io/badge/License-GPL--3.0-blue">
</p>

<p align="center">
  <a href="#whats-changed-vs-upstream-rootlessjamesdsp">What's changed</a> •
  <a href="#themes-typography--dead-space-grain">Themes &amp; grain</a> •
  <a href="#app-support--limitations">App support</a> •
  <a href="#benchmarks-vs-upstream-rootlessjamesdsp-1614">Benchmarks</a> •
  <a href="#under-the-hood-technical-details">Technical notes</a> •
  <a href="#credits--built-on">Credits</a>
</p>

> **Personal project:** Built and tuned as a hobby fork for my own Android phone and tablet, shared here as-is. Uses its own package ID (`com.sphelos.tarndsp`) so it can install side-by-side with upstream. Built directly on [RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP) by Tim Schneeberger (@ThePBone) and [libjamesdsp](https://github.com/james34602/JamesDSPManager) by James Fung (@james34602).

<p align="center">
  <img alt="Main screen with live HUD" width="230" src="img/crop_main.png">
  <img alt="Look and feel palettes" width="230" src="img/crop_themes.png">
  <img alt="Experimental Shizuku Submix" width="230" src="img/crop_submix.png">
</p>

---

## What's Changed vs. Upstream RootlessJamesDSP

- **Paper-backed DSP upgrades (`v0.4.0`–`v0.4.1`):** De-cramped **Vicanek (2016) Matched PEQ**, **3 ms Lookahead True-Peak Limiter** (4× inter-sample peak guard for DACs & Bluetooth codecs), **ADAA-1 Vacuum Tube** (DAFx-16, ~2× lighter CPU), **ISO 226:2023 Dynamic Loudness** (Zavalishin TPT/ZDF shelving filters driven by live Android volume), optional **Ear Safety & Hearing Guard** (IEC 61672-1 A-weighting, Instant Spike Guard, WHO / ITU-T H.870 7-day dose tracker & Smart Auto-Guard), lazy single-mode Crossfeed, and thread-safe effect locking. See [`docs/DSP_ARCHITECTURE.md`](docs/DSP_ARCHITECTURE.md) for all citations & 18/18 automated native tests.
- **Much lower latency & RAM:** Halved output buffer with Android FastMixer (~4× lower output latency), ~45–55% less RAM in Normal Mode, lazy-loaded Crossfeed HRTF assets (`-1.08 MB` compiled C bloat), true `0%` CPU idle sleep, and a ~12 MB `arm64-v8a` APK.
- **Shizuku Submix mode (`TEST`):** Optional Shizuku mode that captures **unpatched Play Store Spotify** and other capture-blocked apps with no Screen Share prompt, no casting icon, and normal volume buttons.
- **Smooth audio, App filter & everyday controls:** Click-free 12 ms fades on bypass/preset switches, 1-tap Quick Preset strip, tap-to-type exact slider numbers with `0 dB` haptic detents, **Blacklist / Exclusive** App filter, and real game & built-in speaker auto-bypass.
- **AutoEQ Convolver:** Generates 48 kHz minimum-phase headphone correction impulses on-device from AutoEQ profiles, with built-in Warmth (105 Hz) & Air (8 kHz) shelf tuning.
- **Dedicated *Monitor & alerts* controls:** Full per-item toggles for both the **In-app live monitor** (L/R dB peaks, sample rate/latency, drop/Submix badges, Bypass button, quick presets) and the **Notification shade monitor** (`0 Hz` event-driven by default so it doesn't wake SystemUI).
- **Liquid Glass dock & adaptive phone/tablet UI (`v0.5.0`):** Floating frosted **Liquid Glass** bottom dock & 3-dot popover with live GPU backdrop blur (Android 12+), grouped DSP deck with 1-tap category filters, pinned control rail on landscape/tablets (`w600dp+`), plain-English `(i)` explainers, Easy vs. Full DSP Studio modes, and Android 15/16 survival fixes.
- **Privacy-first opt-in Crash Reporter & GitHub auto-updater:** Optional zero-SDK crash reporter (100% **off by default**, separate device-info switch also off by default, exact JSON payload preview in Settings) plus built-in GitHub Releases updater (*Settings → About*).

---

## Themes, Typography & Dead-Space Grain

Includes **6 matte mineral palettes** (*Sailor & Tangerine*, *Summerwood & Wreath*, *Woodland & Sage*, *River Delta*, *Amethyst Mineral*, *Hydrangea Matte*), a saveable **Custom Studio** color builder (Android 11+), Pure Black AMOLED mode, Swiss Sans + JetBrains Mono (or Full Monospace), and a **live visual carousel of 10 stationary edge-to-edge surface textures** (*Clean matte*, *Brushed anodized*, *Acoustic grille*, *Soft silk waves*, *Acoustic fabric*, *Studio dot grid*, *Velvet matte*, *Marble vein*, *Film grain*, and *Rock grain*) in *Subtle / Balanced / Expressive* strength:

<p align="center">
  <img alt="Marble Vein, Film Grain, and Rock Grain textures side by side" width="700" src="img/grains_triptych.png">
</p>

---

## App Support & Limitations

### Normal Mode (MediaProjection)
- Works without Shizuku or root on YouTube, YouTube Music, Apple Music, Poweramp, Deezer, Twitch, and most standard media apps.
- Apps that block Android screen-audio capture (stock Spotify, Chrome, SoundCloud) remain unprocessed unless patched.
- On Android 15+, enable **Disable screen share protection** in Developer Options if system notifications hide while capturing.

### Shizuku Submix Mode (`TEST`)
- Captures **unpatched Play Store Spotify**, Chrome, and other capture-blocked media apps directly.
- Needs no Screen Share dialog and shows no status-bar casting icon.
- Hardware volume buttons, Bluetooth/USB/speaker auto-switching, App Blocklist, and phone calls work normally.
- Requires **Shizuku** running in the background. After a reboot (before Shizuku is started again), the app automatically falls back to Normal Mode.

> **Note:** Avoid stacking multiple system-wide FX apps (such as Wavelet) at the same time.

---

## Benchmarks vs. Upstream RootlessJamesDSP 1.6.14

Conservative figures measured head-to-head on the same phone against upstream `me.timschneeberger.rootlessjamesdsp` (v1.6.14) using [`tools/bench_device.py`](tools/bench_device.py). Results vary by device and active effects.

| Metric (Background, Screen on Home) | Upstream 1.6.14 | TarnDSP (Normal) | TarnDSP (Submix `TEST`) |
|---|---:|---:|---:|
| Output track latency (AudioFlinger) | ~358 ms | **~80 ms** *(~4× lower)* | **~80 ms** *(~4× lower)* |
| App memory (Total PSS / Native PSS) | ~189–235 / 132–171 MB | **~99 / 46 MB** *(~50% less)* | ~85+60\* / 41 MB |
| Idle standby wakeups / sec | ~18–20 /s | **< 1 /s** *(0.1 /s)* | **< 1 /s** *(0.2 /s)* |
| Idle standby CPU | ~0.2% | **~0.0%** | **~0.0%** |
| Active DSP app CPU (same preset) | ~13.0% | **~10.7%** | ~15.7%\* |
| Active audio underruns / drops | 0 (steady) | **0** | **0** |
| Installed APK size | 37 MB (univ.) / ~31 MB | **12 MB** (`arm64`) | **12 MB** (`arm64`) |
| Captures unpatched Play Store Spotify | No | No | **Yes** |

*\*Submix runs a separate `:submix` helper (~60 MB RAM, ~1.4% CPU while active) that exits and frees RAM immediately when stopped. Note on cold launch: fresh install takes ~470–490 ms (with procedural texture) vs. ~395 ms on warm AOT-compiled upstream.*

### Test Parameters
- **Device & OS:** Xiaomi 14T (Dimensity 8300-Ultra), Android 16 (HyperOS 3)
- **Audio format:** `48 kHz`, `32-bit float PCM`, `2048`-sample buffer (`~21 ms` chunk)
- **Identical DSP chain on all builds:** Limiter (`-0.10 dB`, `28.02 ms`), Post gain `0.00 dB`, Dynamic Bass Boost ON (`5.20 dB`), Auto-bypass OFF
- **Playback source:** Continuous Spotify playback in background at muted speaker volume
- **Notification setting:** Default `0 Hz` event-driven mode (optional meters off)
- **Measurement method:** 8–15s windows via `/proc/<pid>/stat`, `/proc/<pid>/task/*/status`, `dumpsys meminfo`, and `dumpsys media.audio_flinger`; native DSP math & concurrency verified by 18/18 host regression tests (`tools/run_dsp_tests.sh`)

---

## Under the Hood (Technical Details)

<details>
<summary>Expand for native DSP, capture architecture, updater &amp; build details</summary>

- **Native DSP & JNI:** Fixed release CMake optimization (`-O2`, stripped `-DDEBUG`), wired AArch64 NEON PFFFT convolver + stereo VacuumTube + native biquad PEQ with Auto-Preamp, zero-copy direct `ByteBuffer` audio loop, and 16 KB ELF page alignment (`zipalign -c -P 16 4`).
- **Latency & memory fixes:** Added `AudioAttributes.FLAG_LOW_LATENCY` with 4100-frame FastMixer output track (vs. 8200-frame upstream), skipped compiling/decoding disabled Liveprog/Convolver/VDC modules (frees ~64 MiB EEL2 compile buffer when off), replaced 50 ms idle polling with event-driven `Condition.await()`, and enabled full R8 + resource shrinking (2 DEX → 1 DEX, lossless FLAC Church IR).
- **Shizuku Submix architecture:** Upgraded Shizuku SDK to `13.1.5`. A `uid=2000` `UserService` registers an `AudioPolicy` (`ROUTE_FLAG_LOOP_BACK`) excluding this app's UID and blocklisted UIDs, streaming 48 kHz 32-bit float PCM over a kernel pipe (`ParcelFileDescriptor`) with `IBinder.DeathRecipient` auto-cleanup and `AudioPlaybackCallback` zero-CPU idle sleep (~40–50 ms wake).
- **Transitions & updater:** 12 ms linear dry↔wet crossfade on bypass/preset/IR changes, real `JLimiter` gain-reduction JNI telemetry, and GitHub Releases API updater in `app/src/rootless/java/.../flavor/UpdateManager.kt` (configured to `Sphelos/TarnDSP` in `AndroidConfig.githubUpdateRepo`, overrideable via `-PgithubUpdateRepo=owner/repo`).

</details>

---

## Credits & Built On

- **RootlessJamesDSP** — [Tim Schneeberger (@ThePBone)](https://github.com/ThePBone/RootlessJamesDSP) (original Android app, rootless architecture & Crowdin translators)
- **libjamesdsp / JamesDSPManager** — [James Fung (@james34602)](https://github.com/james34602/JamesDSPManager) (core DSP engine)
- **AutoEQ** — [Jaakko Pasanen](https://github.com/jaakkopasanen/AutoEq) (MIT-licensed headphone EQ database)
- **Shizuku** — [RikkaApps](https://github.com/RikkaApps/Shizuku) (privileged UserService framework)
- **PFFFT** — Julien Pommier (NEON FFT library)
- **Tachiyomi** — original theming & backup foundation inherited from upstream
