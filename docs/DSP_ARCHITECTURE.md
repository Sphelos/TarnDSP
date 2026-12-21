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
│   │   ├── jdsp_header.h                    # Core structs (JLimiter, ParametricEQ, VacuumTube, DynamicLoudness)
│   │   └── Effects/
│   │       ├── parametricEQ.c               # Vicanek (2016) matched 64-bit NEON stereo biquad PEQ
│   │       ├── loudness.c                   # ISO 226:2023 Dynamic Loudness (Zavalishin TPT/ZDF + coeff cache)
│   │       ├── vacuumTube.c                 # ADAA-1 (DAFx-16) NEON stereo vacuum tube
│   │       ├── dynamic.c                    # 3 ms Lookahead ITU-R BS.1770-5 NEON True-Peak Limiter + NEON Gammatone Compander
│   │       ├── dbb.c                        # Fast-path Dynamic Bass Boost
│   │       ├── convolver1D.c                # NEON PFFFT partitioned convolver
│   │       ├── modernReverb.c               # Hadamard FDN reverb with velvet-noise early diffusion
│   │       └── eel2/                        # Lazy-loaded EEL2 VM + shared dr_flac/dr_wav/dr_mp3/libsamplerate
│   ├── libjamesdsp-wrapper/                 # JNI zero-copy direct ByteBuffer bridge & lazy HRTF asset loader
│   └── libjdspimptoolbox/                   # Impulse response loader/resampler (shares codecs from libjamesdsp)
├── assets/                                  # Lazy-loaded Crossfeed HRTF FLAC blobs (hrtf_short.flac, hrtf_long.flac)
├── java/.../rootlessjamesdsp/
│   ├── service/
│   │   ├── RootlessAudioProcessorService.kt # Capture lifecycle (MediaProjection & Shizuku Submix) + volume hook
│   │   ├── AudioFrameProcessor.kt           # Shared zero-copy silence gate, 12 ms crossfade & telemetry
│   │   └── ShizukuSubmixUserService.kt      # AudioPolicy LOOP_BACK capture with 0% CPU idle sleep
│   ├── interop/
│   │   ├── JamesDspBaseEngine.kt            # Preference cache -> native engine synchronization
│   │   └── JamesDspLocalEngine.kt           # JNI handle owner
│   ├── fragment/
│   │   ├── DspFragment.kt                   # Grouped DSP cards, category filter & responsive split layout
│   │   ├── LiveHudController.kt             # 180 ms telemetry HUD & 1-tap quick preset strip
│   │   └── PreferenceGroupFragment.kt       # Card preference host + AutoEQ Convolver synthesis
│   └── utils/
│       ├── SettingsInfoHelper.kt            # Shared plain-English (i) explainers for DSP cards & Settings
│       ├── AutoEqImpulseGenerator.kt        # On-device 4096-tap minimum-phase FIR generator
│       ├── SurfaceTextureEngine.kt          # GPU-cached procedural matte textures
│       ├── UiMotion.kt                      # Shared easing, press feedback & card transitions
│       └── UiLabBridge.kt                   # uiLab-only live preview broadcasts; disabled in release/debug
└── res/
    ├── layout/                              # Portrait phone layouts
    ├── layout-w600dp/                       # Adaptive landscape & tablet two-pane / constrained layouts
    └── xml/                                 # DSP card & Settings preference schemas

tools/
├── dsp_regression_test.c                    # 24 host-side mathematical, stability & concurrency regression tests
├── run_dsp_tests.sh                         # One-command GCC + --sanitizers (Clang ASan/UBSan/TSan) + --rtsan runner
├── fuzz_dsp.cpp                             # libFuzzer + ASan/UBSan stability harness for DSP parameters & audio blocks
├── verify_all.sh                            # One-command local gate: tests, sanitizers, RTSan, fuzzer, privacy & APK checks
├── bench_device.py                          # Real-device latency, CPU, RAM & underrun harness
└── ui_lab.sh                                 # Local ADB helper for uiLab live previews and screenshots
```

TarnDSP's v0.7.0 readability option uses the bundled Atkinson Hyperlegible regular and bold font files. It is applied through a theme overlay; numeric telemetry also requests tabular digits so changing values stay aligned. Studio palette presets are seed colors for the custom Material palette generator and do not alter the DSP signal chain.

---

## 2. Real-Time Audio Signal Chain

```text
System Audio (MediaProjection or Shizuku AudioPolicy LOOP_BACK)
  │
  ▼  Zero-copy Direct ByteBuffer + Fast Silence Gate (AudioFrameProcessor.kt)
  ├─ Vacuum Tube (NEON 6-band LR crossover + ADAA-1 harmonics)
  ├─ Dynamic Range Compander (lazy-allocated FFT)
  ├─ Dynamic Bass Boost (specialized SVFPeak)
  ├─ Multimodal EQ / Arbitrary Response Graphic EQ
  ├─ Parametric EQ (64-band 64-bit Vicanek Matched Biquads + Auto-Preamp)
  ├─ Convolver (NEON PFFFT + AutoEQ 4096-tap minimum-phase FIR)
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

### 3.5 Partitioned NEON PFFFT Convolution & AutoEQ Minimum-Phase FIR
- **Implementation:** `convolver1D.c`, `TwoStageFFTConvolver.c`, `pffft/`, `AutoEqImpulseGenerator.kt`
- **Verification:** Test #6 (`pffft_convolver`) checks 4096-tap stereo convolution; Test #16 (`convolver_2stage_65k`) verifies 65,536-tap two-stage head+tail PFFFT convolution with zero leaks under LeakSanitizer; Tests #17–18 verify all 12 effects stacked across all 6 Crossfeed modes, odd/even block sizes, 44.1/96/48 kHz sample-rate switches, and concurrent multi-threaded effect toggles under ASan + LSan + UBSan.
- **Sources:**
  - William G. Gardner, [*Efficient Convolution without Input/Output Delay*](https://www.aes.org/e-lib/browse.cfm?elib=7925), *JAES*, vol. 43, no. 3, pp. 127–136, March 1995.
  - Julien Pommier, [*PFFFT (Pretty Fast FFT)*](https://bitbucket.org/jpommier/pffft/) — SIMD NEON real/complex FFT.
  - Jaakko Pasanen, [*AutoEq*](https://github.com/jaakkopasanen/AutoEq) (MIT License) — real-cepstrum Hilbert minimum-phase FIR synthesis at 48 kHz / 4096 taps.

### 3.6 Ear Safety & Hearing Guard (IEC 61672-1 A-Weighting + WHO / ITU-T H.870 Sound Dose)
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/earSafety.c` + `EarSafetyManager.kt` + live volume/routing hooks in `RootlessAudioProcessorService.kt`
- **Problem solved:** Android's built-in high-volume warning guesses blindly from the volume slider without seeing actual audio loudness or headphone sensitivity, while sudden loud spikes (screams, ads, hot EQ presets) can startle or fatigue ears.
- **Technique:**
  1. **IEC 61672-1:2013 A-Weighting Filter:** 3 cascaded bilinear-transformed biquads with exact pre-warped poles (`20.6 Hz`, `107.7 Hz`, `737.9 Hz`, `12194.2 Hz`) and exact digital `0.000 dB` magnitude normalization at `1000 Hz`.
  2. **Dual Time-Weighted Detectors:** Fast (`125 ms`) for live `~dBA (est.)` metering & **Instant Spike Guard** (`25 ms` attack / `600 ms` release, catching spikes above `ceiling + 3 dB` or `-6 dBFS` digital momentary RMS); Slow (`1000 ms`) for musical **Smart Auto-Guard** (`250 ms` attack / `1.8 s` release, holding sustained listening near the user's configured safe ceiling).
  3. **WHO / ITU-T H.870 7-Day Sound Dose:** Integrates `10^((dBA - 80) / 10) * dt / 144000` (40 hours/week at `80 dBA` = 100% weekly dose, 3 dB exchange rate, ignoring levels below `60 dBA` or built-in phone speakers), paired with per-headphone max SPL calibration memory. Completely opt-in & zero CPU when disabled.
- **Verification:** Test #13 (`ear_safety_a_weighting`) confirms `89.99 dBA` at `-10 dBFS / 1 kHz`, `-19.01 dB` at `100 Hz`, `+1.27 dB` at `4 kHz`, and `0.00 dB` audio alteration in Monitor-Only mode; Test #14 (`ear_safety_auto_guard`) holds sustained `97 dBA` input to `82.16 dBA` (`-14.84 dB` guard); Test #15 (`ear_safety_spike_pause`) confirms fast spike ducking and `0.00 dB` release on speaker pause/disable.
- **Sources:**
  - [*IEC 61672-1:2013 — Electroacoustics — Sound level meters — Part 1: Specifications*](https://webstore.iec.ch/publication/5708) (A-weighting frequency response & Fast/Slow time weightings).
  - WHO-ITU Global Standard [*ITU-T H.870 — Guidelines for safe listening devices/systems*](https://www.itu.int/rec/T-REC-H.870), World Health Organization & International Telecommunication Union, 2018.

### 3.7 Modern FDN Reverb (Hadamard FDN + Velvet-Noise Early Diffusion)
- **Implementation:** `app/src/main/cpp/libjamesdsp/.../jdsp/Effects/modernReverb.c`
- **Problem solved:** Lightweight digital reverbs often sound hollow, ringing, or "metallic" because a small set of looping echoes repeat on top of each other at regular intervals.
- **Technique:**
  1. **Velvet-Noise Early Diffusion:** A sparse burst of carefully spaced, alternating-polarity taps spreads out sharp transients right away so the start of a clap or snare blends smoothly instead of slapping back as a distinct echo.
  2. **Hadamard Feedback Delay Network (FDN):** Multiple delay lines feed back through a fast Hadamard mixing matrix that redistributes energy evenly across channels with almost no math overhead, avoiding harsh frequency build-up and giving the tail a natural, colorless decay.
- **Verification:** Covered by the expanded 24-test native DSP regression suite (`tools/dsp_regression_test.c`, tests #23–24).
- **Sources:**
  - Gloria Dal Santo, Karolina Prawda, Sebastian J. Schlecht, and Vesa Välimäki, [*Differentiable Feedback Delay Network for Colorless Reverberation*](https://www.dafx.de/paper-archive/2023/DAFx23_paper_32.pdf), *Proceedings of the 26th International Conference on Digital Audio Effects (DAFx-23)*, Copenhagen, Denmark, Sept. 2023, pp. 244–251.
  - Karolina Prawda, Sebastian J. Schlecht, and Vesa Välimäki, [*Multichannel Interleaved Velvet Noise*](https://dafx2020.mdw.ac.at/proceedings/papers/DAFx20in22_paper_28.pdf), *Proceedings of the 25th International Conference on Digital Audio Effects (DAFx20in22)*, Vienna, Austria, Sept. 2022, pp. 208–215.

### 3.8 Out-of-Head Binaural Externalization (Frontal HRTF + 2×2 Quasi-Allpass Diffuse Tail)
- **Problem solved:** Over headphones and earbuds, regular stereo recordings often feel stuck inside the middle of your head because they lack the subtle ear-shaping cues and soft room reflections your brain expects from real speakers in front of you.
- **Technique:**
  1. **Frontal Head-Related Filtering (HRTF):** Compact filters shape the direct sound to mimic audio arriving gently from the front rather than straight into each ear canal, pulling vocals and center instruments forward.
  2. **2×2 Quasi-Allpass Diffuse Tail:** A lightweight stereo reflection network adds subtle, evenly spread room energy around the direct sound (preserving natural tone without hollow comb filtering) so the soundstage feels open and outside the head at very low CPU cost.
- **Verification:** Covered by the expanded 24-test native DSP regression suite (`tools/dsp_regression_test.c`, tests #23–24).
- **Sources:**
  - Jean-Marc Jot, Alexey Lukin, and Christopher Landschoot, [*Binaural Externalization Processing – from Stereo to Object-Based Audio*](https://aes.org/publications/elibrary-page/21939.pdf), *153rd AES Convention*, Oct. 2022.
  - Patrick Nowak, Etienne Gerat, and Udo Zölzer, [*Externalization of Static Virtual Sound Sources using HRTFs Approximated by Parametric IIR Filters and Room Simulation*](https://www.hsu-hh.de/ant/wp-content/uploads/sites/699/2025/01/daga_2023_paper.pdf), *DAGA 2023 (49th German Annual Conference on Acoustics)*, Hamburg, Germany, 2023.
