#!/usr/bin/env python3
"""Verify the Source Control and unified diff screens on a disposable device project."""
import re
import subprocess
from pathlib import Path

from android_background_smoke import ACTIVITY, activity_identity, shell, wait
from android_monitoring_ui import instrument, label, press, scroll, tap, ui, visible


FIXTURE = "NodeHost disposable Git UI fixture"


def screenshot(name):
    destination = Path(".verification") / name
    destination.parent.mkdir(exist_ok=True)
    with destination.open("wb") as image:
        subprocess.run(["adb", "exec-out", "screencap", "-p"], stdout=image, check=True)


def show(text):
    for _ in range(5):
        node = next((node for node in ui() if text in label(node)), None)
        if node is not None:
            return node
        scroll()
    raise AssertionError(f"Missing Git UI text: {text}")


def main():
    report = instrument("git-ui-create")
    fixture_id = re.search(r"fixtureProjectId=([a-f0-9-]{36})", report).group(1)
    try:
        shell("input", "keyevent", "KEYCODE_WAKEUP")
        shell("wm", "dismiss-keyguard", check=False)
        shell("am", "start", "-W", "-f", "0x10008000", "-n", ACTIVITY)
        wait("MainActivity not resumed", activity_identity)
        tap(show(FIXTURE))
        press("Source Control")
        wait("Git branch was not displayed", lambda: visible("main"))
        show("Index M · Worktree M")
        screenshot("v0.8.0-git-working-tree.png")
        tap(show("server.js"))
        wait("The worktree diff was not displayed", lambda: visible("Additional saved Git fixture"))
        screenshot("v0.8.0-git-file-diff.png")
        print("Git branch, mixed staged and unstaged status, and file diff rendered on device")
    finally:
        instrument("git-ui-remove", ("-e", "fixtureId", fixture_id))


if __name__ == "__main__":
    main()
