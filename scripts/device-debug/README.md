# Debug-device bridge & tonight's verification runbook

This directory is the host-side toolkit for the **debug-build-only** Android bridge under
`app/src/debug/`. It is intended for a dedicated emulator or test phone connected over adb.

> Nothing here is compiled into `main` or `release`. The debug manifest adds one exported
> receiver protected by `android.permission.DUMP` (protectionLevel `signature|privileged|development`:
> not granted by default to ordinary third-party apps, but platform/privileged components or an
> app explicitly granted DUMP via ADB `pm grant` can hold it; the adb shell UID normally holds it).
> The debug APK has applicationId `excp.rikkahub.bot.debug`; the release package
> `excp.rikkahub.bot` is untouched.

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

`setup_device.sh` performs only these actions (critical adb/install failures are reported and
abort; individual grant commands are best-effort because OEM/Android versions may reject some):

- **Before install/grants** (unless `--dry-run`, `--no-grants`, or state file already exists),
  records the pre-setup
  `enabled_accessibility_services`, `enabled_notification_listeners`, `accessibility_enabled`,
  battery-whitelist membership, appops presence/modes for `MANAGE_EXTERNAL_STORAGE` /
  `SYSTEM_ALERT_WINDOW`, and known permission grant states to a 0600 host state file (no secrets):
  `$DEVICE_DEBUG_OUTPUT_ROOT/device-state/setup-<actual-adb-serial>.state`
  (default output root `/home/ddwsgood/swarm-research/device-debug`; override with `--state-file`,
  which lexically normalizes `.`/`..`/repeated slashes before validation and rejects state paths
  whose final component or any ancestor is a symlink, as well as directory/non-regular targets).
  The file records the actual serial returned by `adb get-serialno` and must carry `version=1`
  plus all required fields with non-empty values, `package` equal to the debug package, valid
  `0|1` flags/permissions, and valid appops presence/modes; duplicate keys or malformed lines are
  also rejected. Setup refuses an existing incomplete/corrupt state file, while `--revert` warns
  and falls back to surgical removal. Setup, `--revert`, and `--dry-run` (when a device is
  reachable) validate the serial against the currently connected device and refuse on mismatch
  so state from device A is not reused/restored on device B. `--dry-run --serial X` performs the
  read-only `adb -s X get-state` check and refuses if X is not connected (or if adb reports a
  different serial); without `--serial` it queries the reachable device serial via
  `get-serialno`. Critical settings/appops/permission/whitelist reads use strict error checks:
  adb failure, empty output, or non-empty error text (exit code 0) aborts before any state file
  is written, avoiding incomplete snapshots. Appops parsing accepts Android 15/16
  `Uid mode:`/`Default mode:` lines and dual-line output, but only the first valid
  `allow|deny|ignore|foreground|default` mode is recorded/restored (separate Uid vs package
  modes are not preserved). Existing matching state files are reused so a second setup run
  preserves the true pre-setup baseline. The state file is written via a private temp directory
  + noclobber temp file with symlink checks and cleanup on failure.
- installs/updates the debug APK (`adb install -r -t`),
- grants `POST_NOTIFICATIONS` and `MANAGE_EXTERNAL_STORAGE` (appops `allow`) plus overlay appop,
- appends the RikkaHub debug components to `enabled_accessibility_services` and
  `enabled_notification_listeners` (existing entries are preserved), sets
  `accessibility_enabled=1`, and runs best-effort `cmd notification allow_listener`,
- adds the package to the Doze battery-optimization whitelist,
- launches `excp.rikkahub.bot.debug/me.rerere.rikkahub.RouteActivity`,
- verifies the Rikka accessibility service via `adb shell dumpsys accessibility` after launch:
  if the service is enabled but listed in `Crashed services` or absent from `Bound services`
  after a short bind wait, the script logs a warning and reconnects **only** the Rikka component
  by removing and re-appending its entry in `enabled_accessibility_services` (other user
  services are preserved) and re-asserting `accessibility_enabled=1`. This check is skipped
  under `--no-grants`/`--dry-run`; fake-adb scenarios are covered by
  `scripts/device-debug/test_setup_device.sh`.

**Android 16 note:** `adb shell am force-stop excp.rikkahub.bot.debug` clears the Rikka entry
from `enabled_accessibility_services` (other accessibility services remain). After any
force-stop, rerun `scripts/device-debug/setup_device.sh --skip-install` (grants enabled, not
`--no-grants`) or re-enable RikkaHub in Settings → Accessibility before relying on screen
automation; merely relaunching the app does not restore the accessibility service.

Revert those grants/settings later:

```bash
scripts/device-debug/setup_device.sh --revert
```

`--revert` restores the recorded pre-setup secure settings (removing only this app's components
while preserving original other entries), restores `accessibility_enabled` to its recorded value
(or deletes it if originally unset), restores appops presence/modes, permission/whitelist
membership, and only disallows the notification listener if it was not allowed before setup.
For appops recorded as originally absent (`No operations`/empty), revert requests
`appops reset <pkg> <op>`; because current AOSP only implements package-wide
`appops reset <pkg>` (rejecting a second argument), the script verifies the result and falls
back to package-wide reset when a mode remains, when the verification read fails, or when it
returns empty or anything other than the exact trimmed `No operations.` text; it then re-applies
any originally-present tracked appops (other appops of the dedicated debug package may therefore
be reset). If the state file is missing (for
example, grants were applied by an older script) or its serial is unreadable during revert, it
falls back to surgical removal with appops reset and warns that pre-existing package-level grants
may be revoked. A state file for a different device serial is refused rather than reused. Any
entries added to the same recorded secure-setting keys *after* setup are overwritten by the
saved snapshot. `--dry-run` prints commands and the state path without writing state files or
changing the device (it only performs the read-only serial check when adb/device is available;
without `--serial` it compares a saved state file with the reachable `get-serialno`, and with
`--serial X` it verifies `adb -s X get-state` is `device`; unknown/mismatched serials are
refused).

Manual equivalents are documented at the end of this file. No port forwarding is required for
the bridge; the existing `DeviceSmokeTest` manages its own `adb reverse` when used.

On first launch, complete the PRoot workspace onboarding so a workspace rootfs is installed
(`SHELL_PROBE` needs an existing READY workspace; it does not download or create one).

## 2. Debug-only bridge actions

Receiver component: `excp.rikkahub.bot.debug/me.rerere.rikkahub.debug.DebugBridgeReceiver`.

All actions accept an optional string extra `requestId` (the host scripts generate one and
poll for the matching result). Same-action requests are serialized in the receiver, temporary
report files use unique names, and results are atomically renamed to:

- `/sdcard/Android/data/excp.rikkahub.bot.debug/files/debug-bridge/result-<action>-<requestId>.json`
  (per-request file when a non-blank `requestId` is supplied; the host scripts poll this first)
- `/sdcard/Android/data/excp.rikkahub.bot.debug/files/debug-bridge/result-<action>.json`
  (canonical latest-result copy for manual `adb` calls and legacy tooling)

or (if external storage is unavailable) the app-private fallback:
`run-as excp.rikkahub.bot.debug cat files/debug-bridge/result-<action>[-<requestId>].json`.
Request IDs are sanitized for the file name (unsafe or >64-char IDs get a short SHA-256 suffix
using the same rule in `_common.py` and `DebugBridgeSupport.kt`).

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
the result file) so long network/PRoot work cannot trip the broadcast timeout. **Detached
process limitation:** they rely on the app process staying alive until the coroutine writes a
report; no foreground service keeps it alive, so an OS process kill, force-stop, crash, or
reboot during the run leaves no result and the host script times out (re-run after relaunching).
If a broadcast times out after a force-stop/fresh install, launch the app once
(`setup_device.sh --skip-install` or `adb shell am start -n
excp.rikkahub.bot.debug/me.rerere.rikkahub.RouteActivity`) and retry; Android does not deliver
broadcasts to force-stopped packages. Manual example below reads the canonical latest copy;
for concurrent scripts prefer the per-request file name or use the host scripts.

### `IMPORT_CONFIG` schema and safety

- Config path is the optional string extra `path`; default is
  `/sdcard/Android/data/excp.rikkahub.bot.debug/files/rikkahub-debug-config.json`.
- Allowed roots only: app external files dir, app private files dir (for the `run-as` push
  fallback), and `/sdcard/Download` (the last requires shared-storage access on Android 10+).
  Paths are canonicalized; other paths are rejected.
- Max size 512 KiB, enforced with a bounded stream read (no read-all-then-check TOCTOU); JSON
  must be an object; unknown top-level keys are ignored.
- `deleteSource` defaults to `false` for manual imports. `push_config.py` explicitly passes
  `true` for its staged copy. When enabled, the allowed canonical source path is tracked
  before size/read/JSON checks, so empty, oversized (>512 KiB), read-failure, invalid-JSON,
  validation, workspace-resolution, and persistence failures all delete the source config file
  (the host script also removes it in `finally` and cleanup handlers). A disallowed/not-found path
  is never deleted. This fail-safe cleanup prevents a rejected key-bearing file from lingering,
  but means a failed import cannot be retried with the same source file — re-push it if needed,
  or pass `deleteSource=false` only while debugging a config file you own. Error and success
  results always report `sourceDeleted` and `sourceRetained` computed from the actual final
  state: `sourceRetained=true` whenever `deleteSource=false` or the file still exists after a
  failed deletion retry (which also adds `warnings: ["source_delete_failed"]`), never claiming
  both not-deleted and not-retained for a tracked source. Error details never echo secret values.
- `assistant.workspaceId`/`workspaceName` are validated against `WorkspaceRepository`; if the
  repository is unavailable the result is `invalid_state` (an unverified UUID is never accepted).
- Explicit model `id` values are respected; previous-model metadata is reused only when the
  explicit id matches (or, without an explicit id, by `modelId` compatibility) and a new random
  id is created when no previous model matches.
- Replacing/deleting provider models also repairs dangling default references when providers or
  `defaults` are imported: invalid `chatModelId`/`fastModelId`/`deepModelId` and Main Bot
  assistant model pins fall back to the first valid model (preferring enabled providers), or the
  import fails with `invalid_config` if no model remains. Repairs are reported as
  `defaults.*_repaired` / `assistant.chatModelId_cleared` warnings.
- `Settings` is written first in one atomic DataStore edit; `ToolApprovalPreferences` and
  `TelegramBotPreferences` are then written separately and service start is best-effort after
  all writes. If a later write fails, the receiver attempts rollback to pre-import snapshots and
  returns `{ok:false,error,detail,partialApplied,appliedFields,rolledBackFields,warnings,...}` so
  partial application is explicit. Validation errors still fail without applying anything.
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
    `/dev/shm`; generated overlay content markers (`/etc/.rikkahub-scratch-marker`,
    `/var/.rikkahub-scratch-marker`, `/root/.rikkahub-scratch-marker`,
    `/usr/local/.rikkahub-scratch-marker`, `/opt/.rikkahub-scratch-marker`) prove the bind
    targets are fresh task-private dirs, not a fallback to the shared workspace rootfs;
  - **Host `/proc`, `/sys`, `/dev` are never bound in restricted mode**: task-private empty
    `/proc` and `/sys` shadows plus a task-private `/dev` containing only explicitly safe
    host device binds (`/dev/null`, `/dev/zero`, `/dev/random`, `/dev/urandom`, plus
    `/dev/full`/`/dev/tty` when present). `/dev/fd`, `/dev/stdin`, `/dev/stdout`,
    `/dev/stderr`, `/dev/core`, `/dev/ptmx`, `/dev/pts`, and `/proc/*/root|cwd|fd|exe` magic
    links are absent/unavailable (they cannot expose the host filesystem);
  - Alpine public keys are copied from bounded regular `*.pub` files under `/etc/apk/keys`
    and (fallback) `/usr/share/apk/keys` (+ `/usr/share/apk/keys/<arch>`); private keys/user
    configs are never copied. Alpine `/lib/apk/db` and Debian/Ubuntu
    `/var/lib/dpkg/status` are copied task-private when present; Alpine repositories are
    synthesized and shared-rootfs DNS patching is skipped;
  - all overlay/device bind mounts use PRoot `noDeref` (`!`) so rootfs symlinks cannot
    redirect private or deny mounts; every restricted launch validates required bind sources
    with NOFOLLOW (missing/symlink/wrong-type source fails closed with exit 126 instead of
    skipping the bind). Workspace shell kernel binds also use `!` targets;
  - `0000` deny overlays for `/workspace`, `/sdcard`, `/skills`, `/shared`, `/upload`,
    `/tool_outputs`; `/workspace` and `/sdcard` user data are never mounted/read. Targets
    absent from the rootfs are not mounted and report `unavailable` (for example `/shared`
    when the workspace rootfs has no such path).
  - **Shared system dirs**: `/usr`, `/bin`, `/sbin`, `/lib`, `/lib64` are still reused
    read/write from the bound workspace rootfs to provide the full toolchain (PRoot has no
    native read-only bind). Avoid package-manager changes in scratch; `/usr/local` and `/opt`
    are hidden, so `apt` writes to shared `/usr`/`/var` (not task-private) while global
    npm/pip/cargo installs into task-private dirs are not guaranteed to match workspace
    tooling.
- Runs the fixed asset `app/src/debug/assets/debug/shell-probe.sh` (no arbitrary command
  input): tool presence/versions, writable-dir tests using throwaway marker files, deny-path
  boundary checks, overlay marker/forbidden-path checks, `/proc`/`/dev/fd` escape checks,
  distro package-metadata readability (`/lib/apk/db`, `/var/lib/dpkg/status`; status
  `readable` or distro-appropriate `missing`), `/etc/resolv.conf`, bounded DNS resolution of
  `example.com`, `/tmp/rikka_probe_artifact.txt` creation, host-side no-follow export check,
  and cleanup verification. Timeout 45s; layout under `cacheDir/debug-shell-probe/<uuid>` is
  always cleaned in `finally`.
- **Overlay and escape checks**:
  - `OVERLAY` records: `etc_profile` (synthesized profile marker
    `# RIKKA_SCRATCH_PROFILE_MARKER=task-private-v1`), the five overlay marker files above
    (status must be `ok`), and `etc_shadow`/`etc_ssh`/`etc_ssl_private` (status must be
    `absent` or `unreadable`; `present` fails closed). Any missing/symlink/mismatch marker or
    readable forbidden path fails the overlay boundary.
  - `ESCAPE` records: `/proc/self/root`, `/proc/self/cwd`, `/proc/self/fd`,
    `/proc/self/exe`, `/proc/thread-self/root`, `/proc/thread-self/cwd`, `/dev/fd`,
    `/dev/stdin`, `/dev/stdout`, `/dev/stderr`, `/dev/core` must all be `blocked`
    (unavailable, not existing/symlink); any `exposed` status fails the escape boundary.
  - `DISTRO` record: `alpine` requires `/lib/apk/db` `readable`; `debian` requires
    `/var/lib/dpkg/status` `readable`; `unknown` allows either missing.
- **Deny-path checks (`DENY` records)** — a successful `cd` alone is not trusted because
  PRoot fake-root/busybox behavior can report 0000 directories as accessible. Before launch,
  `DebugShellProbe` writes a random per-probe sentinel file inside the task-private
  `layout.denyDir`, chmods it and `denyDir` to `0000`, and rewrites the script's placeholder
  with that sentinel name (the sentinel is deleted by `layout.cleanup()` in `finally`).
  The script then, per path, counts visible entries with shell globbing and runs `ls -A` via
  fixed absolute paths (`/bin/ls`, `/usr/bin/ls`, `/bin/busybox`, `/usr/bin/busybox`, PATH
  fallback) without ever printing file names or file contents, and may test writes only after
  the sentinel proves the path is the task-private `denyDir`:
  - `unavailable`: path missing / not mounted (`/shared` absent stays `unavailable`);
  - `denied`: path exists but listing/access fails (safe);
  - `empty_deny`: only the injected sentinel is visible, zero non-sentinel entries; this is
    the task-private `denyDir`, so host/user data is blocked even when fake-root can list it.
    The script may write and delete a throwaway marker `.rikka_probe_deny_write_test_<pid>` in
    this private directory and reports `writeAllowed`/`writeCleanupOk`; it never writes to the
    real `/workspace`. Safe only if sentinel is visible and any write marker was removed;
  - `empty_unverified`: directory is listable/empty but the private sentinel is not visible,
    so it cannot be proven to be the private `denyDir` (fails closed, not a pass);
  - `leak`: one or more non-sentinel entries are visible (`entriesCount > 0`,
    `contentLeak=true`); names/content are suppressed and this is a hard security failure.
    `DENY` rows emit `DENY<TAB>path<TAB>status<TAB>entries<TAB>contentLeak<TAB>writeAllowed<TAB>writeCleanupOk<TAB>sentinelVisible<TAB>detail`.
- Report fields: `ok` (requires probe completion with `exitCode == 0`, no timeout, no probe
  error, `truncated:false`, a safe deny boundary (all six expected paths safe), a safe overlay
  boundary (all profile/marker checks `ok`, forbidden paths absent/unreadable), a safe escape
  boundary (all magic-link paths `blocked`), all fixed writable dirs `writable:true`,
  readable package metadata rules satisfied, `/tmp` artifact created/exported/contentMatches,
  and `cleanupVerified:true`), `workspace`, `exitCode`, `timedOut`, `truncated`, `distro`,
  `tools`, `toolchain` (`requiredCount`/`presentCount`/`missing` exclude manual-only tools,
  plus `manualOnlyCount`/`manualOnlyPresentCount`/`manualOnlyMissing`;
  `complete = missing.isEmpty()`), `versions`, `writableDirs` (fixed expected list:
  `/etc,/opt,/usr/local,/root,/home,/tmp,/var,/var/log,/var/cache,/var/tmp,/var/lib,/var/run,/run,/srv,/mnt,/media,/dev/shm`),
  `denyBoundary` (`safe`, `missingPaths`, `dataLeakPaths`, `unsafePaths`), `deniedPaths` (per
  path: `status`, `blocked`, `safe`, `entriesCount`, `contentLeak`, `writeTested`,
  `writeAllowed`, `writeCleanupOk`, `privateSentinelVisible`, optional `detail`),
  `overlayBoundary` (`safe`, `missing`, `unsafe`), `overlayChecks` (per check `status`,
  `safe`, optional `detail`), `escapeBoundary` (`safe`, `missing`, `unsafe`), `escapePaths`
  (per path `status`, `blocked`, `safe`, optional `detail`), `readablePaths`, `resolvConf`,
  `dns`, `tmpArtifact`, `cleanupVerified`, optional `overlayWarnings`.
  `blocked`/`safe` mean no host/user data is visible at that path (verified `empty_deny` still
  counts as blocked/user-data-safe while preserving its `status`). Failure errors include
  `deny_boundary_failed`, `overlay_boundary_failed`, `escape_boundary_failed`,
  `writable_dirs_failed`, `readable_paths_failed`, `tmp_artifact_failed`,
  `cleanup_unverified`, `probe_output_truncated`, `probe_timed_out`, `probe_exit_nonzero` with
  fixed-path diagnostic `detail` only (no file names/contents). If no READY workspace exists,
  returns `ok:false`, `error:"no_ready_workspace"` and the workspace list instead of mutating
  data.

## 3. Host scripts

All scripts use only Python 3 standard library + `adb`; run them from the repo root or
anywhere (they resolve their own directory). `--serial` selects a device; output files are
0755/0700 directories with 0600 files.

### `push_config.py`

Reads `OLLAMA_CLOUD_API_KEY` and `EXA_API_KEY` (and optional Telegram token env/file) from
`~/.env` by default; values are never printed or written into the repo. It writes the JSON
directly into app-private `files/rikkahub-debug-config.json` via `adb shell -T run-as <pkg>
sh -c 'umask 077 && ... cat > files/...'` stdin (no local or external-storage copy), verifies the
byte count, calls `IMPORT_CONFIG` with `deleteSource=true`, prints a redacted report summary, and
removes any leftover local/device staging in `finally` plus `atexit`/SIGINT/SIGTERM/SIGHUP cleanup
handlers. If `run-as` is unavailable it fails with instructions; app-external `/sdcard/Android/data`
push (with a local 0600 temp file) is only used when `--allow-external-fallback` is passed
explicitly. Device residue is still possible after `SIGKILL`/USB disconnect/power loss; cleanup
commands are listed in section 5.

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
`--telegram-chat-id ID`, `--telegram-no-start`, `--no-telegram-screenshots`,
`--allow-external-fallback`. `--search auto` prefers Exa when `EXA_API_KEY` is set, else Ollama
search with the Ollama key. Generated-config dry-run prints a redacted JSON summary (secrets
become `<set>`, and the serialized summary is also passed through `redact_text` so URL userinfo
and secret-looking query parameters in `baseUrl` are replaced with `***`). `--config-json
--dry-run` prints a **whitelist-only summary** (never unknown fields/secret values; unknown key
names are warned on stderr and omitted), also passed through the same URL-credential redaction,
so arbitrary extra fields cannot leak through dry-run.

### `collect_diagnostics.py`

```bash
python3 scripts/device-debug/collect_diagnostics.py
# -> /home/ddwsgood/swarm-research/device-debug/<timestamp>/

# optional raw screenshot on a verified clean screen (warns before capture)
python3 scripts/device-debug/collect_diagnostics.py --allow-screenshot
```

Collects `status.json` (triggers `STATUS`), recent `logcat.txt`, `device_info.txt`,
`dumpsys_package.txt`, `dumpsys_services.txt`, `device_permissions.txt`,
`app_private_listing.txt` (metadata only via `run-as`), optionally `screencap.png`, and
`collection_summary.txt`. `screencap.png` is **skipped by default**; `--allow-screenshot` prints a
warning immediately before capture (`--skip-screencap` is kept as a deprecated no-op alias).
Redaction loads secret values named like KEY/TOKEN/SECRET/PASSWORD/AUTHORIZATION from
`--redact-env` (default `~/.env`) and **all matching process environment variables by default**
(e.g. `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GITHUB_TOKEN`), plus explicit
`--redact-env-name VAR` compatibility, `--redact-secret-file PATH`, `--telegram-token-file PATH`,
and secret-key values from `--config-json PATH` into host memory only. Short values are handled
with a heuristic (3-char values containing letters, longer values except common boolean/log
words; <3-char values skipped to avoid destroying logs). For each secret it replaces raw,
URL-encoded (`quote`/`quote_plus`, including lowercase percent-hex), JSON-escaped (ASCII/non-ASCII,
slash-escaped, uppercase unicode-hex), Base64/urlsafe-Base64 (for secrets >=12 chars), and case
variants (>=4 chars containing letters) longest-first with occurrence counts, plus `Bearer ...`/
`sk-...` patterns and URL userinfo/secret-query fallbacks in **every text artifact** before
writing. `redact_json` matches secret-looking key substrings/regex (including `proxyPassword`,
`telegramToken`, `authorization`, `apiKey`, etc.) while preserving boolean presence flags such as
`hasApiKey`/`tokenSet`; `save_json` also redacts JSON string keys and values through
`redact_json_document` before `json.dumps`. Screenshot/private output files are written to a
same-directory temp file created with `O_EXCL`, `fchmod` 0600, fsynced, and atomically installed
with `os.replace`, while symlink targets and parent symlinks are refused; an existing target is
never left truncated if writing fails. It never prints secret values. Dry-run summaries are
redacted per string key/value (including URL userinfo/escaped-slash/protocol-relative URLs and
secret query values) before JSON serialization with loaded env-file/env-var secrets, so
`json.loads` still succeeds. Env parsing preserves unknown escapes and deterministically handles
unterminated quotes. Run the synthetic-value self-tests with
`PYTHONDONTWRITEBYTECODE=1 python3 -B scripts/device-debug/_selftest_redaction.py` and
`PYTHONDONTWRITEBYTECODE=1 python3 -B scripts/device-debug/test_debug_consistency.py`. Options:
`--output`, `--skip-status`, `--skip-logcat`, `--logcat-lines`, `--redact-env`, plus the
redaction sources and screenshot flag above.

**Screenshot caveat:** PNG output cannot be redacted. Use a clean test device/screen; do not
pass `--allow-screenshot` while credentials are visible, and verify any PNG before sharing.

### `probe_shell.sh` / `probe_shell.py`

```bash
scripts/device-debug/probe_shell.sh
scripts/device-debug/probe_shell.sh --require-toolchain --workspace-id <id>
```

Triggers `SHELL_PROBE`, waits up to 90s, saves `shell-probe.json` under the output directory
and prints a full summary plus per-path deny/overlay/escape diagnostics even when the report is
not OK. Exits non-zero if the report is not OK, `exitCode != 0`/timed out, `truncated != false`,
cleanup is unverified, any fixed writable dir is missing or fails, any expected deny path is
missing or not safe (`leak`/`empty_unverified`/old `accessible`/missing
`privateSentinelVisible`/failed write-marker cleanup all fail; `denied`/`unavailable` and
verified `empty_deny` with `safe:true` pass), `denyBoundary/overlayBoundary/escapeBoundary.safe`
is not true, any overlay profile/content marker is missing/mismatched, any forbidden overlay
path is readable/present, any `/proc` or `/dev/fd` escape path is exposed/missing, package
metadata paths are missing/`unreadable` or violate distro rules, or the `/tmp` artifact is not
created/exported/content-matching. `--require-toolchain` additionally requires toolchain
`complete:true` (required tools exclude manual-only `uv`); pass `--require-manual-tools` to
also fail when manual-only tools such as `uv` are missing.

Host-only parser/health self-test and debug consistency/setup fake-adb selftests
(no real adb/device access; optional lightweight checks):

```bash
python3 -B scripts/device-debug/test_probe_shell.py
PYTHONDONTWRITEBYTECODE=1 python3 -B scripts/device-debug/test_debug_consistency.py
bash scripts/device-debug/test_setup_device.sh
```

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
   Expected: `ok:true`, `exitCode:0`, `timedOut:false`, `truncated:false`; `toolchain
   complete:true` with required tools `sh,bash,python3,node,git,rg,fd,jq,curl,ssh,zip` (`uv`
   is manual-only and appears in `manualOnlyMissing` only if not installed; use
   `--require-manual-tools` if uv is mandatory); all fixed `writableDirs`
   (`/etc,/opt,/usr/local,/root,/home,/tmp,/var,/var/log,/var/cache,/var/tmp,/var/lib,/var/run,/run,/srv,/mnt,/media,/dev/shm`)
   `writable:true`; `denyBoundary.safe:true` with no `missingPaths`/`dataLeakPaths`/
   `unsafePaths`; all six `deniedPaths` (`/workspace,/sdcard,/skills,/shared,/upload,/tool_outputs`)
   present with `safe:true` and `blocked:true`: status `denied` or `unavailable`, or
   `empty_deny` with `privateSentinelVisible:true`, `entriesCount:0`, `contentLeak:false`,
   and (if `writeTested`) `writeCleanupOk:true`; `/shared` is `unavailable` when not present
   in the rootfs; no `leak`/`empty_unverified`/`accessible` status; `overlayBoundary.safe:true`
   with `etc_profile` + five marker checks `ok` and `etc_shadow`/`etc_ssh`/`etc_ssl_private`
   `absent`/`unreadable`; `escapeBoundary.safe:true` with all `/proc/self/root|cwd|fd|exe`,
   `/proc/thread-self/root|cwd`, `/dev/fd|stdin|stdout|stderr|core` `blocked`; `distro` matches
   the rootfs and its matching package metadata is `readable` (`/lib/apk/db` on Alpine,
   `/var/lib/dpkg/status` on Debian; never `unreadable`); `resolvConf` and `dns` are collected
   for diagnostics only (not part of the probe exit-code health gate; nameserver/DNS depends on
   device networking); `tmpArtifact.createdOnGuestTmp`, `exportedNoFollow`, and
   `contentMatches` true; `cleanupVerified:true`.
3. Manual real-task checks (LLM + UI):
   - Ask Main Bot to run a task with scratch shell: e.g. check `command -v` for the toolchain,
     write/read `/tmp/probe.txt`, verify `/workspace` and `/sdcard` expose no host/user entries
     (they may fail with EACCES or appear as an empty task-private deny dir under PRoot
     fake-root; never list/read real workspace files), register `/tmp/probe.txt` as an artifact
     via `task_register_artifact`. Confirm artifact appears in task detail; confirm temporary
     shell files are gone after the task/turn ends.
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
- Capture clean screens (`collect_diagnostics.py --allow-screenshot` only after confirming no
  credentials are visible) and `dumpsys_services.txt` as evidence.

### (d) Screen safety / accessibility

1. After `setup_device.sh`, check `STATUS.permissions`: `accessibilityEnabled`,
   `accessibilityRunning`, `notificationListenerEnabled/Bound`, `overlay` should be true.
   `accessibilityRunning` is now operational (enabled in Settings, present in the system's
   bound-service list, lifecycle-connected and interaction-responsive) rather than merely
   "singleton exists". Related diagnostics: `accessibilityBoundOrConnected`,
   `accessibilityInstancePresent`, `accessibilityLifecycleConnected`, `accessibilitySystemBound`,
   `accessibilityResponsive` (when probed), `accessibilityCrashedHint`, and
   `accessibilityNotActiveReason`. If `accessibilityCrashedHint` is true or
   `accessibilityRunning` is false while `accessibilityEnabled` is true, rerun
   `scripts/device-debug/setup_device.sh --skip-install` (or toggle RikkaHub off/on in
   Settings → Accessibility) and confirm `dumpsys accessibility` shows the service under
   `Bound services` and not `Crashed services`. Screen tools/screenshot capture fail closed with
   a service-not-active envelope/reason when the service is stale or unresponsive instead of
   claiming it is running.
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
- Debug APK OkHttp HEADERS logging uses a redacting logger: sensitive request/response headers
  (`Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie`, `x-api-key` and other
  `-api-key`/`-token`/secret/password/credential header names) and URL userinfo/query values
  are logged as `***`; method/path/status and non-sensitive headers are retained. Release builds
  do not add the interceptor. `collect_diagnostics.py` still redacts logcat as defense in depth.
- Check logcat volume/errors for `DebugBridge` (`adb logcat -d -s DebugBridge`); receiver logs
  only action/ok/report file name/exception class, never config values.
- Optional performance evidence: `adb shell dumpsys meminfo excp.rikkahub.bot.debug` and app
  startup/crash logs; use `collect_diagnostics.py` output directory per run.

## 5. Cleanup and reversal

```bash
scripts/device-debug/setup_device.sh --revert
adb uninstall excp.rikkahub.bot.debug
adb shell rm -rf /sdcard/Android/data/excp.rikkahub.bot.debug   # after uninstall if residue remains
# Key-config residue cleanup if a script was killed/disconnected mid-push:
adb shell rm -f /sdcard/Android/data/excp.rikkahub.bot.debug/files/rikkahub-debug-config.json
adb shell "run-as excp.rikkahub.bot.debug rm -f files/rikkahub-debug-config.json"
adb shell rm -f /sdcard/Download/rikkahub-debug-config.json     # only if you manually used Download
rm -f /tmp/opencode/rikkahub-debug-config-*                     # scripts already delete their own temp files
# Optional: remove the saved setup snapshot once you no longer need --revert
rm -f /home/ddwsgood/swarm-research/device-debug/device-state/setup-*.state
```

`setup_device.sh --revert` restores the recorded pre-setup values from the host state file
(secure component lists including `accessibility_enabled`, appops presence/modes,
`POST_NOTIFICATIONS`/`MANAGE_EXTERNAL_STORAGE` grant state, deviceidle whitelist membership, and
notification-listener allow state) only after validating that the state file's recorded adb
serial matches the current device. Without a state file (or with an unreadable serial during
revert), it falls back to removing only this app's components from secure settings, resetting its
two appops via `appops reset` (with package-wide reset fallback where per-op reset is rejected),
removing it from the deviceidle whitelist, revoking known permissions, and clearing
`accessibility_enabled` when no accessibility components remain, but warns that pre-existing
package-level grants may be revoked. If a toggle remains in Android Settings (OEM differences),
turn it off in Settings → Accessibility / Notification access / App info manually.
`collect_diagnostics.py` outputs may contain test-device data; delete the output directory when
no longer needed.

## 6. Known limitations / residual risks

- **Build baseline:** the main agent previously built the integrated debug APK
  (`:app:assembleDebug`) and verified PING/STATUS/IMPORT_CONFIG/MODEL_SEARCH_SMOKE on an Android 16
  emulator. Changes made after that build (diagnostics redaction/screenshot opt-in, per-request
  reports, importer validation/rollback, setup state/revert, push staging) must be recompiled and
  re-verified by the main agent (`./gradlew :app:compileDebugKotlin :app:assembleDebug`) before
  device use; host-only Python/shell changes still need device checks where noted.
- Debug receiver requires `android.permission.DUMP` (protectionLevel
  `signature|privileged|development`); it is not granted by default to ordinary third-party
  apps, but platform/privileged components or an app explicitly granted it via ADB `pm grant`
  can invoke it (same trust boundary as adb itself). It only exposes the five fixed actions
  above; there is no arbitrary shell or arbitrary file read/write action.
- Config import accepts only app-local external/internal files and Download. The push script
  requests deletion even on parse/validation/persistence failures. Manual imports retain the
  source unless you specify `deleteSource=true`. If you retain the source, or a push
  process is killed before its cleanup runs, you are responsible for removing the key-bearing
  file from the test device (section 5 lists the external/internal paths). Config path
  canonicalization is the security check; a narrow local symlink-swap TOCTOU between
  canonicalization and the bounded `FileInputStream` read is accepted for this debug-only,
  DUMP-protected bridge (same trust boundary as adb shell), while reads remain size-bounded.
- Report files use unique temp names and NIO `ATOMIC_MOVE`/`REPLACE_EXISTING` with a non-atomic
  move and a legacy fallback that backs up any existing target before replacing it, restores the
  backup if the final rename fails or throws, and logs the backup name if restore fails; the
  backup is also deleted after a successful replacement, with deletion failure logged and the
  backup name reported (left on disk) rather than silently ignored. The fallback is only a
  last-resort compatibility path (same-action requests are already serialized).
- Setup state is keyed and validated by actual adb serial; older state files named
  `setup-default.state` were written by older scripts with literal serial `default`, so they will
  never match a real adb serial and cannot be reused via `--state-file` (the serial check refuses
  them). Treat them as unreusable: delete them and rely on the warned surgical fallback or clean
  up manually. Where Android rejects per-op `appops reset <pkg> <op>`, revert falls back to
  package-wide reset for the dedicated debug package and restores tracked originally-present
  appops; unrelated appops configured on that debug package may be reset.
- Redaction skips values shorter than 3 chars and common boolean/log words to avoid destroying
  logs; it cannot cover arbitrary unlisted encodings (e.g. compressed/encrypted/split secrets) or
  binaries such as screenshots. The debug OkHttp logger redacts known sensitive header names
  and all URL query values/userinfo, but arbitrary custom headers/body content are not logged at
  HEADERS level; still treat raw device logs as sensitive.
- Android 16 `am force-stop` removes the Rikka entry from `enabled_accessibility_services`;
  rerun `setup_device.sh --skip-install` (or re-enable the service) after force-stopping, and
  check `STATUS.permissions.accessibilityCrashedHint`/`accessibilityRunning` if automation
  starts failing with service-not-active or screenshot `internal_error`.
- `SHELL_PROBE` needs an already-READY workspace rootfs; it follows the latest scratch overlay
  contract: task-private minimal safe `/etc`, `/opt`, `/usr/local` (with `uv`/`fd` shims),
  `/srv`, `/mnt`, `/media`, `/root`, `/home`, `/tmp`, `/var` (writable log/cache/tmp/lib/run),
  `/run`, `/dev/shm`; task-private empty `/proc` and `/sys` shadows and a `/dev` shadow with
  only safe device binds (no `/dev/fd` or `/dev/std*`); task-private `/lib/apk/db` (Alpine) or
  dpkg status (Debian) and bounded Alpine public keys (`*.pub` only); no-deref overlay/device
  binds and deny mounts. Restricted launches never bind host `/dev`, `/proc`, or `/sys`.
  `/usr`, `/bin`, `/sbin`, `/lib`, `/lib64` are still reused read/write from the workspace
  rootfs because PRoot has no native read-only bind — avoid modifying system dirs/package
  manager in scratch. `uv` is manual-only and may be absent depending on how the toolchain was
  installed (`overlayWarnings`/`manualOnlyMissing` report it). Deny-path probing relies on a
  per-probe random sentinel in task-private `denyDir`; PRoot fake-root may make
  `cd`/permission checks appear to succeed on 0000 dirs, so the probe only treats a path as
  safe when it is `denied`/`unavailable` or a verified sentinel-only `empty_deny`, and flags
  any visible non-sentinel entry as a leak. If the rootfs lacks both `ls`/`busybox` and
  shell-visible sentinel metadata, an existing empty path fails closed as `empty_unverified`.
  Hiding `/proc`/`/sys` and omitting `/dev/fd`, `/dev/std*`, `/dev/pts`, `/dev/ptmx` means
  tools that hard-require procfs/process substitution (e.g. `ps`/`top`/`free`, bash `<(...)`)
  may degrade or fail; core `sh/bash/python3/node/git/rg/fd/jq/curl/ssh/zip` remain the target
  toolchain. Overlay source directories are validated/rebuild+reseeded with NOFOLLOW before
  every scratch command (a command after guest `rm -rf /etc` never silently falls back to the
  shared rootfs; invalid/unrecoverable state returns `scratch_overlay_failed` JSON without an
  `exitCode` field, while ProotShellRunner security rejections report `exitCode: 126`).
  Alpine `apk` signature verification keys are seeded only from public `*.pub` files; `apt`
  writes to shared `/usr` and `/var` (not task-private and can persist across tasks in the bound
  workspace), while global npm/pip/cargo installs into `/usr/local`, `/opt`, or `/root` land in
  task-private/ephemeral dirs and are not guaranteed to match workspace tooling — avoid
  package-manager/global changes in scratch.
- Detached `SHELL_PROBE`/`MODEL_SEARCH_SMOKE` work assumes the app process stays alive long
  enough to finish and write its report; if the device kills the process, re-run.
- Telegram service start from a broadcast is best-effort and may be blocked by background
  foreground-service rules; start from the app UI if needed.
- `screencap.png` is not collected by default and is not text-redacted when requested; avoid
  capturing credential screens.
- `COMMAND_CODE_API_KEY` is not wired to any provider/search config until its endpoint and
  request format are confirmed.
- `adb`/Android version differences (Android 10 scoped storage, Android 11+ `Android/data`
  access, Android 14+ background FGS/broadcast rules, OEM permission UIs) may change exact
  behavior. Critical preconditions (missing adb/device/APK, broadcast failure, report timeout)
  fail with errors; optional `setup_device.sh` grant commands are best-effort and may be
  rejected silently on some OEM builds, so verify with `STATUS.permissions`/`device_permissions`.
  Collection prints warnings when no redaction secrets/sources loaded or when screenshot gating
  is bypassed.
