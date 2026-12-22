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
  <img alt="APK Size" src="https://img.shields.io/badge/APK-11%20MB-1f2428?style=flat-square&labelColor=14171a&color=475569">
  <img alt="Native DSP Tests" src="https://img.shields.io/badge/DSP%20Tests-26%2F26%20Pass-1f2428?style=flat-square&labelColor=14171a&color=3f8f6b">
  <img alt="JVM Unit Tests" src="https://img.shields.io/badge/JVM%20Tests-60%2F60%20Pass-1f2428?style=flat-square&labelColor=14171a&color=3f8f6b">
  <img alt="License" src="https://img.shields.io/badge/License-GPL--3.0-1f2428?style=flat-square&labelColor=14171a&color=475569">
</p>

<p align="center">
  <a href="#whats-new-in-v070">What's New</a> •
  <a href="#sound-upgrades">Sound</a> •
  <a href="#themes-fonts--surface-grain">Themes &amp; Fonts</a> •
  <a href="#capture-modes">Capture Modes</a> •
  <a href="#privacy--transparency">Privacy</a> •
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
> **Personal hobby fork** built for my own Android phone and tablet and shared as-is. Uses its own package ID (`com.sphelos.tarndsp`) so it installs side-by-side with upstream [RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP) (`@ThePBone`) and [libjamesdsp](https://github.com/james34602/JamesDSPManager) (`@james34602`). *(Preview images above show an earlier build layout and will be refreshed for the v0.7.0 tag.)*

---

## What's New in v0.7.0

What you actually see, hear, and feel right away:

| Feature | What It Does for You |
|---|---|
| **In-App Feedback** | Open *Settings → About → Send feedback* to share an idea, report a bug, or send a note straight from the app. Device details start **off**, and you can preview the exact JSON before sending. |
| **Rectangular Glass Home & Expandable Monitor** | Clean `6 dp` / `4 dp` frosted glass cards with crisp `1 dp` borders and no harsh divider lines. Tap the floating top capsule to expand live **L/R peak dB meters**, sample rate, latency, drops, and 1-tap Bypass — it glides away as you scroll down and returns cleanly at the top. |
| **Thumb-First Dock Preset Rail** | Switch saved sound profiles with one tap from the horizontal preset strip built right into the bottom frosted glass dock. |
| **Swipe-Right-to-Hide DSP Cards** | Don't use an effect? Swipe its card right to tuck it away with a subtle haptic tick and **Undo** button — your settings stay saved, and you can restore cards anytime from the dock's 3-dot menu (`Visible effects…`). |
| **Per-Ear Quick Hearing Match** | A 2-minute comfort check plays gentle tones (`250 Hz–8 kHz`, `-72` to `-18 dBFS`) one ear at a time to build a subtle left/right balance curve without touching your own EQ bands. Includes a safety warning if phone volume is above 70%. |
| **Sub-Bass Illusion (Virtual Bass)** | Adds clean, alias-free low harmonics from deep sub-bass (`28 Hz` up to `60–110 Hz`) so tiny earbuds and phone speakers feel deeper and fuller — even with Bass Boost at `0 dB`. |
| **Smarter AutoEQ Blend & Best-Rig Sorting** | Search results now sort by measurement-rig quality first (*B&K 5128 → GRAS / oratory1990 → Rtings / Crinacle → legacy*) with a 1-tap A–Z toggle. Tune **Harman / Warm / Studio Flat / Silky Treble** presets, tilt, bass/treble shelves, and upper-treble smoothing right inside the impulse file at `0%` extra playback CPU. |
| **OS System Font, Reyk & Custom `.ttf`/`.otf` Import** | Defaults to your phone's crisp system font, bundles **[Reyk](https://github.com/nwah/Reyk)** (Regular & SemiBold, SIL OFL-1.1), **Atkinson Hyperlegible**, and tuned **Mono**, and safely imports your own `.ttf`, `.otf`, or `.ttc` fonts (`10 MB` cap, header & glyph checks, clipping guard, crash-proof fallback, 1-tap Reset). |
| **1-Tap HyperOS MiSound / Dolby Shortcut** | On Xiaomi / HyperOS devices, a conditional shortcut in *Settings* and Onboarding jumps straight to MiSound / Dolby Atmos so system effects don't fight TarnDSP. |
| **Setup Wizard & 30-Second Buffer Tuner** | Streamlined first-launch setup with a zero-scroll **Privacy & diagnostics** slide, live palette/texture/font preview, and a 30-second real-playback stability check that recommends a safe buffer size. |

---

## Sound Upgrades

| Module | What You Actually Hear |
|---|---|
| **Per-Ear Quick Hearing Match** *(v0.7.0)* | Gentle 5-band left/right comfort curve (`250 Hz–8 kHz`, max `+8 dB`, automatic headroom) that leaves your Parametric EQ untouched. Not a medical test. |
| **Sub-Bass Illusion (Virtual Bass)** *(v0.7.0)* | Deeper perceived low-end punch on small earbuds and speakers using anti-aliased harmonics that never muddy vocals. |
| **AutoEQ Target Blending** *(v0.7.0)* | Zero-extra-CPU warmth, tilt, and treble smoothing baked directly into the 48 kHz minimum-phase headphone correction filter, with mid-band loudness matching (capped below `-0.3 dBFS`). |
| **Modern FDN Reverb** *(v0.6.0)* | *Modern Room* & *Modern Hall* decay smoothly without metallic ringing using ~4× less RAM (~205 KiB vs. ~800 KiB). Classic presets stay untouched. |
| **True-Peak Limiter** *(v0.6.0)* | Official **ITU-R BS.1770-5** 4× true-peak guard inside a 3 ms lookahead window catches hidden peaks before your DAC or Bluetooth codec clips — zero extra delay. |
| **Matched Parametric EQ** | De-cramped high-frequency curves keep treble boosts and cuts natural all the way up to 20 kHz instead of squashing them. |
| **Dynamic Loudness** | Follows **ISO 226:2023** equal-loudness contours tied to your live Android volume so bass and treble stay full at quiet listening levels. |
| **Ear Safety & Hearing Guard** | Optional instant spike guard for sudden loud jumps plus a **WHO / ITU-T H.870** 7-day listening dose tracker (tracks the louder ear, resets at local midnight). |
| **Vacuum Tube & Binaural Externalization** | Anti-aliased tube warmth at ~2× lower CPU cost, plus optional *Natural Externalization* crossfeed that gently moves stereo sound outside your head. |

---

## Speed, Reliability & Everyday Controls

| Area | Improvement |
|---|---|
| **Faster Launch, Smaller Footprint** | Dropped `kotlin-reflect`, moved texture rendering off frame 1, shrunk app code (`-960 KB` dex in v0.7.0), **11 MB** `arm64-v8a` APK, ~4× lower output latency (~80 ms via FastMixer), and ~50% less RAM in Normal Mode. |
| **True `0 Hz` Idle Sleep** | Live monitor and Ear Safety timers stop completely when playback pauses (`0` idle wakeups/sec, `~0.0%` CPU). |
| **Reliable Backups & Routing** | Restoring backups or switching presets now updates Android's live `SharedPreferences` cache immediately (no restart needed), warns before backing up unsaved active effects, and supports **Bluetooth LE Audio (LC3 / Auracast)** and **Hearing Aid** routes. |
| **Daily Polish** | Active-first A–Z effect sorting (with pinned Output Control), click-free 12 ms bypass fades, tap-to-type slider values with `0 dB` detents, **Blacklist / Exclusive** app filter, game & speaker auto-bypass, and `uiLab` preview builds for local development. |

---

## Themes, Fonts & Surface Grain

Matte mineral palettes (including the new **Harbour & Lotus** day/night theme), **4 Studio palettes** (*Studio Amber*, *Warm Paper*, *High-Contrast Slate*, *Calm Sage*), a live **Custom Studio** color builder (Android 11+), Pure Black AMOLED mode, **5 font choices** (*System*, *Reyk*, *Atkinson Hyperlegible*, *Mono*, or your own `.ttf`/`.otf`/`.ttc`), and **11 stationary surface textures** in *Subtle*, *Balanced*, or *Expressive* strength (with pattern seeds and silent randomize-on-open).

<p align="center">
  <img alt="All 9 TarnDSP surface textures at Balanced strength" width="700" src="img/textures_gallery.png">
</p>

<details>
<summary>Included palettes &amp; surface textures</summary>

- **7 Mineral Palettes:** *Sailor & Tangerine*, *Summerwood & Wreath*, *Woodland & Sage*, *River Delta*, *Amethyst Mineral*, *Hydrangea Matte*, *Harbour & Lotus* (Lotus Paper light / Harbour Ink dark).
- **4 Studio Palettes + Custom Studio:** *Studio Amber*, *Warm Paper*, *High-Contrast Slate*, *Calm Sage*, plus saveable custom color palettes.
- **11 Surface Textures:** *Clean matte*, *Brushed anodized*, *Acoustic grille*, *Soft silk waves*, *Acoustic fabric*, *Studio dot grid*, *Velvet matte*, *Marble vein*, *Film grain*, *Rock grain*, *Bauhaus arcs*.

</details>

---

## Capture Modes

| | Normal Mode (MediaProjection) | Shizuku Submix (`TEST`) |
|---|---|---|
| **Setup** | No root needed — one-time permission grant via Shizuku or ADB/WebADB (survives reboots) | No root needed — requires Shizuku actively running (restart Shizuku after reboot) |
| **Works with** | YouTube, YT Music, Apple Music, Poweramp, Deezer, Twitch, and patched apps *(stock Spotify, Chrome & other capture-blocked apps need patching or Submix)* | Unpatched Play Store Spotify, Chrome & capture-blocked apps |
| **Screen Share prompt / icon** | Yes *(Android 15+: enable "Disable screen share protection" in Dev Options if needed)* | None — no prompt and no status-bar casting icon |
| **Volume, routing & calls** | Standard | Hardware volume, BT/USB/speaker/LE Audio switching, blocklist & calls work normally; falls back to Normal Mode after reboot |

> [!TIP]
> Avoid stacking multiple system-wide FX apps (such as Wavelet) or built-in phone effects (like Dolby Atmos / MiSound) at the same time.

---

## Privacy & Transparency

No ads, no analytics SDKs, no tracking profiles. TarnDSP only makes network requests for these transparent features:

| Feature | Default | What Is Sent | How It's Protected |
|---|---|---|---|
| **In-App Update Check** | Checks GitHub Releases | Standard HTTPS request to `api.github.com/repos/Sphelos/TarnDSP/releases/latest` | Strict HTTPS GitHub host allowlist, `150 MB` cap, **SHA-256 checksum**, package match, and **signing-certificate match** against your installed TarnDSP APK. |
| **Send Feedback & Crash Reports** | **Off (opt-in)** | Your feedback note or scrubbed Java/native crash trace. Phone model, Android version, capture mode, and active DSP toggles are a **separate off-by-default switch**. | Client- and server-side PII scrubbing (emails, IPs, tokens, paths, BT MACs), JSON preview before sending, 16-bit SHA-256 Proof-of-Work anti-spam, strict size/rate caps on `tarndsp-crash.sphelos.workers.dev`. |
| **Zero-ID Daily Install Counter** | **On (opt-out)** *(Onboarding & Settings → Misc → Privacy)* | **Only** `{"v":"0.7.0"}` once per UTC day with static User-Agent `tarndsp-ping`. | Zero device IDs, zero model/OS info, zero cookies, zero raw IPs stored. Only increments daily & version totals (rate limiter uses an ephemeral 1-hour hashed IP bucket that expires automatically). |

*AutoEQ headphone search only contacts the AutoEQ API (`https://aeq.timschneeberger.me/` by default, editable in Settings → Misc) when you explicitly search for a headphone model.*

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
| Installed APK size | 37 MB / ~31 MB | **11 MB** (`arm64`) | **11 MB** (`arm64`) |
| Unpatched Play Store Spotify | No | No | **Yes** |

*\*Submix runs a separate `:submix` helper (~60 MB RAM, ~1.4% CPU while active) that exits and frees RAM immediately when stopped. Earlier benchmark runs measured ~470–490 ms cold launch with procedural texture vs. ~395 ms on warm AOT-compiled upstream; v0.7.0 further moves texture rendering off frame 1 and drops `kotlin-reflect`.*

<details>
<summary>Test parameters &amp; verification suite</summary>

- **Device & OS:** Xiaomi 14T (Dimensity 8300-Ultra), Android 16 (HyperOS 3); live `v0.6.0` playback checks on Android 17 measured `1.1%` audio-thread CPU and `0` underruns.
- **Audio & Preset:** `48 kHz`, `32-bit float PCM`, `2048`-sample buffer (`~21 ms`), Limiter (`-0.10 dB`, `28.02 ms`), Dynamic Bass Boost ON (`5.20 dB`), continuous muted Spotify playback, `0 Hz` default notification mode.
- **Automated Gate:** **26/26** native DSP regression tests, **79/79** JVM unit tests, **5** real-Android ART instrumented preset/backup tests (`--device`), Cloudflare Worker security tests (`tools/crash-worker/test_worker.mjs`), Clang ASan/UBSan/LSan/TSan/RTSan, and `libFuzzer` smoke testing via [`tools/verify_all.sh`](tools/verify_all.sh).

</details>

---

## Build & Verify

<details>
<summary>Build `arm64-v8a` release APK and run the full check suite</summary>

Build with **OpenJDK 17** (not GraalVM):

```bash
# Build arm64-v8a release APK (uses private keystore.properties or TARNDSP_KEYSTORE_* env vars when present)
JAVA_HOME=/usr/lib/jvm/java-17-openjdk ./gradlew \
  -Dorg.gradle.java.home=/usr/lib/jvm/java-17-openjdk \
  assembleRootlessFdroidRelease -PtargetAbi=arm64-v8a

# Run native DSP tests (26/26)
bash tools/run_dsp_tests.sh

# Full local verification gate (DSP tests, sanitizers, RTSan, fuzzer, JVM tests, privacy guard & APK checks)
bash tools/verify_all.sh
```

</details>

---

## Research Papers & Standards

<details>
<summary>Expand for full citations &amp; links behind TarnDSP's audio engine</summary>

- **Sub-Bass Illusion (Virtual Bass):** Erik Larsen and Ronald M. Aarts, [*Audio Bandwidth Extension: Application of Psychoacoustics, Signal Processing and Loudspeaker Design*](https://doi.org/10.1002/0470858710) (Wiley, 2004/2005); Julian D. Parker, Vadim Zavalishin, and Efflam Le Bivic, [*Reducing the Aliasing of Nonlinear Waveshaping Using Continuous-Time Convolution*](https://www.dafx.de/paper-archive/2016/dafxpapers/20-DAFx-16_paper_41-PN.pdf) (*DAFx-16*, 2016); Vadim Zavalishin, [*The Art of VA Filter Design*](https://www.discodsp.net/VAFilterDesign_2.1.2.pdf) (rev. 2.1.2).
- **Per-Ear Hearing Match & Matched Parametric EQ:** Martin Vicanek, [*Matched Second Order Digital Filters*](https://vicanek.de/articles/BiquadFits.pdf) (2016); Sophocles J. Orfanidis, [*Digital Parametric Equalizer Design with Prescribed Nyquist-Frequency Gain*](https://www.aes.org/e-lib/browse.cfm?elib=7957) (*JAES*, 1997).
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
<summary>Under the hood (compiler flags, hardening, capture &amp; updater)</summary>

- **Native DSP & Build:** `-O3`, `-fno-math-errno`, `-fno-trapping-math`, `-ftree-vectorize`, ThinLTO (`-flto=thin`), `-Wl,-Bsymbolic-functions`, and `-fvisibility=hidden` on JNI wrapper/toolbox libraries. AArch64 NEON kernels for the BS.1770-5 true-peak FIR, FP64 stereo PEQ, 16-band Gammatone compander, Vacuum Tube, and PFFFT convolver; zero-copy direct `ByteBuffer` JNI transport and 16 KB ELF page alignment (`zipalign -c -P 16 4`).
- **Safety & Security Hardening (`v0.6.0–v0.7.2`):** `NaN`/`Inf` recovery guards across Limiter, Modern Reverb, Binaural Externalization, Ear Safety, Virtual Bass, and Hearing Match; private release keystore signing (V2/V3); transactional parse-before-wipe preset & backup restore with Tar/Zip Slip & XXE guards; strict HTTPS allowlist, SHA-256 checksum & signing-cert pinning on updates; `bash tools/verify_all.sh` (26/26 native DSP tests + 79/79 JVM tests + real-Android ART preset/backup tests + ASan/UBSan/LSan/TSan/RTSan + `libFuzzer`).
- **Latency & Memory:** `AudioAttributes.FLAG_LOW_LATENCY` with 4100-frame FastMixer track (vs. 8200 upstream), lazy allocation of disabled DSP modules (~64 MiB EEL2 compile buffer freed when off), event-driven `Condition.await()` idle sleep, dropped `kotlin-reflect`, and full R8 + resource shrinking (`classes.dex` down to ~4.9 MB).
- **Shizuku Submix:** Shizuku SDK `13.1.5` `uid=2000` `UserService` registering an `AudioPolicy` (`ROUTE_FLAG_LOOP_BACK`), streaming 48 kHz 32-bit float PCM over a size-capped kernel pipe (`ParcelFileDescriptor`) with `IBinder.DeathRecipient` cleanup.
- **Updater:** GitHub Releases API updater in `app/src/rootless/java/.../flavor/UpdateManager.kt` (`AndroidConfig.githubUpdateRepo`, overrideable via `-PgithubUpdateRepo=owner/repo`).

</details>

---

## Credits

| Project | Author / Role |
|---|---|
| **[RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP)** | Tim Schneeberger (`@ThePBone`) — original Android app, rootless architecture & Crowdin translators |
| **[libjamesdsp](https://github.com/james34602/JamesDSPManager)** | James Fung (`@james34602`) — core DSP engine |
| **[Reyk](https://github.com/nwah/Reyk)** | Noah Burney / The Reyk Project Authors — bundled Regular & SemiBold UI typeface ([SIL OFL-1.1](licenses/OFL-Reyk.txt)) |
| **[AutoEq](https://github.com/jaakkopasanen/AutoEq)** | Jaakko Pasanen — MIT-licensed headphone EQ database |
| **[Shizuku](https://github.com/RikkaApps/Shizuku)** | RikkaApps — privileged UserService framework |
| **PFFFT & Tachiyomi** | Julien Pommier (NEON FFT) · Tachiyomi (theming & backup foundation) |
