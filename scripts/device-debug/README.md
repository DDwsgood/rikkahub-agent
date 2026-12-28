# Debug-device bridge & tonight's verification runbook

This directory is the host-side toolkit for the **debug-build-only** Android bridge under
`app/src/debug/`. It is intended for a dedicated emulator or test phone connected over adb.

> Nothing here is compiled into `main` or `release`. The debug manifest adds one exported
> receiver protected by `android.permission.DUMP` (not granted by default to ordinary
> third-party apps; only platform/privileged callers or ADB-authorized callers explicitly
> granted it can invoke it). The debug APK has applicationId `excp.rikkahub.bot.debug`; the
> release package `excp.rikkahub.bot` is untouched.

## 0. Build and install (main agent)

The debug harness is integrated in the main tree; the main agent has built the integrated
baseline with `:app:assembleDebug`. Rebuild after debug/shell changes with:

```bash
./gradlew :app:compileDebugKotlin :app:assembleDebug
```

Expected APK: `app/build/outputs/apk/debug/app-universal-debug.apk` (or another debug APK in the
same directory). The debug APK includes:

- `app/src/debug/AndroidManifest.xml` (receiver registration only)
- `app/src/debug/java/me/rerere/rikkahub/debug/*.kt`
- `app/src/debug/assets/debug/shell-probe.sh` (fixed probe script for `SHELL_PROBE`)

If you intentionally add a debug test, verify it does not run by default in existing CI.

## 1. Device setup

```bash
adb devices                       # confirm exactly one authorized device, or pass --serial
scripts/device-debug/setup_device.sh --apk app/build/outputs/apk/debug/app-universal-debug.apk
# optional: --dry-run to preview, --skip-install, --no-grants, --serial <id>
```

`setup_device.sh` performs only these reversible actions:

- installs/updates the debug APK (`adb install -r -t`),
- grants `POST_NOTIFICATIONS` and `MANAGE_EXTERNAL_STORAGE` (appops `allow`) plus overlay appop,
- appends the RikkaHub debug components to `enabled_accessibility_services` and
  `enabled_notification_listeners` (existing entries are preserved) and runs best-effort
  `cmd notification allow_listener`,
- adds the package to the Doze battery-optimization whitelist,
- launches `excp.rikkahub.bot.debug/me.rerere.rikkahub.RouteActivity`.

Revert those grants/settings later:

```bash
scripts/device-debug/setup_device.sh --revert
```

Manual equivalents are documented at the end of this file. No port forwarding is required for
the bridge; the existing `DeviceSmokeTest` manages its own `adb reverse` when used.

On first launch, complete the PRoot workspace onboarding so a workspace rootfs is installed
(`SHELL_PROBE` needs an existing READY workspace; it does not download or create one).

## 2. Debug-only bridge actions

Receiver component: `excp.rikkahub.bot.debug/me.rerere.rikkahub.debug.DebugBridgeReceiver`.

All actions accept an optional string extra `requestId` (the host scripts generate one and
poll for the matching result). Results are written atomically to:

- `/sdcard/Android/data/excp.rikkahub.bot.debug/files/debug-bridge/result-<action>.json`

or (if external storage is unavailable) the app-private fallback:
`run-as excp.rikkahub.bot.debug cat files/debug-bridge/result-<action>.json`.

| Action | Type | Result file | Purpose |
| --- | --- | --- | --- |
| `me.rerere.rikkahub.debug.action.PING` | quick | `result-ping.json` | ACK; verifies receiver/permission/startup |
| `me.rerere.rikkahub.debug.action.IMPORT_CONFIG` | quick | `result-import-config.json` | Import redacted provider/search/flags/Telegram config |
| `me.rerere.rikkahub.debug.action.STATUS` | quick | `result-status.json` | Redacted build/device/settings/workspaces/permissions/DB/Telegram diagnostics |
| `me.rerere.rikkahub.debug.action.SHELL_PROBE` | detached | `result-shell-probe.json` | Fixed restricted scratch-shell probe on a READY workspace |
| `me.rerere.rikkahub.debug.action.MODEL_SEARCH_SMOKE` | detached | `result-model-search-smoke.json` | One tiny model generation + one search using imported settings |

Example direct adb calls:

```bash
adb shell am broadcast -n excp.rikkahub.bot.debug/me.rerere.rikkahub.debug.DebugBridgeReceiver \
  -a me.rerere.rikkahub.debug.action.PING --es requestId manual-ping

adb shell am broadcast -n excp.rikkahub.bot.debug/me.rerere.rikkahub.debug.DebugBridgeReceiver \
  -a me.rerere.rikkahub.debug.action.STATUS --es requestId manual-status

adb exec-out cat /sdcard/Android/data/excp.rikkahub.bot.debug/files/debug-bridge/result-status.json
```

`SHELL_PROBE` and `MODEL_SEARCH_SMOKE` are detached from `onReceive` (the host scripts poll
the result file) so long network/PRoot work cannot trip the broadcast timeout. Keep the app
process alive while they run. If a broadcast times out after a force-stop/fresh install,
launch the app once (`setup_device.sh --skip-install` or `adb shell am start -n
excp.rikkahub.bot.debug/me.rerere.rikkahub.RouteActivity`) and retry; Android does not deliver
broadcasts to force-stopped packages.

### `IMPORT_CONFIG` schema and safety

- Config path is the optional string extra `path`; default is
  `/sdcard/Android/data/excp.rikkahub.bot.debug/files/rikkahub-debug-config.json`.
- Allowed roots only: app external files dir, app private files dir (for the `run-as` push
  fallback), and `/sdcard/Download` (the last requires shared-storage access on Android 10+).
  Paths are canonicalized; other paths are rejected.
- Max size 512 KiB; JSON must be an object; unknown top-level keys are ignored.
- `deleteSource` boolean extra defaults to `true`: the receiver deletes the source config file
  even on validation failure (the host script also removes it in a `finally`). Keep it `true`
  unless actively debugging a config file you own.
- Validation errors return `{ok:false,error,detail}` without echoing secret values; results
  never include `apiKey`, Telegram token, private key, etc. The host script never prints them.

Example (keys must be real values on device, never committed):

```json
{
  "version": 1,
  "providers": [
    {
      "type": "openai",
      "id": "<stable-uuid>",
      "name": "Ollama Cloud",
      "enabled": true,
      "baseUrl": "https://ollama.com/v1",
      "apiKey": "<REDACTED>",
      "chatCompletionsPath": "/chat/completions",
      "responsesPath": "/responses",
      "useResponseApi": false,
      "promptCaching": true,
      "includeHistoryReasoning": true,
      "models": [
        {
          "id": "<stable-uuid>",
          "modelId": "gemma4:31b",
          "displayName": "gemma4:31b",
          "type": "chat",
          "abilities": ["tool"]
        }
      ]
    }
  ],
  "defaults": { "chatModel": "gemma4:31b", "fastModel": "gemma4:31b", "deepModel": "glm-5.2" },
  "search": {
    "services": [{ "type": "exa", "apiKey": "<REDACTED>" }],
    "selected": "exa",
    "enableWebFetchTools": true
  },
  "capabilityPacks": ["workspace", "browser_interact", "phone_daily", "screen_auto", "privacy_external"],
  "flags": {
    "botModeMigrated": true,
    "prootSetupCompleted": false,
    "developerMode": false,
    "aiLogLevel": "info"
  },
  "bot": { "name": "Rikka", "soulPrompt": "..." },
  "assistant": {
    "workspaceId": "<workspace-uuid-or-null>",
    "workspaceName": "optional-name",
    "enableWebSearch": true,
    "streamOutput": true
  },
  "toolApproval": {
    "permissionMode": "MANUAL",
    "allowBuiltInServerToolsInManual": false
  },
  "telegram": {
    "token": "<REDACTED>",
    "enabled": true,
    "defaultChatId": 123456789,
    "whitelist": [123456789],
    "streamScreenshots": true,
    "start": true
  }
}
```

Supported provider types: `openai`, `google`, `claude` (OpenAI is the main tested path).
Provider upsert matches by `id` first, then by `name`; omitted secret/optional fields preserve
the existing provider's value when replacing. New models default to `abilities: ["tool"]` (needed
for task compatibility); explicitly pass `[]` if you want a model without tool ability. Search
supports `exa` and `ollama` services, matched by type and selected by type/display name/id/index.
`assistant.workspaceId`/`workspaceName` must match an existing workspace. `telegram` writes
existing `TelegramBotPreferences` fields and optionally best-effort starts `TelegramBotService`
(`start: true`); starting a foreground service from a broadcast can be rejected by Android
background-FGS rules, in which case open Settings → Telegram in the app or check
`serviceStartError` in the result.

`COMMAND_CODE_API_KEY` is intentionally **not** mapped: its endpoint/request format is not
confirmed in the repo. Add it later only once the real endpoint/schema is known.

### `STATUS` contents (all redacted)

`build`, `device`, `settings` (provider summaries with `hasApiKey` booleans, selected model
ids, capability packs, bot flags, main assistant workspace/options), `search` (services,
`hasApiKey`, selected), `workspaces` (id/name/shell status/rootfs usable/bound count),
`telegram` (enabled, `tokenSet`, whitelist count, service running), `screenSafety` (enabled,
custom package count, last 5 metadata-only hits), `toolApproval`, `permissions` (notifications,
camera/mic/location, all-files access, overlay, accessibility/notification listener, battery,
exact alarms), and `database` (file/WAL/SHM bytes, `PRAGMA user_version`, pending restore,
settings DataStore size). No key/token values, prompts, or message contents are included.

### `SHELL_PROBE` safety and output

- Requires an existing workspace with `shellStatus == READY` and an installed rootfs. By
  default prefers the Main Bot assistant's bound READY workspace, else the first READY
  workspace; optional string extra `workspaceId` selects a specific one.
- Uses the **same** restricted bind-mount and scratch overlay policy as `TaskScratchShell`
  (`ScratchDirLayout` → `prepareScratchStaticOverlay` → `applyScratchDnsPatch` →
  `buildRestrictedScratchBindMounts` → `executeRestrictedCommand`):
  - task-private `/etc` is a minimal safe synthesized copy (safe `/etc/profile`, minimal
    `passwd`/`group`, `nsswitch.conf`, explicit safe allow-list such as CA bundle / ld.so cache;
    workspace `/etc/profile`, `shadow`, `/etc/ssh` keys and `/etc/ssl/private` are never copied);
  - task-private `/opt`, `/usr/local` (with safe `uv`/`fd` shims), `/root`, `/home`, `/tmp`,
    `/var` (writable root + `log/cache/tmp/lib/run`), `/run`, `/srv`, `/mnt`, `/media`,
    `/dev/shm`;
  - Alpine `/lib/apk/db` and Debian/Ubuntu `/var/lib/dpkg/status` are copied task-private when
    present; Alpine repositories are synthesized and shared-rootfs DNS patching is skipped;
  - all overlay bind mounts use PRoot `noDeref` (`!`) so rootfs symlinks cannot redirect private
    or deny mounts;
  - `0000` deny overlays for `/workspace`, `/sdcard`, `/skills`, `/shared`, `/upload`,
    `/tool_outputs`; `/workspace` and `/sdcard` user data are never mounted/read.
  - **Shared system dirs**: `/usr`, `/bin`, `/sbin`, `/lib`, `/lib64` are still reused
    read/write from the bound workspace rootfs to provide the full toolchain (PRoot has no
    native read-only bind). Avoid package-manager changes in scratch; `/usr/local` and `/opt`
    are hidden.
- Runs the fixed asset `app/src/debug/assets/debug/shell-probe.sh` (no arbitrary command
  input): tool presence/versions, writable-dir tests using throwaway marker files, deny-path
  `cd` checks without listing contents, distro package-metadata readability (`/lib/apk/db`,
  `/var/lib/dpkg/status`; status `readable` or distro-appropriate `missing`), `/etc/resolv.conf`,
  bounded DNS resolution of `example.com`, `/tmp/rikka_probe_artifact.txt` creation, host-side
  no-follow export check, and cleanup verification. Timeout 45s; layout under
  `cacheDir/debug-shell-probe/<uuid>` is always cleaned in `finally`.
- Report fields: `ok` (requires probe completion with `exitCode == 0` and no timeout/error),
  `workspace`, `exitCode`, `timedOut`, `tools`, `toolchain` (`requiredCount`/`presentCount`/
  `missing` exclude manual-only tools, plus `manualOnlyCount`/`manualOnlyPresentCount`/
  `manualOnlyMissing`; `complete = missing.isEmpty()`), `versions`, `writableDirs`,
  `deniedPaths`, `readablePaths`, `resolvConf`, `dns`, `tmpArtifact`, `cleanupVerified`,
  optional `overlayWarnings`. If no READY workspace exists, returns `ok:false`,
  `error:"no_ready_workspace"` and the workspace list instead of mutating data.

## 3. Host scripts

All scripts use only Python 3 standard library + `adb`; run them from the repo root or
anywhere (they resolve their own directory). `--serial` selects a device; output files are
0755/0700 directories with 0600 files.

### `push_config.py`

Reads `OLLAMA_CLOUD_API_KEY` and `EXA_API_KEY` (and optional Telegram token env) from
`~/.env` by default; values are never printed or written into the repo. It creates a 0600
temporary JSON file, pushes it (external files path first, `run-as` stdin fallback), calls
`IMPORT_CONFIG` with `deleteSource=true`, prints a redacted report summary, and deletes both
local and device copies in `finally`.

```bash
# show redacted config only; no adb needed
python3 scripts/device-debug/push_config.py --dry-run

# default: Ollama Cloud OpenAI-compatible endpoint + gemma4:31b + Exa search
python3 scripts/device-debug/push_config.py

# multiple models, ollama search, no packs, manual approvals, workspace binding
python3 scripts/device-debug/push_config.py \
  --model gemma4:31b --model glm-5.2 --search ollama \
  --packs workspace,phone_daily --permission-mode MANUAL \
  --workspace-name "Bot Workspace"

# custom JSON (must contain keys itself; keep file chmod 600)
python3 scripts/device-debug/push_config.py --config-json /tmp/opencode/my-config.json
```

Useful options: `--base-url`, `--chat-path`, `--responses-api`, `--model-key-env`,
`--exa-key-env`, `--fast-model`, `--deep-model`, `--abilities`, `--mark-proot-setup`,
`--developer-mode`, `--ai-log-level`, `--allow-builtin-server-tools-in-manual`,
`--telegram-token-env VAR`, `--telegram-token-file PATH`, `--telegram-whitelist ID`,
`--telegram-chat-id ID`, `--telegram-no-start`, `--no-telegram-screenshots`.
`--search auto` prefers Exa when `EXA_API_KEY` is set, else Ollama search with the Ollama key.
Dry-run prints a redacted JSON summary (secrets become `<set>`).

### `collect_diagnostics.py`

```bash
python3 scripts/device-debug/collect_diagnostics.py
# -> /home/ddwsgood/swarm-research/device-debug/<timestamp>/
```

Collects `status.json` (triggers `STATUS`), recent `logcat.txt`, `device_info.txt`,
`dumpsys_package.txt`, `dumpsys_services.txt`, `device_permissions.txt`,
`app_private_listing.txt` (metadata only via `run-as`), `screencap.png`, and
`collection_summary.txt`. It loads secret values named like KEY/TOKEN/SECRET/PASSWORD from
`--redact-env` (default `~/.env`) plus known env vars into host memory and replaces them with
`***` (also `Bearer ...`/`sk-...` patterns) in **every text artifact** before writing. It never
prints secret values. Options: `--output`, `--skip-status`, `--skip-logcat`,
`--skip-screencap`, `--logcat-lines`, `--redact-env`.

**Screenshot caveat:** PNG output cannot be redacted. Use a clean test device/screen; do not
collect a screenshot while credentials are visible.

### `probe_shell.sh` / `probe_shell.py`

```bash
scripts/device-debug/probe_shell.sh
scripts/device-debug/probe_shell.sh --require-toolchain --workspace-id <id>
```

Triggers `SHELL_PROBE`, waits up to 90s, saves `shell-probe.json` under the output directory
and prints a summary. Exits non-zero if the report is not OK, `exitCode != 0`/timed out,
cleanup is unverified, any writable dir fails, a deny path is accessible, package metadata is
`unreadable`, or the `/tmp` artifact export fails. `--require-toolchain` additionally requires
toolchain `complete:true` (required tools exclude manual-only `uv`); pass
`--require-manual-tools` to also fail when manual-only tools such as `uv` are missing.

### `smoke_test.py`

```bash
python3 scripts/device-debug/smoke_test.py [--model-id gemma4:31b]
```

Triggers `MODEL_SEARCH_SMOKE`, waits up to 180s, saves `model-search-smoke.json`, and prints
`modelOk/searchOk` booleans. Uses the app's stored provider/search config; keys never leave the
device/app process.

## 4. Tonight's verification matrix

Recommended order: build → `setup_device.sh` → complete workspace onboarding → `push_config.py
--dry-run` → `push_config.py` → `smoke_test.py` → `probe_shell.sh` →
`collect_diagnostics.py` → manual UI/Telegram/screen-safety checks → `setup_device.sh --revert`
and cleanup.

### (a) Workspace / temporary shell toolchain and isolation

1. Install a READY workspace (onboarding/workspace hub). Optionally bind Main Bot:
   `push_config.py --workspace-name <name>`.
2. `scripts/device-debug/probe_shell.sh --require-toolchain`.
   Expected: `ok:true` and `exitCode:0`; `toolchain complete:true` with required tools
   `sh,bash,python3,node,git,rg,fd,jq,curl,ssh,zip` (`uv` is manual-only and appears in
   `manualOnlyMissing` only if not installed; use `--require-manual-tools` if uv is mandatory);
   all `writableDirs`
   (`/etc,/opt,/usr/local,/root,/home,/tmp,/var,/var/log,/var/cache,/var/tmp,/var/lib,/var/run,/run,/srv,/mnt,/media,/dev/shm`)
   `writable:true`; all `deniedPaths` statuses `denied`/`unavailable`, `accessible` empty;
   `readablePaths` for `/lib/apk/db` and `/var/lib/dpkg/status` are `readable` on the matching
   distro or `missing` otherwise (never `unreadable`); `resolvConf` has nameserver;
   `dns.ok:true` if network/DNS works; `tmpArtifact.exportedNoFollow` and `contentMatches` true;
   `cleanupVerified:true`.
3. Manual real-task checks (LLM + UI):
   - Ask Main Bot to run a task with scratch shell: e.g. check `command -v` for the toolchain,
     write/read `/tmp/probe.txt`, verify `/workspace` and `/sdcard` fail with EACCES, register
     `/tmp/probe.txt` as an artifact via `task_register_artifact`. Confirm artifact appears in
     task detail; confirm temporary shell files are gone after the task/turn ends.
   - Dynamic grant/revoke: ask a task to request `workspace` capability via
     `task_request_capability`; in the escalation UI approve only for this task (or reject),
     then confirm `/workspace` becomes available only after grant and is denied again after
     revoke/new scratch shell. Check `STATUS` workspaces/assistant binding and no leftover
     `cache/task-shells/*` or `cache/debug-shell-probe/*` dirs via `collect_diagnostics.py`
     listing (or `adb exec-out run-as ... ls -la cache`).
   - Workspace shell: grant workspace pack and run a task writing `/workspace/probe.txt`; verify
     persistence and `/sdcard` behavior per workspace `sdcardMode`.
4. If no workspace is READY, `SHELL_PROBE` reports `no_ready_workspace`; this is expected (it
   never installs or creates one). Rootfs download/install needs network; emulator vs physical
   device network/proxy differences apply.

### (b) Real Bot conversation (Ollama Cloud + Exa)

1. `python3 scripts/device-debug/push_config.py --dry-run` validates env keys exist without
   printing them; run without `--dry-run`.
   Expected report: provider `hasApiKey:true`, models with `abilities:["tool"]`, defaults set,
   search selected `exa` with `hasApiKey:true`, `sourceDeleted:true`.
2. `python3 scripts/device-debug/smoke_test.py` (or `--model-id glm-5.2` after importing it).
   Expected `modelOk:true` and `searchOk:true`. This only reports booleans/error class names.
3. Launch the app and chat with the Main Bot; verify streaming output and tool calls. Confirm
   the app's provider/search settings screen shows the imported values (do not screenshot while
   keys are visible). Use `--base-url`/`--model` or `--config-json` for any different endpoint or
   model name. `COMMAND_CODE_API_KEY` is not configured because its endpoint is unconfirmed.

### (c) Streaming display / RikkaUI / tool approval

- Verify token streaming on a normal chat prompt; verify a task report containing
  `<artifact>` renders a RikkaUI card/artifact in task detail.
- Set `--permission-mode MANUAL` (or `toolApproval.permissionMode` in custom config) and test
  Approve once / Always allow / Deny on a tool call (e.g. scratch shell or search); inspect
  `STATUS.toolApproval.permissionMode` and re-run `collect_diagnostics.py`. Note `FULL_ACCESS`
  is intentionally the debug-test-only escape hatch already present in production prefs; do not
  use it outside test devices.
- Capture clean screens/`screencap.png` and `dumpsys_services.txt` as evidence.

### (d) Screen safety / accessibility

1. After `setup_device.sh`, check `STATUS.permissions`: `accessibilityEnabled`, 
   `accessibilityRunning`, `notificationListenerEnabled/Bound`, `overlay` should be true.
2. Open a protected app from `ScreenSafetyGuard`'s default list (banking/payment/password
   manager) or add a custom protected package in Settings → Accessibility; attempt screen
   automation/reading; verify actions are blocked fail-closed and `STATUS.screenSafety.recentHits`
   records metadata-only hits (no screen text).
3. Open a password field/viewId and verify field/package blocking.
4. Telegram screenshot gate: with Telegram configured and `streamScreenshots` enabled, trigger
   an interactive tool while a protected app/password field is foreground; verify the
   screenshot streamer blocks and does not leak the protected screen. `STATUS.telegram` shows
   whether screenshots are enabled; inspect logs/Telegram chat on the test device.

### (e) Telegram real bot (when a token is provided)

- Put the token in `~/.env` under a variable name (e.g. `TELEGRAM_BOT_TOKEN=...`, never
  committed) or a chmod-600 file, then:
  ```bash
  python3 scripts/device-debug/push_config.py \
    --search none --telegram-token-env TELEGRAM_BOT_TOKEN \
    --telegram-whitelist <your_chat_id> --telegram-chat-id <your_chat_id>
  ```
- Check result `telegram.tokenSet:true`, `serviceStartRequested:true`; if `serviceStartError`
  is present (Android background-FGS restriction), open the app Settings → Telegram and tap
  start. Verify `STATUS.telegram.serviceRunning:true` / `dumpsys_services.txt` shows
  `TelegramBotService`. Test polling, approval inline buttons, `/status`, and screenshot gate.
  Only `TelegramBotPreferences` fields are written through existing APIs; production Telegram
  behavior is untouched.

### (f) DB migration / backup / restore / credentials / file permissions / scoped storage

- `STATUS.database` reports DB file/WAL/SHM size and `PRAGMA user_version` (current schema
  version 35); fresh install should show 35 and `pendingRestore:false`.
- Exercise backup export/restore from the app on test data, relaunch, and re-run `STATUS`;
  verify `pendingRestore:false`, DB opens, settings/models survive. Never restore production
  backups onto the debug package unless intended.
- Check credentials remain in app-private encrypted stores: `collect_diagnostics.py` only lists
  private directories metadata via `run-as`; it does not dump DataStore/DB contents. Confirm
  `status.json` only has `hasApiKey` booleans.
- Scoped storage: compare Android 10 vs 11+ behavior for `/sdcard/Download` config path and
  workspace `sdcardMode`; `setup_device.sh` grants `MANAGE_EXTERNAL_STORAGE` appop for testing
  full access. Without it `STATUS.permissions.allFilesAccess` is false and workspace sdcard
  mount falls back to NONE; verify `STATUS.workspaces[].sdcardMode`.

### (g) Performance / log leakage

- Run `collect_diagnostics.py`; confirm `collection_summary.txt` shows loaded/redacted secret
  counts and inspect text artifacts for any raw keys (the script replaces known values and
  `Bearer`/`sk-` patterns before writing). Never paste raw logcat/screenshots into public issues.
- Check logcat volume/errors for `DebugBridge` (`adb logcat -d -s DebugBridge`); receiver logs
  only action/ok/report file name/exception class, never config values.
- Optional performance evidence: `adb shell dumpsys meminfo excp.rikkahub.bot.debug` and app
  startup/crash logs; use `collect_diagnostics.py` output directory per run.

## 5. Cleanup and reversal

```bash
scripts/device-debug/setup_device.sh --revert
adb uninstall excp.rikkahub.bot.debug
adb shell rm -rf /sdcard/Android/data/excp.rikkahub.bot.debug   # after uninstall if residue remains
rm -rf /tmp/opencode/rikkahub-debug-config-*                   # scripts already delete their own temp files
```

`setup_device.sh --revert` removes only this app's accessibility/notification-listener entries
from secure settings (preserving other entries), resets its two appops to `default`, removes it
from the deviceidle whitelist, and revokes `POST_NOTIFICATIONS`. If a toggle remains in Android
Settings (OEM differences), turn it off in Settings → Accessibility / Notification access / App
info manually. `collect_diagnostics.py` outputs may contain test-device data; delete the output
directory when no longer needed.

## 6. Known limitations / residual risks

- **Build baseline:** the integrated main tree has been built by the main agent
  (`:app:assembleDebug`); debug/shell source changes in a worktree must still be compiled and
  tested by the main agent (`:app:compileDebugKotlin :app:assembleDebug`) before device use.
- Debug receiver requires `android.permission.DUMP`; it is not granted by default to ordinary
  third-party apps, but platform/privileged callers or ADB-authorized callers explicitly
  granted it can invoke it (same trust boundary as adb itself). It only exposes the five fixed
  actions above; there is no arbitrary shell or arbitrary file read/write action.
- Config import accepts only app-local external/internal files and Download; source config is
  deleted by default. If you pass `deleteSource=false`, you are responsible for removing the
  key-bearing file from the test device.
- `SHELL_PROBE` needs an already-READY workspace rootfs; it follows the latest scratch overlay
  contract: task-private minimal safe `/etc`, `/opt`, `/usr/local` (with `uv`/`fd` shims),
  `/srv`, `/mnt`, `/media`, `/root`, `/home`, `/tmp`, `/var` (writable log/cache/tmp/lib/run),
  `/run`, `/dev/shm`; task-private `/lib/apk/db` (Alpine) or dpkg status (Debian); no-deref
  overlay binds and deny mounts. `/usr`, `/bin`, `/sbin`, `/lib`, `/lib64` are still reused
  read/write from the workspace rootfs because PRoot has no native read-only bind — avoid
  modifying system dirs/package manager in scratch. `uv` is manual-only and may be absent
  depending on how the toolchain was installed (`overlayWarnings`/`manualOnlyMissing` report
  it).
- Detached `SHELL_PROBE`/`MODEL_SEARCH_SMOKE` work assumes the app process stays alive long
  enough to finish and write its report; if the device kills the process, re-run.
- Telegram service start from a broadcast is best-effort and may be blocked by background
  foreground-service rules; start from the app UI if needed.
- `screencap.png` is not text-redacted; avoid capturing credential screens.
- `COMMAND_CODE_API_KEY` is not wired to any provider/search config until its endpoint and
  request format are confirmed.
- `adb`/Android version differences (Android 10 scoped storage, Android 11+ `Android/data`
  access, Android 14+ background FGS/broadcast rules, OEM permission UIs) may change exact
  behavior; the scripts report errors instead of hiding them.
