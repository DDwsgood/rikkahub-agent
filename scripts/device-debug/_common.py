"""Shared helpers for the debug-only device bridge host scripts.

Standard library only. Secrets are only ever held in host memory (from ~/.env or
environment variables); nothing here prints or persists secret values.
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import shlex
import subprocess
import time
import uuid
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple
from urllib.parse import quote, quote_plus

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
    "api-key",
    "x-api-key",
    "token",
    "privatekey",
    "private_key",
    "password",
    "passwd",
    "secret",
    "client_secret",
    "accesskey",
    "access_key",
    "access_token",
    "accesstoken",
    "refresh_token",
    "refreshtoken",
    "authorization",
    "bearer",
}
PACKAGE_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)+$")
REQUEST_ID_SAFE_RE = re.compile(r"[^A-Za-z0-9._-]")


def validate_package(package: str) -> str:
    """Validate an Android applicationId before using it in paths or adb shell commands."""
    if not isinstance(package, str) or not PACKAGE_RE.match(package):
        raise RuntimeError("Invalid Android package name (expected dot-separated applicationId)")
    return package


def request_id_slug(request_id: Optional[str]) -> Optional[str]:
    """Return a filesystem-safe slug matching the Kotlin DebugBridgeSupport implementation."""
    if not request_id or not request_id.strip():
        return None
    safe = REQUEST_ID_SAFE_RE.sub("_", request_id)[:64]
    if safe == request_id and len(request_id) <= 64:
        return safe
    digest = hashlib.sha256(request_id.encode("utf-8")).hexdigest()[:12]
    return f"{safe[:48]}-{digest}"


def report_filename(action_key: str, request_id: Optional[str] = None) -> str:
    base = REPORT_FILES[action_key]
    slug = request_id_slug(request_id)
    if not slug:
        return base
    return f"{base[:-5]}-{slug}.json" if base.endswith(".json") else f"{base}-{slug}.json"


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
    return f"/sdcard/Android/data/{validate_package(package)}/files"


def device_result_path(package: str, action_key: str, request_id: Optional[str] = None) -> str:
    return f"{external_files_dir(package)}/debug-bridge/{report_filename(action_key, request_id)}"


def device_config_path(package: str) -> str:
    return f"{external_files_dir(package)}/{CONFIG_FILE_NAME}"


def internal_config_path(package: str) -> str:
    return f"/data/data/{validate_package(package)}/files/{CONFIG_FILE_NAME}"


def read_report(
    serial: Optional[str],
    package: str,
    action_key: str,
    request_id: Optional[str] = None,
) -> Optional[Dict[str, Any]]:
    package = validate_package(package)
    filenames = [report_filename(action_key, request_id), REPORT_FILES[action_key]]
    filenames = list(dict.fromkeys(filenames))
    for filename in filenames:
        external = f"{external_files_dir(package)}/debug-bridge/{filename}"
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
    package = validate_package(package)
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
        report = read_report(serial, package, action_key, request_id=request_id)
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
    package = validate_package(package)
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


def _add_secret_value(values: set, value: Any) -> None:
    if not isinstance(value, str):
        return
    if len(value) >= 4:
        values.add(value)
    stripped = value.strip()
    if stripped and stripped != value and len(stripped) >= 4:
        values.add(stripped)


def load_redaction_secrets(
    env_file: Optional[Path],
    *,
    extra_secrets: Iterable[str] = (),
    extra_env_names: Iterable[str] = (),
) -> List[str]:
    values: set = set()
    env_names = set(SECRET_ENV_NAMES) | set(extra_env_names or [])
    env_values: Dict[str, str] = {}
    if env_file and env_file.is_file():
        env_values = parse_env_file(env_file)
        for name, value in env_values.items():
            if (SECRET_ENV_NAME_RE.search(name) or name in env_names) and value and len(value) >= 4:
                _add_secret_value(values, value)
    for name in env_names:
        value = os.environ.get(name)
        if value and len(value) >= 4:
            _add_secret_value(values, value)
        elif env_values.get(name):
            _add_secret_value(values, env_values[name])
    for secret in extra_secrets or []:
        _add_secret_value(values, secret)
    return sorted(values, key=len, reverse=True)


def extract_json_secrets(value: Any) -> List[str]:
    """Collect string values under secret-looking JSON keys for in-memory redaction only."""
    found: List[str] = []

    def walk(node: Any) -> None:
        if isinstance(node, dict):
            for key, item in node.items():
                key_text = str(key)
                if (key_text.lower() in SECRET_JSON_KEYS or SECRET_ENV_NAME_RE.search(key_text)) and isinstance(item, str):
                    if item:
                        found.append(item)
                else:
                    walk(item)
        elif isinstance(node, list):
            for item in node:
                walk(item)

    walk(value)
    return found


def read_secret_file_values(path: Path) -> List[str]:
    """Read a secret-bearing file into memory without ever logging its contents."""
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError as exc:
        raise RuntimeError(f"Cannot read secret file {path}: {exc.strerror or type(exc).__name__}") from exc
    values: List[str] = []
    if text:
        if len(text) >= 4:
            values.append(text)
        stripped = text.strip()
        if stripped and stripped != text and len(stripped) >= 4:
            values.append(stripped)
        elif stripped and len(stripped) >= 4 and not values:
            values.append(stripped)
        for line in text.splitlines():
            candidate = line.strip()
            if len(candidate) >= 4:
                values.append(candidate)
    return values


def _add_secret_forms(variants: set, value: str) -> None:
    if not value:
        return
    for form in (
        value,
        quote(value, safe=""),
        quote_plus(value),
        json.dumps(value)[1:-1],
    ):
        if len(form) >= 4:
            variants.add(form)


def build_redaction_variants(secrets: Iterable[str]) -> List[str]:
    """Expand raw secrets to raw/URL-encoded/JSON-escaped/case variants, longest first."""
    variants: set = set()
    for secret in secrets:
        if not secret or len(secret) < 4:
            continue
        _add_secret_forms(variants, secret)
        # Case-fold only reasonably long, non-numeric values so short/ordinary words are
        # not over-redacted in unrelated diagnostic text.
        if len(secret) >= 8 and not secret.isdigit() and any(ch.isalpha() for ch in secret):
            for case_value in (secret.lower(), secret.upper()):
                if case_value != secret:
                    _add_secret_forms(variants, case_value)
    return sorted(variants, key=lambda item: (-len(item), item))


BEARER_RE = re.compile(r"(?i)(Bearer\s+)[A-Za-z0-9._~+/=-]{8,}")
SK_RE = re.compile(r"\bsk-[A-Za-z0-9_-]{8,}\b")


def redact_text(text: str, secrets: Iterable[str]) -> Tuple[str, int]:
    count = 0
    for variant in build_redaction_variants(secrets):
        occurrences = text.count(variant)
        if occurrences:
            count += occurrences
            text = text.replace(variant, "***")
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


def write_private_bytes(path: Path, data: bytes, mode: int = 0o600) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(str(path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
    try:
        os.fchmod(fd, mode)
        with os.fdopen(fd, "wb") as handle:
            fd = -1
            handle.write(data)
    finally:
        if fd >= 0:
            try:
                os.close(fd)
            except OSError:
                pass


def write_private_text(path: Path, text: str) -> None:
    write_private_bytes(path, text.encode("utf-8"))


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
