"""Run with USB ADB after installing the debug APK and its instrumentation APK."""
import argparse
import json
import re
import subprocess
import tempfile
import time

PACKAGE = "com.nodehost"
STATE = "cache/tunnel-smoke-"
QUICK_URL = re.compile(r"https://[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.trycloudflare\.com")


def adb(*args, check=True):
    return subprocess.run(["adb", *args], check=check, capture_output=True, text=True)


def shell(*args):
    return adb("shell", *args).stdout.strip()


def state(name):
    result = adb("shell", "run-as", PACKAGE, "cat", STATE + name, check=False)
    return json.loads(result.stdout) if result.returncode == 0 else None


def ack(name):
    shell("run-as", PACKAGE, "touch", STATE + name + "-ack")


def wait_for(process, stage, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        found = state(stage)
        if found is not None:
            return found
        if process.poll() is not None:
            break
        time.sleep(1)
    raise RuntimeError(f"Did not reach {stage}")


def verify(urls, closed=False):
    for name, port in (("basic", 19300), ("express", 19302)):
        url = urls[name + "Url"]
        assert QUICK_URL.fullmatch(url), "Unexpected fixture endpoint"
        # A registered connector and fresh Quick Tunnel URL can precede workstation
        # DNS visibility. Use elapsed time so fast lookup failures get a full retry window.
        deadline = time.monotonic() + (35 if closed else 55)
        while time.monotonic() < deadline:
            response = subprocess.run(
                ["curl", "--silent", "--show-error", "--max-time", "6", "--write-out", "\n%{http_code}", url],
                capture_output=True, text=True,
            )
            body, _, status = response.stdout.rpartition("\n")
            if response.returncode == 0:
                if closed and status in ("404", "502", "503", "530"):
                    print(f"External HTTPS closed for {name} (HTTP {status})", flush=True)
                    break
                if not closed and status == "200":
                    result = json.loads(body)
                    assert result["ok"] is True and result["port"] == port, result
                    assert result["pid"] == urls[name + "Pid"], result
                    print(f"External HTTPS matched {name} on port {port}", flush=True)
                    break
            time.sleep(2)
        else:
            raise AssertionError(
                f"{name} {'closure' if closed else 'response'} did not verify "
                f"(HTTP {status}, curl exit {response.returncode})"
            )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--authorize-fixtures", action="store_true", required=True)
    parser.add_argument("--network-cycle", action="store_true", help="Temporarily turn off phone Wi-Fi and mobile data over USB ADB")
    parser.add_argument("--check-monitoring", action="store_true", help="Verify connector metrics and origin-only public routing")
    args = parser.parse_args()
    if args.network_cycle:
        assert shell("settings", "get", "global", "airplane_mode_on") == "0"
        wifi = shell("settings", "get", "global", "wifi_on")
        mobile = shell("settings", "get", "global", "mobile_data")
        assert wifi in ("0", "1") and mobile in ("0", "1"), (wifi, mobile)
        assert wifi == "1" or mobile == "1"

    shell("run-as", PACKAGE, "sh", "-c", "'rm -f cache/tunnel-smoke-*'")
    command = ["adb", "shell", "am", "instrument", "-w", "-r", "-e", "public", "authorized-fixtures"]
    if args.network_cycle:
        command += ["-e", "network", "authorized"]
    if args.check_monitoring:
        command += ["-e", "monitoring", "verified"]
    command += ["com.nodehost.test/com.nodehost.TunnelSmoke"]
    with tempfile.TemporaryFile(mode="w+") as output, subprocess.Popen(
        command, stdout=output, stderr=subprocess.STDOUT, text=True
    ) as device_test:
        try:
            public = wait_for(device_test, "public", 240)
            verify(public)
            if args.check_monitoring:
                measured = wait_for(device_test, "connector_metrics_measured", 10)
                assert len(measured) == 2 and all(count > 0 for count in measured.values()), measured
                print(f"Loopback connector metrics: {list(measured.values())} registered connections", flush=True)
                for name in ("basic", "express"):
                    response = subprocess.check_output([
                        "curl", "--silent", "--show-error", "--max-time", "10", "--write-out", "\n%{http_code}",
                        public[name + "Url"] + "/metrics",
                    ], text=True)
                    body, _, code = response.rpartition("\n")
                    if name == "basic":
                        origin = json.loads(body)
                        assert code == "200" and origin["pid"] == public[name + "Pid"] and origin["ok"] is True
                    else:
                        assert code == "404" and "Cannot GET /metrics" in body, code
                print("Public /metrics requests resolved to the fixture origins", flush=True)
            ack("public")
            if args.network_cycle:
                wait_for(device_test, "ready_for_network_loss", 10)
                try:
                    shell("svc", "wifi", "disable")
                    shell("svc", "data", "disable")
                    wait_for(device_test, "network_loss_observed", 60)
                finally:
                    if mobile == "1":
                        shell("svc", "data", "enable")
                    if wifi == "1":
                        shell("svc", "wifi", "enable")
                wait_for(device_test, "network_recovery_observed", 75)
                print("Device network loss and recovery observed", flush=True)
            verify(wait_for(device_test, "restarted", 85))
            ack("restarted")
            verify(wait_for(device_test, "closed", 35), closed=True)
            ack("closed")
            device_test.wait(timeout=30)
        finally:
            if device_test.poll() is None:
                # Cancel in-progress validation and let instrumentation stop its own fixtures.
                shell("run-as", PACKAGE, "touch", STATE + "abort")
                try:
                    device_test.wait(timeout=90)
                except subprocess.TimeoutExpired:
                    device_test.terminate()
                    device_test.wait(timeout=10)
                    shell("am", "force-stop", PACKAGE)
            output.seek(0)
            report = output.read()
            print(report, end="")
        assert "INSTRUMENTATION_RESULT: result=PASS" in report


if __name__ == "__main__":
    main()
