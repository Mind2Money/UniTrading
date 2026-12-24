#!/usr/bin/env python3
"""Exercise the unmodified standard APK on a fresh, disposable Android emulator."""
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.unitrading.demo"
ACTIVITY = PACKAGE + "/com.unitrading.android.MainActivity"
GATE = ("输入授权码", "Enter activation code")
SUBMIT = ("验证并进入", "Verify and enter")
LOGIN = ("登录交易账户", "Sign in to trade")


def adb(*args, check=True):
    result = subprocess.run(["adb", *map(str, args)], capture_output=True, text=True, timeout=60)
    if check and result.returncode:
        raise RuntimeError(f"adb {args[0]} failed ({result.returncode})")
    return result.stdout.strip()


def ensure_alive(pid):
    if not pid or adb("shell", "pidof", PACKAGE, check=False) != pid:
        raise RuntimeError("App exited or restarted unexpectedly")
    if PACKAGE not in adb("shell", "dumpsys", "activity", "activities").split("mResumedActivity:")[-1][:1200]:
        focus = adb("shell", "dumpsys", "window", "windows")
        if not any(PACKAGE in s and ("mCurrentFocus" in s or "mFocusedApp" in s) for s in focus.splitlines()):
            raise RuntimeError("App left foreground")


def launch():
    result = adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    if "Status: ok" not in result:
        raise RuntimeError("MainActivity did not start")
    time.sleep(2)
    pid = adb("shell", "pidof", PACKAGE)
    ensure_alive(pid)
    return pid


def wait_ui(pid, labels=None):
    end = time.monotonic() + 55
    while time.monotonic() < end:
        ensure_alive(pid)
        xml = adb("exec-out", "uiautomator", "dump", "/dev/tty", check=False)
        try:
            root = ET.fromstring(xml[xml.index("<?xml"):xml.index("</hierarchy>") + 12])
        except (ET.ParseError, ValueError):
            time.sleep(1)
            continue
        for node in root.iter("node"):
            if node.get("package") != PACKAGE:
                continue
            if labels is None:
                matched = node.get("class") == "android.widget.EditText"
            else:
                matched = any(t in (node.get("text"), node.get("content-desc")) for t in labels)
            if matched and node.get("enabled") == "true":
                left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
                if right > left and bottom > top:
                    return (left + right) // 2, (top + bottom) // 2
        time.sleep(.5)
    raise RuntimeError(f"Timed out waiting for {labels or 'the activation input'}")


def verify():
    if adb("shell", "getprop", "ro.kernel.qemu") != "1":
        raise RuntimeError("Only run on a disposable emulator")
    if adb("shell", "pm", "path", PACKAGE, check=False):
        raise RuntimeError("Use a clean emulator, not an existing installation")
    # The code published with v1.9.4 is exercised through the real UI, never logged.
    code = os.environ.get("UT_ACTIVATION_CODE")
    if not code:
        notes = Path("docs/release-notes.md").read_text(encoding="utf-8")
        previous = notes.split("\n# v1.9.4\n", 1)[1].split("\n# ", 1)[0]
        code = re.search(r"(?m)^\*\*授权码\*\*\s+\x60([a-zA-Z0-9]+)\x60", previous)[1]
    if not re.fullmatch("[a-zA-Z0-9]+", code):
        raise RuntimeError("Expected an alphanumeric activation code")
    if "Success" not in adb("install", "-g", sys.argv[1]):
        raise RuntimeError("Could not install standard release")
    adb("shell", "wm", "size", "1080x2400")
    adb("shell", "wm", "density", "420")
    adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
    adb("logcat", "-b", "crash", "-c")
    try:
        pid = launch()
        wait_ui(pid, GATE)
        time.sleep(4)
        adb("shell", "input", "tap", *wait_ui(pid))
        print("PASS cold launch and activation screen", flush=True)
        adb("shell", "input", "text", code)
        time.sleep(2)
        button = wait_ui(pid, SUBMIT)
        print("PASS activation input", flush=True)
        adb("shell", "input", "tap", *button)
        wait_ui(pid, LOGIN)
        time.sleep(8)
        wait_ui(pid, LOGIN)
        print("PASS production verification and broker login screen", flush=True)
        adb("shell", "am", "force-stop", PACKAGE)
        pid = launch()
        wait_ui(pid, LOGIN)
        time.sleep(5)
        ensure_alive(pid)
        print("PASS force-stop, cold relaunch and saved activation", flush=True)
    finally:
        crash = adb("logcat", "-b", "crash", "-d")
        for line in crash.splitlines():
            if "AndroidRuntime" in line or "FATAL" in line:
                print(line.replace(code, "***")[:300])
        events = adb("logcat", "-b", "events", "-d", "am_crash:I", "am_anr:I", "*:S")
        if PACKAGE in crash or PACKAGE in events:
            raise RuntimeError("Detected crash or ANR in release APK")
    print("PASS no crash or ANR recorded for standard release")


if __name__ == "__main__":
    verify()
