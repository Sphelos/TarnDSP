#!/usr/bin/env python3
"""Capture TarnDSP Android audio-routing glitches for local debugging."""

from __future__ import annotations

import argparse
import datetime as dt
import json
import re
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterable


CONTROL_ACTION = "com.sphelos.tarndsp.debug.CONTROL"
ENGINE_LAUNCHER = "me.timschneeberger.rootlessjamesdsp.activity.EngineLauncherActivity"
DEFAULT_PACKAGE = "com.sphelos.tarndsp.debug"
RUN_ROOT = Path("/tmp/tarndsp-glitch-runs")

# Mirrors the AudioStreamGuard track row and is deliberately strict: unmatched rows
# stay out of the report rather than being guessed from unrelated AudioFlinger data.
ACTIVE_TRACK_RE = re.compile(
    r"^\s*(?:[A-Z0-9]+\s+)?\d+\s+yes\s+(\d+)\s*/\s*(\d+)\s+(\d+)\s+\d+\s+[A-Z]"
    r"\s+0x[0-9a-fA-F]+\s+[0-9a-fA-F]+\s+[0-9a-fA-F]+\s+\d+\s+(\d+)\s+\d+\s+\d+"
    r"\s+(-inf|-?\d+(?:\.\d+)?)\s+.*?\s+(true|false)\s+[0-9a-fA-F]+\s+\d+\s+\d+"
    r"\s+[a-zA-Z]\s+\d+\*?\s+\d+\s+(?:true|false)\s+(true|false)"
)
EFFECT_STATE_RE = re.compile(r"^0*(\d+)\s+\d+\s+[yn]\s+[yn]\s+([yn])\s+[yn]$")
EFFECT_CLIENT_PID_RE = re.compile(r"^(\d+)\s+-?\d+\s+(?:yes|no)\s+(?:yes|no)\s+\d+\s+\d+$")
PHYSICAL_DEVICE_RE = re.compile(
    r"AUDIO_DEVICE_OUT_(?:SPEAKER|EARPIECE|BLUETOOTH|BLE|USB|WIRED|LINE|HDMI|SPDIF)"
    r"|\b(?:A2DP|SPEAKER|USB|WIRED_HEADSET|WIRED_HEADPHONE|HEADPHONES|HDMI)\b",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class Track:
    pid: int
    uid: int
    session_id: int
    stream_type: int
    route: str
    gain_db: float
    port_muted: bool
    internal_muted: bool
    our_mute_effect: bool

    @property
    def audible(self) -> bool:
        return not self.port_muted and not self.internal_muted and self.gain_db > -45.0

    def label(self) -> str:
        state = "audible" if self.audible else "muted"
        return f"pid={self.pid} uid={self.uid} sid={self.session_id} {self.route} {state}"


def now_iso() -> str:
    return dt.datetime.now().astimezone().isoformat(timespec="milliseconds")


def adb_base(serial: str | None) -> list[str]:
    return ["adb", *( ["-s", serial] if serial else [] )]


def adb(serial: str | None, *args: str, check: bool = True, timeout: float = 30.0) -> str:
    command = adb_base(serial) + list(args)
    result = subprocess.run(command, text=True, capture_output=True, timeout=timeout)
    if check and result.returncode:
        raise RuntimeError(f"command failed ({result.returncode}): {' '.join(command)}\n{result.stderr.strip()}")
    return result.stdout.strip()


def shell(serial: str | None, *args: str, check: bool = True, timeout: float = 30.0) -> str:
    return adb(serial, "shell", *args, check=check, timeout=timeout)


def control(serial: str | None, package: str, cmd: str, **extras: str | bool) -> str:
    args = ["am", "broadcast", "-a", CONTROL_ACTION, "-p", package, "--es", "cmd", cmd]
    for key, value in extras.items():
        if isinstance(value, bool):
            args.extend(("--ez", key, "true" if value else "false"))
        else:
            args.extend(("--es", key, str(value)))
    return shell(serial, *args, check=False)


def last_status(serial: str | None, package: str) -> dict[str, Any]:
    control(serial, package, "status")
    for _ in range(8):
        time.sleep(0.2)
        output = shell(serial, "logcat", "-d", "-s", "TarnDebug:I", check=False)
        for line in reversed(output.splitlines()):
            match = re.search(r"TarnDebug:\s*(\{.*\})\s*$", line)
            if not match:
                continue
            try:
                return json.loads(match.group(1))
            except json.JSONDecodeError:
                continue
    return {}


def parse_uid(output: str) -> int | None:
    match = re.search(r"\buid:(\d+)\b", output)
    if match:
        return int(match.group(1))
    match = re.search(r"\buserId=(\d+)\b", output)
    return int(match.group(1)) if match else None


def package_uid(serial: str | None, package: str) -> int | None:
    output = shell(serial, "cmd", "package", "list", "packages", "-U", package, check=False)
    uid = parse_uid(output)
    if uid is not None:
        return uid
    return parse_uid(shell(serial, "dumpsys", "package", package, check=False))


def package_pids(serial: str | None, package: str) -> set[int]:
    output = shell(serial, "pidof", package, check=False)
    return {int(value) for value in re.findall(r"\d+", output)}


def split_output_sections(dump: str) -> list[list[str]]:
    sections: list[list[str]] = []
    current: list[str] | None = None
    for line in dump.splitlines():
        if line.startswith("Output thread "):
            if current is not None:
                sections.append(current)
            current = [line]
        elif line.startswith("Input thread ") or line.startswith("Global session refs"):
            if current is not None:
                sections.append(current)
                current = None
        elif current is not None:
            current.append(line)
    if current is not None:
        sections.append(current)
    return sections


def classify_route(lines: Iterable[str]) -> str:
    material = list(lines)
    route_lines = [
        line for line in material
        if not any(token in line.lower() for token in ("supported", "available", "mask"))
        and any(token in line.lower() for token in ("device", "route", "port", "mtype"))
    ]
    if (material and "REMOTE_SUBMIX" in material[0].upper()) or any("REMOTE_SUBMIX" in line.upper() for line in route_lines):
        return "REMOTE_SUBMIX"
    if any(PHYSICAL_DEVICE_RE.search(line) for line in route_lines):
        return "PHYSICAL"
    return "UNKNOWN"


def our_mute_sessions(lines: Iterable[str], own_pids: set[int]) -> set[int]:
    sessions: set[int] = set()
    effect_session = -1
    effect_enabled = False
    effect_name: str | None = None
    client_pids: set[int] = set()

    def flush() -> None:
        nonlocal effect_session, effect_enabled, effect_name, client_pids
        name = (effect_name or "").lower()
        mute_type = "dynamics processing" in name or "dynamicsprocessing" in name or name == "volume"
        if effect_session > 0 and effect_enabled and mute_type and own_pids.intersection(client_pids):
            sessions.add(effect_session)
        effect_session = -1
        effect_enabled = False
        effect_name = None
        client_pids = set()

    for line in lines:
        if line.lstrip().startswith("Local log:"):
            break
        trimmed = line.strip()
        if trimmed.startswith("Effect ID "):
            flush()
            continue
        state = EFFECT_STATE_RE.match(trimmed)
        if state:
            effect_session = int(state.group(1))
            effect_enabled = state.group(2) == "y"
            continue
        if trimmed.startswith("- name: "):
            effect_name = trimmed.removeprefix("- name: ").strip()
            continue
        client = EFFECT_CLIENT_PID_RE.match(trimmed)
        if client:
            client_pids.add(int(client.group(1)))
    flush()
    return sessions


def parse_audio_flinger(dump: str, own_pids: set[int], own_uid: int | None) -> list[Track]:
    tracks: list[Track] = []
    for lines in split_output_sections(dump):
        route = classify_route(lines)
        mute_sessions = our_mute_sessions(lines, own_pids)
        in_local_log = False
        for line in lines:
            if line.lstrip().startswith("Local log:"):
                in_local_log = True
                continue
            if in_local_log:
                continue
            match = ACTIVE_TRACK_RE.match(line)
            if not match:
                continue
            try:
                pid = int(match.group(1))
                uid = int(match.group(2))
                session_id = int(match.group(3))
                stream_type = int(match.group(4))
            except ValueError:
                continue
            if uid < 10000 or session_id <= 0 or stream_type != 3:
                continue
            gain = -120.0 if match.group(5).lower() == "-inf" else float(match.group(5))
            is_ours = pid in own_pids or (own_uid is not None and uid == own_uid)
            tracks.append(Track(
                pid=pid,
                uid=uid,
                session_id=session_id,
                stream_type=stream_type,
                route=route,
                gain_db=gain,
                port_muted=match.group(6) == "true",
                internal_muted=match.group(7) == "true",
                our_mute_effect=(not is_ours and session_id in mute_sessions),
            ))
    return tracks


def identify_glitches(
    tracks: list[Track],
    running: bool,
    own_pids: set[int],
    own_uid: int | None,
) -> list[dict[str, Any]]:
    if not running:
        return []
    is_ours = lambda track: track.pid in own_pids or (own_uid is not None and track.uid == own_uid)
    tarn_tracks = [track for track in tracks if is_ours(track)]
    app_tracks = [track for track in tracks if not is_ours(track) and track.uid >= 10000]
    glitches: list[dict[str, Any]] = []

    if len(tarn_tracks) >= 2:
        glitches.append({
            "type": "duplicate_tarndsp_tracks",
            "tracks": [track.label() for track in tarn_tracks],
        })

    unmuted_physical = [
        track for track in app_tracks
        if track.route == "PHYSICAL" and track.audible and not track.our_mute_effect
    ]
    if unmuted_physical:
        glitches.append({
            "type": "unmuted_app_on_physical_output",
            "tracks": [track.label() for track in unmuted_physical],
        })

    by_identity: dict[tuple[int, int, int], set[str]] = {}
    identity_tracks: dict[tuple[int, int, int], list[Track]] = {}
    for track in app_tracks:
        identity = (track.pid, track.uid, track.session_id)
        by_identity.setdefault(identity, set()).add(track.route)
        identity_tracks.setdefault(identity, []).append(track)
    split = [
        entry for identity, routes in by_identity.items()
        if "REMOTE_SUBMIX" in routes and "PHYSICAL" in routes
        and any(track.route == "PHYSICAL" and track.audible and not track.our_mute_effect
                for track in identity_tracks[identity])
        for entry in [identity_tracks[identity]]
    ]
    if split:
        glitches.append({
            "type": "app_split_remote_submix_and_physical",
            "tracks": [track.label() for group in split for track in group],
        })
    return glitches


def write_glitch_event(events: list[dict[str, Any]], mode: str, state: str, glitch: dict[str, Any]) -> None:
    events.append({
        "timestamp": now_iso(),
        "mode": mode,
        "state": state,
        **glitch,
    })


def dispatch_media(serial: str | None, action: str) -> None:
    shell(serial, "cmd", "media_session", "dispatch", action, check=False)


def launch_player(serial: str | None, player: str) -> None:
    package = {"spotify": "com.spotify.music", "namida": "com.msob7y.namida"}[player]
    shell(serial, "am", "start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", package, check=False)


def set_bluetooth(serial: str | None, enabled: bool) -> None:
    shell(serial, "cmd", "bluetooth_manager", "enable" if enabled else "disable", check=False)


def start_projection_ui(serial: str | None, package: str) -> None:
    shell(serial, "am", "start", "-n", f"{package}/{ENGINE_LAUNCHER}", check=False)


def capture_bundle(serial: str | None, package: str, args: argparse.Namespace) -> Path:
    stamp = dt.datetime.now().strftime("%Y%m%d_%H%M%S_%f")
    output_dir = RUN_ROOT / stamp
    output_dir.mkdir(parents=True, exist_ok=False)
    snapshots_path = output_dir / "snapshots.txt"
    glitches_path = output_dir / "glitches.json"
    logcat_path = output_dir / "logcat.txt"
    events: list[dict[str, Any]] = []
    active_glitches: dict[str, dict[str, Any]] = {}
    previous_summary: tuple[str, ...] | None = None

    shizuku = False
    try:
        shizuku = bool(last_status(serial, package).get("shizukuReady"))
    except Exception as exc:
        raise RuntimeError(f"TarnDSP Debug Lab did not answer status: {exc}") from exc

    if args.mode == "both":
        modes = ["submix", "mediaprojection"] if shizuku else ["mediaprojection"]
        if not shizuku:
            print("Shizuku is not ready; both mode will run MediaProjection only.", file=sys.stderr)
    elif args.mode == "submix" and not shizuku:
        raise RuntimeError("--mode submix requires Shizuku to be ready and permitted")
    else:
        modes = [args.mode]

    with snapshots_path.open("w", encoding="utf-8") as snapshots:
        snapshots.write(f"TarnDSP glitch run started {now_iso()}\npackage={package}\nmode={args.mode}\n\n")
        for mode in modes:
            print(f"Starting {mode} run ({args.duration:g}s)")
            control(serial, package, "power_off")
            time.sleep(1.0)
            control(serial, package, "set_pref", key="submix", bool_val=(mode == "submix"))
            time.sleep(0.5)
            if mode == "submix":
                control(serial, package, "power_on")
            else:
                start_projection_ui(serial, package)
                print("If Android shows the screen-capture prompt, approve it to start MediaProjection.")

            launch_player(serial, args.player) if args.player != "none" else None
            if args.player != "none":
                time.sleep(2.0)
                dispatch_media(serial, args.media_action)

            own_uid = package_uid(serial, package)
            run_end = time.monotonic() + args.duration
            bluetooth_toggled = False
            bluetooth_restore_at: float | None = None
            try:
                while time.monotonic() < run_end:
                    started = time.monotonic()
                    status = last_status(serial, package)
                    own_pids = package_pids(serial, package)
                    dump = shell(serial, "dumpsys", "media.audio_flinger", check=False, timeout=45.0)
                    tracks = parse_audio_flinger(dump, own_pids, own_uid)
                    glitches = identify_glitches(tracks, bool(status.get("running")), own_pids, own_uid)

                    current: dict[str, dict[str, Any]] = {
                        str(glitch["type"]): glitch for glitch in glitches
                    }
                    for kind, glitch in current.items():
                        if kind not in active_glitches:
                            write_glitch_event(events, mode, "detected", glitch)
                            active_glitches[kind] = glitch
                            snapshots.write(f"\n===== GLITCH {now_iso()} {kind} =====\n{dump}\n")
                    for kind, glitch in list(active_glitches.items()):
                        if kind not in current:
                            write_glitch_event(events, mode, "cleared", glitch)
                            del active_glitches[kind]

                    summary = tuple(sorted(track.label() + f" muteFx={track.our_mute_effect}" for track in tracks))
                    if summary != previous_summary:
                        snapshots.write(
                            f"[{now_iso()}] mode={mode} state={json.dumps(status, sort_keys=True)}\n"
                            f"tracks={json.dumps(summary)}\n"
                        )
                        previous_summary = summary

                    remaining = run_end - time.monotonic()
                    if args.bluetooth_cycle and not bluetooth_toggled and remaining <= args.duration / 2:
                        print("Bluetooth cycle: disabling Bluetooth for 5 seconds")
                        set_bluetooth(serial, False)
                        bluetooth_toggled = True
                        bluetooth_restore_at = time.monotonic() + 5.0
                    if bluetooth_restore_at is not None and time.monotonic() >= bluetooth_restore_at:
                        set_bluetooth(serial, True)
                        bluetooth_restore_at = None

                    elapsed = time.monotonic() - started
                    time.sleep(max(0.0, args.interval - elapsed))
            finally:
                if bluetooth_toggled:
                    set_bluetooth(serial, True)

            for kind, glitch in list(active_glitches.items()):
                write_glitch_event(events, mode, "cleared", glitch)
                del active_glitches[kind]
            end_dump = shell(serial, "dumpsys", "media.audio_flinger", check=False)
            end_status = last_status(serial, package)
            snapshots.write(
                f"\n===== END {now_iso()} mode={mode} state={json.dumps(end_status, sort_keys=True)} =====\n"
                f"{end_dump}\n"
            )
            if mode != modes[-1]:
                control(serial, package, "power_off")

    logcat = shell(serial, "logcat", "-d", "-t", "400", check=False)
    logcat_path.write_text(logcat + "\n", encoding="utf-8")
    glitches_path.write_text(json.dumps(events, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    return output_dir


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pkg", default=DEFAULT_PACKAGE, help=f"TarnDSP debug package (default: {DEFAULT_PACKAGE})")
    parser.add_argument("--serial", help="ADB device serial")
    parser.add_argument("--mode", choices=("submix", "mediaprojection", "both"), default="both")
    parser.add_argument("--duration", type=float, default=60.0, help="Seconds to sample each selected mode")
    parser.add_argument("--interval", type=float, default=1.0, help="Seconds between AudioFlinger snapshots")
    parser.add_argument("--player", choices=("spotify", "namida", "none"), default="spotify")
    parser.add_argument("--media-action", choices=("play", "pause", "play-pause", "next", "previous"), default="play")
    parser.add_argument("--bluetooth-cycle", action="store_true", help="Disable Bluetooth briefly around the middle of each mode run")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.duration <= 0 or args.interval <= 0:
        parser.error("--duration and --interval must be positive")
    try:
        output_dir = capture_bundle(args.serial, args.pkg, args)
    except (RuntimeError, OSError, subprocess.SubprocessError) as exc:
        print(f"debug_glitch_hunter: {exc}", file=sys.stderr)
        return 2
    print(f"Saved glitch run bundle: {output_dir}")
    print(f"  {output_dir / 'snapshots.txt'}")
    print(f"  {output_dir / 'logcat.txt'}")
    print(f"  {output_dir / 'glitches.json'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
