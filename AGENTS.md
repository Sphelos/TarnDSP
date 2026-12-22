# TarnDSP — Project Rules & Checklist

Personal hobby fork of [RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP) (`com.sphelos.tarndsp`), published at `Sphelos/TarnDSP`.

## 1. Release Cadence (Batch Updates)
- **Group changes into meaningful releases** (e.g. `v0.4.0`, `v0.5.0`) instead of cutting tiny one-feature releases.
- **Exception:** Critical crashes or security fixes can ship immediately. Prefix the GitHub Release title or notes with `[CRITICAL]` or `[SECURITY]` so TarnDSP's in-app updater overrides the 24-hour quiet window.
- Keep versions `< 1.0` until the fork feels feature-complete; always increment `versionCode` in `buildSrc/src/main/kotlin/AndroidConfig.kt`.

## 2. Security & Privacy (Always Double-Check Before Pushing)
- **Git identity:** Never set a personal email in `.git/config`. Always commit and tag with the global GitHub noreply email (`167032624+Sphelos@users.noreply.github.com`) and SSH signing (`-S`) so commits/tags stay **Verified**.
- **No secrets or personal data:** Before pushing, scan tracked changes for tokens, real emails, usernames (`hyprtest`), device serials, or LAN/Tailscale IPs.
- **Screenshots:** Crop out the status bar (clock, battery, icons) and navigation bar, and ensure no personal preset names or EXIF metadata leak.
- **Remotes (HARD STOP — NEVER TOUCH UPSTREAM):** Push ONLY to `origin` (`Sphelos/TarnDSP`). **NEVER** commit to, push to, comment on, open PRs against, or interact with `upstream` (`ThePBone/RootlessJamesDSP`) — **EVER**, under any circumstances. Upstream is strictly read-only (`pushurl = no_push`).

## 3. Build, Stability & Double-Check Checklist
- **JDK:** Build with OpenJDK 17 (`JAVA_HOME=/usr/lib/jvm/java-17-openjdk ./gradlew -Dorg.gradle.java.home=/usr/lib/jvm/java-17-openjdk assembleRootlessFdroidRelease -PtargetAbi=arm64-v8a`), not GraalVM.
- **Mandatory checks before any release:**
  1. `zipalign -c -P 16 4` passes (**16 KB ELF page alignment**).
  2. `aapt2 dump badging` confirms `package: name='com.sphelos.tarndsp'` and `application-label:'TarnDSP'`.
  3. `bash tools/run_dsp_tests.sh` passes **26/26** native DSP regression tests (`0 failures`). Use `bash tools/verify_all.sh` as the one-command local verification gate (host tests, sanitizers, RTSan, libFuzzer smoke test, privacy guard, and APK checks; add `--device` to also run the real-Android ART `PresetBackupInstrumentedTest` suite + APK launch/telemetry check on an attached device).
  4. **Preset & Backup Round-Trip Check (Mandatory — Real Android ART):** Always run `connectedRootlessFdroidDebugAndroidTest` (via `bash tools/verify_all.sh --device`) on a real device/emulator before any release so XML parsing, preset creation, **overwriting existing presets**, legacy `v1.6.x` switches, corrupt-file rollback, and full `.tar.gz` backup + clean/dirty restore are verified on real Android ART (not just OpenJDK JVM unit tests).
  5. Install on a real device (or emulator during dev) and confirm `MainActivity` launches and stays open (checks `ContextExtensions.check()` allowlist and guards against startup crashes).
- **Architecture & DSP references:** See `docs/DSP_ARCHITECTURE.md` for the repo map, signal chain, and paper citations.
- **Thread safety:** Never call Android UI/Toast APIs directly from background threads (`ContextExtensions.toast()` dispatches to the main `Looper`).
- **Clean up daemons:** Run `./gradlew --stop` after builds to free RAM.

## 4. Write-Ups, Changelogs & Rule Checks (Priority!)
- **Priority:** Keeping `CHANGELOG.md`, `README.md`, `docs/DSP_ARCHITECTURE.md`, and GitHub Release notes fresh and clear is a top priority — update them alongside every meaningful change, using the `socratic-writeups` skill.
- **Pre-release full `README.md` fact-check:** Before every release, do a full top-to-bottom pass over `README.md` to fact-check every feature, privacy claim, screenshot, and link against the real code, leading with user-facing features (like in-app Feedback, UI, and DSP features) up top before behind-the-scenes work.
- **Plain English, zero "technical vomit":** Explain what listeners actually hear, see, or feel first in everyday words. Avoid raw dev/DSP jargon walls; translate terms briefly when needed.
- **Dedicated clean in-app changelog:** Put a short, plain-text summary at the very top of every GitHub Release body (using `•` bullets, **zero** `*`, `**`, `#`, backticks, or raw Markdown links, under ~850 chars) so both older (`v0.3.0`) and newer in-app update dialogs display a crisp, readable changelog with no mid-word cutoffs.
- **Always include restructuring & paper links:** Cover behind-the-scenes code restructuring/cleanup clearly in plain English, and link every research paper or acoustic standard used with working URLs.
- **Report rule conflicts:** If a request conflicts with any rule here or in global `~/.gemini/AGENTS.md`, report the conflict clearly right away before proceeding.

## 5. Attribution
- Keep upstream credits to `@ThePBone` (RootlessJamesDSP) and `@james34602` (libjamesdsp) intact in `README.md`, `LICENSE`, and About screens.
- Add `Co-authored-by: Gemini <176961590+gemini-code-assist[bot]@users.noreply.github.com>` to AI-assisted commits.
