# TarnDSP — What Changed ✨🎧

A fast, battery-friendly, Android 15/16–ready fork of [ThePBone/RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP), tuned and field-tested on real daily music listening.

---

## v0.4.0 — Better Sound, Optional Ear Safety, Tablet Split View & Big Code Cleanup

### Better Sound Quality (15/15 Automated Audio Math Tests Passing)
- **Accurate treble in Parametric EQ:** Upgraded the digital equalizer filters so high-frequency boosts and AutoEQ air bands stay accurate all the way up to 20 kHz instead of getting squeezed near the top — with zero extra CPU cost ([Vicanek 2016](https://vicanek.de/articles/BiquadFits.pdf), [Orfanidis 1997](https://www.aes.org/e-lib/browse.cfm?elib=7957)).
- **Cleaner loud hits & zero Bluetooth clipping:** Added a 3 ms lookahead true-peak limiter that checks 4× between digital samples so DACs and Bluetooth codecs (AAC/LDAC) stop clipping on sudden hits. Classic 0 ms mode is still toggleable in *Output control* for rhythm games ([ITU-R BS.1770](https://www.itu.int/rec/R-REC-BS.1770)).
- **Lighter, smoother Vacuum Tube warmth:** Replaced heavy 2× oversampling with antiderivative antialiasing so tube warmth stays clean and alias-free using roughly half the CPU ([Parker, Zavalishin & Le Bivic, DAFx-16](https://www.dafx.de/paper-archive/2016/dafxpapers/20-DAFx-16_paper_41-PN.pdf)).
- **Full sound at quiet volumes (Dynamic Loudness):** Watches your live Android media volume and gently restores warm low bass (85 Hz) and subtle air (9.5 kHz) for late-night listening while staying completely flat at full volume, with zero clicks during volume changes ([ISO 226:2023](https://www.iso.org/standard/83117.html), [Zavalishin VA Filter Design](https://www.discodsp.net/VAFilterDesign_2.1.2.pdf)).
- **Optional Ear Safety & Hearing Guard (off by default):** Estimates real listening loudness and tracks your rolling 7-day safe listening budget, catches sudden loud spikes (screams, ads, hot presets), remembers max SPL per headphone, offers Monitor / Gentle nudge / Smart Auto-Guard modes, pauses on phone speakers, and adds an optional Live HUD badge ([IEC 61672-1](https://webstore.iec.ch/publication/5708), [WHO / ITU-T H.870](https://www.itu.int/rec/T-REC-H.870)).

### Easier Layout for Phones, Landscape & Tablets
- **Clear sections & quick filters:** Grouped DSP cards into *Output & dynamics*, *Tone & equalization*, *Space & imaging*, and *Studio & labs* with 1-tap filter chips.
- **Plain-English `(i)` explainers everywhere:** Every DSP card now explains what it does in everyday words.
- **Side-by-side layout for landscape & tablets (`w600dp+`):** Pinned left control rail (live meter, filter chips, quick presets) beside a comfortable-width DSP deck, plus centered reading columns for Settings and Onboarding.

### Code Restructuring & Big Cleanup (−34,200 Net Lines)
- **Removed ~37,700 lines of old and duplicate code:** Deduplicated shared native audio decoders (`dr_flac`, `dr_wav`, `dr_mp3`), resampler (`libsamplerate`), and threading code, pruned uncompiled C++ leftovers, and removed unused upstream flavors (`root`, `plugin`, `full`/Crashlytics, `preview`), Fastlane, and Crowdin scaffolding.
- **Cleaner app structure:** Extracted `AudioFrameProcessor` (shared silence scanning, click-free bypass crossfades, and telemetry) and `LiveHudController` so the core service and main UI stay tidy and maintainable.
- **Sourced documentation:** Added [`docs/DSP_ARCHITECTURE.md`](docs/DSP_ARCHITECTURE.md) with repo map, signal-chain overview, and clickable links to every paper and standard used.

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
