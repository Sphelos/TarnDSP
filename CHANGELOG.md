# TarnDSP — What Changed ✨🎧

A fast, battery-friendly, Android 15/16–ready fork of [ThePBone/RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP), tuned and field-tested on real daily music listening.

---

## v0.4.0 — Research-Backed DSP Upgrades, Adaptive Landscape/Tablet UI & ~37.5k-Line Cleanup

### Studio-Grade DSP Upgrades (Paper-Backed, 15/15 Native Math Tests)
- **Vicanek (2016) Matched Second-Order Biquad PEQ:** Replaced classic bilinear-transform RBJ coefficients with de-cramped matched biquads (`0.000 dB` error at 12 kHz, accurate AutoEQ treble/air shelves up to 20 kHz, **0% extra per-sample CPU**).
- **3 ms Lookahead True-Peak Limiter (ITU-R BS.1770 inspired):** Added 4× Catmull-Rom cubic inter-sample peak detection + O(1) monotonic-deque 3 ms lookahead delay + smooth attack/release envelope (`0.00 dB` overshoot on worst-case `+2.56 dBTP` signals, protecting DACs & Bluetooth AAC/LDAC codecs; classic 0 ms mode still toggleable in Output Control).
- **ADAA-1 Vacuum Tube (DAFx-16):** Replaced 2× crossover oversampling at `>= 40 kHz` with exact algebraic first-order Antiderivative Antialiasing (`(xₙ² + xₙxₙ₋₁ + xₙ₋₁²) / 3`) vectorized in ARM64 NEON — roughly **2× lighter CPU** with warm, alias-free 2nd harmonics.
- **ISO 226:2023 Dynamic Equal-Loudness Compensation:** New DSP module tracking live Android media volume (`AudioManager.getStreamVolumeDb()`) to smoothly boost deep bass (85 Hz) and subtle air (9.5 kHz) at quiet night-listening volumes using click-free **Zavalishin TPT/ZDF** state-variable shelving filters.
- **Ear Safety & Hearing Guard (IEC 61672-1 / WHO ITU-T H.870 — Configurable & Disableable):** Optional opt-in hearing protection suite combining an IEC 61672-1 A-weighted real-time level meter, **Instant Spike & Surprise Guard** (catches loud screams, ads, and hot presets), rolling **7-day WHO safe-listening sound dose tracker**, per-headphone max SPL calibration memory, optional **Smart Auto-Guard** sustained ceiling, optional ear-break reminders, automatic phone-speaker pause, and a subtle Live HUD `~dBA · dose%` badge. Zero CPU & zero tracking when switched off.

### UI Navigation, Plain-English Explainers & Landscape / Tablet Layouts
- **Signal-Flow Grouping & Category Filter:** Organized DSP cards into four clear groups (*Output & dynamics*, *Tone & equalization*, *Space & imaging*, *Studio & labs*) with 1-tap filter chips (`All`, `Dynamics`, `Tone & EQ`, `Space`, `Studio`).
- **Plain-English `(i)` Explainers Everywhere:** Every DSP card now shares the subtle `(i)` button pattern from Settings explaining what each processor does in everyday words.
- **Responsive Landscape & Tablet (`w600dp+`) Layouts:** Added a Material 3 Supporting-Pane split layout with a pinned left control rail (Live HUD, 1-tap Bypass, Category Filter, Quick Presets) alongside the scrollable DSP deck, plus comfortable centered max-width reading columns for Settings and Onboarding.

### Codebase Diet & Documentation
- **~37,700 dead/duplicate lines removed:** Deduplicated `dr_flac`/`dr_wav`/`dr_mp3`, `libsamplerate`, and `cpthread` between `libjdspimptoolbox` and `libjamesdsp`, pruned uncompiled native files, and dropped unused `root`/`plugin`/`full`/Crashlytics/fastlane upstream scaffolding.
- **Cleaner Kotlin architecture:** Extracted `AudioFrameProcessor` (deduplicating MediaProjection & Shizuku Submix DSP loops) and `LiveHudController`.
- **Sourced technical docs:** Added [`docs/DSP_ARCHITECTURE.md`](docs/DSP_ARCHITECTURE.md) with repo map, signal chain diagram, and full paper citations.

---

## Measured Wins (Xiaomi 14T · Android 16 · arm64-v8a)

| Area | Original Upstream | TarnDSP | Improvement |
|---|---:|---:|---|
| **End-to-end AudioFlinger latency** | `595.2 ms` | **`159.7 ms`** (`96.0` out + `63.7` in) | **3.7× lower latency** |
| **Audio underruns / glitches** | `40,978` | **`0 drops`** | **Silky smooth** |
| **Active DSP CPU (DBB + Tube + Convolver)** | `11.1%` (pre-NEON) | **`3.0%`** (screen-off total!) | **3.7× lighter** |
| **Foreground UI + GPU CPU** | `25.9%` | **`4.5%`** | **~6× cooler** |
| **Idle power when paused** | Stuck active forever | **`0.0%` CPU / Standby** | **Zero idle drain** |
| **Native RAM (PSS + Swap)** | `117.0 MB` (`95.2 MB` swap) | **`46.4 MB`** (`0.1 MB` swap) | **−60% RAM** |
| **APK Size (arm64-v8a)** | `31.0 MB` (2 DEX) | **`11.0 MiB` (`11.6 MB`, 1 DEX)** | **−63% smaller** |

---

## What's Inside (Plain-English Changelog)

### ⚡ Faster, Lighter DSP Engine (`libjamesdsp`)
- **Proper release optimization:** Removed upstream's leftover `-DDEBUG` / `-O2` flags and enabled `-O3 -ftree-vectorize` with NDK r28 and full **16 KB ELF page alignment** for Android 15/16+.
- **ARM64 NEON Convolver (PFFFT):** Upgraded `FFTConvolver2x2` to SIMD-accelerated PFFFT (verified `-135.0 dB` precision vs direct convolution) and fixed the `blockSize = 128` partition bug.
- **ARM64 NEON Vacuum Tube + Fast Dynamic Bass Boost:** Vectorized the 6-band Linkwitz-Riley crossover across stereo L/R in `float64x2_t`, specialized DBB's `SVFPeak` loop, and made delay-line indexing branchless.
- **64-bit Native Parametric EQ:** Added a dedicated time-domain DF2T stereo biquad PEQ (up to 64 bands + preamp) with EqualizerAPO `+` gain & `LSQ`/`HSQ` fixes, rotation fixes, and a **1-tap Auto-Preamp** chip.
- **Zero-copy audio path & AArch64 FTZ:** Added direct `ByteBuffer` JNI processing (`processFloatDirect` / `processInt16Direct`) and hardware flush-to-zero (`FPCR.FZ`) to prevent subnormal CPU spikes, plus fixed 6 JNI leaks and thread-safety issues.

### 🔋 Battery & RAM Diet
- **Lazy native allocations (~66 MB saved):** EEL2 VM (~64 MB), FFT Compander, Reverb, HRTF blobs, and idle EQ convolvers now allocate *only* when actually turned on — and turning Liveprog off immediately frees its 64 MB VM.
- **True Suspend-on-Idle:** Fixed `DumpManager` + `AudioService` session detection (`state:started` / `State: Active`) and replaced busy-wait sleep loops with an event-driven `Condition` wait plus a **1.5-second PCM silence gate** — paused playback drops straight to `0.0%` CPU and `Standby: yes`.
- **Half the binder IPC:** Once the preferred dump provider works on a device, `DumpManager` stops firing a redundant fallback `dumpsys media.audio_policy` call on every idle poll.

### 🎯 Lower Latency & Rock-Solid Stability
- **FastMixer low-latency audio:** Switched to `USAGE_MEDIA` / `CONTENT_TYPE_MUSIC`, `PERFORMANCE_MODE_LOW_LATENCY`, `FLAG_LOW_LATENCY`, `THREAD_PRIORITY_URGENT_AUDIO` (`nice -19`), a snappier `2048`-sample default buffer, and tuned `AudioRecord` buffering.
- **Android 15/16 survival fixes:** Switched service to `START_NOT_STICKY`, lowered the persistent notification channel to `IMPORTANCE_LOW`, fixed Android 14+ Quick Settings Tile `PendingIntent` + live subtitle, fixed notification intents, and added a battery-optimization prompt for Rootless mode.

### 🎛️ Quality-of-Life Features
- **Live Telemetry Mini-HUD:** Shows live `Active / Idle / Bypassed` state, **real-time underrun (`drops`) counter**, sample rate, buffer latency, L/R peak dB meters, `CLIP` warning badge, and a **1-tap Bypass / Resume** A/B button — without triggering UI relayout storms.
- **Auto-Bypass for Games & Speaker:** Optional automatic bypass when launching games (`USAGE_GAME`) or switching to the phone's built-in speaker.
- **Notification 1-tap Bypass:** Toggle DSP on/off straight from the persistent notification or Quick Settings tile.
- **FLAC IR import support:** Import `.flac` impulse responses directly via file open/share.

### 📦 Tiny, Clean APK (`31 MB → 11.6 MB`)
- **Fixed upstream R8 blocker:** Removed the mistakenly applied Rikka Refine transform plugin from `:hidden-api-refined`, unlocking full **R8 shrinking + resource shrinking** (shrinking 18.6 MB multi-DEX down to a single 5.5 MB `classes.dex`).
- **Lossless IR compression:** Converted bundled `Church.wav` (`7.4 MB`) to bit-exact lossless `Church.flac` (`0.95 MB`).
- **Static Crashlytics stub:** Linked `crashlytics-connector` statically, removing the redundant `330 KB` `.so` from F-Droid/FOSS builds.
