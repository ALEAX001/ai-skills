#!/usr/bin/env python3
"""UI smoke test for an emulator with a freshly installed APK. Uses only Python + adb."""

import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path


PACKAGE = "app.pora"
ACTIVITY = PACKAGE + "/.MainActivity"
SCREENS = Path("out/screens")
SCREEN_XML = "/sdcard/pora-ui.xml"


def adb(*args, binary=False, timeout=24):
    p = subprocess.run(["adb", *map(str, args)], capture_output=True, timeout=timeout)
    if p.returncode:
        raise RuntimeError(f"adb {args}: {p.stderr.decode('utf-8', 'replace')[:500]}")
    return p.stdout if binary else p.stdout.decode("utf-8", "replace").strip()


def shell(*args):
    return adb("shell", *args)


def screenshot(label):
    png = adb("exec-out", "screencap", "-p", binary=True)
    if not png.startswith(b"\x89PNG"):
        raise RuntimeError("screencap failed")
    (SCREENS / f"{label}.png").write_bytes(png)
    print("Saved", label, flush=True)


def tree():
    msg = shell("uiautomator", "dump", SCREEN_XML)
    if "dumped" not in msg.lower():
        raise RuntimeError(msg or "UI dump failed")
    return ET.fromstring(adb("exec-out", "cat", SCREEN_XML, binary=True))


def bounds(node):
    return tuple(map(int, re.findall(r"-?\d+", node.get("bounds", ""))))


def label(node):
    return re.sub(r'[«»"“”]', "", node.get("text", "")).strip()


def text(value):
    return lambda n: label(n) == value


def is_switch(n):
    return n.get("class") == "android.widget.Switch"


def find(root, predicate):
    for node in root.iter("node"):
        if predicate(node):
            x1, y1, x2, y2 = bounds(node)
            if x2 > x1 and y2 > y1:
                return node
    return None


def swipe(node):
    left, top, right, bottom = bounds(node)
    x = (left + right) // 2
    shell("input", "swipe", x, top + (bottom - top) * 4 // 5,
          x, top + (bottom - top) // 5, 270)


def wait(predicate, description, scroll=False, timeout=38):
    deadline = time.monotonic() + timeout
    last = ""
    while time.monotonic() < deadline:
        try:
            root = tree()
        except (RuntimeError, ET.ParseError) as error:
            last = str(error)
            continue
        # A fresh AOSP image can put a Quickstep ANR on top of a healthy activity.
        # Never dismiss an error in the actual app under test.
        if find(root, lambda n: "Quickstep" in label(n) and "responding" in label(n)) is not None:
            button = find(root, lambda n: n.get("resource-id") == "android:id/aerr_close"
                          or label(n) == "Close app")
            if button is not None:
                print("Closing hung AOSP launcher", flush=True)
                tap(button)
                launch()
                continue
        node = find(root, predicate)
        if node is not None:
            return node
        labels = [label(n) for n in root.iter("node") if label(n)]
        last = str(labels[:20])
        if scroll:
            region = find(root, lambda n: n.get("scrollable") == "true"
                          and n.get("class") in ("android.widget.ListView", "android.widget.ScrollView"))
            if region is not None:
                swipe(region)
    raise AssertionError(f"Missing {description}. Last UI: {last}")


def tap(node):
    left, top, right, bottom = bounds(node)
    shell("input", "tap", (left + right) // 2, (top + bottom) // 2)


def choose(value, scroll=True):
    tap(wait(text(value), value, scroll=scroll))


def launch():
    shell("am", "start", "-W", "-n", ACTIVITY)


def test(sdk, offline):
    launch()
    field = wait(lambda n: n.get("class") == "android.widget.EditText", "search")
    screenshot("01-start")
    tap(field)
    shell("input", "text", "90")
    wait(text("90"), "typed bus number")
    ime = shell("dumpsys", "input_method")
    if re.search(r"mInputShown=true|mIsInputViewShown=true", ime):
        shell("input", "keyevent", "KEYCODE_BACK")
    origin = wait(text("Метро Войковская"), "route 90 origin", scroll=True)
    screenshot("02-origin")
    tap(origin)
    # Ensure we are looking at destinations and not the earlier list.
    wait(lambda n: "Автобус 90 от остановки" in label(n), "route 90 filter")
    destination = wait(text("Метро Речной вокзал"), "direct destination", scroll=True)
    screenshot("03-destination")
    tap(destination)
    wait(text("90"), "bus number on confirmation", scroll=True)
    screenshot("04-confirm")
    choose("Сохранить маршрут")
    if offline:
        wait(text("Нет свежих данных"), "offline state", timeout=48)
    else:
        wait(text("Обновить"), "arrivals screen")
    screenshot("05-board")
    toggle = wait(is_switch, "notifications", scroll=True)
    assert toggle.get("checked") == "false", "notifications should be opt-in"
    tap(toggle)
    if sdk >= 33:
        allow = wait(lambda n: n.get("resource-id", "").endswith(":id/permission_allow_button")
                     or (is_switch(n) and n.get("checked") == "true"), "notification permission")
        if not is_switch(allow):
            tap(allow)
    enabled = wait(lambda n: is_switch(n) and n.get("checked") == "true",
                   "notifications enabled", scroll=True)
    screenshot("06-enabled")
    service = shell("dumpsys", "activity", "services", PACKAGE)
    assert "app.pora/.Alerts" in service and "isForeground=true" in service, "missing foreground board"
    tap(enabled)
    wait(lambda n: is_switch(n) and n.get("checked") == "false",
         "notifications disabled", scroll=True)
    shell("am", "force-stop", PACKAGE)
    launch()
    wait(text("Метро Войковская"), "saved origin")
    wait(text("Метро Речной вокзал"), "saved destination")
    wait(text("Обновить"), "saved trip restored", scroll=True)
    kept = wait(is_switch, "notifications after restart", scroll=True)
    assert kept.get("checked") == "false", "notifications enabled unexpectedly"
    screenshot("07-reopened")


def main():
    if shell("getprop", "ro.kernel.qemu") != "1" and shell("getprop", "ro.boot.qemu") != "1":
        raise RuntimeError("Run only on a fresh Android emulator")
    SCREENS.mkdir(parents=True, exist_ok=True)
    sdk = int(shell("getprop", "ro.build.version.sdk"))
    restore_network = False
    try:
        if sdk >= 30:
            before = shell("cmd", "connectivity", "airplane-mode")
            if before == "disabled":
                restore_network = True
                shell("cmd", "connectivity", "airplane-mode", "enable")
        offline = sdk >= 30 and shell("cmd", "connectivity", "airplane-mode") == "enabled"
        print("SDK", sdk, "airplane mode", offline, flush=True)
        test(sdk, offline)
        print("Pora smoke test passed")
    except Exception:
        screenshot("failure")
        (SCREENS / "failure.xml").write_bytes(adb("exec-out", "cat", SCREEN_XML, binary=True))
        (SCREENS / "crash.txt").write_text(shell("logcat", "-d", "-b", "crash", "-t", "100"),
                                           encoding="utf-8")
        raise
    finally:
        if restore_network:
            shell("cmd", "connectivity", "airplane-mode", "disable")


if __name__ == "__main__":
    main()
