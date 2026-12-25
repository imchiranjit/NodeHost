"""Validate activity recreation, screen-off hosting, supervisor death, and force-stop.

Run on the attached, unlocked test device with the original local basic fixture present.
This exercises NodeHost only. It creates no public endpoints and does not reboot the phone.
"""

import argparse
import json
import re
import subprocess
import time
from urllib.request import urlopen
from xml.etree import ElementTree

PACKAGE = "com.nodehost"
ACTIVITY = PACKAGE + "/.MainActivity"


def adb(*args, check=True):
    return subprocess.run(["adb", *args], check=check, capture_output=True, text=True).stdout.strip()


def shell(*args, check=True):
    return adb("shell", *args, check=check)


def wait(description, check, timeout=18):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if value := check():
                return value
        except OSError:
            pass
        time.sleep(0.4)
    raise AssertionError(description)


def tap_label(label):
    def tap():
        shell("uiautomator", "dump", "/data/local/tmp/nodehost-background-smoke.xml")
        tree = ElementTree.fromstring(shell("cat", "/data/local/tmp/nodehost-background-smoke.xml"))
        for node in tree.iter("node"):
            if node.get("package") != PACKAGE or node.get("content-desc") != label:
                continue
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
            shell("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
            return True
        return False
    wait(f"UI action unavailable: {label}", tap)


def activity_identity():
    out = shell("dumpsys", "activity", "activities")
    match = re.search(r"topResumedActivity=ActivityRecord\{([a-f0-9]+).*com\.nodehost/\.MainActivity", out)
    return match.group(1) if match else None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fixture", default="nodehost-basic")
    parser.add_argument("--port", type=int, default=3000)
    args = parser.parse_args()
    forward = adb("forward", "tcp:0", f"tcp:{args.port}")
    opened = False

    def request():
        with urlopen(f"http://127.0.0.1:{forward}", timeout=1) as response:
            body = json.load(response)
            return body["pid"] if body["ok"] and body["port"] == args.port else None

    def closed():
        try:
            return request() is None
        except OSError:
            return True

    try:
        assert closed(), "Fixture port should be stopped before the test"
        shell("am", "start", "-W", "-n", ACTIVITY)
        original_activity = wait("MainActivity not resumed", activity_identity)
        tap_label(f"Start {args.fixture}")
        opened = True
        first_pid = wait("Fixture not responding", request)
        app_pid = shell("pidof", PACKAGE)
        assert app_pid.isdigit(), app_pid
        services = shell("dumpsys", "activity", "services", PACKAGE)
        assert "isForeground=true" in services and "foregroundId=1147" in services
        print("Foreground service and notification ID 1147 observed", flush=True)

        shell("am", "start", "-W", "-f", "0x10008000", "-n", ACTIVITY)
        wait("Activity was not recreated", lambda: activity_identity() not in {original_activity, None})
        assert request() == first_pid and shell("pidof", PACKAGE) == app_pid
        tap_label(f"Stop {args.fixture}")
        wait("The recreated dashboard did not stop the running fixture", closed)
        tap_label(f"Start {args.fixture}")
        first_pid = wait("Fixture not responding after restart", request)
        print("Recreated Activity reconciled the same server and could stop it", flush=True)

        shell("input", "keyevent", "KEYCODE_HOME")
        shell("input", "keyevent", "KEYCODE_SLEEP")
        def asleep():
            power = shell("dumpsys", "power")
            return "mWakefulness=Asleep" in power and "mHalInteractiveModeEnabled=false" in power

        wait("Device did not report screen off", asleep)
        for _ in range(3):
            time.sleep(10)
            assert asleep() and request() == first_pid
        shell("input", "keyevent", "KEYCODE_WAKEUP")
        shell("wm", "dismiss-keyguard", check=False)
        print("Same child PID served three requests during a 30-second screen-off interval", flush=True)

        # Android can restrict signaling from the run-as domain. Activity Manager
        # exposes a developer crash command for the application instead.
        shell("am", "crash", PACKAGE)
        wait("Server still reachable after abrupt supervisor death", closed)
        def child_exited():
            for line in shell("ps", "-A", "-o", "PID,STAT").splitlines()[1:]:
                pid, *state = line.split()
                if pid == str(first_pid):
                    return bool(state and state[0].startswith("Z"))
            return True

        wait("Child remains active after supervisor death", child_exited)
        shell("am", "start", "-W", "-n", ACTIVITY)
        tap_label(f"Start {args.fixture}")
        second_pid = wait("Fixture could not start after supervisor death", request)
        assert second_pid != first_pid
        print("Activity Manager crash closed the port and a subsequent manual start used a new child PID", flush=True)

        shell("am", "force-stop", PACKAGE)
        wait("Server still reachable after force-stop", closed)
        time.sleep(2)
        assert not shell("pidof", PACKAGE, check=False)
        assert closed()
        shell("am", "start", "-W", "-n", ACTIVITY)
        wait("MainActivity not resumed after force-stop", activity_identity)
        assert closed()
        opened = False
        print("Force-stop left the origin closed until a future manual start", flush=True)
    finally:
        if opened and not closed():
            shell("am", "force-stop", PACKAGE, check=False)
        shell("input", "keyevent", "KEYCODE_WAKEUP", check=False)
        adb("forward", "--remove", f"tcp:{forward}", check=False)
        shell("rm", "-f", "/data/local/tmp/nodehost-background-smoke.xml", check=False)


if __name__ == "__main__":
    main()
