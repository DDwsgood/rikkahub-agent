#!/usr/bin/env python3
"""Generate a debug-only RikkaHub device config, push it, and trigger IMPORT_CONFIG.

Secrets are read from ~/.env (or --env-file) into host memory only. They are written to a
0600 temporary JSON file that is pushed to the device, imported by the debug receiver, and
deleted from both host and device. Key values are never printed.
"""
from __future__ import annotations

import argparse
import json
import os
import shlex
import sys
import tempfile
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional

from _common import (
    CONFIG_FILE_NAME,
    DEFAULT_PACKAGE,
    device_config_path,
    external_files_dir,
    internal_config_path,
    load_env_value,
    redact_json,
    remove_device_file,
    require_device,
    run_adb,
    broadcast_and_wait,
)

ALL_PACKS = ["workspace", "browser_interact", "phone_daily", "screen_auto", "privacy_external"]
DEFAULT_PACKS = ",".join(ALL_PACKS)
UUID_NAMESPACE = uuid.UUID("4a1f64b8-3d7e-4e2c-9a4e-3f8c1b6d5e21")


def stable_uuid(name: str) -> str:
    return str(uuid.uuid5(UUID_NAMESPACE, name))


def parse_packs(raw: str) -> List[str]:
    value = raw.strip()
    if not value or value.lower() == "none":
        return []
    if value.lower() == "all":
        return list(ALL_PACKS)
    packs = [part.strip().lower() for part in value.split(",") if part.strip()]
    unknown = [pack for pack in packs if pack not in ALL_PACKS]
    if unknown:
        raise SystemExit(
            f"Unknown capability pack(s): {', '.join(unknown)}. Allowed: {', '.join(ALL_PACKS)}"
        )
    return list(dict.fromkeys(packs))


def load_required_secret(env_file: Path, name: str) -> str:
    value = load_env_value(name, env_file)
    if not value:
        raise SystemExit(f"Missing required value for {name} in {env_file} or environment (value not printed).")
    return value.strip()


def build_config(args: argparse.Namespace, env_file: Path) -> Dict[str, Any]:
    if args.config_json:
        path = Path(args.config_json).expanduser()
        try:
            config = json.loads(path.read_text(encoding="utf-8"))
        except OSError as exc:
            raise SystemExit(f"Cannot read --config-json {path}: {exc}") from exc
        except json.JSONDecodeError as exc:
            raise SystemExit(f"--config-json is not valid JSON: {exc}") from exc
        if not isinstance(config, dict):
            raise SystemExit("--config-json root must be a JSON object")
        return config

    models = [m.strip() for m in (args.model or ["gemma4:31b"]) if m.strip()]
    if not models:
        raise SystemExit("At least one --model is required")
    model_key = load_required_secret(env_file, args.model_key_env)

    abilities = [a.strip().lower() for a in args.abilities.split(",") if a.strip()]
    if not abilities or any(a not in ("tool", "reasoning") for a in abilities):
        raise SystemExit("--abilities must be a comma list of: tool,reasoning")

    provider_id = stable_uuid(f"provider/{args.provider_name}/{args.base_url}")
    provider_models = [
        {
            "id": stable_uuid(f"model/{args.provider_name}/{model_id}"),
            "modelId": model_id,
            "displayName": model_id,
            "type": "chat",
            "abilities": abilities,
        }
        for model_id in models
    ]

    config: Dict[str, Any] = {
        "version": 1,
        "providers": [
            {
                "type": "openai",
                "id": provider_id,
                "name": args.provider_name,
                "enabled": True,
                "baseUrl": args.base_url,
                "apiKey": model_key,
                "chatCompletionsPath": args.chat_path,
                "responsesPath": args.responses_path,
                "useResponseApi": bool(args.responses_api),
                "promptCaching": True,
                "includeHistoryReasoning": True,
                "models": provider_models,
            }
        ],
        "defaults": {
            "chatModel": models[0],
            "fastModel": args.fast_model or models[0],
            "deepModel": args.deep_model or (models[1] if len(models) > 1 else models[0]),
        },
        "capabilityPacks": parse_packs(args.packs),
        "flags": {"botModeMigrated": True},
    }
    if args.mark_proot_setup:
        config["flags"]["prootSetupCompleted"] = True
    if args.developer_mode:
        config["flags"]["developerMode"] = True
    if args.ai_log_level:
        config["flags"]["aiLogLevel"] = args.ai_log_level

    search_mode = args.search
    exa_key: Optional[str] = None
    ollama_key: Optional[str] = None
    if search_mode == "auto":
        exa_key = load_env_value(args.exa_key_env, env_file)
        if exa_key:
            search_mode = "exa"
        else:
            ollama_key = load_env_value(args.model_key_env, env_file)
            search_mode = "ollama" if ollama_key else "none"
    if search_mode == "exa":
        exa_key = exa_key or load_required_secret(env_file, args.exa_key_env)
    elif search_mode == "ollama":
        ollama_key = ollama_key or load_required_secret(env_file, args.model_key_env)

    search_enabled = search_mode in ("exa", "ollama")
    if search_enabled:
        key = exa_key if search_mode == "exa" else ollama_key
        services = [
            {
                "id": stable_uuid(f"search/{search_mode}"),
                "type": search_mode,
                "apiKey": key or "",
            }
        ]
        config["search"] = {
            "services": services,
            "selected": args.search_selected or search_mode,
            "enableWebFetchTools": True,
        }

    assistant: Dict[str, Any] = {}
    if args.workspace_id or args.workspace_name:
        if args.workspace_id and args.workspace_name:
            raise SystemExit("Use only one of --workspace-id and --workspace-name")
        if args.workspace_id:
            assistant["workspaceId"] = args.workspace_id.strip()
        else:
            assistant["workspaceName"] = args.workspace_name.strip()
    if search_enabled:
        assistant["enableWebSearch"] = True
    if assistant:
        config["assistant"] = assistant

    if args.permission_mode or args.allow_builtin_server_tools_in_manual:
        config["toolApproval"] = {}
        if args.permission_mode:
            config["toolApproval"]["permissionMode"] = args.permission_mode
        if args.allow_builtin_server_tools_in_manual:
            config["toolApproval"]["allowBuiltInServerToolsInManual"] = True

    telegram_token: Optional[str] = None
    if args.telegram_token_env:
        telegram_token = load_required_secret(env_file, args.telegram_token_env)
    if args.telegram_token_file:
        if telegram_token:
            raise SystemExit("Use only one of --telegram-token-env and --telegram-token-file")
        try:
            telegram_token = Path(args.telegram_token_file).expanduser().read_text(encoding="utf-8").strip()
        except OSError as exc:
            raise SystemExit(f"Cannot read --telegram-token-file: {exc}") from exc
        if not telegram_token:
            raise SystemExit("--telegram-token-file is empty")
    telegram_opts_present = bool(
        telegram_token
        or args.telegram_whitelist
        or args.telegram_chat_id is not None
        or args.telegram_disabled
        or args.telegram_stream_screenshots is not None
    )
    if telegram_opts_present:
        telegram: Dict[str, Any] = {}
        if telegram_token:
            telegram["token"] = telegram_token
        if telegram_token or args.telegram_disabled:
            telegram["enabled"] = not args.telegram_disabled
        if args.telegram_whitelist:
            telegram["whitelist"] = [int(v) for v in args.telegram_whitelist]
        if args.telegram_chat_id is not None:
            telegram["defaultChatId"] = int(args.telegram_chat_id)
        if args.telegram_stream_screenshots is not None:
            telegram["streamScreenshots"] = bool(args.telegram_stream_screenshots)
        if telegram_token and not args.telegram_no_start:
            telegram["start"] = True
        config["telegram"] = telegram

    return config


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", help="adb device serial (default: adb's selected device)")
    parser.add_argument("--package", default=DEFAULT_PACKAGE, help=f"debug applicationId (default {DEFAULT_PACKAGE})")
    parser.add_argument("--env-file", default="~/.env", help="env file containing API keys (default ~/.env)")
    parser.add_argument("--config-json", help="use an existing config JSON file instead of generating one")
    parser.add_argument("--dry-run", action="store_true", help="print a redacted config summary and exit without adb")
    parser.add_argument("--timeout", type=int, default=30, help="seconds to wait for the IMPORT_CONFIG report")
    parser.add_argument("--model-key-env", default="OLLAMA_CLOUD_API_KEY")
    parser.add_argument("--exa-key-env", default="EXA_API_KEY")
    parser.add_argument("--provider-name", default="Ollama Cloud")
    parser.add_argument("--base-url", default="https://ollama.com/v1")
    parser.add_argument("--chat-path", default="/chat/completions")
    parser.add_argument("--responses-path", default="/responses")
    parser.add_argument("--responses-api", action="store_true", help="enable useResponseApi")
    parser.add_argument("--model", action="append", help="repeatable modelId (default: gemma4:31b)")
    parser.add_argument("--fast-model", help="modelId for fast tier (default: first model)")
    parser.add_argument("--deep-model", help="modelId for deep tier (default: second model or first)")
    parser.add_argument("--abilities", default="tool", help="comma list: tool,reasoning (default: tool)")
    parser.add_argument("--packs", default=DEFAULT_PACKS, help="comma list, 'all', or 'none' (default: all packs)")
    parser.add_argument("--search", choices=["auto", "exa", "ollama", "none"], default="auto")
    parser.add_argument("--search-selected", help="selected search type/name/id (default: chosen search type)")
    parser.add_argument("--workspace-id", help="bind the Main Bot assistant to this workspace UUID")
    parser.add_argument("--workspace-name", help="bind the Main Bot assistant to a workspace by name")
    parser.add_argument("--permission-mode", choices=["MANUAL", "AUTO_REVIEW", "FULL_ACCESS"])
    parser.add_argument("--allow-builtin-server-tools-in-manual", action="store_true")
    parser.add_argument("--mark-proot-setup", action="store_true", help="set flags.prootSetupCompleted=true")
    parser.add_argument("--developer-mode", action="store_true")
    parser.add_argument("--ai-log-level", choices=["off", "info", "debug"])
    parser.add_argument("--telegram-token-env", help="env var name containing the Telegram bot token")
    parser.add_argument("--telegram-token-file", help="file containing the Telegram bot token (read in memory)")
    parser.add_argument("--telegram-whitelist", action="append", help="repeatable allowed Telegram chat/user ID")
    parser.add_argument("--telegram-chat-id", type=int, help="Telegram default outbound chat id")
    parser.add_argument("--telegram-disabled", action="store_true")
    parser.add_argument("--telegram-no-start", action="store_true", help="do not attempt to start TelegramBotService")
    parser.add_argument(
        "--telegram-stream-screenshots",
        dest="telegram_stream_screenshots",
        action="store_true",
        default=None,
    )
    parser.add_argument(
        "--no-telegram-screenshots",
        dest="telegram_stream_screenshots",
        action="store_false",
    )
    return parser


def print_report_summary(report: Dict[str, Any]) -> None:
    print("IMPORT_CONFIG report:")
    print(f"  ok: {report.get('ok')}")
    if not report.get("ok"):
        print(f"  error: {report.get('error')}")
        if report.get("detail"):
            print(f"  detail: {report.get('detail')}")
        return
    print(f"  sourceDeleted: {report.get('sourceDeleted')} sourceRetained: {report.get('sourceRetained')}")
    for provider in report.get("providers", []):
        models = ", ".join(
            f"{m.get('modelId')}(abilities={','.join(m.get('abilities', []))})"
            for m in provider.get("models", [])
        )
        print(
            "  provider: "
            f"name={provider.get('name')} type={provider.get('type')} enabled={provider.get('enabled')} "
            f"hasApiKey={provider.get('hasApiKey')} host={provider.get('baseUrlHost')} models=[{models}]"
        )
    defaults = report.get("defaults", {})
    print(
        "  defaults: "
        f"chat={defaults.get('chatModel')} fast={defaults.get('fastModel')} deep={defaults.get('deepModel')}"
    )
    search = report.get("search", {})
    services = ", ".join(
        f"{s.get('type')}(hasApiKey={s.get('hasApiKey')})" for s in search.get("services", [])
    )
    print(
        "  search: "
        f"selectedIndex={search.get('selectedIndex')} selectedType={search.get('selectedType')} services=[{services}]"
    )
    print(f"  capabilityPacks: {report.get('capabilityPacks')}")
    print(f"  flags: {report.get('flags')}")
    if "telegram" in report:
        print(f"  telegram: {report.get('telegram')}")
    if "toolApproval" in report:
        print(f"  toolApproval: {report.get('toolApproval')}")
    print(f"  appliedFields: {', '.join(report.get('appliedFields', []))}")
    if report.get("warnings"):
        print(f"  warnings: {report.get('warnings')}")


def push_and_import(args: argparse.Namespace, config: Dict[str, Any]) -> None:
    require_device(args.serial)
    package = args.package
    temp_dir = Path("/tmp/opencode")
    if not temp_dir.is_dir():
        temp_dir = Path(tempfile.gettempdir())
    fd, temp_name = tempfile.mkstemp(prefix="rikkahub-debug-config-", suffix=".json", dir=str(temp_dir))
    temp_path = Path(temp_name)
    device_path: Optional[str] = None
    internal_rel: Optional[str] = None
    try:
        os.chmod(temp_path, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            json.dump(config, handle, ensure_ascii=False)
        # Verify the device-side directory exists, then try the external files path first.
        run_adb(args.serial, ["shell", f"mkdir -p {shlex.quote(external_files_dir(package))}"], check=False, timeout=15)
        external_path = device_config_path(package)
        proc = run_adb(
            args.serial,
            ["push", str(temp_path), external_path],
            check=False,
            timeout=30,
        )
        ok = proc.returncode == 0
        if ok:
            check = run_adb(args.serial, ["shell", "test", "-s", shlex.quote(external_path)], check=False, timeout=15)
            ok = check.returncode == 0
        if ok:
            device_path = external_path
        else:
            # Fallback: stream directly into app-private files/ via run-as (debuggable build).
            data = temp_path.read_bytes()
            rel = f"files/{CONFIG_FILE_NAME}"
            remote = f"run-as {shlex.quote(package)} sh -c 'mkdir -p files && cat > {CONFIG_FILE_NAME}'"
            fallback = run_adb(args.serial, ["shell", remote], check=False, timeout=30, input_bytes=data)
            if fallback.returncode != 0:
                raise RuntimeError(
                    "Could not push config to app external files or app-private files via run-as. "
                    "Make sure the debug APK is installed and has been launched once."
                )
            device_path = internal_config_path(package)
            internal_rel = rel
        # Delete the local temp immediately after a successful device write.
        try:
            temp_path.unlink()
        except OSError:
            pass
        temp_path = None

        report, _ = broadcast_and_wait(
            args.serial,
            package,
            "IMPORT_CONFIG",
            extras=[
                ["--es", "path", device_path],
                ["--ez", "deleteSource", "true"],
            ],
            timeout=args.timeout,
        )
        print_report_summary(report)
        if not report.get("ok"):
            raise SystemExit(1)
    finally:
        if temp_path is not None:
            try:
                temp_path.unlink()
            except OSError:
                pass
        try:
            remove_device_file(
                args.serial,
                package,
                device_config_path(package),
                internal_relative=f"files/{CONFIG_FILE_NAME}",
            )
            if internal_rel:
                remove_device_file(
                    args.serial,
                    package,
                    internal_config_path(package),
                    internal_relative=internal_rel,
                )
        except Exception:
            pass


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    env_file = Path(args.env_file).expanduser()
    config = build_config(args, env_file)

    command_code_note = (
        "Note: COMMAND_CODE_API_KEY is not mapped (endpoint/format unconfirmed)."
    )
    if args.dry_run:
        print("Dry run: config summary (secrets redacted, nothing pushed):")
        print(json.dumps(redact_json(config), indent=2, ensure_ascii=False))
        print(command_code_note)
        return 0

    push_and_import(args, config)
    print(command_code_note)
    return 0


if __name__ == "__main__":
    sys.exit(main())
