#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JDSP_DIR="$ROOT/app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp"
PKG="com.sphelos.tarndsp"
MAIN_ACTIVITY="me.timschneeberger.rootlessjamesdsp.activity.MainActivity"
JDK17="/usr/lib/jvm/java-17-openjdk"

RUN_DEVICE=0
SKIP_APK=0
FUZZ_SECONDS=10

usage() {
    cat <<EOF
Usage: bash tools/verify_all.sh [--device] [--skip-apk] [--fuzz-seconds N]

Options:
  --device            Install the arm64-v8a release APK on a connected ADB device,
                      run connectedRootlessFdroidDebugAndroidTest (ART tests),
                      launch MainActivity (without force-stop), and run a 5s
                      non-intrusive bench_device.py telemetry check.
  --skip-apk          Skip the OpenJDK 17 APK build, zipalign, and aapt2 checks.
  --fuzz-seconds N    Duration for the libFuzzer smoke test (default: 10).
  -h, --help          Show this help message and exit.
EOF
}

while (($#)); do
    case "$1" in
        --device)
            RUN_DEVICE=1
            shift
            ;;
        --skip-apk)
            SKIP_APK=1
            shift
            ;;
        --fuzz-seconds)
            if (($# < 2)) || ! [[ "$2" =~ ^[1-9][0-9]*$ ]]; then
                echo "ERROR: --fuzz-seconds requires a positive integer" >&2
                exit 1
            fi
            FUZZ_SECONDS="$2"
            shift 2
            ;;
        --fuzz-seconds=*)
            val="${1#*=}"
            if ! [[ "$val" =~ ^[1-9][0-9]*$ ]]; then
                echo "ERROR: --fuzz-seconds requires a positive integer" >&2
                exit 1
            fi
            FUZZ_SECONDS="$val"
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "ERROR: Unknown option: $1" >&2
            usage >&2
            exit 1
            ;;
    esac
done

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/tarndsp-verify.XXXXXX")"
GRADLE_STARTED=0

cleanup() {
    local rc=$?
    if ((GRADLE_STARTED)); then
        echo ""
        echo "==> Stopping Gradle daemon"
        (cd "$ROOT" && ./gradlew --stop >/dev/null 2>&1) || true
    fi
    rm -rf "$TMP_DIR"
    exit "$rc"
}
trap cleanup EXIT

banner() {
    echo ""
    echo "================================================================"
    echo " $1"
    echo "================================================================"
}

find_build_tool() {
    local tool="$1"
    local root candidate
    for root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Android/Sdk"; do
        [[ -n "$root" && -d "$root/build-tools" ]] || continue
        candidate="$(find "$root/build-tools" -mindepth 2 -maxdepth 2 -type f -name "$tool" -perm -u+x 2>/dev/null | sort -V | tail -n 1 || true)"
        if [[ -n "$candidate" ]]; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    if command -v "$tool" >/dev/null 2>&1; then
        command -v "$tool"
        return 0
    fi
    return 1
}

find_arm64_apk() {
    local rel_dir="$ROOT/app/build/outputs/apk/rootlessFdroid/release"
    local meta="$rel_dir/output-metadata.json"
    local apk=""
    if [[ -f "$meta" ]] && command -v python3 >/dev/null 2>&1; then
        apk="$(python3 - "$meta" "$rel_dir" <<'PY'
import json, os, sys
meta_path, rel_dir = sys.argv[1], sys.argv[2]
with open(meta_path, "r", encoding="utf-8") as f:
    data = json.load(f)
for elem in data.get("elements", []):
    filters = elem.get("filters", [])
    if any(flt.get("filterType") == "ABI" and flt.get("value") == "arm64-v8a" for flt in filters):
        candidate = os.path.join(rel_dir, elem.get("outputFile", ""))
        if os.path.isfile(candidate):
            print(candidate)
            break
PY
)"
    fi
    if [[ -z "$apk" ]]; then
        apk="$(find "$rel_dir" -maxdepth 1 -type f -name '*-arm64-v8a-release.apk' -printf '%T@ %p\n' 2>/dev/null | sort -nr | head -n 1 | cut -d' ' -f2- || true)"
    fi
    if [[ -z "$apk" || ! -f "$apk" ]]; then
        return 1
    fi
    printf '%s\n' "$apk"
}

cd "$ROOT"

# 1. GCC fast regression suite
banner "1/7 Host DSP Regression Suite (GCC)"
bash tools/run_dsp_tests.sh

# 2. Clang ASan + UBSan + LSan + TSan
banner "2/7 Host DSP Sanitizers (Clang ASan/UBSan/LSan/TSan)"
bash tools/run_dsp_tests.sh --sanitizers

# 3. Clang RTSan steady-state zero-alloc check
banner "3/7 Host DSP Real-Time Safety Check (Clang RTSan)"
bash tools/run_dsp_tests.sh --rtsan

# 4. libFuzzer smoke test
banner "4/7 libFuzzer DSP Smoke Test (${FUZZ_SECONDS}s)"
if ! command -v clang >/dev/null 2>&1 || ! command -v clang++ >/dev/null 2>&1; then
    echo "ERROR: clang and clang++ are required for the libFuzzer smoke test" >&2
    exit 1
fi
mapfile -t SRCS < <(find "$JDSP_DIR" -name '*.c' | sort)
FUZZ_OBJS_DIR="$TMP_DIR/fuzz-objs"
FUZZ_CORPUS_DIR="$TMP_DIR/fuzz-corpus"
FUZZ_BIN="$TMP_DIR/fuzz_dsp"
mkdir -p "$FUZZ_OBJS_DIR" "$FUZZ_CORPUS_DIR"

clang++ -O2 -std=c++17 \
    -fsanitize=fuzzer,address,undefined \
    -I"$JDSP_DIR" -c tools/fuzz_dsp.cpp -o "$FUZZ_OBJS_DIR/fuzz_dsp.o"

OBJS=()
i=0
for src in "${SRCS[@]}"; do
    obj="$FUZZ_OBJS_DIR/jdsp_${i}.o"
    clang -O2 -std=gnu11 \
        -Wno-incompatible-pointer-types -Wno-implicit-int -Wno-implicit-function-declaration \
        -fsanitize=fuzzer-no-link,address,undefined \
        -I"$JDSP_DIR" -c "$src" -o "$obj"
    OBJS+=("$obj")
    i=$((i + 1))
done

clang++ -O2 -fsanitize=fuzzer,address,undefined \
    "$FUZZ_OBJS_DIR/fuzz_dsp.o" "${OBJS[@]}" -lm -lpthread -o "$FUZZ_BIN"

ASAN_OPTIONS=detect_leaks=1:halt_on_error=1 \
UBSAN_OPTIONS=print_stacktrace=1:halt_on_error=1 \
    "$FUZZ_BIN" -max_total_time="$FUZZ_SECONDS" -artifact_prefix="$FUZZ_CORPUS_DIR/" "$FUZZ_CORPUS_DIR"
echo "[PASS] libFuzzer smoke test (${FUZZ_SECONDS}s, 0 crashes/leaks)"

# 5. Privacy grep on tracked files
banner "5/7 Tracked-File Privacy Guard"
PRIVACY_FAIL=0
USER_PAT='hypr''test'

user_hits="$(git grep -nI -F "$USER_PAT" -- \
    ':!AGENTS.md' \
    ':!tools/verify_all.sh' \
    ':!.github/workflows/ci.yml' || true)"
if [[ -n "$user_hits" ]]; then
    echo "FAIL: Local username found in tracked files:" >&2
    echo "$user_hits" >&2
    PRIVACY_FAIL=1
fi

ip_hits="$(git grep -nI -E '(^|[^0-9])(100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]{1,3}\.[0-9]{1,3}|192\.168\.[0-9]{1,3}\.[0-9]{1,3})([^0-9]|$)' -- \
    ':!tools/verify_all.sh' \
    ':!.github/workflows/ci.yml' || true)"
if [[ -n "$ip_hits" ]]; then
    echo "FAIL: Private LAN or Tailscale IP found in tracked files:" >&2
    echo "$ip_hits" >&2
    PRIVACY_FAIL=1
fi

email_hits="$(git grep -nI -E '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}' -- \
    ':!app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp/Effects/eel2/' \
    ':!app/src/main/assets/Liveprog/' \
    ':!app/src/main/cpp/libjdspimptoolbox/' \
    ':!tools/verify_all.sh' \
    ':!.github/workflows/ci.yml' \
    | grep -Ev 'users\.noreply\.github\.com|(this|super|return)@|example\.com' || true)"
if [[ -n "$email_hits" ]]; then
    echo "FAIL: Potential personal email found in tracked files:" >&2
    echo "$email_hits" >&2
    PRIVACY_FAIL=1
fi

if ((PRIVACY_FAIL)); then
    exit 1
fi
echo "[PASS] No leaked usernames, personal emails, or LAN/Tailscale IPs in tracked files"

# 6. JVM unit tests + 7. Release APK build + 16 KB alignment + badging check
APK_PATH=""
if ((SKIP_APK)); then
    banner "6/7 JVM Unit Tests (SKIPPED via --skip-apk)"
    banner "7/7 APK Build & Verification (SKIPPED via --skip-apk)"
else
    if [[ ! -d "$JDK17" ]]; then
        echo "ERROR: OpenJDK 17 not found at $JDK17" >&2
        exit 1
    fi
    GRADLE_STARTED=1

    banner "6/7 JVM Unit Tests (OpenJDK 17)"
    JAVA_HOME="$JDK17" ./gradlew -Dorg.gradle.java.home="$JDK17" \
        testRootlessFdroidDebugUnitTest -PtargetAbi=arm64-v8a
    echo "[PASS] testRootlessFdroidDebugUnitTest"

    banner "7/7 Release APK Build (arm64-v8a), zipalign & aapt2"
    JAVA_HOME="$JDK17" ./gradlew -Dorg.gradle.java.home="$JDK17" \
        assembleRootlessFdroidRelease -PtargetAbi=arm64-v8a

    APK_PATH="$(find_arm64_apk)" || {
        echo "ERROR: Built arm64-v8a release APK not found" >&2
        exit 1
    }
    echo "APK: $APK_PATH"

    ZIPALIGN="$(find_build_tool zipalign)" || {
        echo "ERROR: zipalign not found in ANDROID_HOME/ANDROID_SDK_ROOT/~/Android/Sdk/build-tools" >&2
        exit 1
    }
    AAPT2="$(find_build_tool aapt2)" || {
        echo "ERROR: aapt2 not found in ANDROID_HOME/ANDROID_SDK_ROOT/~/Android/Sdk/build-tools" >&2
        exit 1
    }

    "$ZIPALIGN" -c -P 16 4 "$APK_PATH"
    echo "[PASS] zipalign -c -P 16 4 (16 KB ELF page alignment)"

    BADGING="$("$AAPT2" dump badging "$APK_PATH")"
    if ! grep -Fq "package: name='${PKG}'" <<<"$BADGING"; then
        echo "ERROR: aapt2 badging missing package: name='${PKG}'" >&2
        exit 1
    fi
    if ! grep -Fq "application-label:'TarnDSP'" <<<"$BADGING"; then
        echo "ERROR: aapt2 badging missing application-label:'TarnDSP'" >&2
        exit 1
    fi
    echo "[PASS] aapt2 badging confirmed package='${PKG}' and application-label='TarnDSP'"
fi

# Optional 7. Real-device ART instrumented tests, install, launch & 5s telemetry check
if ((RUN_DEVICE)); then
    banner "Optional Device Check (ART tests, install, launch & 5s bench_device.py)"
    if ! command -v adb >/dev/null 2>&1; then
        echo "ERROR: adb is required for --device" >&2
        exit 1
    fi
    DEVICE_COUNT="$(adb devices | awk 'NR>1 && $2=="device" {c++} END {print c+0}')"
    if ((DEVICE_COUNT == 0)); then
        echo "ERROR: No authorized ADB device found" >&2
        exit 1
    fi
    if [[ ! -d "$JDK17" ]]; then
        echo "ERROR: OpenJDK 17 not found at $JDK17" >&2
        exit 1
    fi
    GRADLE_STARTED=1
    echo "Running Android ART instrumented tests (connectedRootlessFdroidDebugAndroidTest)..."
    JAVA_HOME="$JDK17" ./gradlew -Dorg.gradle.java.home="$JDK17" \
        connectedRootlessFdroidDebugAndroidTest -PtargetAbi=arm64-v8a
    echo "[PASS] connectedRootlessFdroidDebugAndroidTest"
    if [[ -z "$APK_PATH" ]]; then
        APK_PATH="$(find_arm64_apk)" || {
            echo "ERROR: No existing arm64-v8a release APK found (drop --skip-apk to build it)" >&2
            exit 1
        }
    fi
    echo "Installing: $APK_PATH"
    adb install -r "$APK_PATH"
    echo "Launching MainActivity (no force-stop)..."
    adb shell am start -W -n "${PKG}/${MAIN_ACTIVITY}"
    sleep 1
    if ! adb shell pidof "$PKG" >/dev/null 2>&1; then
        echo "ERROR: ${PKG} is not running after launch" >&2
        exit 1
    fi
    python3 "$ROOT/tools/bench_device.py" --pkg "$PKG" --duration 5
    echo "[PASS] Device ART tests, install, launch & 5s telemetry check completed"
fi

echo ""
echo "All requested verification steps passed."
