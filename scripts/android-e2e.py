import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

OUT = pathlib.Path("smoke-out")
UI = "/sdcard/shomer-e2e-window.xml"


def adb(*args, check=True):
    return subprocess.run(["adb", *args], check=check, timeout=45,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True).stdout


def until(message, f, seconds=60):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = f()
        if result:
            return result
        time.sleep(0.6)
    raise RuntimeError(f"Timed out: {message}")


def ui():
    adb("shell", "rm", "-f", UI)
    adb("shell", "uiautomator", "dump", UI, check=False)
    raw = adb("exec-out", "cat", UI, check=False)
    try:
        root = ET.fromstring(raw)
    except ET.ParseError:
        return ET.Element("hierarchy")
    (OUT / "window.xml").write_text(raw, encoding="utf-8")
    return root


def key(*keys):
    for k in keys:
        adb("shell", "input", "keyevent", "KEYCODE_" + k)


def text(node):
    return node.get("text", "")


def text_visible(label):
    return any(text(n) == label for n in ui().iter("node"))


def tap_node(n):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds", "")))
    if x1 >= x2 or y1 >= y2:
        raise RuntimeError(f"No touch bounds for {n.attrib}")
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


def launch(activity):
    key("WAKEUP")
    adb("shell", "wm", "dismiss-keyguard")
    result = adb("shell", "am", "start", "-W", "-n", activity)
    if not re.search(r"(?m)^Status:\s+ok\s*$", result):
        raise RuntimeError(f"Activity did not start: {result}")


def check_crash(package):
    result = adb("logcat", "-b", "crash", "-d")
    if re.search(r"Process:\s+" + re.escape(package) + r"(?:[^a-zA-Z0-9_.]|$)", result):
        raise RuntimeError(f"{package} crashed:\n{result}")


def disposable_emulator():
    lines = [line.split() for line in adb("devices").splitlines()[1:] if line.strip()]
    if len(lines) != 1 or len(lines[0]) < 2 or not re.fullmatch(r"emulator-\d+", lines[0][0]) or lines[0][1] != "device":
        raise RuntimeError("A single disposable Android emulator is required")
    return lines[0][0]


def install_exact(path, *, test=False):
    candidates = list(pathlib.Path(path).glob("*.apk"))
    if len(candidates) != 1:
        raise RuntimeError(f"Expected one APK inside {path}: {candidates}")
    result = adb("install", *(["-t"] if test else []), str(candidates[0]))
    if "Success" not in result:
        raise RuntimeError(f"APK installation failed: {result}")


PACKAGE = "com.shomer.recorder"
ACTIVITY = PACKAGE + "/com.dimowner.audiorecorder.shomer.ShomerActivity"
AAC = "com.dimowner.audiorecorder.v2.audio.AacCodecRecorderInstrumentedTest"
ROOM = "com.dimowner.audiorecorder.v2.data.room.RecordDaoTest"


def time_seconds(s):
    return sum(int(v) * 60**i for i, v in enumerate(reversed(s.split(":"))))


def playback_progress():
    for n in ui().iter("node"):
        match = re.fullmatch(r"(\d+:\d\d(?::\d\d)?)\s*/\s*(\d+:\d\d(?::\d\d)?)", text(n))
        if match and 0 < time_seconds(match[1]) <= time_seconds(match[2]):
            return True
    return False


def main():
    group = sys.argv[1] if len(sys.argv) == 2 else "all"
    if len(sys.argv) > 2 or group not in ("all", "room", "aac", "keypad"):
        raise SystemExit("Use all, room, aac, or keypad")
    disposable_emulator()
    # No real audio. Keep the emulator's virtual audio device, but explicitly disable forwarding.
    result = adb("emu", "avd", "hostmicoff")
    if "OK" not in result.splitlines() or "KO" in result:
        raise RuntimeError(f"Could not disable host microphone forwarding: {result}")

    install_exact("app/build/outputs/apk/debugConfig/debug")
    install_exact("app/build/outputs/apk/androidTest/debugConfig/debug", test=True)
    adb("shell", "pm", "grant", PACKAGE, "android.permission.RECORD_AUDIO")

    # Deliberately exclude exact-bitrate assertions: an AAC encoder can compress silence
    # differently. These tests verify real recording timing, recovery, and SQLite behavior.
    if group != "keypad":
        groups = {
            "room": (ROOM,),
            "aac": (AAC + "#pauseResumeProducesAGaplessTimeline", AAC + "#anInterruptedRecordingIsRestorable"),
            "all": (ROOM, AAC + "#pauseResumeProducesAGaplessTimeline", AAC + "#anInterruptedRecordingIsRestorable"),
        }
        classes = ",".join(groups[group])
        expected = {"room": 27, "aac": 2, "all": 29}[group]
        command = ["adb", "shell", "am", "instrument", "-w", "-r", "-e", "class", classes,
                   PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"]
        result = subprocess.run(command, check=True, timeout=420, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True).stdout
        (OUT / "instrumentation.txt").write_text(result, encoding="utf-8")
        if not re.search(rf"(?m)^OK \({expected} tests\)\s*$", result):
            raise RuntimeError(f"Expected {expected} tests to pass for {group}")
        if re.search(r"INSTRUMENTATION_STATUS_CODE:\s*-[1-4]\b", result):
            raise RuntimeError("Instrumentation reported a failed, ignored, or skipped test")

        print(f"PASS: {group}, {expected} instrumentation tests")
    if group in ("room", "aac"):
        return

    adb("shell", "am", "force-stop", PACKAGE)
    adb("logcat", "-c")
    launch(ACTIVITY)
    until("recorder Ready", lambda: text_visible("Ready"))
    key("DPAD_CENTER")
    until("real recording state", lambda: text_visible("Recording"))
    time.sleep(12)
    key("DPAD_CENTER")
    until("recording Saved", lambda: text_visible("Saved"))
    key("DPAD_RIGHT")
    until("saved recording appears on the Play tab",
          lambda: any(re.match(r"\d+:\d\d(?:\:\d\d)?\s+·\s", text(n)) for n in ui().iter("node")))
    key("DPAD_CENTER")
    until("playback clock advances on the saved recording", playback_progress, seconds=20)
    key("BACK")
    check_crash(PACKAGE)
    print("PASS: keypad recording, saving and playing emulator silence.")


if __name__ == "__main__":
    OUT.mkdir(exist_ok=True)
    try:
        main()
    except Exception:
        try:
            (OUT / "logcat.txt").write_text(adb("logcat", "-d", check=False), encoding="utf-8")
        except (OSError, subprocess.TimeoutExpired):
            pass
        raise
