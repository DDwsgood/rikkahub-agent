"""Run against one disposable emulator or a dedicated, clean physical test phone."""
import base64
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys

APP = "excp.rikkahub.bot.debug"
TEST = APP + ".test"
CLASS = "me.rerere.rikkahub.bot.DeviceSmokeTest"
RUNNER = TEST + "/androidx.test.runner.AndroidJUnitRunner"


def adb(*args):
    return subprocess.check_output(["adb", *args], timeout=120)


def live_test(config):
    # No keys in process arguments, files, instrumentation results, or screenshots.
    nonce = secrets.token_hex(24)
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        server.settimeout(45)
        port = int(adb("reverse", "tcp:0", f"tcp:{server.getsockname()[1]}"))
        try:
            with subprocess.Popen([
                "adb", "shell", "am", "instrument", "-w", "-e", "class", CLASS + "#liveModelAndSearch",
                "-e", "smokePort", str(port), "-e", "smokeNonce", nonce, RUNNER,
            ], stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as process:
                try:
                    client, _ = server.accept()
                    with client:
                        client.settimeout(10)
                        if client.makefile("rb").readline(64) != (nonce + "\n").encode():
                            raise RuntimeError("Unexpected smoke client")
                        client.sendall(config + b"\n")
                    result, _ = process.communicate(timeout=175)
                finally:
                    if process.poll() is None:
                        process.kill()
            if process.returncode or b"OK (1 test)" not in result:
                status = re.search(rb"Smoke result: model=(true|false) search=(true|false)", result)
                raise RuntimeError(status[0].decode() if status else "Live instrumentation failed")
            print("Live Android provider request and web search passed")
        finally:
            adb("reverse", "--remove", f"tcp:{port}")


def main():
    config = base64.b64decode(os.environ.pop("BOT_LIVE_SMOKE_B64", ""), validate=True)
    physical = sys.argv[1] == "physical"
    if not physical and not config:
        raise RuntimeError("Live emulator run requires configuration")
    emulator = adb("shell", "getprop", "ro.kernel.qemu").strip() == b"1"
    if physical == emulator:
        raise RuntimeError("Wrong device type")
    installed = set(adb("shell", "pm", "list", "packages", "-u").decode().splitlines())
    if any("package:" + package in installed for package in (APP, TEST)):
        raise RuntimeError("Refusing to overwrite existing app or test data")
    added = []
    try:
        for package, apk in [(APP, "app-universal-debug.apk"), (TEST, "app-debug-androidTest.apk")]:
            if b"Success" not in adb("install", "-t", "smoke-apks/" + apk):
                raise RuntimeError("Install failed")
            added.append(package)
        result = adb("shell", "am", "instrument", "-w", "-e", "class", CLASS + "#launchAndCaptureAppWindow", RUNNER)
        if b"OK (1 test)" not in result:
            raise RuntimeError("Android app launch test failed")
        png = adb("exec-out", "run-as", APP, "cat", "cache/launch.png")
        if not png.startswith(b"\x89PNG\r\n\x1a\n") or len(png) < 4000:
            raise RuntimeError("Missing app screenshot")
        Path("launch.png").write_bytes(png)
        if config:
            live_test(config)
    finally:
        for package in reversed(added):
            subprocess.run(["adb", "uninstall", package], timeout=60, check=False)


if __name__ == "__main__":
    main()
