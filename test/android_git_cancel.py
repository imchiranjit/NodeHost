#!/usr/bin/env python3
"""Run the Git device suite with a disposable TCP peer that holds a TLS handshake."""
import argparse
import socketserver
import subprocess
import threading


class HoldTls(socketserver.BaseRequestHandler):
    def handle(self):
        self.request.settimeout(50)
        try:
            while self.request.recv(4096):
                pass
        except TimeoutError:
            pass


class TestServer(socketserver.ThreadingTCPServer):
    daemon_threads = True


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--public", action="store_true", help="Also exercise anonymous GitHub HTTPS")
    parser.add_argument("--clone-only", action="store_true", help="Check interrupted clone staging cleanup")
    args = parser.parse_args()
    suite = "git-cancel-clone" if args.clone_only else "git"
    with TestServer(("127.0.0.1", 0), HoldTls) as server:
        port = server.server_address[1]
        address = f"tcp:{port}"
        subprocess.run(["adb", "reverse", address, address], check=True)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            command = ["adb", "shell", "am", "instrument", "-w", "-r", "-e", "suite", suite,
                       "-e", "cancelUrl", f"https://127.0.0.1:{port}/fixture.git"]
            if args.public:
                command += ["-e", "network", "public"]
            command += ["com.nodehost.test/com.nodehost.TunnelSmoke"]
            result = subprocess.run(command, capture_output=True, text=True, timeout=360, check=True)
            print(result.stdout, end="")
            if "INSTRUMENTATION_RESULT: result=PASS" not in result.stdout:
                raise SystemExit("Git device suite did not report PASS")
        finally:
            subprocess.run(["adb", "reverse", "--remove", address], check=True)
            server.shutdown()
