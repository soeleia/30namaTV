#!/usr/bin/env python3
"""Read-only Android TV snapshots. Only allowlisted metrics leave the parser."""
import argparse
from collections import Counter
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

APP = "com.doxigo.tv30"
STATES = {0: "none", 1: "stopped", 2: "paused", 3: "playing", 4: "fast_forward", 5: "rewind",
          6: "buffering", 7: "error", 8: "connecting", 9: "previous", 10: "next", 11: "skipping"}


def number(pattern, text):
    match = re.search(pattern, text, re.M)
    return int(match.group(1)) if match else None


def display(size, density):
    sizes = re.findall(r"(?:Physical|Override) size:\s*(\d+)x(\d+)", size)
    densities = re.findall(r"(?:Physical|Override) density:\s*(\d+)", density)
    return {"pixels": list(map(int, sizes[-1])) if sizes else None,
            "density_dpi": int(densities[-1]) if densities else None}


def memory(text):
    kb = number(r"\bTOTAL PSS:\s*(\d+)", text)
    if kb is None:
        kb = number(r"^\s*TOTAL\s+(\d+)\s", text)
    return round(kb / 1024, 2) if kb is not None else None


def playback(text):
    for session in re.split(r"^\s*package=", text, flags=re.M)[1:]:
        if session.split(None, 1)[:1] != [APP] or re.search(r"^\s*active=false", session, re.M):
            continue
        code = number(r"^\s*state=PlaybackState\s*\{state=(?:[A-Z_]+\()?(\d+)", session)
        if code in STATES:
            return STATES[code]
    return None


def launches(text):
    rows = []
    for entry in text.split("ApplicationStartInfo ")[1:]:
        if not re.search(r"\bpackage=" + re.escape(APP) + r"\s", entry):
            continue
        times = re.search(r"^\s*timestamps:\s*([0-9= ]+)", entry, re.M)
        kind = re.search(r"\bstartType=(COLD|WARM|HOT)\b", entry)
        if times and kind:
            ns = dict(re.findall(r"(\d+)=(\d+)", times[1]))
            if "0" in ns and "4" in ns and int(ns["4"]) >= int(ns["0"]):
                rows.append({"type": kind[1].lower(), "launch_to_first_frame_ms":
                             round((int(ns["4"]) - int(ns["0"])) / 1e6, 2)})
    return rows


def frames(text):
    epoch = (number(r"Graphics info for pid (\d+)", text), number(r"Stats since:\s*(\d+)", text))
    stats = {"frames": number(r"Total frames rendered:\s*(\d+)", text),
             "janky": number(r"Janky frames:\s*(\d+)", text)}
    for p in (50, 95, 99):
        stats[f"p{p}_ms"] = number(rf"{p}th percentile:\s*(\d+)ms", text) if stats["frames"] else None
    return epoch, stats


def frame_delta(before, after):
    epoch, old = before
    other, new = after
    if epoch != other or None in epoch or any(s[k] is None for s in (old, new) for k in ("frames", "janky")):
        return None
    rendered = new["frames"] - old["frames"]
    janky = new["janky"] - old["janky"]
    if 0 <= janky <= rendered:
        return {"frames": rendered, "janky": janky}
    return None


def summary(samples):
    pss = [s["pss_mib"] for s in samples if s["pss_mib"] is not None]
    deltas = [s["interval_ui"] for s in samples if s["interval_ui"] is not None]
    total = sum(d["frames"] for d in deltas)
    slow = sum(d["janky"] for d in deltas)
    return {
        "peak_sampled_pss_mib": max(pss, default=None),
        "pss_change_mib": round(pss[-1] - pss[0], 2) if len(pss) >= 2 else None,
        "valid_frame_intervals": len(deltas),
        "frames_in_intervals": total if deltas else None,
        "janky_percent_in_intervals": round(100 * slow / total, 2) if total else None,
        "playback_samples": dict(Counter(s["playback"] for s in samples if s["playback"])),
    }


def capture(shell, duration, interval):
    sdk = number(r"^(\d+)\s*$", shell("getprop", "ro.build.version.sdk"))
    version = number(r"\bversionCode=(\d+)", shell("dumpsys", "package", APP))
    total_kb = number(r"^MemTotal:\s*(\d+)", shell("head", "-1", "/proc/meminfo"))
    device = {"ram_mib": round(total_kb / 1024) if total_kb else None,
              "cpu_cores_online": number(r"^(\d+)\s*$", shell("getconf", "_NPROCESSORS_ONLN")),
              **display(shell("wm", "size"), shell("wm", "density"))}
    samples = []
    previous = None
    start = time.monotonic()
    while True:
        elapsed = time.monotonic() - start
        gfx = frames(shell("dumpsys", "gfxinfo", APP))
        pss = memory(shell("dumpsys", "meminfo", APP))
        state = playback(shell("dumpsys", "media_session"))
        samples.append({"elapsed_s": round(elapsed, 2), "pss_mib": pss, "playback": state,
                        "cumulative_ui": gfx[1], "interval_ui": frame_delta(previous, gfx) if previous else None})
        previous = gfx
        if elapsed >= duration:
            break
        due = min(duration, (math.floor((time.monotonic() - start) / interval) + 1) * interval)
        time.sleep(max(0, start + due - time.monotonic()))
    if not any(s["pss_mib"] is not None or s["cumulative_ui"]["frames"] is not None for s in samples):
        raise ValueError("No metrics. Check adb access and open 30namaTV on the selected device.")
    history = launches(shell("dumpsys", "activity", "start-info", APP)) if sdk and sdk >= 35 else []
    return {"sdk": sdk, "version_code": version, "device": device, "launch_history": history,
            "summary": summary(samples), "samples": samples}


def self_test():
    def fake(*args):
        return {
            ("getprop", "ro.build.version.sdk"): "35",
            ("head", "-1", "/proc/meminfo"): "MemTotal:      2097152 kB",
            ("getconf", "_NPROCESSORS_ONLN"): "4\n",
            ("wm", "size"): "Physical size: 3840x2160\nOverride size: 1920x1080",
            ("wm", "density"): "Physical density: 480\nOverride density: 320",
            ("dumpsys", "package", APP): "versionCode=26 minSdk=23",
            ("dumpsys", "gfxinfo", APP): f"** Graphics info for pid 9 [{APP}] **\nStats since: 11ns\n"
                "Total frames rendered: 80\nJanky frames: 10 (12.50%)\n95th percentile: 35ms",
            ("dumpsys", "meminfo", APP): "TOTAL PSS: 98304  TOTAL RSS: 123000",
            ("dumpsys", "media_session"): f"package=other\nstate=PlaybackState {{state=6\n"
                f"package={APP}\nactive=true\nstate=PlaybackState {{state=PLAYING(3), position=99\ntitle=private",
            ("dumpsys", "activity", "start-info", APP): f"ApplicationStartInfo #1:\n package={APP} "
                "process=private startType=COLD\n intent=private\n timestamps: 0=123000000 4=623000000 ",
        }[args]

    data = capture(fake, 0, 5)
    sample = data["samples"][0]
    assert data["device"] == {"ram_mib": 2048, "cpu_cores_online": 4, "pixels": [1920, 1080], "density_dpi": 320}
    assert display("", "") == {"pixels": None, "density_dpi": None}
    assert data["launch_history"] == [{"type": "cold", "launch_to_first_frame_ms": 500.0}]
    assert data["summary"]["peak_sampled_pss_mib"] == 96
    assert sample["cumulative_ui"]["p95_ms"] == 35 and sample["playback"] == "playing"
    assert "private" not in json.dumps(data)
    assert memory(" TOTAL 2048 100 200") == 2 and memory("No process found") is None
    assert playback(f"package={APP}\nstate=PlaybackState {{state=6, position=0") == "buffering"
    before = ((9, 11), sample["cumulative_ui"])
    after = ((9, 11), {"frames": 100, "janky": 12})
    assert frame_delta(after, before) is None
    assert frame_delta(before, ((10, 11), after[1])) is None
    assert frame_delta(before, ((9, 12), after[1])) is None
    following = dict(sample, interval_ui=frame_delta(before, after), pss_mib=100)
    totals = summary([sample, following])
    assert totals["janky_percent_in_intervals"] == 10 and totals["pss_change_mib"] == 4
    print("TV benchmark self-test passed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--serial", help="adb device serial (required for measurements)")
    parser.add_argument("--duration", type=int, default=0, help="seconds, default one snapshot")
    parser.add_argument("--interval", type=int, default=5, help="seconds, minimum 2")
    parser.add_argument("--output", type=Path, help="new local JSON file (default stdout)")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if not args.serial or args.duration < 0 or args.interval < 2:
        parser.error("Provide --serial, a nonnegative duration, and an interval of at least two seconds.")
    if args.output and (args.output.exists() or not args.output.parent.is_dir()):
        parser.error("Choose a new file in an existing directory.")
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    adb = shutil.which("adb") or (os.path.join(sdk, "platform-tools", "adb") if sdk else None)
    if not adb:
        parser.error("Add adb to PATH or set ANDROID_HOME.")

    def shell(*command):
        try:
            result = subprocess.run([adb, "-s", args.serial, "shell", *command], capture_output=True,
                                    timeout=12, text=True, errors="replace")
            return result.stdout if result.returncode == 0 else ""
        except subprocess.TimeoutExpired:
            return ""

    try:
        data = capture(shell, args.duration, args.interval)
        if args.output:
            with args.output.open("x", encoding="utf-8") as file:
                json.dump(data, file, indent=2)
            print(json.dumps(data["summary"], indent=2))
        else:
            print(json.dumps(data, indent=2))
    except (OSError, ValueError) as error:
        sys.exit(str(error))


if __name__ == "__main__":
    main()
