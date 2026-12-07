# RootlessJamesDSP Turbo — Matte Instrument Design Concept & Onboarding

## 1. Visual Direction
RootlessJamesDSP is a real-time pocket audio processor, not a social feed. The visual language draws from **matte mineral ceramics, anodized hi-fi faceplates, and Swiss technical instrumentation (Braun / Dieter Rams)**: flat matte surfaces with crisp hairline borders, warm muted accents, and zero glossy gradients or neon clutter.

### Matte Mineral Palettes
All four palettes come directly from the matte architectural & mineral references and work in both dark (matte slate/stone) and light (matte limestone/quartz) modes:

| Palette | Role | Dark Surface | Elevated Matte Card | Primary Accent | Secondary / Highlight | Ink |
|---|---|---|---|---|---|---|
| **Sailor & Tangerine** *(Hero Default)* | Warm studio glow on matte blue concrete | `#0C212C` | `#123040` (`#0F445C` container) | `#FF8449` Tangerine Dream | `#4E92AD` Sailor Mist | `#EFECE8` |
| **River Delta** | Volcanic stone & glacial mineral channels | `#1D2022` | `#2B2E30` (`#3C3F41` volcanic sand) | `#2F9F96` Glacial Turquoise | `#DF923A` Amber Edge | `#EAE8E3` |
| **Amethyst Mineral** | Velvet plum geode & muted bronze hardware | `#19101D` | `#281830` (`#4D2657` deep violet) | `#C7935B` Matte Bronze *(Light: `#8F5F2C`)* | `#A97BB8` Quartz Violet | `#E0DBD9` Quartz White |
| **Hydrangea Matte** | Deep botanical indigo & chalky orchid | `#12182B` | `#1C2544` (`#223A88` hydrangea blue) | `#CC74AA` Orchid Pink *(Light: `#B5508D`)* | `#C3BF8D` Pale Lime | `#E9EAF0` |

### Typography (Swiss Neo-Grotesque + Precision Mono)
- **Primary UI (`Liberation Sans` — open-source Helvetica-metric grotesque):** Clean, calm sentence-case headings, module titles, and plain-English onboarding copy. Tight, readable proportions with zero decorative flair.
- **Technical Instrumentation (`JetBrains Mono`):** Used *functionally* for tabular numeric readouts (sample rate, ms latency, dB meters, underruns, slider values, PEQ frequencies, ADB commands) so numbers never jitter horizontally while music plays.
- **Full Mono Toggle:** Users who prefer a pure hardware-terminal look can switch the entire app to **Full Mono (`JetBrains Mono`)** in *Settings → Appearance*.

### Surface & Component Rules
- **Matte Card Geometry:** `14dp` outer cards with `1dp` hairline borders (`?attr/colorOutlineVariant`) and flat `0dp` drop shadows — looks like machined matte plates rather than floating blobs.
- **One Deliberate Bold Moment:** Live matte palette swatch picker right on Onboarding Page 1 so the user feels the tactile color change immediately before even finishing setup. Everything else stays quiet, legible, and restrained.

---

## 2. Easy vs. Advanced Onboarding Flow

```
[1. Welcome + Matte Palette Picker]
      │  Tap any of the 4 matte swatches live (Sailor, River Delta, Amethyst, Hydrangea)
      ▼
[2. Experience Mode: Easy vs. Advanced]
      │  ○ Easy listening (default) — hides 6 deep DSP lab modules & raw diagnostics
      │  ○ Full DSP studio          — unlocks every module, Liveprog scripts & tuning
      ▼
[3. Limitations (kept concise)]
      ▼
[4. Setup Method (Shizuku / ADB)] ──► [5. Permissions] ──► [6. Ready]
```

### What Easy Mode Keeps Visible vs. Tucks Away
| Always visible in **Easy listening** | Tucked away until **Full DSP studio** |
|---|---|
| Live Telemetry HUD + 1-tap Bypass | Dynamic Range Compander |
| Output Control (Limiter & Post-Gain) | Multimodal Equalizer (FIR/IIR) |
| Dynamic Bass Boost | Graphic Equalizer (Arbitrary Response) |
| Parametric Equalizer (64-band + Auto-Preamp) | ViPER-DDC (`.vdc`) |
| **Convolver (with built-in AutoEQ headphone search!)** | Liveprog EEL2 Script Engine |
| Analog Modelling (Vacuum Tube) | Reverberation |
| Stereo Wide & Crossfeed | Deep troubleshooting / dump tweaks |

- **Zero dead ends:** Easy mode shows a calm matte footer pill at the bottom of the DSP list (*"6 studio modules hidden · Switch to Advanced"*) and a 1-tap switch in *Settings → Appearance*, so anyone can grow into Advanced mode anytime without losing settings.

---

## 3. AutoEQ Integrated Directly Into Convolver
- **Licensing:** `jaakkopasanen/AutoEq` is **MIT-licensed** and RootlessJamesDSP already integrates an official AutoEQ search/profile client (`AutoEqClient` / `AeqSelectorActivity`).
- **How it works inside Convolver:**
  1. Tap **"Browse AutoEQ headphones"** directly inside the **Convolver** card.
  2. Search any of the 5,000+ supported headphones or IEMs (e.g. *Truthear Hexa*, *HD 600*, *AirPods Pro 2*).
  3. On selection, **AutoEqImpulseGenerator** synthesizes a **4096-tap 48 kHz Minimum-Phase FIR Impulse Response** right on-device from the AutoEQ `GraphicEQ` frequency curve (log-frequency interpolation → real-cepstrum Hilbert minimum-phase reconstruction → Hann tail taper → `-0.5 dB` peak normalization → standard 32-bit float `.wav`).
  4. Saves cleanly to `Convolver/AutoEQ - <Model> (<Source>).wav`, selects it automatically, turns Convolver on, and pushes it live to the NEON PFFFT convolver engine with **~1 ms phase latency** and zero clipping!
