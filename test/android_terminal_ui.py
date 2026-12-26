"""Physical terminal UI smoke. Uses a general shell and disposable terminal-home files."""
import re
import shlex
import subprocess
import time
from pathlib import Path
from uuid import uuid4

import android_monitoring_ui as ui_tools
from android_background_smoke import ACTIVITY, PACKAGE, activity_identity, shell, wait

ui_tools.DUMP = "/data/local/tmp/nodehost-terminal-ui.xml"
press, visible, ui = ui_tools.press, ui_tools.visible, ui_tools.ui
EVIDENCE = Path(".verification")


def capture(name):
    with (EVIDENCE / f"terminal-{name}.png").open("wb") as output:
        subprocess.run(["adb", "exec-out", "screencap", "-p"], stdout=output, check=True, timeout=8)


def cmd(text):
    assert re.search(r"topResumedActivity=.*com\.nodehost/", shell("dumpsys", "activity", "activities")), "NodeHost lost input focus"
    shell("input", "text", shlex.quote(text.replace(" ", "%s")))
    shell("input", "keyevent", "KEYCODE_ENTER")


def rotated():
    return "mDisplayRotation=ROTATION_90" in shell("dumpsys", "window", "displays")


def activate_console():
    press("Show terminal keyboard")
    wait("Android software keyboard not shown",
         lambda: "mInputShown=true" in shell("dumpsys", "input_method"), 8)


def new_shell():
    press("New session")
    press("Continue")
    press("Trust and start")
    wait("Terminal did not reach RUNNING", lambda: visible("Running"), 25)


def main():
    identifier = uuid4().hex[:10]
    folder = f"files/nodehost/terminal/home"
    filename = f"terminal-ui-{identifier}.txt"
    path = f"{folder}/{filename}"
    rotation = shell("settings", "get", "system", "user_rotation")
    auto = shell("settings", "get", "system", "accelerometer_rotation")
    EVIDENCE.mkdir(exist_ok=True)
    try:
        shell("input", "keyevent", "KEYCODE_WAKEUP")
        shell("wm", "dismiss-keyguard", check=False)
        shell("am", "start", "-W", "-f", "0x10008000", "-n", ACTIVITY)
        app_pid = shell("pidof", PACKAGE)
        original = wait("Original Activity unavailable", activity_identity)
        press("Terminal")
        new_shell()
        activate_console()
        cmd(f"echo $$ > {filename}")
        def data():
            value = shell("run-as", PACKAGE, "cat", path, check=False)
            return value if re.fullmatch(r"\d+(?:\n\d+(?: \d+)?)*", value) else None
        first = wait("Software keyboard did not deliver shell input", data)
        cmd(f"stty size >> {filename}")
        portrait = wait("Portrait PTY size unavailable", lambda: (data() or "").splitlines()[1:] or None)
        cmd("printf '\\033[32mNodeHost-terminal-fixture\\033[0m\\n'")
        cmd(r"printf '\303'; sleep 0.2; printf '\251 \346\274\242 \360\237\220\210\n'")
        time.sleep(0.5)
        capture("portrait-ime")
        shell("input", "keyevent", "KEYCODE_BACK")
        shell("wm", "user-rotation", "lock", "1")
        wait("Landscape window did not resize", rotated, 12)
        activate_console()
        cmd(f"stty size >> {filename}")
        landscape = wait("Landscape PTY size unavailable", lambda: (data() or "").splitlines()[2:] or None)
        assert landscape[-1] != portrait[-1], (portrait, landscape)
        capture("landscape-ime")
        shell("input", "keyevent", "KEYCODE_BACK")
        shell("wm", "user-rotation", "lock", "0")
        wait("Portrait window did not resize", lambda: not rotated(), 10)
        shell("am", "start", "-W", "-f", "0x10008000", "-n", ACTIVITY)
        wait("Activity did not recreate", lambda: activity_identity() not in (None, original), 15)
        assert shell("pidof", PACKAGE) == app_pid
        press("Terminal")
        wait("Existing session did not reconnect", lambda: visible("Running"))
        activate_console()
        cmd(f"echo $$ >> {filename}")
        lines = wait("Restored terminal did not take input",
                     lambda: (data() or "").splitlines() if len((data() or "").splitlines()) >= 4 else None)
        assert lines[-1] == first.splitlines()[0], (lines, first)
        print(f"PTY sizes with keyboard: portrait={portrait[-1]}, landscape={landscape[-1]}; Activity restored shell {lines[-1]}")
        shell("am", "force-stop", PACKAGE)
        shell("am", "start", "-W", "-n", ACTIVITY)
        press("Terminal")
        wait("Interrupted status unavailable after force-stop", lambda: visible("Interrupted"), 20)
        assert not visible("Running")
        print("Force-stop restored recent metadata as interrupted")
    except Exception:
        if activity_identity():
            capture("failed-ui-state")
            print("Visible app labels:", [ui_tools.label(node) for node in ui()
                if node.get("package") == PACKAGE and ui_tools.label(node)])
        raise
    finally:
        shell("run-as", PACKAGE, "rm", "-f", path, check=False)
        if rotation != "null":
            shell("settings", "put", "system", "user_rotation", rotation)
        if auto != "null":
            shell("settings", "put", "system", "accelerometer_rotation", auto)


if __name__ == "__main__":
    main()
