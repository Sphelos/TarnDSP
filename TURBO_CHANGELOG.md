# RootlessJamesDSP Turbo — What Changed ✨🎧

A fast, battery-friendly, Android 15/16–ready fork of [ThePBone/RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP), tuned and field-tested on real daily music listening.

---

## Measured Wins (Xiaomi 14T · Android 16 · arm64-v8a)

| Area | Original Upstream | Turbo Fork | Improvement |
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
