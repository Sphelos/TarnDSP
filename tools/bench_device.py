#!/usr/bin/env python3
"""
Repeatable ADB benchmark & telemetry harness for TarnDSP.

Measures:
  - Cold-start launch time (am start -W)
  - Memory footprint (dumpsys meminfo: Total PSS, Native Heap Alloc, SwapPss)
    for both the main app AND any Shizuku :submix UserService process
  - AudioFlinger live capture & output track latency, FastMixer flag, standby, underruns
  - Per-thread CPU % + wakeups/sec (voluntary context switches) for:
    main app, :submix UserService, audioserver, and com.android.systemui
  - Combined CPU & estimated relative battery impact (CPU ms/sec + wakeups/sec)

Usage:
  python3 tools/bench_device.py [--serial SERIAL] [--pkg PKG] [--duration 10] [--cold-start]
"""

import argparse
import datetime
import json
import re
import statistics
import subprocess
import time
from pathlib import Path


def adb(serial: str | None, *args: str, check: bool = False) -> str:
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += list(args)
    res = subprocess.run(cmd, capture_output=True, text=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb failed: {' '.join(cmd)}\n{res.stderr}")
    return res.stdout


def pick_serial(requested: str | None) -> str:
    if requested:
        return requested
    out = adb(None, "devices")
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            return parts[0]
    raise SystemExit("No authorized ADB device found.")


def measure_cold_start(serial: str, pkg: str) -> dict:
    adb(serial, "shell", "am", "force-stop", pkg)
    time.sleep(0.6)
    out = adb(
        serial,
        "shell",
        "am",
        "start",
        "-W",
        "-n",
        f"{pkg}/me.timschneeberger.rootlessjamesdsp.activity.MainActivity",
    )
    total = re.search(r"TotalTime:\s*(\d+)", out)
    wait = re.search(r"WaitTime:\s*(\d+)", out)
    state = re.search(r"LaunchState:\s*(\S+)", out)
    return {
        "launch_state": state.group(1) if state else "?",
        "total_ms": int(total.group(1)) if total else -1,
        "wait_ms": int(wait.group(1)) if wait else -1,
    }


def read_meminfo(serial: str, target: str) -> dict:
    out = adb(serial, "shell", "dumpsys", "meminfo", target)
    total_pss = re.search(r"TOTAL PSS:\s*(\d+)", out)
    swap_pss = re.search(r"TOTAL SWAP PSS:\s*(\d+)", out)
    native = re.search(r"Native Heap\s+(\d+)\s+\d+\s+\d+\s+\d+\s+\d+\s+(\d+)", out)
    return {
        "total_pss_mb": round(int(total_pss.group(1)) / 1024.0, 1) if total_pss else None,
        "swap_pss_mb": round(int(swap_pss.group(1)) / 1024.0, 1) if swap_pss else None,
        "native_pss_mb": round(int(native.group(1)) / 1024.0, 1) if native else None,
        "native_alloc_mb": round(int(native.group(2)) / 1024.0, 1) if native else None,
    }


def read_audio_flinger(serial: str, pids: list[str]) -> dict:
    out = adb(serial, "shell", "dumpsys", "media.audio_flinger")
    info = {
        "output_tracks": [],
        "capture_tracks": [],
        "capture_standby": None,
    }
    cur_section = None
    for line in out.splitlines():
        if "Output thread" in line:
            cur_section = "out"
        elif "Input thread" in line or "RecordThread" in line:
            cur_section = "in"
        if cur_section == "in" and "Standby:" in line and info["capture_standby"] is None:
            m = re.search(r"Standby:\s*(\w+)", line)
            if m:
                info["capture_standby"] = m.group(1)
        if any(f"{pid}/" in line for pid in pids) and "AT::add" not in line and "removeTrack" not in line:
            clean = " ".join(line.split())
            if cur_section == "out":
                info["output_tracks"].append(clean)
            elif cur_section == "in":
                info["capture_tracks"].append(clean)
    return info


def read_proc_stats(serial: str, pid: str) -> tuple[int, int, dict[str, int]]:
    script = f"""
    if [ ! -d /proc/{pid} ]; then exit 0; fi
    awk '{{print "PROC", $14+$15}}' /proc/{pid}/stat 2>/dev/null
    awk '
      /^voluntary_ctxt_switches:/ {{v += $2}}
      /^nonvoluntary_ctxt_switches:/ {{nv += $2}}
      END {{print "CTXT", v+nv}}
    ' /proc/{pid}/task/*/status 2>/dev/null
    for t in /proc/{pid}/task/*/stat; do
        awk '{{
            name=$2; gsub(/[()]/, "", name);
            print "TID", name, $14+$15
        }}' "$t" 2>/dev/null
    done
    """
    out = adb(serial, "shell", script)
    proc_ticks = 0
    ctxt = 0
    threads: dict[str, int] = {}
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[0] == "PROC":
            proc_ticks = int(parts[1])
        elif len(parts) >= 2 and parts[0] == "CTXT":
            ctxt = int(parts[1])
        elif len(parts) >= 3 and parts[0] == "TID":
            name = parts[1]
            threads[name] = threads.get(name, 0) + int(parts[2])
    return proc_ticks, ctxt, threads


def find_pid(serial: str, proc_name: str) -> str | None:
    out = adb(serial, "shell", "pidof", proc_name).strip().split()
    return out[0] if out else None


def sample_cpu(serial: str, pkg: str, duration: float) -> dict:
    p_app = find_pid(serial, pkg)
    p_submix = find_pid(serial, f"{pkg}:submix")
    p_sysui = find_pid(serial, "com.android.systemui")
    p_audio = find_pid(serial, "audioserver")
    hz_out = adb(serial, "shell", "getconf", "CLK_TCK").strip()
    clk_tck = int(hz_out) if hz_out.isdigit() else 100

    t0 = time.monotonic()
    app0 = read_proc_stats(serial, p_app) if p_app else (0, 0, {})
    sub0 = read_proc_stats(serial, p_submix) if p_submix else (0, 0, {})
    sys0 = read_proc_stats(serial, p_sysui) if p_sysui else (0, 0, {})
    aud0 = read_proc_stats(serial, p_audio) if p_audio else (0, 0, {})
    time.sleep(duration)
    dt = time.monotonic() - t0
    app1 = read_proc_stats(serial, p_app) if p_app else (0, 0, {})
    sub1 = read_proc_stats(serial, p_submix) if p_submix else (0, 0, {})
    sys1 = read_proc_stats(serial, p_sysui) if p_sysui else (0, 0, {})
    aud1 = read_proc_stats(serial, p_audio) if p_audio else (0, 0, {})

    def to_pct(delta_ticks: int) -> float:
        return round((delta_ticks / clk_tck) / dt * 100.0, 2)

    def to_hz(delta_ctxt: int) -> float:
        return round(max(0, delta_ctxt) / dt, 1)

    def top_threads(th0: dict[str, int], th1: dict[str, int]) -> dict[str, float]:
        res = {}
        for name, ticks1 in th1.items():
            pct = to_pct(max(0, ticks1 - th0.get(name, 0)))
            if pct >= 0.05:
                res[name] = pct
        return dict(sorted(res.items(), key=lambda kv: kv[1], reverse=True)[:8])

    app_cpu = to_pct(max(0, app1[0] - app0[0])) if p_app else 0.0
    sub_cpu = to_pct(max(0, sub1[0] - sub0[0])) if p_submix else 0.0
    app_wkp = to_hz(app1[1] - app0[1]) if p_app else 0.0
    sub_wkp = to_hz(sub1[1] - sub0[1]) if p_submix else 0.0

    return {
        "pid": p_app,
        "submix_pid": p_submix,
        "window_s": round(dt, 2),
        "pkg_cpu_pct": app_cpu,
        "submix_cpu_pct": sub_cpu if p_submix else None,
        "combined_cpu_pct": round(app_cpu + sub_cpu, 2),
        "pkg_wakeups_hz": app_wkp,
        "submix_wakeups_hz": sub_wkp if p_submix else None,
        "combined_wakeups_hz": round(app_wkp + sub_wkp, 1),
        "audioserver_cpu_pct": to_pct(max(0, aud1[0] - aud0[0])) if p_audio else None,
        "systemui_cpu_pct": to_pct(max(0, sys1[0] - sys0[0])) if p_sysui else None,
        "top_threads": top_threads(app0[2], app1[2]),
        "submix_threads": top_threads(sub0[2], sub1[2]) if p_submix else {},
    }


def read_app_version(serial: str, pkg: str) -> dict:
    out = adb(serial, "shell", "dumpsys", "package", pkg)
    vn = re.search(r"versionName=(\S+)", out)
    vc = re.search(r"versionCode=(\d+)", out)
    return {
        "version_name": vn.group(1) if vn else None,
        "version_code": int(vc.group(1)) if vc else None,
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=None)
    ap.add_argument("--pkg", default="com.sphelos.tarndsp")
    ap.add_argument("--duration", type=float, default=10.0)
    ap.add_argument("--cold-start", action="store_true")
    ap.add_argument("--cold-start-runs", type=int, default=1)
    ap.add_argument("--label", default="")
    ap.add_argument("--json-out", default=None, help="Write sanitized JSON benchmark snapshot (no serial)")
    args = ap.parse_args()

    serial = pick_serial(args.serial)
    model = adb(serial, "shell", "getprop", "ro.product.model").strip()
    sdk = adb(serial, "shell", "getprop", "ro.build.version.sdk").strip()
    release = adb(serial, "shell", "getprop", "ro.build.version.release").strip()
    ver = read_app_version(serial, args.pkg)
    print(
        f"Device: {model}, Android {release} (SDK {sdk}), pkg={args.pkg} "
        f"v{ver['version_name']} ({ver['version_code']})"
    )

    cold_starts = []
    if args.cold_start:
        runs = max(1, args.cold_start_runs)
        for _ in range(runs):
            cs = measure_cold_start(serial, args.pkg)
            cold_starts.append(cs)
            print(f"Cold Start: state={cs['launch_state']} total={cs['total_ms']}ms wait={cs['wait_ms']}ms")
            time.sleep(1.0)
        time.sleep(0.8)

    mem = read_meminfo(serial, args.pkg)
    print(
        f"Memory (App): TotalPSS={mem['total_pss_mb']}MB | NativePSS={mem['native_pss_mb']}MB "
        f"| NativeAlloc={mem['native_alloc_mb']}MB | SwapPss={mem['swap_pss_mb']}MB"
    )

    sub_pid = find_pid(serial, f"{args.pkg}:submix")
    smem = None
    if sub_pid:
        smem = read_meminfo(serial, sub_pid)
        tot = round((mem["total_pss_mb"] or 0) + (smem["total_pss_mb"] or 0), 1)
        print(
            f"Memory (Submix pid={sub_pid}): TotalPSS={smem['total_pss_mb']}MB "
            f"| NativePSS={smem['native_pss_mb']}MB | CombinedPSS={tot}MB"
        )

    cpu = sample_cpu(serial, args.pkg, args.duration)
    print(
        f"CPU ({cpu['window_s']}s): app={cpu['pkg_cpu_pct']}% | submix={cpu['submix_cpu_pct']}% "
        f"| COMBINED={cpu['combined_cpu_pct']}% | audioserver={cpu['audioserver_cpu_pct']}% "
        f"| SystemUI={cpu['systemui_cpu_pct']}%"
    )
    print(
        f"Wakeups ({cpu['window_s']}s): app={cpu['pkg_wakeups_hz']}/s | submix={cpu['submix_wakeups_hz']}/s "
        f"| COMBINED={cpu['combined_wakeups_hz']}/s"
    )
    print(f"App threads: {cpu['top_threads']}")
    if cpu["submix_threads"]:
        print(f"Submix threads: {cpu['submix_threads']}")

    af = None
    pids = [p for p in [cpu["pid"], cpu["submix_pid"]] if p]
    if pids:
        af = read_audio_flinger(serial, pids)
        print(f"AudioFlinger: out_tracks={len(af['output_tracks'])} in_tracks={len(af['capture_tracks'])}")
        for t in af["output_tracks"]:
            print(f"  OUT: {t}")
        for t in af["capture_tracks"]:
            print(f"  IN : {t}")

    if args.json_out:
        valid_totals = [c["total_ms"] for c in cold_starts if c["total_ms"] > 0]
        valid_waits = [c["wait_ms"] for c in cold_starts if c["wait_ms"] > 0]
        snapshot = {
            "timestamp_utc": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "label": args.label,
            "device_model": model,
            "android_release": release,
            "android_sdk": int(sdk) if sdk.isdigit() else sdk,
            "package": args.pkg,
            "app_version": ver,
            "cold_start": {
                "runs": cold_starts,
                "median_total_ms": round(statistics.median(valid_totals), 1) if valid_totals else None,
                "median_wait_ms": round(statistics.median(valid_waits), 1) if valid_waits else None,
            },
            "memory_app": mem,
            "memory_submix": smem,
            "cpu": cpu,
            "audio_flinger": af,
        }
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(snapshot, indent=2) + "\n", encoding="utf-8")
        print(f"Saved sanitized JSON snapshot -> {out_path}")


if __name__ == "__main__":
    main()
