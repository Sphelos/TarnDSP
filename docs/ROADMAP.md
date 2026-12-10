# TarnDSP — Roadmap (`v0.6.0` & Beyond) ✨🎧

Completed milestones and planned work for future releases, following TarnDSP's batch-release and plain-English documentation guidelines.

---

## `v0.5.0` *(Shipped!)* — Liquid Glass Dock, 10 Surface Textures, Monitor Controls, Crash Reporter & Native Diet

### 1. Opt-In Anonymous Crash Reporter *(Shipped in `v0.5.0`)*
- Zero-SDK Java/Kotlin + Android 11+ native tombstone (`ApplicationExitInfo`) crash capture.
- Strictly **off by default** with a separate toggle for device/setup details (also off by default), one-time onboarding/upgrade prompt, and exact JSON sample preview in *Settings → Misc → Privacy*.
- Backed by the hardened Cloudflare Worker (`tarndsp-crash.sphelos.workers.dev`) with 16-bit SHA-256 Proof-of-Work, rate limiting, PII scrubbing, crash grouping, and daily outbound triage.

### 2. Native Code & APK Diet *(Shipped in `v0.5.0`)*
- **Move `binaryBlobs.c` (`1.08 MB`) out of compiled C into `assets/`:** Extracted the embedded Crossfeed HRTF `.flac` blobs into `assets/hrtf_short.flac` & `assets/hrtf_long.flac`, loaded lazily only when Crossfeed HRTF/Surround is turned on.
- **Remove dead Crashlytics leftovers:** Deleted the unused `libcrashlytics-connector` C++ stub and legacy `CrashlyticsImpl` Kotlin hooks now that TarnDSP has its own zero-SDK opt-in Crash Reporter.

### 3. Build & Repo Polish *(Shipped in `v0.5.0`)*
- **Gradle / Kotlin modernization:** Removed legacy `kapt` (pure `ksp` now) and cleared AGP 9 deprecation warnings (`buildFeatures.buildConfig`, `layout.buildDirectory`).
- **Cleaner GitHub language stats (`.gitattributes`):** Marked vendored third-party C math libraries (`eel2`, `generalDSP`, `libjdspimptoolbox`, `codeview`, `hidden-api-stubs`) as `linguist-vendored` so GitHub reflects TarnDSP's real Kotlin + custom DSP balance.

### 4. Liquid Glass Dock, Texture Carousel & Monitor Controls *(Shipped in `v0.5.0`)*
- **Floating Liquid Glass dock & 3-dot popover:** Replaced the solid bottom bar on the start screen with a floating GPU-blurred Liquid Glass dock (`LiquidGlassView`) and matching Liquid Glass 3-dot popover menu so scrolling cards and sliders refract smoothly behind the controls with zero hard cutoff.
- **Stationary edge-to-edge background textures:** Removed duplicate fragment-level background painting and wired safe edge-to-edge window insets in `BaseActivity`, fixing moving textures during Settings transitions and boxed borders in landscape/tablet layouts.
- **10-style live Surface Texture Carousel (AMOLED-calibrated):** Added *Brushed anodized*, *Acoustic grille*, *Soft silk waves*, *Acoustic fabric*, *Studio dot grid*, and *Velvet matte* alongside *Clean matte*, *Marble vein*, *Film grain*, and *Rock grain* in a horizontal card carousel with density-aware scaling and crisp *Subtle* / *Balanced* / *Expressive* contrast.
- **Dedicated *Monitor & alerts* Settings page:** Split live monitor and notification controls out of *Audio processing* with full per-element toggles for both the in-app Live HUD and the shade notification.

---

## `v0.6.0` *(In Progress on `main`)*

### 1. Angular Control Deck & Divider Cleanup *(Done)*
- **Effect Groups Switch Bank:** Connected 5-segment angular hardware switch bank (`ALL | DYN | EQ | SPC | LAB`) with an active readout bar inside its own tile.
- **Draggable Profiles Pad Matrix:** Separate angular tile with a pinned full-width `P00 · NONE` bar at the top (when a `None` preset exists) above a 2-column wrapping grid (`P01`, `P02`, …) supporting long-press drag reordering saved to preferences.
- **Zero thin dividers & solid glass dock:** Removed the tablet rail vertical hairline and Settings horizontal dividers, and stopped touch events from falling through the empty space of the floating Liquid Glass dock.

### 2. Seedable & Auto-Randomizable Surface Textures *(Done)*
- Deterministic numeric seed support (`0` = classic default, `1..999999`) across all procedural textures, saved favorite seed chips in *Settings → Look & feel → Pattern seed*, and a *Randomize on app open* switch that rolls before the window draws.

### 3. Event-Driven Single-Stream Audio Guard & Duplicate-FX Detector *(Done)*
- Fixed Speaker ↔ Bluetooth routing handoff races and dropped follow-up polls so TarnDSP stays the sole audible stream.
- Strictly event-driven (`AudioStreamGuard`, 3-second cooldown, zero polling loops or idle wakeups) with a dismissible plain-English banner when another app runs conflicting system effects (e.g., built-in Loudness Enhancer) or remains unmuted.

### 4. Upcoming
- Any further audio tweaks, UI polish, or bug reports caught by the Watcher / opt-in Crash Reporter before cutting `v0.6.0`.
