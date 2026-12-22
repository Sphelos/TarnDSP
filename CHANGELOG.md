# TarnDSP — What Changed ✨🎧

A fast, battery-friendly, Android 10–17–ready fork of [ThePBone/RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP), tuned and field-tested on real daily music listening.

---

## v0.7.2 — [CRITICAL] Bulletproof Preset & Backup Loading Fix (Android XML Parser)

### Critical Fix (Another Sorry :3 — Blame Android's Harmony XML Parser!)
- **Fixed presets & backups loading with `0 ON` on real Android devices:** In `v0.7.1`, our XML security hardening called `isXIncludeAware = false` on `DocumentBuilderFactory`. That passed all 72 desktop OpenJDK unit tests cleanly, **but Android's built-in Harmony XML parser throws `UnsupportedOperationException`** on that call! Because `Preset.load()` cleared old settings before importing and silently swallowed the parser error, every preset switch or backup restore wiped effects to `0 ON`. Your saved `.tar` presets and `.tar.gz` backups were **100% intact** — they just couldn't be read back until now.
- **Transactional Parse-Before-Wipe with Automatic Rollback:** `Preset.load()`, `BackupManager.restoreBackup()`, and `LegacyImportManager` now parse and validate **every** `dsp_*.xml` file into memory *before* touching a single live setting, and keep an in-memory rollback snapshot. If any file is corrupt, partial, or fails to save, your existing effects stay **100% untouched** instead of wiping to zero.
- **Live In-Memory Save & Cleaner Android Hooks:** `Preset.save()` and `BackupManager.createBackup()` now serialize directly from Android's live `SharedPreferences` memory (no more racing against background `.apply()` disk flushes), `findLiveprogScriptPath()` reads directly from `SharedPreferences` instead of re-parsing disk XML, `ProfileManager.storeClearCurrent()` no longer clears prefs if saving fails, and external `.tar` file opens validate strictly before importing.
- **Fixed in-app updater "problem parsing the package" error:** `Cache.getReleaseUri()` previously sliced string paths across `/data/user/0` vs canonical `/data/data`, producing a malformed `content://` URI rejected by `Cache.Provider`. It now builds the `releases/<file>` URI cleanly via `Uri.Builder.appendPath(...)` and is verified on real Android ART via `ContentResolver`.
- **Real-Android ART Automated Test Gate (`PresetBackupInstrumentedTest`, 79/79 JVM + 7 ART device tests):** Added a real on-device Android instrumented test suite wired into `tools/verify_all.sh --device` that tests XML XXE rejection, preset save/overwrite/load, legacy `v1.6.x` preset switches, corrupt-file rollback, full backup/restore, and in-app updater `ContentProvider` APK delivery **on real Android ART** so an OpenJDK-vs-Android mismatch can never slip past again.

---

## v0.7.1 — [CRITICAL] Preset Overwrite & Legacy Preset Switch Fix + Side-by-Side Tablet UI

### Critical Regression Fix (Slipped into v0.7.0 — Sorry :3)
- **Fixed preset overwrite failures:** `Preset.save()` previously deleted the existing `.tar` file before composing the new archive, shared a single `metadata` temp file, and failed on scoped/FUSE storage renames or missing embedded Liveprog paths. Overwriting presets now stages atomically to a `.tmp` archive with a safe in-place copy fallback, uses unique temp metadata files, and treats missing Liveprog scripts as non-fatal so your preset is never lost or corrupted.
- **Fixed switching to older / imported presets:** Switching from a `v0.7.0` preset to an older preset (`v1.6.x` or earlier, missing newer `dsp_loudness.xml` / `dsp_ear_safety.xml` / `dsp_parametriceq.xml` files) previously left newer effects stuck ON, could collide on a shared `cacheDir/preset` folder during rapid dock taps, or failed outright when merging incompatible embedded Liveprog scripts. `Preset.load()` now isolates each extraction in a unique temp directory, clears stale DSP stores before importing, and logs embedded Liveprog warnings without aborting the preset switch.
- **Added automated preset regression tests (`PresetTest`, 64/64 JVM tests):** Locked in automated tests for atomic preset creation, repeated overwrites, preserving existing presets on failed writes, and 16-way concurrent temp-directory isolation.

### Responsive Side-by-Side Tablet Studio UI (`w840dp+`)
- **Side-by-side split layout on wide tablets:** On landscape and wide tablets (`≥ 840 dp`), the Top Glass Capsule, Active Monitor, Notices, and Bottom Glass Dock now sit cleanly in a compact stationary Control Rail (`~316 dp`) beside the full-height scrolling DSP Card Deck with zero floating overlap. Smaller or portrait tablets (`< 840 dp`) automatically fall back to the floating over-the-top layout so cards never feel cramped.
- **1-tap Left ↔ Right flip:** Added a swap button (`⇄`) right on the tablet Control Rail to flip controls between the Left and Right side immediately with a smooth animation (saved across sessions, zero restart).

---

## v0.7.0 — Rectangular Glass Home, Personal Sound Tools, Custom Fonts & Transparent Privacy

### New Sound & Headphone Tools
- **Per-Ear Quick Hearing Match:** A guided 2-minute comfort check plays gentle tones one ear at a time (`250 Hz–8 kHz`, starting at `-72 dBFS` and capped at `-18 dBFS`) to build a subtle left/right comfort curve (`+8 dB` max with automatic headroom) without touching your own Parametric EQ bands. Warns you before starting if phone volume is above 70% (with a 1-tap *Lower to 50%* button) or muted. *(Comfort check only, not a medical test.)*
- **Sub-Bass Illusion (Virtual Bass):** Generates clean, alias-free low harmonics from deep sub-bass (`28 Hz` up to a selectable `60–110 Hz` cutoff) so small earbuds and phone speakers feel deeper and fuller — even with Bass Boost set to `0 dB`.
- **Smarter AutoEQ Target Blending & Treble Smoothing:** Fine-tune your AutoEQ headphone correction right inside the impulse file at `0%` extra playback CPU using four 1-tap presets (*Harman Default*, *Warm & Relaxed*, *Studio Flat*, *Silky Treble*), preference tilt (`1 kHz` pivot), bass shelf (`105 Hz`), treble shelf (`8 kHz`), upper-treble Gaussian smoothing (`>4 kHz`), and mid-band loudness matching (capped below `-0.3 dBFS`).
- **Best-Rig AutoEQ Search Sorting:** Search results now float newer, higher-precision measurement rigs to the top automatically (*Brüel & Kjær 5128 → GRAS / oratory1990 → Rtings / Crinacle → other → legacy Innerfidelity / HeadRoom*), with a 1-tap A–Z sort toggle.

### Redesigned Home, Fonts & Everyday Controls
- **Rectangular Architectural Glass & Expandable Active Monitor:** Unified the home screen, cards, previews, onboarding, and dialogs on crisp `6 dp` outer / `4 dp` inner frosted glass with `1 dp` hairline borders and zero leftover divider lines. Tap the floating top glass capsule to smoothly expand live **L/R peak dB meters**, sample rate, latency, drops, and 1-tap Bypass. Scrolling down glides the capsule away; arriving back at the top glides it right back over seamless status-bar texture.
- **Thumb-First Bottom Dock Preset Rail:** Placed a scrollable 1-tap preset rail right inside the bottom frosted glass dock (alongside Settings, Power, and More) so switching sound profiles is always within thumb reach, with instant refresh after editing presets.
- **Swipe-Right-to-Hide DSP Cards:** Swipe any effect card right to hide it cleanly with resistance, a reddening backdrop, haptic tick, and an **Undo** Snackbar. Hidden cards keep their saved settings and can be restored anytime from the 3-dot menu (`Visible effects…`). Output Control stays pinned at the top of Active, and cards won't jump around while you're adjusting sliders.
- **OS System Font, Reyk, Atkinson Hyperlegible, Tuned Mono & Safe Custom Fonts:** Switched the default font to your phone's crisp OS sans-serif, bundled **[Reyk](https://github.com/nwah/Reyk)** (Regular & SemiBold by Noah Burney, [SIL OFL-1.1](licenses/OFL-Reyk.txt)) alongside **Atkinson Hyperlegible** and tuned **Mono** (keeping tabular digits aligned on telemetry), and added safe `.ttf`/`.otf`/`.ttc` custom font import with magic-byte checks, a `10 MB` cap, private storage copy, core Latin/digit glyph verification, automatic `Paint.FontMetrics` clipping guard (fixing clipped descenders like `g`/`y`/`p`), crash-proof startup fallback, and 1-tap Reset.
- **In-App Send Feedback & Cleaner About Screen:** Moved Version, **Send feedback**, and Updates & what's new right to the top of About. Send ideas, bug reports, or notes right from the app — device details start **off**, you can preview the exact JSON before sending, and personal emails, IPs, paths, tokens, and Bluetooth addresses are scrubbed both on your phone and at the collector.
- **1-Tap HyperOS MiSound / Dolby Shortcut:** Xiaomi / HyperOS devices now show a conditional shortcut in *Settings* and Onboarding to jump straight to MiSound / Dolby Atmos settings so built-in effects don't fight TarnDSP.
- **New *Harbour & Lotus* Theme & *Bauhaus arcs* Texture (11 total):** Added the **Harbour & Lotus** day/night palette — calm sage paper with cerulean teal, coral, and warm sand in light mode (*Lotus Paper*), and deep maritime navy with crisp harbour blue, warm brass, and terracotta in dark mode (*Harbour Ink*), all tuned for clean contrast and Pure Black AMOLED. Also added **Bauhaus arcs**, a seamless geometric surface texture of mixed-size squares filled with concentric quarter-circle arcs and thin hairline borders tinted by your active theme (bringing the total to **11 stationary surface textures**).
- **Four Studio Palettes & Convolver Polish:** Added *Studio Amber*, *Warm Paper*, *High-Contrast Slate*, and *Calm Sage* alongside saved custom palettes. Cleaned up the Convolver screen by folding the waveform editor into a compact wand button on the Impulse response row.
- **Zero-Scroll Setup Wizard & Privacy Slide:** Streamlined Onboarding with live palette, Pure Black (AMOLED), texture carousel (with randomize-on-open), and font pickers, a calm Normal Mode vs. Shizuku Submix guide, and a dedicated zero-scroll **Privacy & diagnostics** slide.
- **Zero-ID Daily Install Counter (Opt-Out) & Real-World Stability Tuner:** Added an ultra-minimal daily counter (toggleable in Onboarding and *Settings → Misc → Privacy*) that sends **only** `{"v":"0.7.0"}` once per UTC day with static User-Agent `tarndsp-ping` — zero device IDs, zero model/OS info, zero cookies, zero raw IPs stored (only an ephemeral 1-hour hashed rate-limit bucket). Also added a 30-second live listening stability test that spots Bluetooth LE Audio (LC3 / Auracast) and recommends a safe buffer size.

### Faster Startup, Smoother Scrolling & Stronger Security
- **Cold-start & APK diet (`-960 KB` dex):** Dropped `kotlin-reflect`, moved procedural background texture rendering off the first frame onto a background thread, lazy-loaded WorkManager and Device Profile routing, kept `.flac`/`.gz` assets uncompressed, and brought the `arm64-v8a` release APK to **11 MB** (`classes.dex` ~4.9 MB).
- **True `0 Hz` idle polling & smoother glass:** Eliminated all foreground polling timers in `LiveHudController` and Ear Safety while paused/idle via edge-triggered `ACTION_IDLE_STATE_CHANGED` broadcasts, stopped per-frame layout + GPU blur storms while expanding the top capsule, and eliminated main-thread disk `stat()` calls on custom font cache hits.
- **Live `SharedPreferences` backup & preset restore:** Fixed Android's in-memory cache bug where restored backups, loaded presets, and legacy imports copied XML to disk without refreshing live preferences (requiring a restart before). Added a pre-backup nudge when effects are active with no saved presets yet, cleared stale DSP keys on profile/restore switches, and blocked `.tar.gz` backups from being loaded as single presets.
- **DSP safety, Ear Safety & Bluetooth LE Audio routing:** Added full `NaN`/`Inf` recovery guards across the True-Peak Limiter, Modern FDN Reverb, Binaural Externalization, Ear Safety, Virtual Bass, and Hearing Match; fixed a `44.1 kHz` delay resonance in Externalization; balanced mono excitation across all 8 Modern Reverb lines; tracked the louder ear in Ear Safety with local-midnight dose rollover; fixed muted volume (`0`) accidentally triggering max loudness boost; made Hearing Match teardown thread-safe with rotation persistence; and added **Bluetooth LE Audio (Auracast)** and **Hearing Aid** route support.
- **Security & release signing hardening:** Wired private release keystore signing (V2/V3) with strict HTTPS GitHub host allowlisting, `150 MB` cap, SHA-256 checksum verification, package check, and **signing-certificate pinning** on in-app updates; hardened `Tar`/backup/preset/file imports against Tar archive bombs, Zip Slip / path traversal, and XML external DTD (XXE) attacks; wrote AutoEq WAV files atomically; fixed background-thread Toast crashes and `AudioTrack.ERROR_DEAD_OBJECT` zombie services; bounded `audio_flinger` dump reads; and hardened the Cloudflare crash/feedback/ping worker against replay attacks, oversized streams, and PII leaks (including Bearer tokens and IPv6 addresses).

### Under the Hood (Restructuring & Cleanup)
- **Removed dead legacy code & bloat:** Deleted 17 unused upstream root/plugin/menu/drawable files during the main cleanup (19 files total removed since `v0.6.0`, including retired pad layouts), aligned Coroutines/Retrofit dependencies, fixed Korean and Thai format strings, updated translation links to TarnDSP pull requests, and stripped **1,147 orphaned translation lines** left over from upstream.
- **Expanded verification net (`26/26` native + `60/60` JVM):** Expanded the native C DSP test suite from 24 to **26 tests** (adding `virtual_bass_harmonics` and `hearing_match_asymmetric`), added **60 automated JVM unit tests** to CI and `tools/verify_all.sh`, expanded Cloudflare Worker tests (`tools/crash-worker/test_worker.mjs`), and added the non-debug `uiLab` build + `tools/ui_lab.sh` preview helper.

### Papers & Standards Used
- Erik Larsen and Ronald M. Aarts, [*Audio Bandwidth Extension: Application of Psychoacoustics, Signal Processing and Loudspeaker Design*](https://doi.org/10.1002/0470858710), Wiley, 2004/2005 (Virtual Bass missing-fundamental synthesis).
- Julian D. Parker, Vadim Zavalishin, and Efflam Le Bivic, [*Reducing the Aliasing of Nonlinear Waveshaping Using Continuous-Time Convolution*](https://www.dafx.de/paper-archive/2016/dafxpapers/20-DAFx-16_paper_41-PN.pdf), DAFx-16, 2016 (ADAA-1 anti-aliased harmonics).
- Martin Vicanek, [*Matched Second Order Digital Filters*](https://vicanek.de/articles/BiquadFits.pdf), 2016 (Per-Ear Hearing Match asymmetric peaking EQ).
- Vadim Zavalishin, [*The Art of VA Filter Design*](https://www.discodsp.net/VAFilterDesign_2.1.2.pdf), rev. 2.1.2 (TPT/ZDF state-variable filters).
- Jaakko Pasanen, [*AutoEq*](https://github.com/jaakkopasanen/AutoEq) (minimum-phase real-cepstrum headphone correction & target blending).
- ITU-R [*BS.1770-5*](https://www.itu.int/rec/R-REC-BS.1770-5-202311-I/en), [*ISO 226:2023*](https://www.iso.org/standard/83117.html), [*IEC 61672-1:2013*](https://webstore.iec.ch/publication/5708), and WHO-ITU [*ITU-T H.870*](https://www.itu.int/rec/T-REC-H.870).

---

## v0.6.0 — Modern FDN Reverb, Broadcast True-Peak Limiting, Binaural Externalization & Deep Engine Hardening

### Better Sound & New Listening Modes
- **Modern Room & Modern Hall Reverb (pinned to the top of Reverb):** Added a brand-new, smoother reverb engine using an 8-line feedback delay network with velvet-noise early diffusion and natural high-frequency damping. Compared to the older presets, tails decay smoothly without metallic ringing while using roughly 4× less memory (~204 KiB, loaded only when active). All classic presets stay untouched right below them.
- **Broadcast-grade True-Peak Limiting (0 ms extra delay):** Upgraded the 3 ms lookahead limiter from simple cubic estimation to the official **ITU-R BS.1770-5** 48-tap 4× oversampling filter (vectorized on ARM64 NEON) and fixed a 2-sample alignment lag. Loud drums and high-frequency peaks that previously slipped past by up to 1.1 dB are now caught cleanly before reaching your DAC or Bluetooth AAC/LDAC encoder, with zero extra latency.
- **Optional Out-of-Head Binaural Externalization (Crossfeed):** Added a new *Natural Externalization (Binaural Room)* mode in Crossfeed that pairs frontal headphone cues with a short ~50 ms diffuse room tail to gently move stereo sound slightly outside your head — completely optional and unloaded when not selected.

### Faster, Smoother & More Reliable Playback
- **Lighter CPU on modern phones (ARM64 NEON & smart caching):** Vectorized the 64-bit Parametric EQ stereo loop (and folded preamp gain directly into band 0 to skip a full buffer pass), vectorized the 16-band Gammatone Compander while removing expensive per-sample `hypotf`/`sqrtf` calls, and cached Dynamic Loudness filter math once volume settles — keeping live audio processing around ~1.1% CPU with zero underruns on real hardware.
- **Clean, glitch-free audio thread:** Moved Ear Safety notification alerts, `SharedPreferences` flushes, and service notification updates off the high-priority audio thread, added explicit output-routing change monitoring on MediaProjection tracks, and capped Shizuku Submix's kernel pipe buffer so brief stalls can no longer queue hundreds of milliseconds of stale audio.
- **Major crash, race & memory-safety fixes:** Rewrote the two-stage convolver's worker threading to fix cross-thread lock bugs and potential deadlocks, eliminated audio-thread data races and live buffer reallocations during normal playback, fixed a sample-rate buffer overflow in Dynamic Bass Boost caught by automated fuzz testing, fixed null-pointer edge cases in the convolver, and added 31+ missing bounds and null checks across the native JNI bridge.

### Under the Hood (Build, Testing & Verification)
- **Leaner native libraries:** Enabled ThinLTO, intra-library direct calls (`-Wl,-Bsymbolic-functions`), and hidden symbol visibility on the JNI wrapper and impulse toolbox (`libjdspimprestoolbox.so` dropped from 70 KB / 57 exports to 57 KB / 6 exports, and the wrapper no longer pulls in the toolbox on audio-only startup).
- **Automated safety net (24/24 tests + Sanitizers + RTSan + Fuzzing):** Expanded the host DSP test suite from 18 to **24 automated tests**, added Clang Address/Undefined/Leak/Thread Sanitizer runs, added Clang RealtimeSanitizer (RTSan) to verify zero heap allocations during steady-state playback, added a `libFuzzer` stress harness (`tools/fuzz_dsp.cpp`), and created a one-command verification gate (`tools/verify_all.sh`) alongside tightened CI checks.

### Papers & Standards Used
- ITU-R Recommendation [*BS.1770-5 — Algorithms to measure audio programme loudness and true-peak audio level*](https://www.itu.int/rec/R-REC-BS.1770-5-202311-I/en), Annex 2, International Telecommunication Union, Nov. 2023.
- Gloria Dal Santo, Karolina Prawda, Sebastian J. Schlecht, and Vesa Välimäki, [*Differentiable Feedback Delay Network for Colorless Reverberation*](https://www.dafx.de/paper-archive/2023/DAFx23_paper_32.pdf), DAFx 2023.
- Karolina Prawda, Sebastian J. Schlecht, and Vesa Välimäki, [*Multichannel Interleaved Velvet Noise*](https://dafx2020.mdw.ac.at/proceedings/papers/DAFx20in22_paper_28.pdf), DAFx 2022.
- Jean-Marc Jot, Alexey Lukin, and Christopher Landschoot, [*Binaural Externalization Processing – from Stereo to Object-Based Audio*](https://aes.org/publications/elibrary-page/21939.pdf), AES 153rd Convention, 2022.
- Patrick Nowak, Etienne Gerat, and Udo Zölzer, [*Externalization of Static Virtual Sound Sources using HRTFs Approximated by Parametric IIR Filters and Room Simulation*](https://www.hsu-hh.de/ant/wp-content/uploads/sites/699/2025/01/daga_2023_paper.pdf), DAGA 2023.

---

## v0.5.6 — MediaProjection Double-Audio & Bluetooth Reconnect Fix

### MediaProjection Single-Stream Reliability (Android 15/16)
- **Fixed double audio & stuck muting after Bluetooth reconnect:** On Android 16 (including HyperOS), Android's primary audio session list can temporarily stop reporting apps like Spotify after Bluetooth disconnects and reconnects, even while music is actively playing. Previously, TarnDSP trusted that empty list and dropped the app's mute effect — causing either doubled echo audio or TarnDSP going silent until restarted. TarnDSP now checks whether media is genuinely playing and automatically falls back to Android's policy session list whenever the primary list comes up empty during active playback.
- **Caught suspended mute effects & idle-wakeup races:** The event-driven audio stream guard now checks whether Android has *suspended* TarnDSP's mute effect (not just whether it is enabled), remembers Bluetooth/output switches that happened while music was paused so it verifies muting as soon as you press Play again, and runs one short follow-up check when Bluetooth codecs like LDAC take a moment to settle — still strictly event-driven with zero idle battery drain.
- **Direct background start for Shizuku Submix:** Turning TarnDSP on via Quick Settings, automations, or broadcasts while in Shizuku Submix mode now starts the audio service directly instead of bouncing through a hidden launcher screen that Android 14+ blocks in the background.

### Under the Hood (Developer Debug Lab)
- **Debug-only Audio Lab (`com.sphelos.tarndsp.debug`):** Added a self-contained debug build toolset (strictly excluded from release builds) with a live on-device audio-track monitor, one-tap toggles, snapshot capture, and a host stress-test runner (`tools/debug_glitch_hunter.py`) so routing and mute-effect edge cases can be reproduced and verified in seconds.

---

## v0.5.5 — Angular Deck Redesign, Seedable Textures & Bluetooth Single-Stream Guard

### Angular Workspace Polish (Phones & Tablets)
- **Separate Effect Groups Switch Bank:** Replaced the pill row with a crisp connected 5-button hardware switch bank (`ALL | DYN | EQ | SPC | LAB`) inside its own angular tile, paired with a left-accented active readout strip underneath.
- **Separate Draggable Profiles Pad Matrix:** Moved quick presets into their own angular tile as a 2-column hardware pad grid (`P01`, `P02`, `P03`, … with corner LED indicators) that wraps cleanly across multiple rows instead of cutting off horizontally on tablets. If you have a `None` preset, it automatically pins flat across the very top as `P00 · NONE`, while every other preset underneath can be long-pressed and dragged into your preferred order (saved automatically).
- **Removed thin divider lines everywhere:** Cleared the vertical hairline between the tablet side rail and DSP deck and removed all thin horizontal dividers across Settings screens so symmetrical background textures (*Studio dot grid*, *Acoustic grille*, *Marble vein*) stay clean and unbroken.
- **Fixed Liquid Glass dock click-through:** Tapping the empty frosted glass between the Settings, Power, and More buttons on the floating dock now stops cleanly at the dock instead of accidentally clicking effect cards scrolling behind it.

### Seedable & Auto-Randomizable Background Textures
- **Pattern seeds & saved favorites:** Every procedural surface texture now supports a numeric pattern seed (`#0` stays the classic default). Open *Settings → Look & feel → Pattern seed* to type any seed number, roll random variations live, or save favorite seeds as 1-tap chips.
- **Silent randomize on app open:** Added a *Randomize on app open* switch that quietly rolls a fresh texture seed before the screen appears whenever you open or return to TarnDSP — zero visible flash or flicker.

### Bluetooth Doubled-Sound Fix & Duplicate-Effect Guard
- **Event-driven single-stream mute guard:** Fixed a race where switching outputs (such as Speaker → Bluetooth) or launching playback could leave an app's original audio playing alongside TarnDSP's processed stream (heard as a doubled echo). TarnDSP now coalesces back-to-back session checks and re-verifies mute effects automatically on output switches and session changes — strictly event-driven with a 3-second cooldown and zero background polling timers, so idle battery drain stays at zero.
- **Duplicate / conflicting effect detector:** When another app attaches its own competing system audio effect (such as an app's built-in Loudness Enhancer or a second EQ app) or refuses to stay muted, TarnDSP surfaces a clear, dismissible in-app alert naming the app and effect with quick guidance to turn it off or switch to Shizuku Submix mode.

---

## v0.5.0 — Liquid Glass Dock, 10 Surface Textures, Monitor Controls, Opt-In Crash Reporter & Native Diet

### Cleaner Interface, Liquid Glass Dock, 10 Surface Textures & Dedicated Monitor Controls
- **Floating Liquid Glass dock & matching 3-dot menu:** Replaced the solid bottom bar on the start screen with a floating frosted Liquid Glass capsule (Settings · Power · More) and a matching rounded Liquid Glass popover menu — using live GPU backdrop blur on Android 12+ (`RenderNode` + `RenderEffect`) with a specular glass rim so scrolling DSP cards, sliders, and textures melt smoothly behind the dock with zero hard black cutoff and zero idle GPU drain.
- **Stationary edge-to-edge background canvas:** Pinned background textures cleanly to the full window edge-to-edge (including behind system bars and landscape camera cutouts) and removed duplicate inner fragment backgrounds — so switching Settings menus glides smoothly over one rock-solid background with zero boxed borders in portrait, landscape, or tablet mode.
- **Visual Background Texture Carousel (10 styles, AMOLED-calibrated):** Replaced the text dropdown in *Look & feel* with a live preview carousel just like Themes, keeping *Marble vein*, *Film grain*, and *Rock grain* and adding 6 calmer audio-inspired procedural surfaces: *Brushed anodized*, *Acoustic grille*, *Soft silk waves*, *Acoustic fabric*, *Studio dot grid*, and *Velvet matte* — all density-scaled, calibrated to stay razor-sharp even on Pure Black AMOLED, and live-updating across *Subtle*, *Balanced*, and *Expressive* strengths.
- **New *Monitor & alerts* settings screen:** Separated monitoring and notification controls out of *Audio processing* into their own Settings page with granular toggles for both the **In-app live monitor** (card visibility, L/R peak dB meters, sample rate & latency, drop/Submix badges, quick Bypass button, quick preset strip) and the **Notification shade monitor** (live monitor, L/R meters, sample rate & latency, active app name, quick Bypass button, keep pinned).

### Privacy-First Crash Reporting (100% Off by Default)
- **Optional automatic crash reporting:** Captures unexpected app crashes (Java/Kotlin) and native audio engine crashes (Android 11+ tombstones) with zero third-party analytics SDKs. Off by default and asks once during first-time setup (or once on upgrade).
- **Separate toggle for device & setup details:** Phone model, Android version, audio capture mode, and active DSP toggles are kept in a separate switch that is also **off by default** — when off, only TarnDSP's version and the scrubbed crash trace are sent.
- **Full transparency & edge protection:** Preview the exact JSON payload anytime in *Settings → Misc → Privacy*. Reports are scrubbed for personal paths/IPs/emails on your phone and again at the Cloudflare edge collector (`tarndsp-crash.sphelos.workers.dev`) with Proof-of-Work anti-spam, strict size/rate limits, and automatic crash grouping.

### Under the Hood (Native Diet & Build Cleanup)
- **Moved Crossfeed HRTF audio out of compiled C code (`-1.08 MB` C bloat):** Extracted the embedded `binaryBlobs.c` hex arrays into raw lossless `.flac` asset files (`hrtf_short.flac` & `hrtf_long.flac`) that are loaded lazily only if you turn on HRTF/Surround Crossfeed — shrinking `libjamesdsp.so`, speeding up native builds, and saving memory when Crossfeed is off.
- **Removed dead Crashlytics stubs:** Deleted the leftover `libcrashlytics-connector` C++ library and legacy `CrashlyticsImpl` Kotlin hooks now that TarnDSP has its own zero-SDK opt-in Crash Reporter.
- **Cleaner Gradle & GitHub stats:** Removed legacy `kapt` (pure `ksp` now), cleared AGP 9 deprecation warnings (`buildFeatures.buildConfig`, `layout.buildDirectory`), and added `.gitattributes` so GitHub language stats reflect TarnDSP's real Kotlin + DSP codebase instead of vendored math libraries.

---

## v0.4.1 — Critical Crash Fixes, Real Game Bypass & Exclusive App Filter

### Stability & Sound Engine Fixes (18/18 Automated Audio & Concurrency Tests Passing)
- **Fixed Crossfeed crashes & massive RAM spike:** Switching Crossfeed on or changing between Surround presets no longer crashes the app when music and profiles (such as Convolver/AutoEQ) are active. Crossfeed now loads only the single filter needed for your chosen mode instead of allocating all four surround filters at once (~80 MB lighter when active).
- **Fixed long Convolver impulse crashes & memory leak:** Long stereo impulse response files that use two-stage convolution now run through the fast NEON path cleanly instead of crashing, and switching impulse responses or buffer sizes no longer leaks memory.
- **Made effect stacking thread-safe:** Protected the entire native audio chain and every effect switch with a recursive engine lock so toggling Crossfeed, Soundstage, Compander, Reverb, PEQ, Loudness, or Ear Safety while music is playing can no longer collide with live audio or deadlock on sample-rate changes.
- **Fixed subtle edge cases found by sanitizer testing:** Fixed an out-of-bounds read in the Compander curve builder, an 8-byte memory alignment issue in Soundstage wideness, and a possible divide-by-zero in Soundstage processing.

### Cleaner Game Bypass & App Filtering
- **Game bypass without doubled audio:** *Auto-bypass games* now detects installed Android games automatically (even when a game plays audio on the normal media channel instead of a dedicated game channel) and skips them cleanly in both MediaProjection and Shizuku Submix mode — so games stay instant with zero doubled audio.
- **New Exclusive (Whitelist) & Blacklist App Filter:** The *App filter* screen now includes a clean **Blacklist / Exclusive** toggle. Use *Blacklist* to skip specific apps, or switch to *Exclusive* to process only the apps you pick while everything else plays untouched (with zero-CPU standby when the Exclusive list is empty).
- **Fixed Live HUD Resume on phone speaker:** Tapping *Resume* on the Live HUD now temporarily overrides *Auto-bypass on speaker* so you can audition effects on your speakers without digging into Settings.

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
