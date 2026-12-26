"""Exercise monitoring UI, Android Documents export and short screen-off hosting."""
import argparse
import csv
import io
import json
from pathlib import Path
import re
import subprocess
import time
from urllib.request import urlopen
from uuid import uuid4
from xml.etree import ElementTree

from android_background_smoke import ACTIVITY, PACKAGE, activity_identity, adb, shell, wait

DUMP = "/data/local/tmp/nodehost-monitoring-ui.xml"
SUITE = "com.nodehost.test/com.nodehost.TunnelSmoke"
FIXTURE = "NodeHost disposable monitoring UI fixture"
PORT = 19370


def ui():
    shell("uiautomator", "dump", DUMP)
    return list(ElementTree.fromstring(shell("cat", DUMP)).iter("node"))


def label(node):
    return "\n".join(filter(None, (node.get("text"), node.get("content-desc"))))


def tap(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
    shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def find_label(text, timeout=25):
    def find():
        for node in ui():
            if any(part == text or part.startswith(text + "\n") for part in label(node).splitlines()):
                return (node,)
        return None
    return wait(f"UI label unavailable: {text}", find, timeout)[0]


def press(text):
    tap(find_label(text))


def visible(text):
    return any(text in label(node) for node in ui())


def scroll():
    width, height = map(int, re.findall(r"(\d+)x(\d+)", shell("wm", "size"))[-1])
    shell("input", "swipe", str(width // 2), str(height * 3 // 4),
          str(width // 2), str(height // 3), "300")


def instrument(name, extra=()):
    result = shell("am", "instrument", "-w", "-r", "-e", "suite", name, *extra, SUITE)
    assert "result=PASS" in result, result
    return result


def save_export(kind):
    for _ in range(5):
        if visible(f"Export {kind}"):
            break
        scroll()
    press(f"Export {kind}")
    field = wait("Android Documents filename field unavailable", lambda: next(
        ((node,) for node in ui() if node.get("class") == "android.widget.EditText"
         and "documentsui" in (node.get("package") or "")), None), 18)[0]
    filename = f"nodehost-monitor-test-{uuid4().hex[:8]}.{kind.lower()}"
    tap(field)
    shell("input", "keyevent", "123", *(["67"] * 80))
    shell("input", "text", filename)
    for node in ui():
        if "documentsui" in (node.get("package") or "") and label(node).strip().lower() == "save":
            tap(node)
            break
    else:
        raise AssertionError("Android Documents Save button unavailable")

    def read_export():
        for folder in ("/sdcard/Download", "/sdcard/Documents"):
            body = shell("cat", f"{folder}/{filename}", check=False)
            if body and "No such file" not in body:
                return folder, body
        return None

    folder, body = wait(f"{kind} output unavailable", read_export)
    try:
        rows = list(csv.DictReader(io.StringIO(body))) if kind == "CSV" else json.loads(body)
        assert rows and all(row["source"] == "PROC_STAT" for row in rows)
        assert any(float(row["value"]) >= 0 for row in rows if row["value"] not in ("", None))
        print(f"Android Documents {kind} export verified with {len(rows)} CPU history rows", flush=True)
    finally:
        shell("rm", "-f", f"{folder}/{filename}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--evidence", type=Path, default=Path(".verification"))
    parser.add_argument("--fixture-id", help="Reuse a previously created monitoring UI fixture")
    parser.add_argument("--background-only", action="store_true", help="Skip export and Activity recreation checks")
    args = parser.parse_args()
    fixture_id = None
    forward = None
    args.evidence.mkdir(parents=True, exist_ok=True)

    def pid():
        with urlopen(f"http://127.0.0.1:{forward}/", timeout=2) as response:
            return json.load(response)["pid"]

    try:
        fixture_id = args.fixture_id
        if fixture_id is None:
            fixture = instrument("monitoring-ui-create")
            fixture_id = re.search(r"fixtureProjectId=([a-f0-9-]+)", fixture).group(1)
        assert re.fullmatch(r"[a-f0-9-]{36}", fixture_id)
        shell("input", "keyevent", "KEYCODE_WAKEUP")
        shell("wm", "dismiss-keyguard", check=False)
        shell("am", "start", "-W", "-f", "0x10008000", "-n", ACTIVITY)
        original_activity = wait("MainActivity not resumed", activity_identity)
        forward = adb("forward", "tcp:0", f"tcp:{PORT}")
        def open_project():
            for _ in range(4):
                for node in ui():
                    if label(node).startswith(FIXTURE):
                        tap(node)
                        return
                scroll()
            raise AssertionError("Disposable project was not visible")

        def open_monitor():
            open_project()
            press("Monitor")
            wait("Process PID not displayed", lambda: visible(str(first_pid)), 30)

        open_project()
        press("Start server")
        first_pid = wait("Disposable origin did not start", pid)
        app_pid = shell("pidof", PACKAGE)
        press("Monitor")
        wait("Process PID not displayed", lambda: visible(str(first_pid)), 30)
        if not args.background_only:
            with (args.evidence / "monitoring-project.png").open("wb") as screenshot:
                subprocess.run(["adb", "exec-out", "screencap", "-p"], stdout=screenshot, check=True)
            press("History")
            time.sleep(4)
            save_export("CSV")
            save_export("JSON")
            shell("am", "start", "-W", "-f", "0x10008000", "-n", ACTIVITY)
            wait("Activity did not recreate", lambda: activity_identity() not in (None, original_activity))
            assert shell("pidof", PACKAGE) == app_pid and pid() == first_pid
            open_monitor()
            print("Recreated Activity displayed the same managed PID", flush=True)

        shell("input", "keyevent", "KEYCODE_HOME")
        shell("input", "keyevent", "KEYCODE_SLEEP")

        def display_off():
            power = shell("dumpsys", "power")
            return ("Display Power: state=OFF" in power or
                    ("mWakefulness=Asleep" in power and "mHalInteractiveModeEnabled=false" in power))

        wait("Device stayed interactive", display_off)
        for _ in range(3):
            time.sleep(10)
            assert display_off(), "The display woke during the observation window"
            assert pid() == first_pid, "The disposable process PID changed during short screen-off hosting"
        print("Same disposable origin served requests during 30 seconds of screen-off hosting", flush=True)
    finally:
        shell("input", "keyevent", "KEYCODE_WAKEUP", check=False)
        shell("wm", "dismiss-keyguard", check=False)
        if forward:
            adb("forward", "--remove", f"tcp:{forward}", check=False)
        if fixture_id:
            instrument("monitoring-ui-remove", ("-e", "fixtureId", fixture_id))
        shell("rm", "-f", DUMP, check=False)


if __name__ == "__main__":
    main()
