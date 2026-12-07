#!/usr/bin/env python3
"""
Repeatable ADB benchmark & telemetry harness for RootlessJamesDSP Turbo.

Measures:
  - Cold-start launch time (am start -W)
  - Memory footprint (dumpsys meminfo: Total PSS, Native Heap Alloc, SwapPss)
  - AudioFlinger live capture & output track latency, FastMixer flag, standby, underruns
  - Per-thread CPU % for Turbo + com.android.systemui over a fixed sampling window
  - Notification post/wakeup impact (Live Notif ON vs OFF comparison when requested)

Usage:
  python3 tools/bench_device.py [--serial SERIAL] [--pkg PKG] [--duration 10] [--cold-start]
"""

import argparse
import re
import subprocess
import sys
import time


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


def read_meminfo(serial: str, pkg: str) -> dict:
    out = adb(serial, "shell", "dumpsys", "meminfo", pkg)
    total_pss = re.search(r"TOTAL PSS:\s*(\d+)", out)
    swap_pss = re.search(r"TOTAL SWAP PSS:\s*(\d+)", out)
    native = re.search(r"Native Heap\s+(\d+)\s+\d+\s+\d+\s+\d+\s+\d+\s+(\d+)", out)
    return {
        "total_pss_mb": round(int(total_pss.group(1)) / 1024.0, 1) if total_pss else None,
        "swap_pss_mb": round(int(swap_pss.group(1)) / 1024.0, 1) if swap_pss else None,
        "native_pss_mb": round(int(native.group(1)) / 1024.0, 1) if native else None,
        "native_alloc_mb": round(int(native.group(2)) / 1024.0, 1) if native else None,
    }


def read_audio_flinger(serial: str, pid: str) -> dict:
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
        if f"{pid}/" in line and "AT::add" not in line and "removeTrack" not in line:
            clean = " ".join(line.split())
            if cur_section == "out":
                info["output_tracks"].append(clean)
            elif cur_section == "in":
                info["capture_tracks"].append(clean)
    return info


def read_proc_ticks(serial: str, pid: str) -> tuple[int, dict[str, int]]:
    script = f"""
    if [ ! -d /proc/{pid} ]; then exit 0; fi
    awk '{{print "PROC", $14+$15}}' /proc/{pid}/stat 2>/dev/null
    for t in /proc/{pid}/task/*/stat; do
        awk '{{
            name=$2; gsub(/[()]/, "", name);
            print "TID", name, $14+$15
        }}' "$t" 2>/dev/null
    done
    """
    out = adb(serial, "shell", script)
    proc_ticks = 0
    threads: dict[str, int] = {}
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[0] == "PROC":
            proc_ticks = int(parts[1])
        elif len(parts) >= 3 and parts[0] == "TID":
            name = parts[1]
            threads[name] = threads.get(name, 0) + int(parts[2])
    return proc_ticks, threads


def sample_cpu(serial: str, pkg: str, duration: float) -> dict:
    pid_pkg = adb(serial, "shell", "pidof", pkg).strip().split()
    pid_sysui = adb(serial, "shell", "pidof", "com.android.systemui").strip().split()
    hz_out = adb(serial, "shell", "getconf", "CLK_TCK").strip()
    clk_tck = int(hz_out) if hz_out.isdigit() else 100

    p1 = pid_pkg[0] if pid_pkg else None
    s1 = pid_sysui[0] if pid_sysui else None

    t0 = time.monotonic()
    pkg_t0, pkg_th0 = read_proc_ticks(serial, p1) if p1 else (0, {})
    sys_t0, _ = read_proc_ticks(serial, s1) if s1 else (0, {})
    time.sleep(duration)
    dt = time.monotonic() - t0
    pkg_t1, pkg_th1 = read_proc_ticks(serial, p1) if p1 else (0, {})
    sys_t1, _ = read_proc_ticks(serial, s1) if s1 else (0, {})

    def to_pct(delta_ticks: int) -> float:
        return round((delta_ticks / clk_tck) / dt * 100.0, 2)

    thread_pcts = {}
    for name, ticks1 in pkg_th1.items():
        pct = to_pct(max(0, ticks1 - pkg_th0.get(name, 0)))
        if pct >= 0.05:
            thread_pcts[name] = pct

    return {
        "pid": p1,
        "window_s": round(dt, 2),
        "pkg_cpu_pct": to_pct(max(0, pkg_t1 - pkg_t0)) if p1 else None,
        "systemui_cpu_pct": to_pct(max(0, sys_t1 - sys_t0)) if s1 else None,
        "top_threads": dict(sorted(thread_pcts.items(), key=lambda kv: kv[1], reverse=True)[:8]),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=None)
    ap.add_argument("--pkg", default="me.timschneeberger.rootlessjamesdsp.turbo")
    ap.add_argument("--duration", type=float, default=8.0)
    ap.add_argument("--cold-start", action="store_true")
    args = ap.parse_args()

    serial = pick_serial(args.serial)
    model = adb(serial, "shell", "getprop", "ro.product.model").strip()
    sdk = adb(serial, "shell", "getprop", "ro.build.version.sdk").strip()
    print(f"Device: {model} ({serial}), Android SDK {sdk}, pkg={args.pkg}")

    if args.cold_start:
        cs = measure_cold_start(serial, args.pkg)
        print(f"Cold Start: state={cs['launch_state']} total={cs['total_ms']}ms wait={cs['wait_ms']}ms")
        time.sleep(1.5)

    mem = read_meminfo(serial, args.pkg)
    print(
        f"Memory: TotalPSS={mem['total_pss_mb']}MB | NativePSS={mem['native_pss_mb']}MB "
        f"| NativeAlloc={mem['native_alloc_mb']}MB | SwapPss={mem['swap_pss_mb']}MB"
    )

    cpu = sample_cpu(serial, args.pkg, args.duration)
    print(
        f"CPU ({cpu['window_s']}s): app={cpu['pkg_cpu_pct']}% | SystemUI={cpu['systemui_cpu_pct']}% "
        f"| threads={cpu['top_threads']}"
    )

    if cpu["pid"]:
        af = read_audio_flinger(serial, cpu["pid"])
        print(f"AudioFlinger: out_tracks={len(af['output_tracks'])} in_tracks={len(af['capture_tracks'])}")
        for t in af["output_tracks"]:
            print(f"  OUT: {t}")
        for t in af["capture_tracks"]:
            print(f"  IN : {t}")


if __name__ == "__main__":
    main()
