#!/usr/bin/env bash
# Prepare a test device/emulator for the debug-only ADB bridge and tonight's verification.
# Only touches the debug package's permissions and the two accessibility/notification
# service entries; use --revert to undo those system-setting changes.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PKG="excp.rikkahub.bot.debug"
SERIAL=""
APK=""
SKIP_INSTALL=0
NO_GRANTS=0
DRY_RUN=0
REVERT=0

ACCESSIBILITY_COMP="$PKG/me.rerere.rikkahub.service.RikkaAccessibilityService"
NOTIFICATION_COMP="$PKG/me.rerere.rikkahub.service.RikkaNotificationListenerService"

usage() {
  cat <<'EOF'
Usage: setup_device.sh [options]

Options:
  --serial SERIAL        adb device serial (default: adb's selected device)
  --apk PATH             debug APK path (default: app/build/outputs/apk/debug/*universal*.apk)
  --skip-install         do not install an APK
  --no-grants            only install/start; skip permission and service grants
  --dry-run              print commands without running them
  --revert               remove this script's permission/service grants and exit
  --help                 show this help

No secrets are read or printed by this script.
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --serial) SERIAL="${2:?--serial needs a value}"; shift 2 ;;
    --apk) APK="${2:?--apk needs a value}"; shift 2 ;;
    --skip-install) SKIP_INSTALL=1; shift ;;
    --no-grants) NO_GRANTS=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    --revert) REVERT=1; shift ;;
    --help|-h) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

ADB=(adb)
if [[ -n "$SERIAL" ]]; then
  ADB+=(-s "$SERIAL")
fi

say() { printf '%s\n' "$*"; }

quote_cmd() {
  local out="[dry-run]"
  local arg
  for arg in "$@"; do
    out+=" $(printf '%q' "$arg")"
  done
  printf '%s\n' "$out"
}

adb_run() {
  if [[ "$DRY_RUN" -eq 1 ]]; then
    quote_cmd "${ADB[@]}" "$@"
    return 0
  fi
  "${ADB[@]}" "$@"
}

adb_best_effort() {
  if [[ "$DRY_RUN" -eq 1 ]]; then
    quote_cmd "${ADB[@]}" "$@"
    return 0
  fi
  "${ADB[@]}" "$@" >/dev/null 2>&1 || true
}

check_adb_device() {
  if [[ "$DRY_RUN" -eq 1 ]]; then
    say "[dry-run] adb get-state"
    return 0
  fi
  if ! command -v adb >/dev/null 2>&1; then
    echo "adb was not found in PATH" >&2
    exit 1
  fi
  local state
  state="$("${ADB[@]}" get-state 2>/dev/null | tr -d '\r' || true)"
  if [[ "$state" != "device" ]]; then
    echo "No adb device in 'device' state (got '${state:-none}'). Run 'adb devices' and authorize USB debugging." >&2
    exit 1
  fi
}

get_secure_setting() {
  local key="$1"
  if [[ "$DRY_RUN" -eq 1 ]]; then
    printf ''
    return 0
  fi
  local value
  value="$("${ADB[@]}" shell settings get secure "$key" 2>/dev/null | tr -d '\r' || true)"
  if [[ "$value" == "null" ]]; then
    value=""
  fi
  printf '%s' "$value"
}

append_secure_component() {
  local key="$1"
  local component="$2"
  if [[ "$DRY_RUN" -eq 1 ]]; then
    say "[dry-run] append ${component} to secure ${key}"
    return 0
  fi
  local current new
  current="$(get_secure_setting "$key")"
  case ":${current}:" in
    *":${component}:"*) return 0 ;;
  esac
  if [[ -z "$current" ]]; then
    new="$component"
  else
    new="${current}:${component}"
  fi
  adb_run shell settings put secure "$key" "$new" >/dev/null
}

remove_secure_component() {
  local key="$1"
  local component="$2"
  if [[ "$DRY_RUN" -eq 1 ]]; then
    say "[dry-run] remove ${component} from secure ${key}"
    return 0
  fi
  local current new
  current="$(get_secure_setting "$key")"
  if [[ -z "$current" ]]; then
    return 0
  fi
  new="$(printf '%s' "$current" | tr ':' '\n' | grep -vxF "$component" | paste -sd: - || true)"
  if [[ -z "$new" ]]; then
    adb_run shell settings delete secure "$key" >/dev/null || true
  else
    adb_run shell settings put secure "$key" "$new" >/dev/null
  fi
}

find_apk() {
  if [[ -n "$APK" ]]; then
    if [[ ! -f "$APK" ]]; then
      echo "APK not found: $APK" >&2
      exit 1
    fi
    return 0
  fi
  local candidates=()
  shopt -s nullglob
  local file
  for file in "$ROOT"/app/build/outputs/apk/debug/*.apk; do
    case "$file" in
      *androidTest*) continue ;;
    esac
    candidates+=("$file")
  done
  shopt -u nullglob
  if [[ "${#candidates[@]}" -eq 0 ]]; then
    if [[ "$DRY_RUN" -eq 1 ]]; then
      APK="$ROOT/app/build/outputs/apk/debug/app-universal-debug.apk"
      return 0
    fi
    echo "No debug APK found under $ROOT/app/build/outputs/apk/debug" >&2
    echo "Build it first with: ./gradlew :app:compileDebugKotlin :app:assembleDebug" >&2
    exit 1
  fi
  for file in "${candidates[@]}"; do
    if [[ "$file" == *universal* ]]; then
      APK="$file"
      return 0
    fi
  done
  APK="${candidates[0]}"
}

revert_grants() {
  check_adb_device
  say "Reverting debug bridge permission/service grants for $PKG"
  remove_secure_component "enabled_accessibility_services" "$ACCESSIBILITY_COMP"
  remove_secure_component "enabled_notification_listeners" "$NOTIFICATION_COMP"
  adb_best_effort shell cmd notification disallow_listener "$NOTIFICATION_COMP"
  adb_best_effort shell appops set "$PKG" MANAGE_EXTERNAL_STORAGE default
  adb_best_effort shell appops set "$PKG" SYSTEM_ALERT_WINDOW default
  adb_best_effort shell dumpsys deviceidle whitelist "-$PKG"
  adb_best_effort shell cmd deviceidle whitelist "-$PKG"
  adb_best_effort shell pm revoke "$PKG" android.permission.POST_NOTIFICATIONS
  say "Reverted service/appop/battery grants (permissions are also revocable from Android Settings)."
}

if [[ "$REVERT" -eq 1 ]]; then
  revert_grants
  exit 0
fi

check_adb_device

if [[ "$SKIP_INSTALL" -eq 0 ]]; then
  find_apk
  say "Installing debug APK: $APK"
  if [[ "$DRY_RUN" -eq 1 ]]; then
    quote_cmd "${ADB[@]}" install -r -t "$APK"
  else
    install_output="$("${ADB[@]}" install -r -t "$APK" 2>&1 || true)"
    printf '%s\n' "$install_output"
    if [[ "$install_output" != *"Success"* ]]; then
      echo "APK install failed" >&2
      exit 1
    fi
  fi
else
  say "Skipping APK install (--skip-install)"
fi

if [[ "$NO_GRANTS" -eq 0 ]]; then
  say "Granting debug test permissions/services (reversible with --revert)"
  adb_best_effort shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
  adb_best_effort shell pm grant "$PKG" android.permission.MANAGE_EXTERNAL_STORAGE
  adb_best_effort shell appops set "$PKG" MANAGE_EXTERNAL_STORAGE allow
  adb_best_effort shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow

  append_secure_component "enabled_accessibility_services" "$ACCESSIBILITY_COMP"
  adb_best_effort shell settings put secure accessibility_enabled 1

  append_secure_component "enabled_notification_listeners" "$NOTIFICATION_COMP"
  adb_best_effort shell cmd notification allow_listener "$NOTIFICATION_COMP"

  adb_best_effort shell dumpsys deviceidle whitelist "+$PKG"
  adb_best_effort shell cmd deviceidle whitelist "+$PKG"
else
  say "Skipping grants (--no-grants)"
fi

say "Launching $PKG"
adb_best_effort shell am start -n "$PKG/me.rerere.rikkahub.RouteActivity" \
  -a android.intent.action.MAIN -c android.intent.category.LAUNCHER

if [[ "$DRY_RUN" -eq 0 ]]; then
  pid=""
  for _ in 1 2 3 4 5 6 7 8 9 10; do
    pid="$("${ADB[@]}" shell pidof "$PKG" 2>/dev/null | tr -d '\r' || true)"
    if [[ -n "$pid" ]]; then
      break
    fi
    sleep 0.5
  done
  if [[ -n "$pid" ]]; then
    say "App process is running (pid $pid)."
  else
    say "App process not observed yet; launch $PKG manually once from the launcher."
  fi
fi

say ""
say "Next:"
say "  1. Complete PRoot workspace onboarding in the app if needed (workspace hub)."
say "  2. Run: python3 scripts/device-debug/push_config.py --dry-run"
say "     then: python3 scripts/device-debug/push_config.py"
say "  3. Trigger STATUS/SHELL_PROBE via the scripts or documented adb broadcast commands."
say "Reverse grants later with: scripts/device-debug/setup_device.sh --revert"
say "No port forwarding is required for the debug bridge (existing DeviceSmokeTest manages its own adb reverse)."
