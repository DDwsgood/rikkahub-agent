"""Shared helpers for the debug-only device bridge host scripts.

Standard library only. Secrets are only ever held in host memory (from ~/.env or
environment variables); nothing here prints or persists secret values.
"""
from __future__ import annotations

import json
import os
import re
import shlex
import subprocess
import time
import uuid
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

DEFAULT_PACKAGE = "excp.rikkahub.bot.debug"
RECEIVER_CLASS = "me.rerere.rikkahub.debug.DebugBridgeReceiver"
ACTIONS = {
    "PING": "me.rerere.rikkahub.debug.action.PING",
    "IMPORT_CONFIG": "me.rerere.rikkahub.debug.action.IMPORT_CONFIG",
    "STATUS": "me.rerere.rikkahub.debug.action.STATUS",
    "SHELL_PROBE": "me.rerere.rikkahub.debug.action.SHELL_PROBE",
    "MODEL_SEARCH_SMOKE": "me.rerere.rikkahub.debug.action.MODEL_SEARCH_SMOKE",
}
REPORT_FILES = {
    "PING": "result-ping.json",
    "IMPORT_CONFIG": "result-import-config.json",
    "STATUS": "result-status.json",
    "SHELL_PROBE": "result-shell-probe.json",
    "MODEL_SEARCH_SMOKE": "result-model-search-smoke.json",
}
CONFIG_FILE_NAME = "rikkahub-debug-config.json"
DEFAULT_OUTPUT_ROOT = Path("/home/ddwsgood/swarm-research/device-debug")
SECRET_ENV_NAMES = (
    "OLLAMA_CLOUD_API_KEY",
    "EXA_API_KEY",
    "COMMAND_CODE_API_KEY",
    "TELEGRAM_BOT_TOKEN",
)
SECRET_ENV_NAME_RE = re.compile(r"(KEY|TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL)", re.IGNORECASE)
SECRET_JSON_KEYS = {
    "apikey",
    "api_key",
    "token",
    "privatekey",
    "private_key",
    "password",
    "passwd",
    "secret",
    "accesskey",
    "access_key",
}


def repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def adb_prefix(serial: Optional[str] = None) -> List[str]:
    prefix = ["adb"]
    if serial:
        prefix += ["-s", serial]
    return prefix


def run_adb(
    serial: Optional[str],
    args: Sequence[str],
    *,
    check: bool = True,
    timeout: int = 60,
    input_bytes: Optional[bytes] = None,
) -> subprocess.CompletedProcess:
    cmd = adb_prefix(serial) + list(args)
    try:
        proc = subprocess.run(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            input=input_bytes,
            timeout=timeout,
            check=False,
        )
    except FileNotFoundError as exc:
        raise RuntimeError("adb was not found in PATH") from exc
    except subprocess.TimeoutExpired as exc:
        raise RuntimeError(f"adb timed out after {timeout}s") from exc
    if check and proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"adb command failed (exit {proc.returncode}): {err[:300]}")
    return proc


def require_device(serial: Optional[str] = None) -> None:
    proc = run_adb(serial, ["get-state"], check=False, timeout=15)
    state = proc.stdout.decode("utf-8", errors="replace").strip()
    if proc.returncode != 0 or state != "device":
        raise RuntimeError(
            f"No adb device in 'device' state (got {state or 'none'}); check `adb devices` and authorization."
        )


def find_debug_apk(root: Optional[Path] = None) -> Path:
    root = root or repo_root()
    debug_dir = root / "app" / "build" / "outputs" / "apk" / "debug"
    if not debug_dir.is_dir():
        raise RuntimeError(
            f"No debug APK directory at {debug_dir}; build with `./gradlew :app:assembleDebug`."
        )
    candidates = [
        p
        for p in sorted(debug_dir.glob("*.apk"))
        if p.is_file() and "androidTest" not in p.name
    ]
    if not candidates:
        raise RuntimeError(f"No debug APK found under {debug_dir}")
    universal = [p for p in candidates if "universal" in p.name]
    return (universal or candidates)[0]


def external_files_dir(package: str) -> str:
    return f"/sdcard/Android/data/{package}/files"


def device_result_path(package: str, action_key: str) -> str:
    return f"{external_files_dir(package)}/debug-bridge/{REPORT_FILES[action_key]}"


def device_config_path(package: str) -> str:
    return f"{external_files_dir(package)}/{CONFIG_FILE_NAME}"


def internal_config_path(package: str) -> str:
    return f"/data/data/{package}/files/{CONFIG_FILE_NAME}"


def read_report(serial: Optional[str], package: str, action_key: str) -> Optional[Dict[str, Any]]:
    filename = REPORT_FILES[action_key]
    external = device_result_path(package, action_key)
    attempts = [
        ["exec-out", "cat", external],
        ["exec-out", "run-as", package, "cat", f"files/debug-bridge/{filename}"],
        ["exec-out", "run-as", package, "cat", external],
    ]
    for args in attempts:
        proc = run_adb(serial, args, check=False, timeout=15)
        if proc.returncode != 0 or not proc.stdout:
            continue
        try:
            obj = json.loads(proc.stdout.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            continue
        if isinstance(obj, dict):
            return obj
    return None


def broadcast_and_wait(
    serial: Optional[str],
    package: str,
    action_key: str,
    *,
    extras: Optional[Sequence[Sequence[str]]] = None,
    request_id: Optional[str] = None,
    timeout: int = 30,
) -> Tuple[Dict[str, Any], str]:
    action = ACTIONS[action_key]
    request_id = request_id or uuid.uuid4().hex
    component = f"{package}/{RECEIVER_CLASS}"
    parts = [
        "am",
        "broadcast",
        "-n",
        component,
        "-a",
        action,
        "--es",
        "requestId",
        request_id,
    ]
    for extra in extras or []:
        parts.extend(extra)
    remote_cmd = " ".join(shlex.quote(part) for part in parts)
    proc = run_adb(serial, ["shell", remote_cmd], check=False, timeout=30)
    combined = (proc.stdout + proc.stderr).decode("utf-8", errors="replace")
    if "Permission Denial" in combined or "SecurityException" in combined:
        raise RuntimeError(
            "Broadcast rejected by Android (check receiver is the debug build and caller is adb shell): "
            + combined.strip()[:300]
        )
    if proc.returncode != 0:
        raise RuntimeError(f"am broadcast failed (exit {proc.returncode}): {combined.strip()[:300]}")

    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        report = read_report(serial, package, action_key)
        if (
            report is not None
            and report.get("requestId") == request_id
            and "finishedAtMs" in report
        ):
            return report, request_id
        time.sleep(0.4)
    raise RuntimeError(
        f"Timed out after {timeout}s waiting for {action_key} report (requestId={request_id}). "
        f"Try: adb logcat -d -s DebugBridge"
    )


def remove_device_file(
    serial: Optional[str],
    package: str,
    path: str,
    *,
    internal_relative: Optional[str] = None,
) -> None:
    run_adb(serial, ["shell", "rm", "-f", shlex.quote(path)], check=False, timeout=15)
    if internal_relative:
        run_adb(
            serial,
            ["shell", f"run-as {shlex.quote(package)} rm -f {shlex.quote(internal_relative)}"],
            check=False,
            timeout=15,
        )


ENV_LINE_RE = re.compile(r"^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)\s*$")


def parse_env_file(path: Path) -> Dict[str, str]:
    result: Dict[str, str] = {}
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return result
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        match = ENV_LINE_RE.match(line)
        if not match:
            continue
        name, raw = match.group(1), match.group(2).strip()
        if len(raw) >= 2 and raw[0] == raw[-1] and raw[0] in ("'", '"'):
            value = raw[1:-1]
            if raw[0] == '"':
                value = (
                    value.replace("\\n", "\n")
                    .replace("\\r", "\r")
                    .replace('\\"', '"')
                    .replace("\\\\", "\\")
                )
        else:
            value = re.split(r"\s+#", raw, maxsplit=1)[0].strip()
        result[name] = value
    return result


def load_env_value(name: str, env_file: Optional[Path]) -> Optional[str]:
    if env_file and env_file.is_file():
        env = parse_env_file(env_file)
        if name in env and env[name]:
            return env[name]
    value = os.environ.get(name)
    return value if value else None


def load_redaction_secrets(env_file: Optional[Path]) -> List[str]:
    values = set()
    if env_file and env_file.is_file():
        for name, value in parse_env_file(env_file).items():
            if SECRET_ENV_NAME_RE.search(name) and value and len(value) >= 4:
                values.add(value)
    for name in SECRET_ENV_NAMES:
        value = os.environ.get(name)
        if value and len(value) >= 4:
            values.add(value)
    return sorted(values, key=len, reverse=True)


BEARER_RE = re.compile(r"(?i)(Bearer\s+)[A-Za-z0-9._~+/=-]{8,}")
SK_RE = re.compile(r"\bsk-[A-Za-z0-9_-]{8,}\b")


def redact_text(text: str, secrets: Iterable[str]) -> Tuple[str, int]:
    count = 0
    for secret in secrets:
        if not secret:
            continue
        occurrences = text.count(secret)
        if occurrences:
            count += occurrences
            text = text.replace(secret, "***")
    text, n1 = BEARER_RE.subn(r"\1***", text)
    text, n2 = SK_RE.subn("sk-***", text)
    return text, count + n1 + n2


def redact_json(value: Any) -> Any:
    if isinstance(value, dict):
        result = {}
        for key, item in value.items():
            if str(key).lower() in SECRET_JSON_KEYS:
                if isinstance(item, str) and item:
                    result[key] = "<set>"
                elif item in (None, ""):
                    result[key] = "<empty>"
                else:
                    result[key] = "<redacted>"
            else:
                result[key] = redact_json(item)
        return result
    if isinstance(value, list):
        return [redact_json(item) for item in value]
    return value


def write_private_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


def new_output_dir(prefix: str = "") -> Path:
    stamp = time.strftime("%Y%m%d-%H%M%S")
    base = DEFAULT_OUTPUT_ROOT / (f"{prefix}{stamp}" if prefix else stamp)
    candidate = base
    suffix = 1
    while candidate.exists():
        candidate = Path(f"{base}-{suffix}")
        suffix += 1
    candidate.mkdir(parents=True, exist_ok=False)
    try:
        os.chmod(DEFAULT_OUTPUT_ROOT, 0o700)
        os.chmod(candidate, 0o700)
    except OSError:
        pass
    return candidate
