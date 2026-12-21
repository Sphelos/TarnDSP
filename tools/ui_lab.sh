#!/usr/bin/env bash
set -euo pipefail

readonly ACTION="com.sphelos.tarndsp.UI_LAB_RELOAD"
readonly PACKAGE="com.sphelos.tarndsp"
readonly PREFERRED_DEVICE="${UI_LAB_DEVICE:-}"

device=""
screenshot=""
broadcast_args=()

usage() {
    cat <<'HELP'
Usage: tools/ui_lab.sh [--device SERIAL] [UI lab options] [--screenshot PATH]

Send live UI changes to a running TarnDSP uiLab build. Uses --device, $UI_LAB_DEVICE
when connected, or the first connected adb device.

Options:
  --device SERIAL          Select an adb device
  --theme NAME             Select an app theme enum, such as SAILOR_TANGERINE
  --preset NAME            Apply studio_amber, warm_paper,
                           high_contrast_slate, or calm_sage
  --accent HEX             Set the custom accent color
  --secondary HEX          Set the custom secondary color
  --canvas HEX             Set the custom canvas color
  --mode MODE              Set dark, light, or system appearance
  --amoled BOOL            Set pure black mode to true or false
  --active-first BOOL      Put enabled DSP effects first alphabetically
  --high-clarity BOOL      Set high clarity typography to true or false
  --mono-font BOOL         Set monospace typography to true or false
  --texture NAME           Set the background texture style
  --open-screen NAME       Open main, settings, appearance, audio_format, or about
  --preview-verdict NAME   Preview an Audio Stability Advisor verdict
  --screenshot PATH        Save a screenshot to PATH after applying changes
  -h, --help               Show this help

Examples:
  tools/ui_lab.sh --preset studio_amber
  tools/ui_lab.sh --mode light --high-clarity true --open-screen appearance
  tools/ui_lab.sh --preview-verdict bt_honest --screenshot /tmp/tarndsp.png
HELP
}

fail() {
    printf 'ui_lab: %s\n' "$*" >&2
    exit 2
}

require_value() {
    [[ $# -ge 2 && -n "$2" ]] || fail "Missing value for $1"
}

add_string_extra() {
    local option="$1"
    local extra="$2"
    local value="${3-}"
    require_value "$option" "$value"
    broadcast_args+=(--es "$extra" "$value")
}

add_boolean_extra() {
    local option="$1"
    local extra="$2"
    local value="${3-}"
    require_value "$option" "$value"
    value="${value,,}"
    [[ "$value" == true || "$value" == false ]] || fail "$option expects true or false"
    broadcast_args+=(--ez "$extra" "$value")
}

while (($#)); do
    case "$1" in
        --device)
            require_value "$1" "${2-}"
            device="$2"
            shift 2
            ;;
        --screenshot)
            require_value "$1" "${2-}"
            screenshot="$2"
            shift 2
            ;;
        --theme) add_string_extra "$1" theme "${2-}"; shift 2 ;;
        --preset) add_string_extra "$1" preset "${2-}"; shift 2 ;;
        --accent) add_string_extra "$1" accent "${2-}"; shift 2 ;;
        --secondary) add_string_extra "$1" secondary "${2-}"; shift 2 ;;
        --canvas) add_string_extra "$1" canvas "${2-}"; shift 2 ;;
        --mode) add_string_extra "$1" mode "${2-}"; shift 2 ;;
        --amoled) add_boolean_extra "$1" amoled "${2-}"; shift 2 ;;
        --active-first) add_boolean_extra "$1" active_first "${2-}"; shift 2 ;;
        --high-clarity) add_boolean_extra "$1" high_clarity "${2-}"; shift 2 ;;
        --mono-font) add_boolean_extra "$1" mono_font "${2-}"; shift 2 ;;
        --texture) add_string_extra "$1" texture "${2-}"; shift 2 ;;
        --open-screen) add_string_extra "$1" open_screen "${2-}"; shift 2 ;;
        --preview-verdict) add_string_extra "$1" preview_verdict "${2-}"; shift 2 ;;
        -h|--help)
            usage
            exit 0
            ;;
        *) fail "Unknown option: $1" ;;
    esac
done

command -v adb >/dev/null 2>&1 || fail "adb was not found in PATH"

if [[ -z "$device" ]]; then
    mapfile -t connected_devices < <(adb devices | awk 'NR > 1 && $2 == "device" { print $1 }')
    for candidate in "${connected_devices[@]}"; do
        if [[ "$candidate" == "$PREFERRED_DEVICE" ]]; then
            device="$candidate"
            break
        fi
    done
    if [[ -z "$device" && ${#connected_devices[@]} -gt 0 ]]; then
        device="${connected_devices[0]}"
    fi
fi
[[ -n "$device" ]] || fail "No connected adb device found; connect one or pass --device SERIAL"

if ((${#broadcast_args[@]})); then
    adb -s "$device" shell am broadcast \
        -a "$ACTION" \
        -p "$PACKAGE" \
        "${broadcast_args[@]}"
fi

if [[ -n "$screenshot" ]]; then
    adb -s "$device" shell screencap -p /data/local/tmp/screen.png
    mkdir -p "$(dirname "$screenshot")"
    adb -s "$device" pull /data/local/tmp/screen.png "$screenshot"
fi
