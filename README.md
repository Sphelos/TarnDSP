<h1 align="center">
  <img alt="TarnDSP icon" width="72" src="img/icons/web/icon-192.png">
  <br>
  TarnDSP
</h1>

<p align="center">
  <strong>A faster, cleaner, system-wide audio DSP for non-rooted Android devices (Android 10+)</strong>
</p>

<p align="center">
  <img alt="Android 10+" src="https://img.shields.io/badge/Android-10%2B%20arm64-1f2428?style=flat-square&labelColor=14171a&color=d9945e">
  <img alt="16 KB aligned" src="https://img.shields.io/badge/16%20KB%20Pages-Aligned-1f2428?style=flat-square&labelColor=14171a&color=475569">
  <img alt="APK Size" src="https://img.shields.io/badge/APK-12%20MB-1f2428?style=flat-square&labelColor=14171a&color=475569">
  <img alt="DSP Tests" src="https://img.shields.io/badge/DSP%20Tests-24%2F24%20Pass-1f2428?style=flat-square&labelColor=14171a&color=3f8f6b">
  <img alt="License" src="https://img.shields.io/badge/License-GPL--3.0-1f2428?style=flat-square&labelColor=14171a&color=475569">
</p>

<p align="center">
  <a href="#sound-upgrades">Sound</a> •
  <a href="#everyday-speed--controls">Speed &amp; Controls</a> •
  <a href="#themes--surface-grain">Themes</a> •
  <a href="#capture-modes">Capture Modes</a> •
  <a href="#benchmarks-vs-upstream-1614">Benchmarks</a> •
  <a href="#research-papers--standards">Papers</a> •
  <a href="#credits">Credits</a>
</p>

<table>
  <tr>
    <td align="center"><img alt="Main screen with live HUD" src="img/crop_main.png"></td>
    <td align="center"><img alt="Look and feel palettes" src="img/crop_themes.png"></td>
    <td align="center"><img alt="Experimental Shizuku Submix" src="img/crop_submix.png"></td>
  </tr>
</table>

> [!NOTE]
> **Personal hobby fork** built for my own Android phone and tablet and shared as-is. Uses its own package ID (`com.sphelos.tarndsp`) so it installs side-by-side with upstream [RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP) (`@ThePBone`) and [libjamesdsp](https://github.com/james34602/JamesDSPManager) (`@james34602`).

---

## Sound Upgrades

| Module | What You Actually Hear |
|---|---|
| **Modern FDN Reverb** *(v0.6.0)* | Two new rooms (*Modern Room* & *Modern Hall*) at the top of Reverb — smooth decay without metallic ringing, using ~4× less RAM (~205 KiB vs. ~800 KiB). Classic presets stay untouched. |
| **True-Peak Limiter** *(v0.6.0)* | Official **ITU-R BS.1770-5** 4× true-peak guard inside a 3 ms lookahead window catches hidden inter-sample peaks before your DAC or Bluetooth codec clips — zero added delay. |
| **Matched Parametric EQ** | De-cramped high-frequency curves keep treble boosts and cuts natural near the top of human hearing instead of squashing them. |
| **Dynamic Loudness** | Follows **ISO 226:2023** equal-loudness curves tied to your live Android volume so bass and treble stay full at quiet listening levels. |
| **Ear Safety & Hearing Guard** | Optional instant spike guard for sudden loud jumps plus a gentle **WHO / ITU-T H.870** 7-day listening dose tracker. |
| **Vacuum Tube & AutoEQ** | Anti-aliased tube warmth at ~2× lower CPU cost, plus on-device 48 kHz minimum-phase AutoEQ headphone correction with Warmth (105 Hz) and Air (8 kHz) shelves. |
| **Binaural Externalization** *(v0.6.0)* | Optional *Natural Externalization* crossfeed blends frontal head-shadow cues with a subtle ~50 ms diffuse room tail for a more out-of-head speaker feel. |

---

## Everyday Speed & Controls

| Area | Improvement |
|---|---|
| **Latency, RAM & Idle** | ~4× lower output track delay (~80 ms via FastMixer), ~50% less RAM in Normal Mode, true `~0%` CPU idle sleep (`< 1` wakeup/sec), and a **12 MB** `arm64-v8a` APK. |
| **Smooth Daily Controls** | Click-free 12 ms bypass/preset fades, 1-tap Quick Preset strip, tap-to-type slider values with `0 dB` haptic detents, **Blacklist / Exclusive** app filter, and game & speaker auto-bypass. |
| **Liquid Glass & Adaptive UI** | Frosted **Liquid Glass** dock & popover (live GPU blur on Android 12+), grouped DSP deck, pinned landscape/tablet rail (`w600dp+`), plain-English `(i)` explainers, and Easy vs. Full Studio modes. |
| **Calm Monitor & Privacy** | Per-metric toggles for the in-app HUD, event-driven `0 Hz` notification shade, built-in GitHub Releases updater, and an opt-in zero-SDK Crash Reporter (**100% off by default**, with JSON preview). |

---

## Themes & Surface Grain

Matte mineral palettes, a live **Custom Studio** color builder (Android 11+), Pure Black AMOLED mode, Swiss Sans / JetBrains Mono typography, and **10 stationary surface textures** in *Subtle*, *Balanced*, or *Expressive* strength.

<p align="center">
  <img alt="All 9 TarnDSP surface textures at Balanced strength" width="700" src="img/textures_gallery.png">
</p>

<details>
<summary>Included palettes &amp; surface textures</summary>

- **6 Mineral Palettes:** *Sailor & Tangerine*, *Summerwood & Wreath*, *Woodland & Sage*, *River Delta*, *Amethyst Mineral*, *Hydrangea Matte* + **Custom Studio** (saveable palettes).
- **10 Surface Textures:** *Clean matte*, *Brushed anodized*, *Acoustic grille*, *Soft silk waves*, *Acoustic fabric*, *Studio dot grid*, *Velvet matte*, *Marble vein*, *Film grain*, *Rock grain*.

</details>

---

## Capture Modes

| | Normal Mode (MediaProjection) | Shizuku Submix (`TEST`) |
|---|---|---|
| **Setup** | No root or Shizuku needed | Requires Shizuku running |
| **Works with** | YouTube, YT Music, Apple Music, Poweramp, Deezer, Twitch, and patched apps *(stock Spotify, Chrome & other capture-blocked apps need patching or Submix)* | Unpatched Play Store Spotify, Chrome & capture-blocked apps |
| **Screen Share prompt / icon** | Yes *(Android 15+: enable "Disable screen share protection" in Dev Options if needed)* | None — no prompt and no status-bar casting icon |
| **Volume, routing & calls** | Standard | Hardware volume, BT/USB/speaker switching, blocklist & calls work normally; falls back to Normal Mode after reboot |

> [!TIP]
> Avoid stacking multiple system-wide FX apps (such as Wavelet) at the same time.

---

## Benchmarks vs. Upstream 1.6.14

Measured head-to-head on the same phone against upstream `me.timschneeberger.rootlessjamesdsp` (v1.6.14) using [`tools/bench_device.py`](tools/bench_device.py). Results vary by device and active effects.

| Metric *(Background, Screen on Home)* | Upstream 1.6.14 | TarnDSP (Normal) | TarnDSP (Submix `TEST`) |
|---|---:|---:|---:|
| Output track latency (AudioFlinger) | ~358 ms | **~80 ms** *(~4× lower)* | **~80 ms** *(~4× lower)* |
| App memory (Total / Native PSS) | ~189–235 / 132–171 MB | **~99 / 46 MB** *(~50% less)* | ~85+60\* / 41 MB |
| Idle standby wakeups / sec | ~18–20 /s | **< 1 /s** *(0.1 /s)* | **< 1 /s** *(0.2 /s)* |
| Idle standby CPU | ~0.2% | **~0.0%** | **~0.0%** |
| Active DSP app CPU *(same preset)* | ~13.0% | **~10.7%** | ~15.7%\* |
| Active audio underruns / drops | 0 | **0** | **0** |
| Installed APK size | 37 MB / ~31 MB | **12 MB** (`arm64`) | **12 MB** (`arm64`) |
| Unpatched Play Store Spotify | No | No | **Yes** |

*\*Submix runs a separate `:submix` helper (~60 MB RAM, ~1.4% CPU while active) that exits and frees RAM immediately when stopped. Fresh cold launch is ~470–490 ms (with procedural texture) vs. ~395 ms on warm AOT-compiled upstream.*

<details>
<summary>Test parameters &amp; verification suite</summary>

- **Device & OS:** Xiaomi 14T (Dimensity 8300-Ultra), Android 16 (HyperOS 3); later `v0.6.0` live playback checks on Android 17 measured `1.1%` audio-thread CPU and `0` underruns.
- **Audio & Preset:** `48 kHz`, `32-bit float PCM`, `2048`-sample buffer (`~21 ms`), Limiter (`-0.10 dB`, `28.02 ms`), Dynamic Bass Boost ON (`5.20 dB`), continuous muted Spotify playback, `0 Hz` default notification mode.
- **Automated Gate:** **24/24** native DSP regression tests, Clang ASan/UBSan/LSan/TSan/RTSan, and `libFuzzer` smoke testing via [`tools/verify_all.sh`](tools/verify_all.sh).

</details>

---

## Research Papers & Standards

<details>
<summary>Expand for full citations &amp; links behind TarnDSP's audio engine</summary>

- **Matched Parametric EQ:** Martin Vicanek, [*Matched Second Order Digital Filters*](https://vicanek.de/articles/BiquadFits.pdf) (2016); Sophocles J. Orfanidis, [*Digital Parametric Equalizer Design with Prescribed Nyquist-Frequency Gain*](https://www.aes.org/e-lib/browse.cfm?elib=7957) (*JAES*, 1997).
- **True-Peak Limiter:** ITU-R [*BS.1770-5 — Algorithms to measure audio programme loudness and true-peak audio level*](https://www.itu.int/rec/R-REC-BS.1770-5-202311-I/en) (Annex 2, Nov. 2023).
- **Anti-Aliased Vacuum Tube:** Julian D. Parker, Vadim Zavalishin, and Efflam Le Bivic, [*Reducing the Aliasing of Nonlinear Waveshaping Using Continuous-Time Convolution*](https://www.dafx.de/paper-archive/2016/dafxpapers/20-DAFx-16_paper_41-PN.pdf) (*DAFx-16*, 2016).
- **Dynamic Loudness:** [*ISO 226:2023 — Normal equal-loudness-level contours*](https://www.iso.org/standard/83117.html) (2023); Vadim Zavalishin, [*The Art of VA Filter Design*](https://www.discodsp.net/VAFilterDesign_2.1.2.pdf) (rev. 2.1.2).
- **Ear Safety & Hearing Guard:** [*IEC 61672-1:2013 — Sound level meters*](https://webstore.iec.ch/publication/5708); WHO-ITU [*ITU-T H.870 — Guidelines for safe listening devices/systems*](https://www.itu.int/rec/T-REC-H.870) (2018).
- **Modern FDN Reverb:** Gloria Dal Santo, Karolina Prawda, Sebastian J. Schlecht, and Vesa Välimäki, [*Differentiable Feedback Delay Network for Colorless Reverberation*](https://www.dafx.de/paper-archive/2023/DAFx23_paper_32.pdf) (*DAFx-23*, 2023); Karolina Prawda, Sebastian J. Schlecht, and Vesa Välimäki, [*Multichannel Interleaved Velvet Noise*](https://dafx2020.mdw.ac.at/proceedings/papers/DAFx20in22_paper_28.pdf) (*DAFx20in22*, 2022).
- **Binaural Externalization:** Jean-Marc Jot, Alexey Lukin, and Christopher Landschoot, [*Binaural Externalization Processing – from Stereo to Object-Based Audio*](https://aes.org/publications/elibrary-page/21939.pdf) (*153rd AES Convention*, 2022); Patrick Nowak, Etienne Gerat, and Udo Zölzer, [*Externalization of Static Virtual Sound Sources using HRTFs Approximated by Parametric IIR Filters and Room Simulation*](https://www.hsu-hh.de/ant/wp-content/uploads/sites/699/2025/01/daga_2023_paper.pdf) (*DAGA 2023*).
- **Convolution & AutoEQ:** William G. Gardner, [*Efficient Convolution without Input/Output Delay*](https://www.aes.org/e-lib/browse.cfm?elib=7925) (*JAES*, 1995); Julien Pommier, [*PFFFT*](https://bitbucket.org/jpommier/pffft/); Jaakko Pasanen, [*AutoEq*](https://github.com/jaakkopasanen/AutoEq).

Full signal-chain map and module notes live in [`docs/DSP_ARCHITECTURE.md`](docs/DSP_ARCHITECTURE.md).

</details>

<details>
<summary>Under the hood (compiler flags, concurrency hardening, capture &amp; updater)</summary>

- **Native DSP & Build:** `-O3`, `-fno-math-errno`, `-fno-trapping-math`, `-ftree-vectorize`, ThinLTO (`-flto=thin`), `-Wl,-Bsymbolic-functions`, and `-fvisibility=hidden` on JNI wrapper/toolbox libraries. AArch64 NEON kernels for the BS.1770-5 true-peak FIR, FP64 stereo PEQ, 16-band Gammatone compander, Vacuum Tube, and PFFFT convolver; zero-copy direct `ByteBuffer` JNI transport and 16 KB ELF page alignment (`zipalign -c -P 16 4`).
- **Concurrency & RT Hygiene (`v0.6.0`):** Single-mutex + condition-variable rewrite of `TwoStageFFTConvolver`, zero notification/preference work on the audio thread, live MediaProjection `AudioRouting.OnRoutingChangedListener`, and `bash tools/verify_all.sh` (24/24 tests + ASan/UBSan/LSan/TSan/RTSan + `libFuzzer`).
- **Latency & Memory:** `AudioAttributes.FLAG_LOW_LATENCY` with 4100-frame FastMixer track (vs. 8200 upstream), lazy allocation of disabled DSP modules (~64 MiB EEL2 compile buffer freed when off), event-driven `Condition.await()` idle sleep, and full R8 + resource shrinking.
- **Shizuku Submix:** Shizuku SDK `13.1.5` `uid=2000` `UserService` registering an `AudioPolicy` (`ROUTE_FLAG_LOOP_BACK`), streaming 48 kHz 32-bit float PCM over a size-capped kernel pipe (`ParcelFileDescriptor`) with `IBinder.DeathRecipient` cleanup.
- **Updater:** GitHub Releases API updater in `app/src/rootless/java/.../flavor/UpdateManager.kt` (`AndroidConfig.githubUpdateRepo`, overrideable via `-PgithubUpdateRepo=owner/repo`).

</details>

---

## Credits

| Project | Author / Role |
|---|---|
| **[RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP)** | Tim Schneeberger (`@ThePBone`) — original Android app, rootless architecture & Crowdin translators |
| **[libjamesdsp](https://github.com/james34602/JamesDSPManager)** | James Fung (`@james34602`) — core DSP engine |
| **[AutoEq](https://github.com/jaakkopasanen/AutoEq)** | Jaakko Pasanen — MIT-licensed headphone EQ database |
| **[Shizuku](https://github.com/RikkaApps/Shizuku)** | RikkaApps — privileged UserService framework |
| **PFFFT & Tachiyomi** | Julien Pommier (NEON FFT) · Tachiyomi (theming & backup foundation) |
