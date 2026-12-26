#!/usr/bin/env python3
"""Bounded broker acceptance on Linux or an installed ARM64 Android debug APK."""
import os
from pathlib import Path
import re
import selectors
import struct
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = "--android" in sys.argv
if DEVICE:
    sys.argv.remove("--android")


class Terminal:
    def __init__(self, command):
        self.process = subprocess.Popen(command, stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.output = bytearray()
        self.pending = bytearray()

    def expect(self, pattern, timeout=5):
        if isinstance(pattern, bytes):
            pattern = re.compile(re.escape(pattern))
        with selectors.DefaultSelector() as selector:
            selector.register(self.process.stdout, selectors.EVENT_READ)
            deadline = time.monotonic() + timeout
            while (match := pattern.search(self.pending)) is None:
                remaining = deadline - time.monotonic()
                if remaining <= 0 or not selector.select(remaining):
                    raise AssertionError(f"Missing {pattern!r}. Output: {self.output[-1200:]!r}")
                data = os.read(self.process.stdout.fileno(), 16384)
                if not data:
                    raise AssertionError(f"Unexpected EOF. Output: {self.output[-1200:]!r}; "
                                         f"status: {self.process.poll()!r}")
                self.pending.extend(data)
                self.output.extend(data)
                if len(self.output) > 512 * 1024:
                    raise AssertionError("Fixture output exceeded its bound")
            matched = match.group()
            del self.pending[:match.end()]
            return matched

    def frame(self, kind, payload):
        self.process.stdin.write(kind + struct.pack(">H", len(payload)) + payload)
        self.process.stdin.flush()

    def send(self, data):
        self.frame(b"I", data)

    def resize(self, columns, rows):
        self.frame(b"R", struct.pack(">HH", columns, rows))

    def close(self):
        self.process.stdin.close()
        try:
            self.process.wait(timeout=3)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait(timeout=3)
            raise
        finally:
            self.process.stdout.close()
            self.process.stderr.close()


class PtyAcceptance(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if DEVICE:
            package = subprocess.check_output(["adb", "shell", "dumpsys", "package", "com.nodehost"], text=True)
            directory = re.search(r"(?:nativeLibraryDir|legacyNativeLibraryDir)=(/[A-Za-z0-9_./=+~-]+)", package)[1]
            cls.native = directory if directory.endswith("/arm64") else directory + "/arm64"
            cls.command = ["adb", "shell", "-T", "run-as", "com.nodehost", cls.native + "/libnh_pty.so"]
            cls.shell = "/system/bin/sh"
        else:
            cls.tmp = tempfile.TemporaryDirectory()
            executable = Path(cls.tmp.name) / "nodehost-pty"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2",
                            str(ROOT / "native/terminal/pty.c"), "-o", str(executable)], check=True)
            cls.command = [str(executable)]
            cls.shell = "/bin/sh"

    @classmethod
    def tearDownClass(cls):
        if not DEVICE:
            cls.tmp.cleanup()

    def terminal(self, *args):
        terminal = Terminal(self.command + ["80", "24", *args])
        self.addCleanup(terminal.close)
        return terminal

    def test_interactive_shell(self):
        terminal = self.terminal(self.shell, "-i")
        terminal.send(b"printf 'READY_%s\\n' shell; stty size\n")
        terminal.expect(b"READY_shell\r\n")
        terminal.expect(b"24 80\r\n")
        terminal.resize(102, 32)
        terminal.send(b"stty size\n")
        terminal.expect(b"32 102\r\n")
        terminal.send(b"printf 'INPUT_%s' prompt; read answer; printf 'VALUE_%s\\n' \"$answer\"\n")
        terminal.expect(b"INPUT_prompt")
        terminal.send("é 漢 🐈\n".encode())
        terminal.expect("VALUE_é 漢 🐈\r\n".encode())
        terminal.send(b"echo 'SLEEP_'go; sleep 30\n")
        terminal.expect(b"SLEEP_go\r\n")
        time.sleep(0.15)
        started = time.monotonic()
        terminal.send(b"\x03")
        terminal.send(b"printf 'INTERRUPT_%s\\n' \"$?\"\n")
        terminal.expect(b"INTERRUPT_130\r\n", timeout=2)
        print(f"interrupt-to-shell roundtrip: {(time.monotonic()-started)*1000:.1f} ms")
        terminal.send(b"\x04")
        terminal.process.wait(timeout=3)

    def test_independent_sessions_and_exit(self):
        first = self.terminal(self.shell, "-i")
        second = self.terminal(self.shell, "-i")
        first.send(b"printf 'FIRST_%s\\n' ready; exit 19\n")
        first.expect(b"FIRST_ready\r\n")
        first.process.wait(timeout=3)
        self.assertEqual(first.process.returncode, 19)
        second.send(b"printf 'SECOND_%s\\n' alive\n")
        second.expect(b"SECOND_alive\r\n")
        self.assertNotIn(b"FIRST_ready\r\n", second.output)

    def test_close_hangs_up_owned_job(self):
        terminal = self.terminal(self.shell, "-i")
        terminal.send(b"sleep 30 & printf 'OWNED_PID_%s\\n' \"$!\"\n")
        marker = terminal.expect(re.compile(rb"OWNED_PID_[0-9]+\r+\n"))
        pid = int(marker.removeprefix(b"OWNED_PID_").strip())
        def stat():
            if DEVICE:
                return subprocess.run(
                    ["adb", "shell", "run-as", "com.nodehost", "cat", f"/proc/{pid}/stat"],
                    capture_output=True, timeout=3,
                ).stdout
            path = Path(f"/proc/{pid}/stat")
            try:
                return path.read_bytes()
            except FileNotFoundError:
                return b""
        original = stat().rsplit(b") ", 1)[-1].split()
        self.assertGreater(len(original), 19)
        terminal.process.stdin.close()
        terminal.process.wait(timeout=3)
        time_limit = time.monotonic() + 3
        while time.monotonic() < time_limit:
            current = stat().rsplit(b") ", 1)[-1].split()
            if len(current) < 20 or current[19] != original[19]:
                break
            time.sleep(0.03)
        else:
            self.fail(f"Owned child {pid} survived broker shutdown")

    def test_exec_failure(self):
        terminal = self.terminal("/nodehost-does-not-exist")
        terminal.process.wait(timeout=3)
        self.assertEqual(terminal.process.returncode, 127)
        self.assertIn(b"PTY_EXEC_FAILED", terminal.process.stderr.read(256))

    @unittest.skipUnless(DEVICE, "Uses the packaged Android Node runtime")
    def test_repl_returns_to_interactive_shell(self):
        terminal = self.terminal(self.shell, "-i")
        terminal.send(f"NODE_REPL_HISTORY='' {self.native}/libnode_exec.so\n".encode())
        terminal.expect(b"Welcome to Node.js v26.13.0", timeout=10)
        terminal.send(b"console.log('REPL_' + 'tty')\n")
        terminal.expect(b"REPL_tty\r\n")
        terminal.send(b"\x04")
        terminal.expect(b"$ ")
        terminal.send(b"printf 'SHELL_%s\\n' resumed\n")
        terminal.expect(b"SHELL_resumed\r\n")


if __name__ == "__main__":
    unittest.main()
