#!/usr/bin/env python3
"""Generate a debug-only RikkaHub device config, push it, and trigger IMPORT_CONFIG.

Secrets are read from ~/.env (or --env-file) into host memory only. They are written to a
0600 temporary JSON file that is pushed to the device, imported by the debug receiver, and
deleted from both host and device. Key values are never printed.
"""
from __future__ import annotations

import argparse
import atexit
import json
import os
import shlex
import signal
import sys
import tempfile
import threading
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urlsplit

from _common import (
    CONFIG_FILE_NAME,
    DEFAULT_PACKAGE,
    device_config_path,
    external_files_dir,
    internal_config_path,
    load_env_value,
    load_redaction_secrets,
    redact_json,
    redact_text,
    require_device,
    run_adb,
    broadcast_and_wait,
    validate_package,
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
    parser.add_argument(
        "--allow-external-fallback",
        action="store_true",
        help="if run-as app-private writes fail, explicitly allow pushing to app external files (less private)",
    )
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
        if "partialApplied" in report:
            print(f"  partialApplied: {report.get('partialApplied')}")
        if report.get("appliedFields"):
            print(f"  appliedFields: {', '.join(report.get('appliedFields', []))}")
        if report.get("rolledBackFields"):
            print(f"  rolledBackFields: {', '.join(report.get('rolledBackFields', []))}")
        if report.get("warnings"):
            print(f"  warnings: {report.get('warnings')}")
        if "sourceDeleted" in report:
            print(f"  sourceDeleted: {report.get('sourceDeleted')} sourceRetained: {report.get('sourceRetained')}")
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


def _secret_state(value: Any) -> str:
    if isinstance(value, str):
        return "<set>" if value else "<empty>"
    if value is None:
        return "<empty>"
    return "<redacted>"


def _host_of_url(value: Any) -> Optional[str]:
    if not isinstance(value, str) or not value:
        return None
    try:
        parts = urlsplit(value)
        if not parts.scheme or not parts.hostname:
            return None
        host = f"{parts.scheme}://{parts.hostname}"
        if parts.port:
            host += f":{parts.port}"
        return host
    except ValueError:
        return None


TOP_LEVEL_KEYS = {
    "version", "providers", "defaults", "search", "capabilityPacks", "flags", "bot",
    "assistant", "toolApproval", "telegram",
}
PROVIDER_KEYS = {
    "type", "id", "name", "enabled", "apiKey", "baseUrl", "models", "model",
    "chatCompletionsPath", "responsesPath", "useResponseApi", "promptCaching",
    "includeHistoryReasoning", "vertexAI", "useServiceAccount", "privateKey",
    "serviceAccountEmail", "location", "projectId", "promptCacheTtl",
}
MODEL_KEYS = {"id", "modelId", "displayName", "type", "abilities", "tools", "contextLength"}
SEARCH_KEYS = {"services", "selected", "enableWebFetchTools"}
SEARCH_SERVICE_KEYS = {"type", "id", "apiKey"}
DEFAULTS_KEYS = {"chatModel", "fastModel", "deepModel"}
FLAGS_KEYS = {"botModeMigrated", "prootSetupCompleted", "developerMode", "aiLogLevel"}
BOT_KEYS = {"name", "soulPrompt"}
ASSISTANT_KEYS = {
    "workspaceId", "workspaceName", "enableWebSearch", "streamOutput",
    "enableMemory", "useGlobalMemory",
}
TOOL_APPROVAL_KEYS = {"permissionMode", "allowBuiltInServerToolsInManual"}
TELEGRAM_KEYS = {
    "token", "enabled", "defaultChatId", "whitelist", "streamScreenshots",
    "assistantId", "start",
}


def safe_config_summary(config: Dict[str, Any]) -> Tuple[Dict[str, Any], List[str]]:
    """Whitelist-only dry-run summary: never echoes unknown fields or known secret strings."""
    unknown_keys: List[str] = []

    def check_unknown(obj: Any, allowed: set, prefix: str) -> None:
        if not isinstance(obj, dict):
            return
        for key in obj:
            if key not in allowed:
                unknown_keys.append(f"{prefix}{key}")

    check_unknown(config, TOP_LEVEL_KEYS, "")
    summary: Dict[str, Any] = {"version": config.get("version")}

    providers = []
    raw_providers = config.get("providers")
    if isinstance(raw_providers, list):
        for idx, provider in enumerate(raw_providers):
            if not isinstance(provider, dict):
                continue
            check_unknown(provider, PROVIDER_KEYS, f"providers[{idx}].")
            models = []
            raw_models = provider.get("models")
            if isinstance(raw_models, list):
                for m_idx, model in enumerate(raw_models):
                    if not isinstance(model, dict):
                        continue
                    check_unknown(model, MODEL_KEYS, f"providers[{idx}].models[{m_idx}].")
                    models.append({
                        "id": model.get("id"),
                        "modelId": model.get("modelId"),
                        "displayName": model.get("displayName"),
                        "type": model.get("type"),
                        "abilities": model.get("abilities"),
                        "tools": model.get("tools"),
                        "contextLength": model.get("contextLength"),
                    })
            providers.append({
                "type": provider.get("type"),
                "id": provider.get("id"),
                "name": provider.get("name"),
                "enabled": provider.get("enabled"),
                "baseUrlHost": _host_of_url(provider.get("baseUrl")),
                "apiKey": _secret_state(provider.get("apiKey")),
                "privateKey": _secret_state(provider.get("privateKey")),
                "serviceAccountEmail": _secret_state(provider.get("serviceAccountEmail")),
                "chatCompletionsPath": provider.get("chatCompletionsPath"),
                "responsesPath": provider.get("responsesPath"),
                "useResponseApi": provider.get("useResponseApi"),
                "promptCaching": provider.get("promptCaching"),
                "includeHistoryReasoning": provider.get("includeHistoryReasoning"),
                "vertexAI": provider.get("vertexAI"),
                "useServiceAccount": provider.get("useServiceAccount"),
                "location": provider.get("location"),
                "projectId": provider.get("projectId"),
                "promptCacheTtl": provider.get("promptCacheTtl"),
                "models": models,
            })
    summary["providers"] = providers

    raw_defaults = config.get("defaults")
    if isinstance(raw_defaults, dict):
        check_unknown(raw_defaults, DEFAULTS_KEYS, "defaults.")
        summary["defaults"] = {key: raw_defaults.get(key) for key in ("chatModel", "fastModel", "deepModel")}

    raw_search = config.get("search")
    if isinstance(raw_search, dict):
        check_unknown(raw_search, SEARCH_KEYS, "search.")
        services = []
        raw_services = raw_search.get("services")
        if isinstance(raw_services, list):
            for idx, service in enumerate(raw_services):
                if not isinstance(service, dict):
                    continue
                check_unknown(service, SEARCH_SERVICE_KEYS, f"search.services[{idx}].")
                services.append({
                    "type": service.get("type"),
                    "id": service.get("id"),
                    "apiKey": _secret_state(service.get("apiKey")),
                })
        summary["search"] = {
            "services": services,
            "selected": raw_search.get("selected"),
            "enableWebFetchTools": raw_search.get("enableWebFetchTools"),
        }

    if isinstance(config.get("capabilityPacks"), list):
        summary["capabilityPacks"] = config.get("capabilityPacks")
    raw_flags = config.get("flags")
    if isinstance(raw_flags, dict):
        check_unknown(raw_flags, FLAGS_KEYS, "flags.")
        summary["flags"] = {key: raw_flags.get(key) for key in FLAGS_KEYS if key in raw_flags}

    raw_bot = config.get("bot")
    if isinstance(raw_bot, dict):
        check_unknown(raw_bot, BOT_KEYS, "bot.")
        soul_prompt = raw_bot.get("soulPrompt")
        summary["bot"] = {
            "name": raw_bot.get("name"),
            "soulPromptChars": len(soul_prompt) if isinstance(soul_prompt, str) else None,
        }

    raw_assistant = config.get("assistant")
    if isinstance(raw_assistant, dict):
        check_unknown(raw_assistant, ASSISTANT_KEYS, "assistant.")
        summary["assistant"] = {key: raw_assistant.get(key) for key in ASSISTANT_KEYS if key in raw_assistant}

    raw_tool_approval = config.get("toolApproval")
    if isinstance(raw_tool_approval, dict):
        check_unknown(raw_tool_approval, TOOL_APPROVAL_KEYS, "toolApproval.")
        summary["toolApproval"] = {key: raw_tool_approval.get(key) for key in TOOL_APPROVAL_KEYS if key in raw_tool_approval}

    raw_telegram = config.get("telegram")
    if isinstance(raw_telegram, dict):
        check_unknown(raw_telegram, TELEGRAM_KEYS, "telegram.")
        whitelist = raw_telegram.get("whitelist")
        summary["telegram"] = {
            "token": _secret_state(raw_telegram.get("token")),
            "enabled": raw_telegram.get("enabled"),
            "defaultChatId": raw_telegram.get("defaultChatId"),
            "whitelistCount": len(whitelist) if isinstance(whitelist, list) else None,
            "streamScreenshots": raw_telegram.get("streamScreenshots"),
            "assistantId": raw_telegram.get("assistantId"),
            "start": raw_telegram.get("start"),
        }

    if unknown_keys:
        summary["unknownKeys"] = sorted(set(unknown_keys))
    return summary, sorted(set(unknown_keys))


def _redact_json_strings(value: Any, secrets: Any) -> Any:
    if isinstance(value, str):
        redacted, _ = redact_text(value, secrets)
        return redacted
    if isinstance(value, dict):
        return {key: _redact_json_strings(item, secrets) for key, item in value.items()}
    if isinstance(value, list):
        return [_redact_json_strings(item, secrets) for item in value]
    return value


def redact_dry_run_json(value: Any, secrets: Any = ()) -> str:
    """Redact string values (including URL credentials) before JSON serialization.

    Sanitizing string values before json.dumps keeps the output valid JSON; raw URL/query
    fallback redaction on serialized text alone could otherwise consume JSON punctuation.
    """
    sanitized = _redact_json_strings(value, secrets)
    return json.dumps(sanitized, indent=2, ensure_ascii=False)


class StagingCleanup:
    """Tracks key-bearing staging files and removes them on exit, SIGINT, or SIGTERM."""

    def __init__(self, serial: Optional[str], package: str):
        self.serial = serial
        self.package = validate_package(package)
        self.local_paths: set = set()
        self.external_paths: set = set()
        self.internal_rels: set = set()
        self._cleaning = False
        self._prev_handlers: Dict[int, Any] = {}
        self._atexit_registered = False

    def install(self) -> None:
        if not self._atexit_registered:
            atexit.register(self.cleanup)
            self._atexit_registered = True
        if threading.current_thread() is threading.main_thread():
            for sig_name in ("SIGINT", "SIGTERM", "SIGHUP"):
                sig = getattr(signal, sig_name, None)
                if sig is None or sig in self._prev_handlers:
                    continue
                try:
                    self._prev_handlers[sig] = signal.getsignal(sig)
                    signal.signal(sig, self._handle_signal)
                except (ValueError, OSError):
                    pass

    def uninstall(self) -> None:
        for sig, prev in list(self._prev_handlers.items()):
            try:
                signal.signal(sig, prev)
            except (ValueError, OSError, TypeError):
                pass
        self._prev_handlers.clear()
        if self._atexit_registered:
            try:
                atexit.unregister(self.cleanup)
            except Exception:
                pass
            self._atexit_registered = False

    def _handle_signal(self, signum: int, _frame: Any) -> None:
        self.cleanup()
        self.uninstall()
        raise SystemExit(128 + signum)

    def track_local(self, path: Path) -> None:
        self.local_paths.add(str(path))

    def remove_local(self, path: Path) -> None:
        text = str(path)
        try:
            os.unlink(text)
            self.local_paths.discard(text)
        except FileNotFoundError:
            self.local_paths.discard(text)
        except OSError:
            pass

    def track_external(self, path: str) -> None:
        self.external_paths.add(path)

    def track_internal(self, rel: str) -> None:
        self.internal_rels.add(rel)

    def cleanup(self) -> None:
        if self._cleaning:
            return
        self._cleaning = True
        try:
            for path in list(self.local_paths):
                self.remove_local(Path(path))
            for path in list(self.external_paths):
                try:
                    proc = run_adb(self.serial, ["shell", f"rm -f {shlex.quote(path)}"], check=False, timeout=10)
                    if proc.returncode == 0:
                        self.external_paths.discard(path)
                except Exception:
                    pass
            if self.internal_rels:
                rels = sorted(self.internal_rels)
                joined = " ".join(shlex.quote(rel) for rel in rels)
                try:
                    proc = run_adb(
                        self.serial,
                        ["shell", f"run-as {shlex.quote(self.package)} rm -f {joined}"],
                        check=False,
                        timeout=10,
                    )
                    if proc.returncode == 0:
                        for rel in rels:
                            self.internal_rels.discard(rel)
                except Exception:
                    pass
        finally:
            self._cleaning = False


def create_private_temp_file(temp_dir: Path, data: bytes, cleanup: StagingCleanup) -> Path:
    old_umask = os.umask(0o077)
    try:
        fd = -1
        candidate: Optional[Path] = None
        for _ in range(16):
            attempt = temp_dir / f"rikkahub-debug-config-{uuid.uuid4().hex}.json"
            try:
                fd = os.open(str(attempt), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                candidate = attempt
                break
            except FileExistsError:
                continue
        if fd < 0 or candidate is None:
            raise RuntimeError("Could not create a private temporary config file")
        cleanup.track_local(candidate)
        try:
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "wb") as handle:
                fd = -1
                handle.write(data)
        except Exception:
            if fd >= 0:
                try:
                    os.close(fd)
                except OSError:
                    pass
            cleanup.remove_local(candidate)
            raise
        return candidate
    finally:
        os.umask(old_umask)


def push_and_import(args: argparse.Namespace, config: Dict[str, Any]) -> None:
    try:
        package = validate_package(args.package)
    except RuntimeError as exc:
        raise SystemExit(str(exc)) from exc
    require_device(args.serial)
    data = json.dumps(config, ensure_ascii=False).encode("utf-8")
    cleanup = StagingCleanup(args.serial, package)
    cleanup.install()
    try:
        device_path: Optional[str] = None
        rel = f"files/{CONFIG_FILE_NAME}"
        remote_write = (
            f"umask 077 && mkdir -p files && cat > {rel} && "
            f"test \"$(wc -c < {rel} | tr -d '[:space:]')\" -eq {len(data)}"
        )
        remote_cmd = f"run-as {shlex.quote(package)} sh -c {shlex.quote(remote_write)}"
        cleanup.track_internal(rel)
        proc = run_adb(args.serial, ["shell", "-T", remote_cmd], check=False, timeout=30, input_bytes=data)
        if proc.returncode == 0:
            device_path = internal_config_path(package)
        else:
            if not args.allow_external_fallback:
                detail = (proc.stderr or proc.stdout).decode("utf-8", errors="replace").strip()[:200]
                raise RuntimeError(
                    "Could not write config via run-as stdin into app-private files. "
                    "Make sure the debug APK is installed and launched once; or pass "
                    "--allow-external-fallback to push to app external files explicitly."
                    + (f" adb: {detail}" if detail else "")
                )
            temp_dir = Path("/tmp/opencode")
            if not temp_dir.is_dir():
                temp_dir = Path(tempfile.gettempdir())
            try:
                temp_path = create_private_temp_file(temp_dir, data, cleanup)
            except (OSError, RuntimeError) as exc:
                raise RuntimeError(f"Could not create private temporary config file: {exc}") from exc
            external_path = device_config_path(package)
            cleanup.track_external(external_path)
            run_adb(args.serial, ["shell", f"mkdir -p {shlex.quote(external_files_dir(package))}"], check=False, timeout=15)
            try:
                push_proc = run_adb(args.serial, ["push", str(temp_path), external_path], check=False, timeout=30)
            finally:
                cleanup.remove_local(temp_path)
            ok = push_proc.returncode == 0
            if ok:
                check = run_adb(args.serial, ["shell", "test", "-s", shlex.quote(external_path)], check=False, timeout=15)
                ok = check.returncode == 0
            if not ok:
                raise RuntimeError("Could not write config to app external files fallback path.")
            device_path = external_path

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
        cleanup.cleanup()
        cleanup.uninstall()


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    env_file = Path(args.env_file).expanduser()
    config = build_config(args, env_file)

    command_code_note = (
        "Note: COMMAND_CODE_API_KEY is not mapped (endpoint/format unconfirmed)."
    )
    if args.dry_run:
        dry_run_secrets = load_redaction_secrets(env_file)
        print("Dry run: config summary (secrets redacted, nothing pushed):")
        if args.config_json:
            summary, unknown_keys = safe_config_summary(config)
            print(redact_dry_run_json(summary, dry_run_secrets))
            if unknown_keys:
                safe_unknown_keys = list(dict.fromkeys(
                    redact_text(key, dry_run_secrets)[0] for key in unknown_keys
                ))
                print(
                    "Warning: --config-json contains keys outside the known schema; unknown field values "
                    "are omitted from this summary and ignored by the importer: "
                    + ", ".join(safe_unknown_keys[:50]),
                    file=sys.stderr,
                )
        else:
            print(redact_dry_run_json(redact_json(config), dry_run_secrets))
        print(command_code_note)
        return 0

    push_and_import(args, config)
    print(command_code_note)
    return 0


if __name__ == "__main__":
    sys.exit(main())
