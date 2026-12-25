"""Exercise the packaged launcher's control protocol against real Linux process groups."""

import ctypes
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]


def alive(pid):
    try:
        return Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()[0] != "Z"
    except FileNotFoundError:
        return False


def wait_dead(*pids):
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        if not any(map(alive, pids)):
            return
        time.sleep(0.04)
    raise AssertionError(f"Live processes after shutdown: {[pid for pid in pids if alive(pid)]}")


class ControlledLauncher(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workspace = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.workspace.cleanup)
        cls.launcher = str(Path(cls.workspace.name) / "launcher")
        subprocess.run(
            ["gcc", "-Wall", "-Wextra", "-Werror", str(ROOT / "native/launcher.c"), "-o", cls.launcher],
            check=True,
        )
        assert ctypes.CDLL(None).prctl(36, 1, 0, 0, 0) == 0

    def setUp(self):
        self.descendant = (
            "import os, signal, time;"
            "signal.signal(signal.SIGTERM, signal.SIG_IGN);"
            "print('ready', flush=True); time.sleep(120)"
        )
        self.child = (
            "import os, signal, subprocess, sys, time;"
            "signal.signal(signal.SIGTERM, signal.SIG_IGN);"
            "child = subprocess.Popen([sys.executable, '-c', sys.argv[1]], stdout=subprocess.PIPE);"
            "assert child.stdout.readline() == b'ready\\n';"
            "print(os.getpid(), child.pid, flush=True); time.sleep(120)"
        )
        self.command = [self.launcher, "--controlled", "350", sys.executable, "-c", self.child, self.descendant]

    def reap_adopted(self):
        while True:
            try:
                if os.waitpid(-1, os.WNOHANG)[0] == 0:
                    return
            except ChildProcessError:
                return

    def test_control_eof_forces_full_group_shutdown(self):
        with subprocess.Popen(self.command, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as owner:
            pids = tuple(map(int, owner.stdout.readline().split()))
            unrelated = subprocess.Popen([shutil.which("sleep"), "120"])
            try:
                before = time.monotonic()
                owner.stdin.close()
                self.assertEqual(owner.wait(timeout=4), 137)
                self.assertGreaterEqual(time.monotonic() - before, 0.3)
                wait_dead(*pids)
                self.assertIsNone(unrelated.poll())
            finally:
                unrelated.terminate()
                unrelated.wait(timeout=3)
                self.reap_adopted()

    def test_parent_sigkill_cleans_owned_group(self):
        supervisor = (
            "import subprocess, sys, time;"
            "wrapper = subprocess.Popen(sys.argv[1:], stdin=subprocess.PIPE, stdout=subprocess.PIPE);"
            "print(wrapper.pid, wrapper.stdout.readline().decode().strip(), flush=True); time.sleep(120)"
        )
        with subprocess.Popen([sys.executable, "-c", supervisor, *self.command], stdout=subprocess.PIPE) as parent:
            pids = tuple(map(int, parent.stdout.readline().split()))
            os.kill(parent.pid, signal.SIGKILL)
            parent.wait(timeout=4)
            wait_dead(*pids)
            self.reap_adopted()


if __name__ == "__main__":
    unittest.main()
