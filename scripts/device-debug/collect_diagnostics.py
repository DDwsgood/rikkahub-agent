#!/usr/bin/env python3
"""Collect redacted device diagnostics into an output directory.

Secrets from ~/.env (or --redact-env), additional secret files/config JSON, and all secret-named
environment variables are loaded into host memory and replaced with *** in every text artifact
before it is written. Each secret is matched as raw, URL-encoded (including lowercase percent
hex), JSON-escaped, Base64 (for long values), and case variants. Secret values are never printed
or stored.

Screenshots are binary and cannot be redacted, so capture is skipped by default; pass
--allow-screenshot only on a clean device screen without credentials.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shlex
import sys
import time
from pathlib import Path
from typing import Any, Dict, List

from _common import (
    DEFAULT_PACKAGE,
    broadcast_and_wait,
    extract_json_secrets,
    load_redaction_secrets,
    new_output_dir,
    read_secret_file_values,
    redact_json,
    redact_json_values,
    redact_text,
    require_device,
    run_adb,
    validate_package,
    write_private_bytes,
    write_private_text,
)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", help="adb device serial")
    parser.add_argument("--package", default=DEFAULT_PACKAGE)
    parser.add_argument("--output", help="output directory (default /home/ddwsgood/swarm-research/device-debug/<timestamp>)")
    parser.add_argument("--redact-env", default="~/.env", help="env file whose secret values are redacted (default ~/.env)")
    parser.add_argument("--skip-status", action="store_true", help="do not trigger debug STATUS action")
    parser.add_argument("--skip-logcat", action="store_true")
    parser.add_argument(
        "--allow-screenshot",
        action="store_true",
        help="capture screencap.png (raw binary, cannot be redacted; skipped by default)",
    )
    parser.add_argument(
        "--skip-screencap",
        action="store_true",
        help="deprecated alias; screenshots are already skipped unless --allow-screenshot is passed",
    )
    parser.add_argument("--redact-env-name", action="append", default=[], metavar="VAR",
                        help="additional environment variable name whose value is redacted")
    parser.add_argument("--redact-secret-file", action="append", default=[], metavar="PATH",
                        help="file whose contents are loaded into memory for redaction only")
    parser.add_argument("--telegram-token-file", metavar="PATH",
                        help="Telegram token file loaded into memory for redaction only")
    parser.add_argument("--config-json", metavar="PATH",
                        help="config JSON whose secret-key values are loaded into memory for redaction only")
    parser.add_argument("--logcat-lines", type=int, default=20000)
    parser.add_argument("--timeout", type=int, default=30, help="seconds to wait for STATUS report")
    return parser


def main() -> int:
    args = build_parser().parse_args()
    try:
        package = validate_package(args.package)
    except RuntimeError as exc:
        raise SystemExit(str(exc)) from exc
    require_device(args.serial)
    out_dir = Path(args.output).expanduser() if args.output else new_output_dir()
    out_dir.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(out_dir, 0o700)
    except OSError:
        pass

    env_file = Path(args.redact_env).expanduser() if args.redact_env else None
    extra_secrets: List[str] = []
    extra_source_count = 0
    for raw_path in args.redact_secret_file or []:
        try:
            values = read_secret_file_values(Path(raw_path).expanduser())
            extra_secrets.extend(values)
            extra_source_count += 1
        except RuntimeError as exc:
            print(f"Warning: {exc}; continuing with remaining redaction sources.", file=sys.stderr)
    if args.telegram_token_file:
        try:
            extra_secrets.extend(read_secret_file_values(Path(args.telegram_token_file).expanduser()))
            extra_source_count += 1
        except RuntimeError as exc:
            print(f"Warning: {exc}; continuing with remaining redaction sources.", file=sys.stderr)
    if args.config_json:
        config_path = Path(args.config_json).expanduser()
        try:
            parsed_config = json.loads(config_path.read_text(encoding="utf-8"))
            extra_secrets.extend(extract_json_secrets(parsed_config))
            extra_source_count += 1
        except (OSError, json.JSONDecodeError) as exc:
            print(f"Warning: cannot load --config-json {config_path} for redaction ({type(exc).__name__}); "
                  "continuing.", file=sys.stderr)
    secrets = load_redaction_secrets(
        env_file,
        extra_secrets=extra_secrets,
        extra_env_names=args.redact_env_name or [],
    )
    redaction_total = 0
    files_written: List[str] = []
    screenshot_captured = False

    def save_text(name: str, text: str) -> None:
        nonlocal redaction_total
        redacted, count = redact_text(text, secrets)
        redaction_total += count
        path = out_dir / name
        write_private_text(path, redacted)
        files_written.append(name)

    def save_json(name: str, obj: Any) -> None:
        nonlocal redaction_total
        # Redact object string values before serialization so URL/secret fallback redaction
        # cannot corrupt JSON syntax (e.g. escaped quotes inside query values).
        redacted_obj = redact_json(obj)
        redacted_obj, count = redact_json_values(redacted_obj, secrets)
        text = json.dumps(redacted_obj, indent=2, ensure_ascii=False)
        redaction_total += count
        path = out_dir / name
        write_private_text(path, text)
        files_written.append(name)

    # 1. Debug STATUS report (redacted by the app; redacted again host-side).
    if not args.skip_status:
        try:
            report, _ = broadcast_and_wait(args.serial, package, "STATUS", timeout=args.timeout)
            save_json("status.json", report)
        except Exception as exc:  # keep collecting other evidence
            save_text("status_error.txt", f"STATUS collection failed: {exc}\n")

    # 2. Recent logcat (filtered to text and redacted before writing).
    if not args.skip_logcat:
        proc = run_adb(
            args.serial,
            ["logcat", "-d", "-v", "threadtime", "-t", str(max(1, args.logcat_lines))],
            check=False,
            timeout=90,
        )
        log_text = (proc.stdout + proc.stderr).decode("utf-8", errors="replace")
        save_text("logcat.txt", log_text)

    # 3. Current screen (binary, NOT redacted; opt-in only, with a warning before capture).
    if args.allow_screenshot and not args.skip_screencap:
        print(
            "WARNING: capturing screencap.png (raw binary image, cannot be redacted). "
            "Ensure no credentials or private data are visible on the device screen.",
            file=sys.stderr,
        )
        proc = run_adb(args.serial, ["exec-out", "screencap", "-p"], check=False, timeout=30)
        png = proc.stdout
        if png.startswith(b"\x89PNG\r\n\x1a\n") and len(png) > 1000:
            write_private_bytes(out_dir / "screencap.png", png)
            files_written.append("screencap.png")
            screenshot_captured = True
        else:
            save_text("screencap_error.txt", "screencap failed or returned no PNG\n")

    # 4. Device properties / display / storage summary.
    props_proc = run_adb(args.serial, ["shell", "getprop"], check=False, timeout=30)
    props_all = (props_proc.stdout + props_proc.stderr).decode("utf-8", errors="replace")
    wanted_props = [
        "ro.product.manufacturer",
        "ro.product.model",
        "ro.product.device",
        "ro.product.cpu.abilist",
        "ro.build.version.release",
        "ro.build.version.sdk",
        "ro.build.type",
        "ro.build.tags",
        "ro.build.fingerprint",
        "ro.kernel.qemu",
        "ro.debuggable",
        "ro.secure",
        "ro.adb.secure",
        "sys.boot_completed",
    ]
    prop_lines = []
    for line in props_all.splitlines():
        for key in wanted_props:
            if line.startswith(f"[{key}]:") or line.startswith(f"{key}="):
                prop_lines.append(line)
                break
    device_sections = ["== selected properties ==", *prop_lines]
    for title, shell_args in [
        ("wm size", ["shell", "wm", "size"]),
        ("wm density", ["shell", "wm", "density"]),
        ("df /data", ["shell", "df", "-h", "/data"]),
        ("deviceidle whitelist", ["shell", "dumpsys", "deviceidle", "whitelist"]),
    ]:
        proc = run_adb(args.serial, shell_args, check=False, timeout=30)
        out = (proc.stdout + proc.stderr).decode("utf-8", errors="replace")
        if title == "deviceidle whitelist":
            # Keep the whole small whitelist table; it contains package names only.
            pass
        device_sections += [f"== {title} ==", out.strip()[:8000]]
    save_text("device_info.txt", "\n".join(device_sections) + "\n")

    # 5. Package/services/permission summaries (no arbitrary app data reads).
    pkg_proc = run_adb(args.serial, ["shell", "dumpsys", "package", package], check=False, timeout=45)
    pkg_out = (pkg_proc.stdout + pkg_proc.stderr).decode("utf-8", errors="replace")
    pkg_keep = re.compile(
        r"(versionName|versionCode|firstInstallTime|lastUpdateTime|codePath|granted=true|"
        r"DebugBridgeReceiver|RikkaAccessibilityService|RikkaNotificationListenerService|"
        r"User 0:|pkg=|flags=|privateFlags=)"
    )
    filtered_pkg = "\n".join(line for line in pkg_out.splitlines() if pkg_keep.search(line))
    save_text("dumpsys_package.txt", filtered_pkg[:20000] + "\n")

    svc_proc = run_adb(args.serial, ["shell", "dumpsys", "activity", "services", package], check=False, timeout=30)
    save_text(
        "dumpsys_services.txt",
        (svc_proc.stdout + svc_proc.stderr).decode("utf-8", errors="replace")[:30000],
    )

    perm_lines = []
    for key in ("enabled_accessibility_services", "enabled_notification_listeners"):
        proc = run_adb(args.serial, ["shell", "settings", "get", "secure", key], check=False, timeout=15)
        perm_lines.append(f"{key} = {(proc.stdout + proc.stderr).decode('utf-8', errors='replace').strip()}")
    for op in ("MANAGE_EXTERNAL_STORAGE", "SYSTEM_ALERT_WINDOW"):
        proc = run_adb(args.serial, ["shell", "appops", "get", package, op], check=False, timeout=15)
        perm_lines.append(f"appops {op} = {(proc.stdout + proc.stderr).decode('utf-8', errors='replace').strip()}")
    proc = run_adb(args.serial, ["shell", "pm", "list", "packages", "-u", package], check=False, timeout=15)
    perm_lines.append(f"pm list packages = {(proc.stdout + proc.stderr).decode('utf-8', errors='replace').strip()}")
    save_text("device_permissions.txt", "\n".join(perm_lines) + "\n")

    # 6. App-private data listing via run-as (debuggable build only; metadata only).
    listing_parts = []
    quoted_package = shlex.quote(package)
    run_as_cmd = (
        f"run-as {quoted_package} sh -c 'for d in . files files/debug-bridge cache databases shared_prefs; "
        f"do echo \"== $d ==\"; ls -la \"$d\" 2>&1; done'"
    )
    proc = run_adb(args.serial, ["shell", run_as_cmd], check=False, timeout=30)
    listing_parts.append("== run-as private listing ==")
    listing_parts.append((proc.stdout + proc.stderr).decode("utf-8", errors="replace").strip())
    external_bridge_path = f"/sdcard/Android/data/{package}/files/debug-bridge"
    proc = run_adb(
        args.serial,
        ["shell", f"ls -la {shlex.quote(external_bridge_path)}"],
        check=False,
        timeout=15,
    )
    listing_parts.append("== external debug-bridge listing ==")
    listing_parts.append((proc.stdout + proc.stderr).decode("utf-8", errors="replace").strip())
    save_text("app_private_listing.txt", "\n".join(listing_parts) + "\n")

    summary = (
        f"Collected at {time.strftime('%Y-%m-%d %H:%M:%S')}\n"
        f"package={package}\n"
        f"redaction_secret_values_loaded={len(secrets)}\n"
        f"redaction_extra_sources_loaded={extra_source_count}\n"
        f"redacted_occurrences={redaction_total}\n"
        f"screenshot_captured={screenshot_captured}\n"
        f"files={', '.join(files_written)}\n"
    )
    write_private_text(out_dir / "collection_summary.txt", summary)
    print(f"Diagnostics collected in {out_dir}")
    print(f"Files: {', '.join(files_written + ['collection_summary.txt'])}")
    print(f"Redacted {redaction_total} occurrence(s) using {len(secrets)} loaded secret value(s).")
    if not secrets:
        print("Warning: no redaction secrets loaded; check --redact-env/--redact-secret-file if logs may contain credentials.")
    if screenshot_captured:
        print("Warning: screencap.png is binary and cannot be redacted; verify it contains no secrets before sharing.")
    else:
        print("Screenshot skipped (pass --allow-screenshot on a clean screen to capture it).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
