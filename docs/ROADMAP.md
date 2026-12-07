# TarnDSP — Roadmap (`v0.5.0` & Beyond) ✨🎧

Planned work grouped for the next meaningful release (`v0.5.0`), following TarnDSP's batch-release and plain-English documentation guidelines.

---

## `v0.5.0` — Privacy-First Crash Reporting, Native Diet & Toolchain Refresh

### 1. Opt-In Anonymous Crash Reporter *(Done on `main`)*
- Zero-SDK Java/Kotlin + Android 11+ native tombstone (`ApplicationExitInfo`) crash capture.
- Strictly **off by default** with a separate toggle for device/setup details (also off by default), one-time onboarding/upgrade prompt, and exact JSON sample preview in *Settings → Misc → Privacy*.
- Backed by the hardened Cloudflare Worker (`tarndsp-crash.sphelos.workers.dev`) with 16-bit SHA-256 Proof-of-Work, rate limiting, PII scrubbing, crash grouping, and daily outbound triage in `hpdevkev`'s TarnDSP Watcher.

### 2. Native Code & APK Diet *(Done on `main`)*
- **Move `binaryBlobs.c` (`1.08 MB`) out of compiled C into `assets/`:** Extracted the embedded Crossfeed HRTF `.flac` blobs into `assets/hrtf_short.flac` & `assets/hrtf_long.flac`, loaded lazily only when Crossfeed HRTF/Surround is turned on.
- **Remove dead Crashlytics leftovers:** Deleted the unused `libcrashlytics-connector` C++ stub and legacy `CrashlyticsImpl` Kotlin hooks now that TarnDSP has its own zero-SDK opt-in Crash Reporter.

### 3. Build & Repo Polish *(Done on `main`)*
- **Gradle / Kotlin modernization:** Removed legacy `kapt` (pure `ksp` now) and cleared AGP 9 deprecation warnings (`buildFeatures.buildConfig = true`, `layout.buildDirectory`).
- **Cleaner GitHub language stats (`.gitattributes`):** Marked vendored third-party C math libraries (`eel2`, `generalDSP`, `libjdspimptoolbox`, `codeview`, `hidden-api-stubs`) as `linguist-vendored` so GitHub reflects TarnDSP's real Kotlin + custom DSP balance.

### 4. UI Polish, Texture Carousel & Monitor Controls *(Done on `main`)*
- **Solid bottom bar (`embed` FAB):** Eliminated the transparent bottom bar cutout so scrolled DSP card text never peeks beneath the power button.
- **Stationary edge-to-edge background textures:** Removed duplicate fragment-level background painting and wired safe edge-to-edge window insets in `BaseActivity`, fixing moving textures during Settings transitions and boxed borders in landscape/tablet layouts.
- **10-style live Surface Texture Carousel:** Added *Brushed anodized*, *Acoustic grille*, *Soft silk waves*, *Acoustic fabric*, *Studio dot grid*, and *Velvet matte* alongside *Clean matte*, *Marble vein*, *Film grain*, and *Rock grain* in a horizontal card carousel matching the Theme picker.
- **Dedicated *Monitor & alerts* Settings page:** Split live monitor and notification controls out of *Audio processing* with full per-element toggles for both the in-app Live HUD and the shade notification.

### 5. Room for Extra Ideas
- Any new audio tweaks, UI polish, or bug reports caught by the Watcher / Crash Reporter while running `v0.4.1`!
