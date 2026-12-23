#!/usr/bin/env python3
"""Run isolated native TV regressions and collect their screenshots."""
import argparse
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import tarfile
import tempfile
import time
import xml.etree.ElementTree as ET

CHECKS = ("performance", "intro", "controls", "alignment", "subtitles", "secondsubtitle", "translate", "skip", "title", "lists", "search", "genres", "trailer", "updates", "watched", "resume", "filters", "captions", "dismiss", "preview", "playback", "logos", "episodes", "seasons", "manyseasons", "playernotice", "offline", "gridnote", "homenote", "searchnote")


def passed(output):
    return bool(re.search(r"^INSTRUMENTATION_CODE: -1\s*$", output, re.M)
                and re.search(r"^INSTRUMENTATION_RESULT: stream=PASS:", output, re.M))


def extract_reports(payload, destination, required=True):
    screenshots = 0
    with tarfile.open(fileobj=io.BytesIO(payload)) as archive:
        for member in archive:
            path = PurePosixPath(member.name)
            if path.is_absolute() or ".." in path.parts:
                raise ValueError(f"Unsafe report path: {member.name}")
            if not member.isfile() or path.suffix not in (".png", ".xml", ".txt"):
                continue
            target = destination.joinpath(*path.parts)
            target.parent.mkdir(parents=True, exist_ok=True)
            with archive.extractfile(member) as source:
                data = source.read()
            if path.suffix == ".png":
                if not data.startswith(b"\x89PNG\r\n\x1a\n"):
                    raise ValueError(f"Invalid screenshot: {member.name}")
                screenshots += 1
            target.write_bytes(data)
    # A rerun of one suite may be of one that takes none (alignment, controls).
    if screenshots == 0 and required:
        raise ValueError("No PNG screenshots were collected")
    return screenshots


def crashed(log):
    """Whether logcat holds an uncaught exception of the app's: AndroidRuntime names the process under FATAL EXCEPTION."""
    return re.search(r"AndroidRuntime: Process: com\.doxigo\.tv30, PID:", log) is not None


def release_catalogue(adb):
    """Open a real poster with the remote, using a saved fixture on userdebug emulators."""
    def shell(*args, **kwargs):
        return subprocess.run(adb + ["shell", *args], text=True, capture_output=True, check=True,
                              timeout=25, **kwargs).stdout.strip()

    def wait_for(label, read):
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            path = "/data/local/tmp/30nama-window.xml"
            if "dumped to" in shell("uiautomator", "dump", path):
                result = read(ET.fromstring(shell("cat", path)))
                if result:
                    return result
            time.sleep(0.3)
        raise ValueError(f"Release did not show {label}")

    def poster(root):
        focus = root.find(".//node[@focused='true']")
        if focus is None:
            return None
        if focus.find(".//node[@resource-id='com.doxigo.tv30:id/main_image']") is not None:
            return focus.get("content-desc")
        if focus.get("resource-id", "").endswith("/promo_more"):
            shell("input", "keyevent", "KEYCODE_DPAD_DOWN")
        return None

    disabled = []
    try:
        # Stock TV images use the public guest catalogue. Userdebug images can exercise a cold offline launch.
        if shell("getprop", "ro.debuggable") == "1" and shell("which su || true"):
            home = {"movies": {"posts": [{"id": 1, "title": {"english": "Release smoke title"}, "options": {"title_type": "movie"}}]}}
            app_dir = "/data/user/0/com.doxigo.tv30"
            uid = str(int(shell("su", "0", "stat", "-c", "%u", app_dir)))
            folder = f"{app_dir}/files/home"
            shell("su", uid, "mkdir", "-p", folder)
            shell("-T", "su", uid, "sh", "-c", f"'cat > {folder}/home.json'", input="1 guest fa\n" + json.dumps(home))
            shell("su", "0", "restorecon", "-RF", folder)
            for radio, setting in [("wifi", "wifi_on"), ("data", "mobile_data")]:
                if shell("settings", "get", "global", setting) != "0":
                    shell("svc", radio, "disable")
                    disabled.append(radio)

        shell("am", "start", "-S", "-W", "-n", "com.doxigo.tv30/.MainActivity", "--ez", "guest", "true")
        description = wait_for("a focused guest poster", poster)
        shell("input", "keyevent", "KEYCODE_DPAD_CENTER")

        def details(root):
            title = root.find(".//node[@resource-id='com.doxigo.tv30:id/bb_title']")
            name = title.get("text") if title is not None else None
            if name and (description == name or description.startswith(name + "، ")):
                if re.search(r"(?:mResumedActivity|topResumedActivity|ResumedActivity)[^\n]*com\.doxigo\.tv30/\.DetailsActivity",
                             shell("dumpsys", "activity", "activities")):
                    return name
            return None

        return wait_for("the selected title in Details", details)
    finally:
        for radio in disabled:
            shell("svc", radio, "enable")


def launch_release(adb, apk, output):
    """Starts the APK that ships. The suites run the debug build, so a class or member that only R8
    strips (a missing keep rule) crashed in the release alone, and passed every check on its way out."""
    report = []
    problems = []
    try:
        # The release has another signer than the debug pair, and would not install over them.
        for package in ("com.doxigo.tv30.test", "com.doxigo.tv30"):
            subprocess.run(adb + ["uninstall", package], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=60)
        subprocess.run(adb + ["install", "-r", str(apk)], check=True, timeout=90)
        subprocess.run(adb + ["logcat", "-c"], check=True, timeout=15)
        start = subprocess.run(adb + ["shell", "am", "start", "-W", "-n", "com.doxigo.tv30/.MainActivity"],
                               text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=60)
        report.append(start.stdout)
        title = release_catalogue(adb)
        report.append(f"Guest poster opened in Details: {title}")
        pid = subprocess.run(adb + ["shell", "pidof", "com.doxigo.tv30"], text=True, stdout=subprocess.PIPE, timeout=15).stdout.strip()
        if start.returncode != 0 or "Error" in start.stdout:
            problems.append("am start failed")
        if not pid:
            problems.append("the process is not alive")
        report.append(f"pid: {pid or 'none'}")
    except (subprocess.SubprocessError, OSError, ValueError, ET.ParseError) as error:
        problems.append(str(error))
    try:
        log = subprocess.run(adb + ["logcat", "-d", "-v", "threadtime"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             check=True, timeout=30).stdout.decode(errors="replace")
        (output / "release-logcat.txt").write_text(log)
        if crashed(log):
            problems.append("FATAL EXCEPTION in logcat")
    except (subprocess.SubprocessError, OSError) as error:
        problems.append(str(error))
    report.append("FAIL: " + ", ".join(problems) if problems else "PASS: the release APK opened a focused guest poster in Details with no fatal exception")
    (output / "release.txt").write_text("\n".join(report) + "\n")
    print("\n".join(report), flush=True)
    return not problems


def prepare_stream(adb):
    with tempfile.TemporaryDirectory() as folder, tempfile.TemporaryFile() as payload:
        subprocess.run([
            "ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=24",
            "-t", "240", "-an", "-c:v", "libx264", "-preset", "ultrafast", "-g", "48", "-keyint_min", "48",
            "-sc_threshold", "0", "-b:v", "600k", "-maxrate", "700k", "-bufsize", "1200k", "-f", "hls",
            "-hls_time", "2", "-hls_playlist_type", "vod", "-hls_segment_filename", "%03d.ts", "index.m3u8",
        ], cwd=folder, check=True, timeout=90)
        with tarfile.open(fileobj=payload, mode="w", format=tarfile.USTAR_FORMAT) as archive:
            for part in Path(folder).iterdir():
                archive.add(part, arcname=part.name)
        payload.seek(0)
        subprocess.run(adb + ["shell", "run-as", "com.doxigo.tv30", "mkdir", "-p", "cache/flow"], check=True, timeout=15)
        subprocess.run(adb + ["shell", "-T", "run-as", "com.doxigo.tv30", "tar", "-xf", "-", "-C", "cache/flow"],
                       stdin=payload, check=True, timeout=60)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"))
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--output", type=Path, default=Path("app/build/reports/tv-checks"))
    stream_checks = ("streamtiming", "streamlinks", "streamdisk", "streamfast")
    parser.add_argument("--check", action="append", choices=CHECKS + ("cards", "hometiming") + stream_checks)
    parser.add_argument("--release", type=Path, metavar="APK",
                        help="after the suites, open a guest poster in Details using this release APK")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        assert passed("INSTRUMENTATION_RESULT: stream=PASS: fixture\nINSTRUMENTATION_CODE: -1\n")
        assert not passed("INSTRUMENTATION_STATUS: stream=PUBLIC PASS: video\nINSTRUMENTATION_CODE: 0\n")
        assert not passed("INSTRUMENTATION_RESULT: stream=AssertionError\nINSTRUMENTATION_CODE: -1\n")
        assert not passed("INSTRUMENTATION_FAILED: Process crashed.\n")
        fatal = "11-10 12:00:00.000  4321  4321 E AndroidRuntime: FATAL EXCEPTION: main\n11-10 12:00:00.000  4321  4321 E AndroidRuntime: Process: {}, PID: 4321\n"
        assert crashed(fatal.format("com.doxigo.tv30"))
        assert not crashed(fatal.format("com.android.tv.settings"))
        assert not crashed("11-10 12:00:00.000  4321  4321 I ActivityTaskManager: Displayed com.doxigo.tv30/.MainActivity: +1s200ms\n")
        for name, safe in (("./fixture.png", True), ("../outside.png", False)):
            image = b"\x89PNG\r\n\x1a\nproof"
            payload = io.BytesIO()
            with tarfile.open(fileobj=payload, mode="w") as archive:
                entry = tarfile.TarInfo(name)
                entry.size = len(image)
                archive.addfile(entry, io.BytesIO(image))
            with tempfile.TemporaryDirectory() as folder:
                try:
                    assert extract_reports(payload.getvalue(), Path(folder)) == 1
                    assert safe and (Path(folder) / "fixture.png").read_bytes() == image
                except ValueError:
                    assert not safe
        for payload in (b"tar: Permission denied\n", bytes(1024)):
            with tempfile.TemporaryDirectory() as folder:
                try:
                    extract_reports(payload, Path(folder))
                except (tarfile.TarError, ValueError):
                    pass
                else:
                    raise AssertionError("Invalid or empty report archive was accepted")
        print("PASS: instrumentation results, release crash detection, internal report extraction, PNG evidence and invalid archive rejection")
        return 0
    if not args.serial:
        parser.error("--serial is required: choose a disposable emulator, never a signed-in TV")
    if not args.serial.startswith("emulator-"):
        parser.error("Fixture checks require a disposable emulator; they replace local preferences")
    if args.release and not args.release.is_file():
        parser.error(f"No release APK at {args.release}")
    args.output.mkdir(parents=True, exist_ok=True)
    adb = [args.adb, "-s", args.serial]
    subprocess.run(adb + ["wait-for-device"], check=True, timeout=60)
    subprocess.run(adb + ["shell", "setprop", "debug.lily.readonly", "1"], check=True, timeout=15)
    for apk in ("app/build/outputs/apk/debug/app-debug.apk", "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"):
        subprocess.run(adb + ["install", "-r", "-t", apk], check=True, timeout=90)
    if args.check and set(stream_checks).intersection(args.check):
        prepare_stream(adb)
    failed = []
    for check in args.check or CHECKS:
        subprocess.run(adb + ["logcat", "-c"], check=True, timeout=15)
        command = adb + ["shell", "am", "instrument", "-w", "-r", "-e", "check", check,
                         "com.doxigo.tv30.test/com.doxigo.tv30.PerformanceChecks"]
        try:
            result = subprocess.run(command, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=180)
            output = result.stdout
            ok = result.returncode == 0 and passed(output)
        except subprocess.TimeoutExpired as error:
            output = (error.stdout or b"").decode() if isinstance(error.stdout, bytes) else error.stdout or ""
            output += "\nFAIL: instrumentation exceeded 180 seconds\n"
            ok = False
            subprocess.run(adb + ["shell", "am", "force-stop", "com.doxigo.tv30"], check=True, timeout=15)
        (args.output / f"{check}.txt").write_text(output)
        with (args.output / f"{check}-logcat.txt").open("w") as log:
            subprocess.run(adb + ["logcat", "-d", "-v", "threadtime"], stdout=log, stderr=subprocess.STDOUT, timeout=30)
        print(output, flush=True)
        print(f"{check}: {'PASS' if ok else 'FAIL'}", flush=True)
        if not ok:
            failed.append(check)
    screenshots = args.output / "screenshots"
    screenshots.mkdir(exist_ok=True)
    try:
        reports = subprocess.run(adb + ["shell", "-T", "run-as", "com.doxigo.tv30", "tar", "-C", "files", "-cf", "-", "."],
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60)
        if reports.returncode != 0:
            raise RuntimeError(f"Remote tar exited {reports.returncode}: {reports.stderr.decode(errors='replace').strip()}")
        count = extract_reports(reports.stdout, screenshots, required=not args.check)
        print(f"Collected {count} PNG screenshots", flush=True)
    except (subprocess.TimeoutExpired, tarfile.TarError, ValueError, OSError, RuntimeError) as error:
        message = f"Internal screenshot collection failed: {error}"
        (args.output / "screenshot-extraction.txt").write_text(message)
        print(message, file=sys.stderr)
        failed.append("screenshots")
    with (args.output / "device.txt").open("w") as device:
        subprocess.run(adb + ["shell", "getprop"], stdout=device, check=True, timeout=15)
    # Last: it uninstalls the debug build, and the screenshots above are read from that build's files.
    if args.release and not launch_release(adb, args.release, args.output):
        failed.append("release")
    if failed:
        print("Failed checks: " + ", ".join(failed), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
