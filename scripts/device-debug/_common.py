"""Shared helpers for the debug-only device bridge host scripts.

Standard library only. Secrets are only ever held in host memory (from ~/.env or
environment variables); nothing here prints or persists secret values.
"""
from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import shlex
import stat
import subprocess
import tempfile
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
SECRET_ENV_NAME_RE = re.compile(
    r"(KEY|TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL|AUTHORIZATION)",
    re.IGNORECASE,
)
NON_SECRET_VALUES = {
    "true",
    "false",
    "yes",
    "no",
    "on",
    "off",
    "none",
    "auto",
    "null",
    "debug",
    "info",
    "warn",
    "warning",
    "error",
    "trace",
    "utf-8",
    "1",
    "0",
}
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


def _parse_env_value(raw: str) -> str:
    """Parse one env value: quoted strings may be followed by a trailing # comment."""
    raw = raw.strip()
    if not raw:
        return ""
    if raw[0] in ("'", '"'):
        quote_char = raw[0]
        chars: List[str] = []
        i = 1
        escaped = False
        closed = False
        while i < len(raw):
            ch = raw[i]
            if quote_char == '"' and escaped:
                if ch == "n":
                    chars.append("\n")
                elif ch == "r":
                    chars.append("\r")
                elif ch == '"':
                    chars.append('"')
                elif ch == "\\":
                    chars.append("\\")
                else:
                    chars.append("\\")
                    chars.append(ch)
                escaped = False
            elif quote_char == '"' and ch == "\\":
                escaped = True
            elif ch == quote_char:
                closed = True
                i += 1
                break
            else:
                chars.append(ch)
            i += 1
        if closed:
            # Anything after the closing quote should be whitespace and/or a # comment.
            return "".join(chars)
        # Unterminated quote: return the parsed literal characters instead of dropping them or
        # keeping the opening quote, preserving unknown escapes and a trailing backslash.
        if quote_char == '"' and escaped:
            chars.append("\\")
        return "".join(chars)
    return re.split(r"\s+#", raw, maxsplit=1)[0].strip()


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
        result[name] = _parse_env_value(raw)
    return result


def load_env_value(name: str, env_file: Optional[Path]) -> Optional[str]:
    if env_file and env_file.is_file():
        env = parse_env_file(env_file)
        if name in env and env[name]:
            return env[name]
    value = os.environ.get(name)
    return value if value else None


def _valid_secret(value: Any) -> bool:
    if not isinstance(value, str) or not value:
        return False
    if value.lower() in NON_SECRET_VALUES:
        return False
    if len(value) >= 4:
        return True
    # Short values are still redacted when they contain a letter (e.g. an abbreviated
    # credential/password), while avoiding single/double-character over-redaction.
    return len(value) >= 3 and any(ch.isalpha() for ch in value)


def _add_secret_value(values: set, value: Any) -> None:
    if not isinstance(value, str):
        return
    for candidate in (value, value.strip()):
        if candidate and _valid_secret(candidate):
            values.add(candidate)


def load_redaction_secrets(
    env_file: Optional[Path],
    *,
    extra_secrets: Iterable[str] = (),
    extra_env_names: Iterable[str] = (),
) -> List[str]:
    values: set = set()
    env_names = set(SECRET_ENV_NAMES) | set(extra_env_names or [])
    if env_file and env_file.is_file():
        for name, value in parse_env_file(env_file).items():
            if SECRET_ENV_NAME_RE.search(name) or name in env_names:
                _add_secret_value(values, value)
    # Default to every environment variable with a secret-looking name (e.g. OPENAI_API_KEY,
    # ANTHROPIC_API_KEY, GITHUB_TOKEN), while retaining explicit names for compatibility.
    for name, value in os.environ.items():
        if name in env_names or SECRET_ENV_NAME_RE.search(name):
            _add_secret_value(values, value)
    for secret in extra_secrets or []:
        _add_secret_value(values, secret)
    return sorted(values, key=len, reverse=True)


def _is_secret_json_key(key: Any) -> bool:
    key_text = str(key)
    return key_text.lower() in SECRET_JSON_KEYS or SECRET_ENV_NAME_RE.search(key_text) is not None


def extract_json_secrets(value: Any) -> List[str]:
    """Collect string values under secret-looking JSON keys for in-memory redaction only."""
    found: List[str] = []

    def walk(node: Any) -> None:
        if isinstance(node, dict):
            for key, item in node.items():
                if _is_secret_json_key(key) and isinstance(item, str):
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

    def add(candidate: str) -> None:
        if _valid_secret(candidate):
            values.append(candidate)
        stripped_candidate = candidate.strip()
        if stripped_candidate and stripped_candidate != candidate and _valid_secret(stripped_candidate):
            values.append(stripped_candidate)

    if text:
        add(text)
        for line in text.splitlines():
            add(line)
    return list(dict.fromkeys(values))


def _lower_percent_hex(encoded: str) -> str:
    return re.sub(r"%[0-9A-Fa-f]{2}", lambda match: match.group(0).lower(), encoded)


def _upper_unicode_hex(escaped: str) -> str:
    return re.sub(
        r"\\u[0-9a-f]{4}",
        lambda match: "\\u" + match.group(0)[2:].upper(),
        escaped,
    )


def _add_secret_forms(variants: set, value: str) -> None:
    if not value:
        return
    forms = {value}
    for encoded in (quote(value, safe=""), quote_plus(value)):
        forms.add(encoded)
        forms.add(_lower_percent_hex(encoded))
    for escaped in (
        json.dumps(value, ensure_ascii=True)[1:-1],
        json.dumps(value, ensure_ascii=False)[1:-1],
        json.dumps(value, ensure_ascii=True)[1:-1].replace("/", "\\/"),
    ):
        forms.add(escaped)
        forms.add(_upper_unicode_hex(escaped))
    if len(value) >= 12:
        raw_bytes = value.encode("utf-8")
        b64 = base64.b64encode(raw_bytes).decode("ascii")
        urlsafe_b64 = base64.urlsafe_b64encode(raw_bytes).decode("ascii")
        for encoded_b64 in (b64, urlsafe_b64):
            forms.add(encoded_b64)
            unpadded = encoded_b64.rstrip("=")
            if len(unpadded) >= 8:
                forms.add(unpadded)
    for form in forms:
        if form and len(form) >= 3:
            variants.add(form)


def build_redaction_variants(secrets: Iterable[str]) -> List[str]:
    """Expand raw secrets to raw/URL-encoded/JSON-escaped/case/Base64 variants, longest first."""
    variants: set = set()
    for secret in secrets:
        if not _valid_secret(secret):
            continue
        _add_secret_forms(variants, secret)
        # Case-fold any accepted length >= 4 letter-containing secret (including short ones),
        # avoiding only length 3 short secrets where case matching would be too aggressive.
        if len(secret) >= 4 and any(ch.isalpha() for ch in secret):
            for case_value in (secret.lower(), secret.upper()):
                if case_value != secret:
                    _add_secret_forms(variants, case_value)
    return sorted(variants, key=lambda item: (-len(item), item))


BEARER_RE = re.compile(r"(?i)(Bearer\s+)[A-Za-z0-9._~+/=-]{8,}")
SK_RE = re.compile(r"\bsk-[A-Za-z0-9_-]{8,}\b")
# Matches scheme URLs (with normal or JSON-escaped slashes), protocol-relative URLs, and
# greedily consumes userinfo up to the last unencoded "@" before path/query/fragment.
URL_USERINFO_RE = re.compile(
    r"(?i)((?<![A-Za-z0-9])(?:(?:[a-z][a-z0-9+.-]*:)?(?:\\?/){2}))([^/?#\s]+@)"
)
# Query value stops before &/#/whitespace and the closing JSON quote so redacting even
# serialized JSON keeps it valid while still consuming punctuation inside the value.
URL_QUERY_SECRET_RE = re.compile(
    r"(?i)([?&](?:[A-Za-z0-9_.-]*(?:key|token|secret|password|passwd|auth|credential)"
    r"[A-Za-z0-9_.-]*)=)([^&#\s\"]+)"
)


def redact_text(text: str, secrets: Iterable[str]) -> Tuple[str, int]:
    count = 0
    for variant in build_redaction_variants(secrets):
        occurrences = text.count(variant)
        if occurrences:
            count += occurrences
            text = text.replace(variant, "***")
    text, n1 = BEARER_RE.subn(r"\1***", text)
    text, n2 = SK_RE.subn("sk-***", text)
    text, n3 = URL_USERINFO_RE.subn(r"\1***@", text)
    text, n4 = URL_QUERY_SECRET_RE.subn(r"\1***", text)
    return text, count + n1 + n2 + n3 + n4


def redact_json_values(value: Any, secrets: Iterable[str]) -> Tuple[Any, int]:
    """Recursively redact every string key/value before JSON serialization (keeps JSON valid)."""
    count = 0

    def walk(node: Any) -> Any:
        nonlocal count
        if isinstance(node, str):
            redacted, n = redact_text(node, secrets)
            count += n
            return redacted
        if isinstance(node, dict):
            result = {}
            for key, item in node.items():
                if isinstance(key, str):
                    redacted_key, n = redact_text(key, secrets)
                    count += n
                    result[redacted_key] = walk(item)
                else:
                    result[key] = walk(item)
            return result
        if isinstance(node, list):
            return [walk(item) for item in node]
        return node

    return walk(value), count


def redact_json_document(value: Any, secrets: Iterable[str], *, indent: int = 2) -> Tuple[str, int]:
    """Mask secret-key fields and redact keys/values, returning valid serialized JSON."""
    redacted_obj = redact_json(value)
    redacted_obj, count = redact_json_values(redacted_obj, secrets)
    return json.dumps(redacted_obj, indent=indent, ensure_ascii=False), count


def redact_json_text(value: Any, secrets: Iterable[str], *, indent: int = 2) -> Tuple[str, int]:
    """Return valid JSON with string keys/values redacted (never applies regexes to JSON syntax)."""
    sanitized, count = redact_json_values(value, secrets)
    return json.dumps(sanitized, indent=indent, ensure_ascii=False), count


def redact_json(value: Any) -> Any:
    if isinstance(value, dict):
        result = {}
        for key, item in value.items():
            if _is_secret_json_key(key):
                if isinstance(item, bool):
                    # Presence flags such as hasApiKey/tokenSet are not secret values.
                    result[key] = item
                elif isinstance(item, str) and item:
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


def _ensure_private_parent(path: Path) -> None:
    """Create parent directories while refusing any existing symlink component."""
    parent = path.parent
    if parent.anchor:
        current = Path(parent.anchor)
        parts = parent.parts[1:]
    else:
        current = Path(".")
        parts = parent.parts
    for part in parts:
        current = current / part
        if current.is_symlink():
            raise OSError(f"Refusing symbolic link in output directory path: {current}")
        if current.exists():
            if not current.is_dir():
                raise OSError(f"Output parent is not a directory: {current}")
        else:
            current.mkdir(mode=0o700)
            try:
                os.chmod(current, 0o700)
            except OSError:
                pass


def write_private_bytes(path: Path, data: bytes, mode: int = 0o600) -> None:
    """Atomically write a private file via a same-directory temp file + os.replace.

    Parent symlinks and symlink targets are refused; the temp file is created with O_EXCL,
    fchmod'ed to [mode], fsynced, and renamed atomically so an existing target is never left
    truncated if writing fails.
    """
    path = Path(os.path.abspath(str(path)))
    _ensure_private_parent(path)
    try:
        existing = os.lstat(str(path))
    except FileNotFoundError:
        existing = None
    if existing is not None and stat.S_ISLNK(existing.st_mode):
        raise OSError(f"Refusing symbolic link target: {path}")
    fd = -1
    tmp_path: Optional[Path] = None
    try:
        fd, tmp_name = tempfile.mkstemp(
            prefix=f".{path.name}.",
            suffix=".tmp",
            dir=str(path.parent),
        )
        tmp_path = Path(tmp_name)
        os.fchmod(fd, mode)
        with os.fdopen(fd, "wb") as handle:
            fd = -1
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        try:
            current = os.lstat(str(path))
        except FileNotFoundError:
            current = None
        if current is not None and stat.S_ISLNK(current.st_mode):
            raise OSError(f"Refusing symbolic link target: {path}")
        os.replace(str(tmp_path), str(path))
        tmp_path = None
    finally:
        if fd >= 0:
            try:
                os.close(fd)
            except OSError:
                pass
        if tmp_path is not None:
            try:
                os.unlink(str(tmp_path))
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
