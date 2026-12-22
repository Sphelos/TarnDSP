# TarnDSP — Architecture & DSP Paper References

A concise, self-contained guide to TarnDSP's codebase layout, real-time audio signal chain, and the peer-reviewed audio DSP literature backing its algorithms. Designed for both human contributors and AI coding agents.

---

## 1. Repository Map

```text
app/src/main/
├── cpp/
│   ├── CMakeLists.txt                       # -O3 -flto=thin -Wl,-Bsymbolic-functions, 16 KB ELF alignment
│   ├── libjamesdsp/.../jdsp/                # Vendored & patched C11 DSP engine
│   │   ├── jdspController.c                 # Signal chain dispatch & lifecycle
│   │   ├── jdsp_header.h                    # Core structs (JLimiter, ParametricEQ, VacuumTube, DynamicLoudness, VirtualBass, HearingMatch)
│   │   └── Effects/
│   │       ├── parametricEQ.c               # Vicanek (2016) matched 64-bit NEON stereo biquad PEQ
│   │       ├── hearingMatch.c               # Independent asymmetric 5-band Vicanek PEQ for per-ear comfort match
│   │       ├── virtualBass.c                # ADAA-1 missing-fundamental Virtual Bass (zero-alloc, RTSan-clean)
│   │       ├── loudness.c                   # ISO 226:2023 Dynamic Loudness (Zavalishin TPT/ZDF + coeff cache)
│   │       ├── vacuumTube.c                 # ADAA-1 (DAFx-16) NEON stereo vacuum tube
│   │       ├── dynamic.c                    # 3 ms Lookahead ITU-R BS.1770-5 NEON True-Peak Limiter + NEON Gammatone Compander
│   │       ├── dbb.c                        # Fast-path Dynamic Bass Boost
│   │       ├── earSafety.c                  # IEC 61672-1 A-weighting, Spike Guard, Smart Auto-Guard & NaN/Inf recovery
│   │       ├── convolver1D.c                # NEON PFFFT partitioned convolver
│   │       ├── modernReverb.c               # Hadamard FDN reverb with velvet-noise early diffusion
│   │       └── eel2/                        # Lazy-loaded EEL2 VM + shared dr_flac/dr_wav/dr_mp3/libsamplerate
│   ├── libjamesdsp-wrapper/                 # JNI zero-copy direct ByteBuffer bridge & lazy HRTF asset loader
│   └── libjdspimptoolbox/                   # Impulse response loader/resampler (shares codecs from libjamesdsp)
├── assets/                                  # Lazy-loaded Crossfeed HRTF FLAC blobs (hrtf_short.flac, hrtf_long.flac)
├── java/.../rootlessjamesdsp/
│   ├── service/
│   │   ├── RootlessAudioProcessorService.kt # Capture lifecycle (MediaProjection & Shizuku Submix) + volume/routing hooks
│   │   ├── AudioFrameProcessor.kt           # Shared zero-copy silence gate, 12 ms crossfade & telemetry
│   │   └── ShizukuSubmixUserService.kt      # AudioPolicy LOOP_BACK capture with 0% CPU idle sleep
│   ├── interop/
│   │   ├── JamesDspBaseEngine.kt            # Preference cache -> native engine synchronization
│   │   └── JamesDspLocalEngine.kt           # JNI handle owner
│   ├── fragment/
│   │   ├── DspFragment.kt                   # Rectangular frosted glass deck, swipe-right-to-hide & responsive split layout
│   │   ├── LiveHudController.kt             # Expandable top glass monitor & 0 Hz idle gating via ACTION_IDLE_STATE_CHANGED
│   │   ├── HearingMatchDialogFragment.kt    # Guided 2-minute per-ear tone check (-72..-18 dBFS) + >70% volume warning
│   │   └── PreferenceGroupFragment.kt       # Card preference host + AutoEQ Target Blend & Convolver synthesis
│   └── utils/
│       ├── SettingsInfoHelper.kt            # Shared plain-English (i) explainers for DSP cards & Settings
│       ├── AutoEqImpulseGenerator.kt        # 4096-tap minimum-phase FIR with tilt, shelves, Gaussian treble smoothing & loudness match
│       ├── AutoEqResultSorter.kt            # Best-rig AutoEQ sorting (B&K 5128 -> GRAS/oratory1990 -> Rtings/Crinacle -> legacy)
│       ├── CustomFontManager.kt             # Safe .ttf/.otf/.ttc importer, glyph check, FontMetrics clipping guard & cached fallback
│       ├── AnonymousCounterManager.kt       # Opt-out zero-ID daily counter (POST /v1/ping with {"v":"<version>"})
│       ├── FeedbackManager.kt               # Opt-in feedback sender with PII scrubbing, JSON preview & PoW
│       ├── CrashReportManager.kt            # Opt-in Java/native crash reporter with PII scrubbing & PoW
│       ├── HyperOsSoundHelper.kt            # Conditional 1-tap MiSound / Dolby Atmos shortcut on Xiaomi/HyperOS
│       ├── SurfaceTextureEngine.kt          # GPU-cached procedural matte textures (off-frame-1 render)
│       ├── UiMotion.kt                      # Shared easing, press feedback & card transitions
│       └── UiLabBridge.kt                   # uiLab-only live preview broadcasts; disabled in release/debug
└── res/
    ├── layout/                              # Portrait phone layouts (6 dp outer / 4 dp inner glass)
    ├── layout-w600dp/                       # Adaptive landscape & tablet two-pane / constrained layouts
    └── xml/                                 # DSP card & Settings preference schemas

app/src/test/                                # 60 JVM unit tests (AutoEQ, fonts, counter, stability advisor, storage, EEL)
tools/
├── dsp_regression_test.c                    # 26 host-side mathematical, stability & concurrency regression tests
├── run_dsp_tests.sh                         # One-command GCC + --sanitizers (Clang ASan/UBSan/TSan) + --rtsan runner
├── fuzz_dsp.cpp                             # libFuzzer + ASan/UBSan stability harness for DSP parameters & audio blocks
├── verify_all.sh                            # One-command local gate: DSP tests, sanitizers, RTSan, fuzzer, JVM tests, privacy & APK checks
├── bench_device.py                          # Real-device latency, CPU, RAM & underrun harness
├── crash-worker/                            # Hardened Cloudflare Worker (POST /v1/crash, /v1/feedback, /v1/ping) + tests
└── ui_lab.sh                                # Local ADB helper for uiLab live previews and screenshots
```

TarnDSP defaults to the OS System sans-serif font, with **Atkinson Hyperlegible** (bundled regular/bold), tuned **Mono** (keeping tabular digits aligned on telemetry), and user-imported **`.ttf`/`.otf`/`.ttc`** fonts via `CustomFontManager.kt` as mutually exclusive options. Studio palette presets supply seed colors for Material palette generation and never alter the DSP signal chain.

---

## 2. Real-Time Audio Signal Chain

```text
System Audio (MediaProjection or Shizuku AudioPolicy LOOP_BACK)
  │
  ▼  Zero-copy Direct ByteBuffer + Fast Silence Gate (AudioFrameProcessor.kt)
  ├─ Vacuum Tube (NEON 6-band LR crossover + ADAA-1 harmonics)
  ├─ Dynamic Range Compander (lazy-allocated FFT)
  ├─ Dynamic Bass Boost (specialized SVFPeak)
  ├─ Virtual Bass / Sub-Bass Illusion (28..cutoffHz TPT SVF + ADAA-1 2nd/3rd harmonics)
  ├─ Multimodal EQ / Arbitrary Response Graphic EQ
  ├─ Parametric EQ (64-band 64-bit Vicanek Matched Biquads + Auto-Preamp)
  ├─ Per-Ear Hearing Match (asymmetric 5-band Vicanek PEQ, 0..+8 dB, -max makeup headroom)
  ├─ Convolver (NEON PFFFT + AutoEQ 4096-tap minimum-phase FIR w/ target blend & smoothing)
  ├─ ViPER-DDC / Liveprog (lazy 64 MiB EEL2 VM)
  ├─ Crossfeed (BS2B / HRTF / Out-of-Head Externalization) -> Stereo Widener -> Reverb (Classic / Modern FDN)
  ├─ Dynamic Equal-Loudness (ISO 226:2023 + Zavalishin TPT/ZDF Shelving SVF)
  ├─ Ear Safety & Hearing Guard (IEC 61672-1 A-Weighting + Spike Guard + Smart Auto-Guard)
  └─ Output Limiter (3 ms Lookahead + 4× ITU-R BS.1770-5 NEON Polyphase True-Peak Brickwall)
  │
  ▼  12 ms Click-Free Dry/Wet Bypass Crossfade -> Low-Latency AudioTrack
```

---

## 3. Research & Paper Sources

### 3.1 De-Cramped Matched Second-Order Biquad PEQ
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/parametricEQ.c` (`computePeqBiquad`)
- **Problem solved:** Standard RBJ Audio EQ Cookbook filters use the bilinear transform (`s -> z`), which compresses the frequency axis near Nyquist (`fs / 2`). At 44.1 / 48 kHz, high-frequency peaking and shelf bands above ~8 kHz (especially AutoEQ air corrections at 10–16 kHz) cramp prematurely toward 0 dB.
- **Technique:** Impulse-invariant pole mapping combined with exact magnitude-squared matching at DC (`ω = 0`), Nyquist (`ω = π`, matching the true analog prototype magnitude `|H_a(j·π/ω₀)|²`), and center frequency (`ω₀`). Runs inside the exact same 5-coefficient 64-bit DF2T inner loop (**0% extra per-sample CPU**), with automatic fallback to RBJ only for degenerate edge cases.
- **Verification:** Test #8 (`vicanek_peq_hf_decramp`) verifies `0.000 dB` peak error at 12 kHz (`+6 dB`, `Q = 1.4`) and accurate analog response at 16 kHz for a 10 kHz high shelf.
- **Sources:**
  - Martin Vicanek, [*Matched Second Order Digital Filters*](https://vicanek.de/articles/BiquadFits.pdf), Technical Note, 2016.
  - Sophocles J. Orfanidis, [*Digital Parametric Equalizer Design with Prescribed Nyquist-Frequency Gain*](https://www.aes.org/e-lib/browse.cfm?elib=7957), *Journal of the Audio Engineering Society (JAES)*, vol. 45, no. 6, pp. 444–455, June 1997.

### 3.2 Lookahead True-Peak Brickwall Limiter
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/dynamic.c` (`JLimiterProcess`, `catmullRomTruePeak4x`)
- **Problem solved:** Zero-lookahead sample-peak limiters step gain down instantaneously when a transient arrives (causing harmonic distortion/crunch) and miss **inter-sample peaks (ISPs)** — continuous analog wave overshoots between discrete samples that clip DACs and lossy Bluetooth codecs (AAC/LDAC/SBC) by 1–3 dB even below `0 dBFS`.
- **Technique:**
  1. **4× ITU-R BS.1770-5 Annex 2 Polyphase FIR True-Peak Detector** runs the published 48-tap (4 phases × 12 taps) oversampling filter vectorized in ARM64 NEON (`12× vfmaq_f32` per channel/sample, ~4.6M stereo MAC/s at 48 kHz), combined with the aligned raw center samples so high-frequency tones near `0.45 Fs` never under-read.
  2. **O(1) Amortized Monotonic-Deque Sliding-Window Maximum** tracks the maximum true peak across a **3.0 ms lookahead horizon** (`144` samples @ 48 kHz), with the 5.875-sample FIR group delay aligned inside the existing lookahead ring buffer (**0 ms extra user latency**).
  3. **Smooth Attack + Configurable Release Envelope** ramps gain reduction ahead of the delayed transient, with a hard ceiling guard (`env >= delayedPeak`) guaranteeing `0.00 dB` overshoot.
  4. Classic 0 ms mode remains user-selectable in Output Control for ultra-low-latency rhythm games.
- **Verification:** Test #9 (`true_peak_lookahead_isp`) and Test #19 (`bs1770_true_peak_align`) verify exact 144-sample latency, `0.00 dB` impulse overshoot, and strict `-1.0 dBTP` (`0.8913`) continuous peak limiting on worst-case `0.25 Fs` and `0.45 Fs` tones.
- **Sources:**
  - ITU-R Recommendation [*BS.1770-5 — Algorithms to measure audio programme loudness and true-peak audio level*](https://www.itu.int/rec/R-REC-BS.1770-5-202311-I/en), Annex 2, International Telecommunication Union, Nov. 2023.
  - S. Mansbridge, S. Finn, and J. D. Reiss, *"Implementation and Evaluation of Autonomous Multi-Track Fader Control"* & AES/DAFx true-peak lookahead limiter design literature.

### 3.3 Antiderivative Antialiasing (ADAA-1) for Vacuum Tube Saturation
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/vacuumTube.c` (`adaa1_square_vec`, `adaa1_square_scalar`)
- **Problem solved:** Applying `f(x) = x²` directly in discrete time folds high-frequency harmonics back across Nyquist as harsh digital aliasing. Previously, `vacuumTube.c` ran **2× oversampling** across all 15 Linkwitz-Riley crossover biquads at 44.1 / 48 kHz to suppress aliasing.
- **Technique:** For the quadratic harmonic generator `f(x) = x²`, its antiderivative is `F₁(x) = x³ / 3`. First-order ADAA simplifies algebraically with exact cancellation:
  ```text
  (F₁(x[n]) - F₁(x[n-1])) / (x[n] - x[n-1]) = (x[n]² + x[n]·x[n-1] + x[n-1]²) / 3
  ```
  Zero divisions, zero epsilon branches, vectorized directly in ARM64 NEON (`float64x2_t`). Because the saturated bands (`b1..b4`) are already crossover-limited below 6 kHz, ADAA-1 removes the need for 2× oversampling at `>= 40 kHz`, cutting Vacuum Tube CPU roughly in half while keeping warm 2nd-harmonic saturation clean.
- **Verification:** Test #10 (`adaa1_vacuum_tube_warmth`) confirms `needOversample == 0` at 48 kHz and clean 2nd-harmonic generation (`H2/H1 ≈ -37.3 dB` on a 1 kHz sine).
- **Sources:**
  - Julian D. Parker, Vadim Zavalishin, and Efflam Le Bivic, [*Reducing the Aliasing of Nonlinear Waveshaping Using Continuous-Time Convolution*](https://www.dafx.de/paper-archive/2016/dafxpapers/20-DAFx-16_paper_41-PN.pdf), *Proceedings of the 19th International Conference on Digital Audio Effects (DAFx-16)*, Brno, Czech Republic, Sept. 2016.

### 3.4 ISO 226:2023 Dynamic Equal-Loudness with Zavalishin TPT/ZDF Shelving Filters
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/loudness.c` + live `AudioManager.getStreamVolumeDb()` tracking in `RootlessAudioProcessorService.kt`
- **Problem solved:** Human hearing loses sensitivity to low bass and upper treble much faster than midrange as playback volume drops (Fletcher-Munson / ISO 226 contours), making music sound thin at quiet night-listening volumes.
- **Technique:**
  1. Tracks real-time media volume attenuation (`0–45 dB` below reference listening level) via Android's `AudioManager.getStreamVolumeDb()` and `VOLUME_CHANGED_ACTION`.
  2. Maps loudness attenuation along **ISO 226:2023** contour slopes into a smooth low shelf (`85 Hz`, `Q = 0.65`, up to `+12 dB`) and subtle air high shelf (`9.5 kHz`, `Q = 0.70`, up to `+3.5 dB`), keeping `1 kHz` midrange at exact `0 dB` reference and scaled by user strength (`0–100%`).
  3. Uses **Zavalishin Topology-Preserving Transform / Zero-Delay Feedback (TPT/ZDF) State-Variable Shelving Filters** with 25 ms exponential parameter slewing so rapid hardware volume rocker sweeps remain 100% click-free, zipper-free, and unconditionally stable.
- **Verification:** Test #11 (`iso226_loudness_contour`) verifies `0.00 dB` flatness at full volume and `+6.36 dB` (60 Hz) / `+1.67 dB` (12 kHz) contour at `-25 dB` attenuation; Test #12 (`iso226_zdf_zipper_free`) sweeps volume attenuation between `0 dB` and `-35 dB` every 128 samples with zero instability or clicks.
- **Sources:**
  - [*ISO 226:2023 — Acoustics — Normal equal-loudness-level contours*](https://www.iso.org/standard/83117.html), International Organization for Standardization, 2023.
  - Leonardo Fierro, Jussi Rämö, and Vesa Välimäki, *"Adaptive Loudness Compensation in Music Listening"*, *Proceedings of the Sound and Music Computing Conference (SMC)*, Aalto University, 2019.
  - Pradeep Prasad, *"A Low Complexity Approach for Loudness Compensation"*, *129th AES Convention*, San Francisco, 2010.
  - Vadim Zavalishin, [*The Art of VA Filter Design*](https://www.discodsp.net/VAFilterDesign_2.1.2.pdf), Native Instruments, rev. 2.1.2 (TPT/ZDF State-Variable Filter formulation).

### 3.5 Partitioned NEON PFFFT Convolution & AutoEQ Target Blending
- **Implementation:** `convolver1D.c`, `TwoStageFFTConvolver.c`, `pffft/`, `AutoEqImpulseGenerator.kt`, `AutoEqResultSorter.kt`
- **Problem solved:** Headphone correction curves can sound too bright, thin, or spiky on a listener's own ears and often come from measurement rigs of varying accuracy. Baking preference tuning directly into the impulse avoids extra real-time EQ stages.
- **Technique:** Synthesizes a 48 kHz / 4096-tap minimum-phase FIR filter via real-cepstrum Hilbert reconstruction (`16384`-point FFT, half-Hann fade), now with optional **preference tilt** (`±1.0 dB/oct` around `1 kHz`), **warmth low shelf** (`105 Hz`, `±6 dB`), **air high shelf** (`8 kHz`, `±4 dB`), **log-frequency Gaussian upper-treble smoothing** (raised-cosine blend from `3.0–4.5 kHz` to tame sharp `>6 kHz` coupler spikes), and **pink-noise-weighted mid-band loudness matching** (`250 Hz–4 kHz`, clamped below `-0.3 dBFS`). Atomic WAV writes prevent half-written impulses. `AutoEqResultSorter.kt` sorts search results by measurement rig quality (`B&K 5128 → GRAS / oratory1990 → Rtings / Crinacle → other → legacy Innerfidelity / HeadRoom`) with a 1-tap A–Z toggle.
- **Verification:** Test #6 (`pffft_convolver`) checks 4096-tap stereo convolution; Test #16 (`convolver_2stage_65k`) verifies 65,536-tap two-stage head+tail PFFFT convolution with zero leaks under LeakSanitizer; Tests #17–18 verify stacked effects and sample-rate switches under ASan + LSan + UBSan; `AutoEqImpulseGeneratorTest` (4 tests) and `AutoEqResultSorterTest` (5 tests) verify blend curves, smoothing, headroom, and rig ordering.
- **Sources:**
  - William G. Gardner, [*Efficient Convolution without Input/Output Delay*](https://www.aes.org/e-lib/browse.cfm?elib=7925), *JAES*, vol. 43, no. 3, pp. 127–136, March 1995.
  - Julien Pommier, [*PFFFT (Pretty Fast FFT)*](https://bitbucket.org/jpommier/pffft/) — SIMD NEON real/complex FFT.
  - Jaakko Pasanen, [*AutoEq*](https://github.com/jaakkopasanen/AutoEq) (MIT License) — real-cepstrum Hilbert minimum-phase FIR synthesis at 48 kHz / 4096 taps.

### 3.6 Ear Safety & Hearing Guard (IEC 61672-1 A-Weighting + WHO / ITU-T H.870 Sound Dose)
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/earSafety.c` + `EarSafetyManager.kt` + live volume/routing hooks in `RootlessAudioProcessorService.kt`
- **Problem solved:** Android's built-in high-volume warning guesses blindly from the volume slider without seeing actual audio loudness or headphone sensitivity, while sudden loud spikes (screams, ads, hot EQ presets) can startle or fatigue ears.
- **Technique:**
  1. **IEC 61672-1:2013 A-Weighting Filter:** 3 cascaded bilinear-transformed biquads with exact pre-warped poles (`20.6 Hz`, `107.7 Hz`, `737.9 Hz`, `12194.2 Hz`) and exact digital `0.000 dB` magnitude normalization at `1000 Hz`.
  2. **Dual Time-Weighted Detectors:** Fast (`125 ms`) for live `~dBA (est.)` metering & **Instant Spike Guard** (`25 ms` attack / `600 ms` release); Slow (`1000 ms`) for musical **Smart Auto-Guard** (`250 ms` attack / `1.8 s` release). Tracks the **louder ear** rather than averaging L/R, with full `NaN`/`Inf` recovery guards on inputs, biquads, power, and gain states.
  3. **WHO / ITU-T H.870 7-Day Sound Dose:** Integrates `10^((dBA - 80) / 10) * dt / 144000` (40 hours/week at `80 dBA` = 100% weekly dose, 3 dB exchange rate, rolling over at **local midnight**, ignoring `< 60 dBA`, muted volume `0`, or built-in phone speakers), paired with per-headphone max SPL calibration memory. Completely opt-in & `0 Hz` idle polling when paused.
- **Verification:** Test #13 (`ear_safety_a_weighting`), Test #14 (`ear_safety_auto_guard`), and Test #15 (`ear_safety_spike_pause`).
- **Sources:**
  - [*IEC 61672-1:2013 — Electroacoustics — Sound level meters — Part 1: Specifications*](https://webstore.iec.ch/publication/5708).
  - WHO-ITU Global Standard [*ITU-T H.870 — Guidelines for safe listening devices/systems*](https://www.itu.int/rec/T-REC-H.870), World Health Organization & International Telecommunication Union, 2018.

### 3.7 Modern FDN Reverb (Hadamard FDN + Velvet-Noise Early Diffusion)
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/modernReverb.c`
- **Problem solved:** Lightweight digital reverbs often sound hollow, ringing, or "metallic" because a small set of looping echoes repeat on top of each other at regular intervals.
- **Technique:** Sparse alternating-polarity velvet-noise early diffusion spreads transients smoothly before feeding an 8-line Hadamard Feedback Delay Network (FDN) with balanced mono excitation, natural high-frequency damping, and `NaN`/`Inf` guards.
- **Verification:** Test #23 (`modern_fdn_reverb`) in the 26-test native DSP regression suite (`tools/dsp_regression_test.c`).
- **Sources:**
  - Gloria Dal Santo, Karolina Prawda, Sebastian J. Schlecht, and Vesa Välimäki, [*Differentiable Feedback Delay Network for Colorless Reverberation*](https://www.dafx.de/paper-archive/2023/DAFx23_paper_32.pdf), *DAFx-23*, Copenhagen, 2023, pp. 244–251.
  - Karolina Prawda, Sebastian J. Schlecht, and Vesa Välimäki, [*Multichannel Interleaved Velvet Noise*](https://dafx2020.mdw.ac.at/proceedings/papers/DAFx20in22_paper_28.pdf), *DAFx20in22*, Vienna, 2022, pp. 208–215.

### 3.8 Out-of-Head Binaural Externalization (Frontal HRTF + 2×2 Quasi-Allpass Diffuse Tail)
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/crossfeed.c`
- **Problem solved:** Over headphones and earbuds, regular stereo recordings often feel stuck inside the middle of your head because they lack frontal ear-shaping cues and soft room reflections.
- **Technique:** Pairs compact frontal HRTF filtering with a lightweight 2×2 quasi-allpass diffuse tail (~50 ms) — guarded against `NaN`/`Inf` and tuned to avoid `44.1 kHz` delay resonance — to open up the soundstage at low CPU cost.
- **Verification:** Test #24 (`binaural_externalization`) in the 26-test native DSP regression suite (`tools/dsp_regression_test.c`).
- **Sources:**
  - Jean-Marc Jot, Alexey Lukin, and Christopher Landschoot, [*Binaural Externalization Processing – from Stereo to Object-Based Audio*](https://aes.org/publications/elibrary-page/21939.pdf), *153rd AES Convention*, Oct. 2022.
  - Patrick Nowak, Etienne Gerat, and Udo Zölzer, [*Externalization of Static Virtual Sound Sources using HRTFs Approximated by Parametric IIR Filters and Room Simulation*](https://www.hsu-hh.de/ant/wp-content/uploads/sites/699/2025/01/daga_2023_paper.pdf), *DAGA 2023*, Hamburg, 2023.

### 3.9 Psychoacoustic Sub-Bass Illusion / Virtual Bass
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/virtualBass.c` (`.h`)
- **Problem solved:** Small earbuds and built-in phone speakers physically cannot reproduce deep sub-bass (`28–85 Hz`) loudly without distorting or running out of excursion.
- **Technique:** Zero-allocation, RTSan-clean missing-fundamental harmonic synthesizer:
  1. **Band Extraction:** Extracts deep sub-bass between `28 Hz` and user-configurable `cutoffHz` (`60–110 Hz`, default `85 Hz`) using TPT/ZDF Butterworth SVFs.
  2. **ADAA-1 Nonlinear Shaper:** Generates clean 2nd and 3rd harmonics (`f(x) = w2·x² + w3·x³`) via exact first-order antiderivative antialiasing (`F₁(x) = w2·x³/3 + w3·x⁴/4`) to suppress digital aliasing without oversampling overhead.
  3. **Envelope & Cleanup:** Shapes dynamics with a smooth envelope follower (`15 ms` attack / `120 ms` release), removes DC offset (`22 Hz` 1-pole blocker), and bandpass-limits harmonics to `55–280 Hz` so vocals and midrange stay clean. Full denormal and `NaN`/`Inf` recovery guards.
- **Verification:** Test #25 (`virtual_bass_harmonics`) verifies harmonic generation, dry pass-through, quiet-input gating, peak safety, and `NaN` recovery.
- **Sources:**
  - Erik Larsen and Ronald M. Aarts, [*Audio Bandwidth Extension: Application of Psychoacoustics, Signal Processing and Loudspeaker Design*](https://doi.org/10.1002/0470858710), Wiley, 2004/2005.
  - Julian D. Parker, Vadim Zavalishin, and Efflam Le Bivic, [*Reducing the Aliasing of Nonlinear Waveshaping Using Continuous-Time Convolution*](https://www.dafx.de/paper-archive/2016/dafxpapers/20-DAFx-16_paper_41-PN.pdf), *DAFx-16*, 2016.
  - Vadim Zavalishin, [*The Art of VA Filter Design*](https://www.discodsp.net/VAFilterDesign_2.1.2.pdf), rev. 2.1.2.

### 3.10 Per-Ear Quick Hearing Match
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/hearingMatch.c` (`.h`) + `HearingMatchDialogFragment.kt`
- **Problem solved:** Mild left/right hearing differences or headphone channel imbalances make stereo images lean slightly to one side — fixing this inside the user's Parametric EQ would overwrite their tone preferences.
- **Technique:** Applies an independent, broad (`Q = 1.1`) **5-band asymmetric Vicanek matched peaking EQ** per ear at `250 Hz`, `1 kHz`, `2 kHz`, `4 kHz`, and `8 kHz`. Effective gains are strictly clamped to `[0.0, 8.0] dB` with automatic negative makeup headroom (`-max(maxL, maxR)`) so output can never clip. The guided 2-minute UI plays gentle per-ear tones from `-72 dBFS` up to a hard `-18 dBFS` cap, warns if `STREAM_MUSIC` exceeds `70%` (with a 1-tap *Lower to 50%* action) or is muted, and uses thread-safe `AtomicBoolean` cancellation + `AudioTrack` flush before join.
- **Verification:** Test #26 (`hearing_match_asymmetric`) verifies unity bypass, `4 kHz` asymmetric boost accuracy, `[0, 8] dB` clamping, makeup headroom, and `NaN` recovery.
- **Sources:**
  - Martin Vicanek, [*Matched Second Order Digital Filters*](https://vicanek.de/articles/BiquadFits.pdf), Technical Note, 2016.

---

## 4. App Helpers: Fonts, Privacy & Diagnostics

- **Custom Font Manager (`CustomFontManager.kt`):** Validates user-selected `.ttf`, `.otf`, and `.ttc` files via 4-byte magic-byte headers (`0x00010000`, `OTTO`, `true`, `ttcf`), streams with a hard `10 MB` cap atomically into private storage (`filesDir/fonts/custom_font.ttf`), checks required Latin/digit glyphs via `Paint.hasGlyph(...)`, keeps `@font/turbo_mono`, `@font/jetbrainsmono`, `tnum` telemetry, and `CodeView` protected, applies `Paint.FontMetrics`-derived ascender/descender padding so tall glyphs never clip, caches in memory (zero main-thread `stat()` calls), and automatically falls back to System font on any load error. Verified by `CustomFontManagerTest` (11 tests).
- **Zero-ID Daily Install Counter (`AnonymousCounterManager.kt`):** Opt-out counter (default on, toggleable on the Onboarding Privacy slide and in *Settings → Misc → Privacy*). Sends at most one HTTPS `POST /v1/ping` per UTC day with static User-Agent `tarndsp-ping` and body `{"v":"<versionName>"}` only — zero device IDs, zero model/OS info, zero cookies, no redirects. On `tools/crash-worker/src/index.js`, payloads are capped at `256 B`, validated strictly to key `v` matching semver, rate-limited using an ephemeral 1-hour hashed-IP bucket (raw IP never stored), and only increment `stats:dau:<date>` and `stats:ver:<version>`. Verified by `AnonymousCounterManagerTest` (4 tests) and `tools/crash-worker/test_worker.mjs`.
- **Feedback & Crash Reporting (`FeedbackManager.kt`, `CrashReportManager.kt`):** Strictly opt-in (off by default), separate off-by-default device-details toggle, JSON preview dialog, client- and server-side PII scrubbing (emails, IPv4/IPv6, paths, tokens, Bearer headers, BT MACs), and 16-bit SHA-256 Proof-of-Work anti-spam.
