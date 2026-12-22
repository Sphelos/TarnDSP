# TarnDSP v0.8.0 — Clean-Room Backend Rewrite Plan (Presets, Backups, Imports & Updates)

## Strategy: Clean-Room Branch First, Backwards Compatibility Second
Start a dedicated branch (e.g. `refactor/v0.8.0-android-backend`), **rip out** the inherited upstream backend for **presets, backups/restores, legacy imports, and in-app update delivery**, build a lean, memory-safe, transactional, Android-native system from scratch, verify it on real Android ART (`connectedRootlessFdroidDebugAndroidTest`), and **then** wire in a clean, read-only backwards-compatibility layer for older `.tar` / `.tar.gz` archives.

---

## Findings from the v0.7.1 / v0.7.2 Helium Audits (Why We Are Rewriting)

1. **Raw `/shared_prefs/dsp_*.xml` disk access races with Android's `SharedPreferencesImpl`:**
   - UI controls write asynchronously via `.apply()`; zipping `/shared_prefs/*.xml` off disk can capture stale or mid-rename files, and overwriting XML files on disk leaves Android's in-memory `SharedPreferencesImpl` cache stale.
2. **OpenJDK (Xerces) vs Android ART (Apache Harmony) XML DOM mismatch:**
   - `javax.xml.parsers.DocumentBuilderFactory` passes desktop JVM tests (`Xerces`) while throwing `UnsupportedOperationException` on Android (`Harmony`, e.g. `isXIncludeAware = false`), and silently ignores several `javax.xml` security flags.
   - Even Robolectric runs on JVM `javax.xml` — only real on-device `androidTest` catches ART/Harmony bugs.
3. **Abandoned `org.kamranzafar:jtar:2.3`:**
   - Had an infinite-loop 100% CPU hang in `TarInputStream.skipPad()` on truncated/corrupt streams, ASCII / 100-char filename limits, and forced disk-temp metadata workarounds (`Tar.Composer.close()` injecting Android `Context` via Koin).
4. **Non-transactional wipe-before-verify:**
   - Upstream cleared live DSP preferences before validating archive contents, turning any parse or I/O error into a silent `0 ON` wipe.
   - `ProfileManager` stored profiles in `profile.tar` and cleared current prefs even if saving failed.
5. **Fragile In-App Updater `Cache.Provider` URI & Path Slicing:**
   - `Cache.getReleaseUri()` sliced `file.path` (canonical `/data/data/...`) against `context.cacheDir.path` (`/data/user/0/...`), corrupting the `content://` URI and causing Android Package Installer *"There was a problem parsing the package."* errors.
6. **Scattered Namespace & File-Type Definitions:**
   - DSP preference namespaces (`dsp_*`), file extensions, and path sanitization were duplicated across `Preset.kt`, `BackupManager.kt`, `LegacyImportManager.kt`, `SharedPrefsXmlImporter.kt`, `MainActivity.kt`, and `FileLibraryDialogFragment.kt`.

---

## Target Clean-Room Architecture (v0.8.0)

### 1. Live Runtime Storage
- **Stay on `SharedPreferences` for live UI runtime** (AndroidX `PreferenceFragmentCompat` binds synchronously via `OnSharedPreferenceChangeListener`; Jetpack DataStore would require `runBlocking` on the main thread for ~15 tiny audio-knob maps).
- Consolidate all DSP namespaces into a single source of truth (`DspNamespaces.ALL`).

### 2. New Lean, Memory-Safe `SnapshotRepository` (Presets & Backups)
- **Zero raw `/shared_prefs/*.xml` disk I/O:** Snapshot and restore directly via `Context.getSharedPreferences(ns, MODE_PRIVATE).all` in memory.
- **Versioned JSON + SHA-256 Envelope (`kotlinx.serialization`, already in project):**
  - Typed schema (`schemaVersion`, `appVersion`, `createdAtUtc`, `sha256`, `namespaces: Map<String, Map<String, TypedPrefValue>>`, `assets` manifest).
  - Bounded streaming reads (strict entry count + total byte caps, zero unbounded memory spikes).
- **Standard Android `java.util.zip` Container:**
  - Built directly into Android ART — drop `org.kamranzafar:jtar:2.3` from `app/build.gradle.kts` completely.
  - Primary extensions: `.tdsp` (presets) and `.tdsp-backup.zip` (full backups), while keeping `.tar` intent filters in `AndroidManifest.xml`.
- **Transactional 2-Phase Apply + Atomic Rollback:**
  1. Validate archive limits, parse JSON + verify SHA-256, and stage any external assets (`Convolver/`, `DDC/`, `Liveprog/`, optional custom font) in a unique temp directory **before** touching any live preference or user file.
  2. Capture an in-memory rollback snapshot of current `SharedPreferences`.
  3. Commit all namespaces; if any write fails, immediately restore the rollback snapshot and abort cleanly (zero partial wipes).
- **Clean `ProfileManager`:** Store per-device profiles using the same `SnapshotRepository` (JSON snapshot, no `profile.tar`, no deprecated `finalize()`).

### 3. Clean, Bulletproof In-App Updater (`UpdateInstaller` + `FileProvider`)
- Replace custom `Cache.Provider` string-slicing with standard AndroidX `FileProvider` (or a minimal, URI-builder-only `ContentProvider` with zero string slicing).
- Keep strict HTTPS GitHub host allowlist, `150 MB` cap, SHA-256 verification, package ID check, and signing-certificate pinning.
- Verify `ContentProvider` URI resolution + `ContentResolver.openInputStream` + `PackageInstaller` / `Intent.ACTION_VIEW` handoff in real-Android ART tests.

### 4. Backwards Compatibility Layer (Wired In After Core Passes)
- Add a clean, isolated, **read-only** `LegacyArchiveAdapter`:
  - Minimal bounded TAR/GZIP reader (no `jtar:2.3`, proper PAX/USTAR/EOF handling) + Android-native `XmlPullParser` (`org.xmlpull.v1` / `android.util.Xml` with `DOCTYPE` rejected).
  - Imports every legacy `v1.6.x`–`v0.7.x` `.tar` preset and `.tar.gz` backup directly into the exact same `SnapshotEnvelope` data model so the transactional apply & rollback engine handles legacy and modern files identically.
  - Optional legacy `.tar` export only if needed for sharing presets back with upstream RootlessJamesDSP.

### 5. Mandatory Verification Gate (Real Android ART)
- Expand `app/src/androidTest/` (`PresetBackupInstrumentedTest.kt` + `UpdaterInstrumentedTest.kt`) run via `bash tools/verify_all.sh --device`:
  - Full save / overwrite / switch / corrupt-rollback / clean & dirty backup round-trips on real Android ART.
  - Fixture corpus of real `v1.6.x`–`v0.7.2` `.tar` and `.tar.gz` archives verified through `LegacyArchiveAdapter`.
  - Live `ContentProvider` APK URI delivery test for the in-app updater.
- Keep `26/26` native DSP tests, ASan/UBSan/LSan/TSan/RTSan, `libFuzzer`, and JVM unit tests green throughout.
