# TarnDSP — Roadmap (`v0.5.0` & Beyond) ✨🎧

Planned work grouped for the next meaningful release (`v0.5.0`), following TarnDSP's batch-release and plain-English documentation guidelines.

---

## `v0.5.0` — Privacy-First Crash Reporting, Native Diet & Toolchain Refresh

### 1. Opt-In Anonymous Crash Reporter *(Done on `main`)*
- Zero-SDK Java/Kotlin + Android 11+ native tombstone (`ApplicationExitInfo`) crash capture.
- Strictly **off by default** with a separate toggle for device/setup details (also off by default), one-time onboarding/upgrade prompt, and exact JSON sample preview in *Settings → Misc → Privacy*.
- Backed by the hardened Cloudflare Worker (`tarndsp-crash.sphelos.workers.dev`) with 16-bit SHA-256 Proof-of-Work, rate limiting, PII scrubbing, crash grouping, and daily outbound triage in `hpdevkev`'s TarnDSP Watcher.

### 2. Native Code & APK Diet
- **Move `binaryBlobs.c` (`1.08 MB`) out of compiled C into `assets/`:** Extract the embedded Crossfeed HRTF `.flac` blobs into raw asset files loaded lazily only when Crossfeed HRTF/Surround is turned on (~500 KB smaller `libjamesdsp.so`, faster native builds, cleaner repo).
- **Remove dead Crashlytics leftovers:** Delete the unused `libcrashlytics-connector` C++ stub and legacy `CrashlyticsImpl` Kotlin hooks now that TarnDSP has its own zero-SDK opt-in Crash Reporter.

### 3. Build & Repo Polish
- **Gradle / Kotlin modernization:** Drop legacy `kapt` (migrate fully to `ksp`), resolve AGP 9 deprecation warnings (`buildFeatures.buildConfig = true`, `layout.buildDirectory`), and refresh Kotlin/KSP versions cleanly.
- **Cleaner GitHub language stats (`.gitattributes`):** Mark vendored third-party C math libraries (`pffft`, `HPFloat`, `eel2`) as `linguist-vendored` so GitHub reflects TarnDSP's real Kotlin + custom DSP balance.

### 4. Room for Extra Ideas
- Any new audio tweaks, UI polish, or bug reports caught by the Watcher / Crash Reporter while running `v0.4.1`!
