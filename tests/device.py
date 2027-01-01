#!/usr/bin/env python3
"""UI smoke test for an emulator with a freshly installed APK. Uses only Python + adb."""

import re
import shlex
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path


PACKAGE = "app.pora"
ACTIVITY = PACKAGE + "/.MainActivity"
POST = "android.permission.POST_NOTIFICATIONS"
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


def review(number, origin, destination):
    field = wait(lambda n: n.get("class") == "android.widget.EditText", "search")
    if number == "90":
        screenshot("01-start")
    tap(field)
    shell("input", "text", number)
    wait(text(number), "typed bus number")
    ime = shell("dumpsys", "input_method")
    if re.search(r"mInputShown=true|mIsInputViewShown=true", ime):
        shell("input", "keyevent", "KEYCODE_BACK")
    start = wait(text(origin), origin, scroll=True)
    if number == "90":
        screenshot("02-origin")
    tap(start)
    wait(lambda n: f"Автобус {number} от остановки" in label(n), "line filter")
    end = wait(text(destination), destination, scroll=True)
    if number == "90":
        screenshot("03-destination")
    tap(end)
    # Neither action may require scrolling, even on the two-platform route.
    save = wait(text("Сохранить маршрут"), "pinned save")
    wait(text("Только сейчас"), "pinned one-off")
    screenshot("04-confirm" if number == "90" else "10-large-confirm")
    badge = wait(text(number), "last bus on confirmation", scroll=True)
    pinned = wait(text("Сохранить маршрут"), "save after scrolling")
    assert bounds(pinned) == bounds(save), "save moved when scrolling the trip"
    assert bounds(badge)[3] <= bounds(pinned)[1], "the footer covers the last bus"


def check_notification(destination=None, temporary=False):
    """Wait for the foreground service and the actual AOSP notification to agree."""
    deadline = time.monotonic() + 18
    while True:
        service = shell("dumpsys", "activity", "services", PACKAGE)
        running = "app.pora/.Alerts" in service and "isForeground=true" in service
        keys = [k for k in shell("cmd", "notification", "list").splitlines()
                if f"|{PACKAGE}|" in k]
        if destination is None and not keys and "app.pora/.Alerts" not in service:
            return
        if destination and running and len(keys) == 1:
            # adb shell joins arguments. Quote the pipes in Android's notification key.
            card = shell("cmd", "notification", "get", shlex.quote(keys[0]))
            if destination in card and ("Разовая до " in card) == temporary:
                actions = re.findall(r'\[\d+\] "([^"]+)" ->', card)
                assert actions == ["Обновить"], f"unexpected notification actions: {actions}"
                return keys[0]
        if time.monotonic() >= deadline:
            raise AssertionError(f"Expected notification for {destination}, temporary={temporary}, "
                                 f"foreground={running}, keys={keys}")
        time.sleep(0.5)


def theme(option, screenshot_name):
    tap(wait(lambda n: n.get("content-desc") == "Тема оформления", "theme picker"))
    choose(option, scroll=False)
    wait(text("Обновить"), "board after changing theme")
    screenshot(screenshot_name)


def test(sdk, offline):
    launch()
    review("90", "Метро Войковская", "Метро Речной вокзал")
    choose("Сохранить маршрут", scroll=False)
    if sdk >= 33:
        tap(wait(lambda n: n.get("resource-id", "").endswith(":id/permission_allow_button"),
                 "system notification permission on first save"))
    if offline:
        wait(text("Нет свежих данных"), "offline state", timeout=48)
    else:
        wait(text("Обновить"), "arrivals screen")
    screenshot("05-board")
    assert find(tree(), lambda n: n.get("class") == "android.widget.Switch") is None
    check_notification("Речной вокзал")
    theme("Тёмная", "06-dark")
    theme("Системная", "07-system")

    if sdk >= 33:
        shell("am", "force-stop", PACKAGE)
        shell("pm", "revoke", PACKAGE, POST)
        launch()
        wait(text("Обновить"), "board with notifications disabled")
        check_notification()
        screenshot("08-disabled")
        shell("pm", "grant", PACKAGE, POST)

    shell("am", "force-stop", PACKAGE)
    shell("settings", "put", "system", "font_scale", "1.5")
    launch()
    wait(text("Метро Войковская"), "saved origin")
    wait(text("Метро Речной вокзал"), "saved destination")
    key = check_notification("Речной вокзал")
    screenshot("09-reopened")
    choose("Другая поездка")
    review("270", "Метро Беломорская", "Метро Ховрино")
    check_notification("Речной вокзал")
    choose("Только сейчас", scroll=False)
    wait(text("Разовая поездка"), "one-off board")
    assert check_notification("Ховрино", temporary=True) == key
    screenshot("11-one-off")
    choose("К обычному маршруту")
    wait(text("Метро Войковская"), "ordinary trip still saved")
    wait(text("Метро Речной вокзал"), "ordinary trip destination")
    assert check_notification("Ховрино", temporary=True) == key
    screenshot("12-ordinary")


def main():
    if shell("getprop", "ro.kernel.qemu") != "1" and shell("getprop", "ro.boot.qemu") != "1":
        raise RuntimeError("Run only on a fresh Android emulator")
    SCREENS.mkdir(parents=True, exist_ok=True)
    sdk = int(shell("getprop", "ro.build.version.sdk"))
    restore_network = False
    font = shell("settings", "get", "system", "font_scale")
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
        try:
            if font == "null":
                shell("settings", "delete", "system", "font_scale")
            else:
                shell("settings", "put", "system", "font_scale", font)
        finally:
            if restore_network:
                shell("cmd", "connectivity", "airplane-mode", "disable")


if __name__ == "__main__":
    main()
