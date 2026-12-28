#!/usr/bin/env bash
# Prepare a test device/emulator for the debug-only ADB bridge and tonight's verification.
# Only touches the debug package's permissions, appops, battery whitelist, and the two
# accessibility/notification service entries. Before changing anything it saves the relevant
# pre-setup values to a host-side 0600 state file (no secrets); --revert restores them.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PKG="excp.rikkahub.bot.debug"
SERIAL=""
APK=""
SKIP_INSTALL=0
NO_GRANTS=0
DRY_RUN=0
REVERT=0
STATE_FILE_OVERRIDE=""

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
  --dry-run              print commands without running them or writing state/device changes;
                         when a device is connected, still validates its adb serial read-only
  --revert               restore the pre-setup state saved on this host and exit
  --state-file PATH      override the saved state file path
                         (default: $DEVICE_DEBUG_OUTPUT_ROOT/device-state/setup-<actual-adb-serial>.state)
  --help                 show this help

No secrets are read or printed by this script. Before install/grants the relevant pre-setup
secure settings, deviceidle whitelist membership, appops presence/modes, and known permission
grants are recorded in a 0600 host-side state file keyed by the actual adb serial (validated on
setup/revert/dry-run; override output root with DEVICE_DEBUG_OUTPUT_ROOT).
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
    --state-file) STATE_FILE_OVERRIDE="${2:?--state-file needs a value}"; shift 2 ;;
    --help|-h) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

STATE_ROOT="${DEVICE_DEBUG_OUTPUT_ROOT:-/home/ddwsgood/swarm-research/device-debug}"
STATE_DIR="$STATE_ROOT/device-state"
STATE_FILE=""
DEVICE_SERIAL=""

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

adb_restore() {
  if [[ "$DRY_RUN" -eq 1 ]]; then
    quote_cmd "${ADB[@]}" "$@"
    return 0
  fi
  if ! "${ADB[@]}" "$@" >/dev/null 2>&1; then
    echo "Warning: restore command failed: adb $*" >&2
  fi
}

check_adb_device() {
  if ! command -v adb >/dev/null 2>&1; then
    if [[ "$DRY_RUN" -eq 1 ]]; then
      say "[dry-run] adb get-state (adb not found; serial check skipped)"
      return 0
    fi
    echo "adb was not found in PATH" >&2
    exit 1
  fi
  if [[ "$DRY_RUN" -eq 1 ]]; then
    say "[dry-run] adb get-state"
    local dry_serial
    dry_serial="$("${ADB[@]}" get-serialno 2>/dev/null | tr -d '\r\n' || true)"
    case "$dry_serial" in
      ""|unknown|*"error"*|*"not found"*) ;;
      *)
        DEVICE_SERIAL="$dry_serial"
        say "[dry-run] connected device serial: $DEVICE_SERIAL"
        ;;
    esac
    return 0
  fi
  local state
  state="$("${ADB[@]}" get-state 2>/dev/null | tr -d '\r' || true)"
  if [[ "$state" != "device" ]]; then
    echo "No adb device in 'device' state (got '${state:-none}'). Run 'adb devices' and authorize USB debugging." >&2
    exit 1
  fi
  local serial
  serial="$("${ADB[@]}" get-serialno 2>/dev/null | tr -d '\r\n' || true)"
  if [[ -z "$serial" || "$serial" == "unknown" ]]; then
    echo "Could not determine connected device serial via adb get-serialno" >&2
    exit 1
  fi
  if [[ -n "$SERIAL" && "$serial" != "$SERIAL" ]]; then
    echo "Requested --serial '$SERIAL' but adb reports connected device serial '$serial'." >&2
    exit 1
  fi
  DEVICE_SERIAL="$serial"
}

get_secure_setting_raw() {
  local key="$1"
  local value
  value="$("${ADB[@]}" shell settings get secure "$key" 2>/dev/null | tr -d '\r' || true)"
  printf '%s' "$value"
}

get_secure_setting() {
  local key="$1"
  if [[ "$DRY_RUN" -eq 1 ]]; then
    printf ''
    return 0
  fi
  local value
  value="$(get_secure_setting_raw "$key")"
  if [[ "$value" == "null" ]]; then
    value=""
  fi
  printf '%s' "$value"
}

component_present() {
  local key="$1"
  local component="$2"
  local current
  current="$(get_secure_setting_raw "$key")"
  case ":${current}:" in
    *":${component}:"*) return 0 ;;
    *) return 1 ;;
  esac
}

permission_granted() {
  local perm="$1"
  local out
  out="$("${ADB[@]}" shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' || true)"
  if printf '%s\n' "$out" | grep -qF "android.permission.${perm}: granted=true"; then
    return 0
  fi
  return 1
}

deviceidle_whitelisted() {
  local out pkg_re
  out="$("${ADB[@]}" shell dumpsys deviceidle whitelist 2>/dev/null | tr -d '\r' || true)"
  pkg_re="${PKG//./\\.}"
  if printf '%s\n' "$out" | grep -Eq "(^|[^A-Za-z0-9_.])${pkg_re}([^A-Za-z0-9_.]|$)"; then
    return 0
  fi
  return 1
}

state_write() {
  local key="$1"
  local value="$2"
  local encoded
  encoded="$(printf '%s' "$value" | base64 | tr -d '\n')"
  printf '%s\t%s\n' "$key" "$encoded"
}

read_state_value() {
  local key="$1"
  local encoded
  encoded="$(awk -F '\t' -v k="$key" '$1 == k { print $2; found=1 } END { exit(found ? 0 : 1) }' "$STATE_FILE")" || return 1
  printf '%s' "$encoded" | base64 -d
}

appops_mode_from_raw() {
  local raw="$1"
  local mode
  mode="$(printf '%s\n' "$raw" | sed -n 's/^[[:space:]]*[A-Za-z_]*: *\([a-z][a-z]*\).*/\1/p' | head -n 1)"
  case "$mode" in
    allow|deny|ignore|foreground|default) printf '%s' "$mode" ;;
    *) printf '' ;;
  esac
}

appops_get_raw() {
  local op="$1"
  "${ADB[@]}" shell appops get "$PKG" "$op" 2>/dev/null | tr -d '\r' || true
}

state_file_serial() {
  read_state_value "serial"
}

validate_state_file_serial() {
  local action="$1"
  [[ -f "$STATE_FILE" ]] || return 0
  local recorded
  if ! recorded="$(state_file_serial 2>/dev/null)"; then
    if [[ "$action" == "revert" ]]; then
      say "Warning: state file $STATE_FILE has no readable device serial; ignoring it and using surgical fallback."
      return 2
    fi
    if [[ "$DRY_RUN" -eq 1 ]]; then
      say "Warning: state file $STATE_FILE has no readable device serial; serial check skipped in dry-run."
      return 0
    fi
    echo "Refusing: state file $STATE_FILE has no readable device serial. Remove it or pass --state-file." >&2
    return 1
  fi
  if [[ -z "$DEVICE_SERIAL" ]]; then
    say "Warning: cannot verify state file serial '$recorded' against current device (no adb serial available in dry-run)."
    return 0
  fi
  if [[ "$recorded" != "$DEVICE_SERIAL" ]]; then
    echo "Refusing: state file $STATE_FILE belongs to device '$recorded', but connected device is '$DEVICE_SERIAL'." >&2
    echo "Connect the matching device, pass the matching --state-file, or remove the stale state file." >&2
    return 1
  fi
  return 0
}

save_state() {
  if [[ "$DRY_RUN" -eq 1 ]]; then
    say "[dry-run] would save pre-setup device state to $STATE_FILE (0600, no secrets)"
    return 0
  fi
  if [[ -z "$DEVICE_SERIAL" ]]; then
    echo "Cannot determine connected device serial; refusing to save state file." >&2
    exit 1
  fi
  if [[ -f "$STATE_FILE" ]]; then
    chmod 600 "$STATE_FILE" 2>/dev/null || true
    say "Keeping existing pre-setup state file: $STATE_FILE"
    return 0
  fi
  mkdir -p "$STATE_DIR" "$(dirname "$STATE_FILE")"
  chmod 700 "$STATE_ROOT" "$STATE_DIR" 2>/dev/null || true
  local old_umask tmp op op_raw op_mode op_present
  old_umask="$(umask)"
  umask 077
  tmp="${STATE_FILE}.tmp.$$"
  {
    state_write "version" "1"
    state_write "serial" "$DEVICE_SERIAL"
    state_write "package" "$PKG"
    state_write "secure.enabled_accessibility_services" "$(get_secure_setting_raw enabled_accessibility_services)"
    state_write "secure.enabled_notification_listeners" "$(get_secure_setting_raw enabled_notification_listeners)"
    state_write "secure.accessibility_enabled" "$(get_secure_setting_raw accessibility_enabled)"
    for op in MANAGE_EXTERNAL_STORAGE SYSTEM_ALERT_WINDOW; do
      op_raw="$(appops_get_raw "$op")"
      op_mode="$(appops_mode_from_raw "$op_raw")"
      if [[ -n "$op_mode" ]]; then op_present=1; else op_present=0; fi
      state_write "appops.$op" "$op_raw"
      state_write "appops.$op.present" "$op_present"
      state_write "appops.$op.mode" "$op_mode"
    done
    state_write "permission.POST_NOTIFICATIONS" "$(permission_granted POST_NOTIFICATIONS && echo 1 || echo 0)"
    state_write "permission.MANAGE_EXTERNAL_STORAGE" "$(permission_granted MANAGE_EXTERNAL_STORAGE && echo 1 || echo 0)"
    state_write "deviceidle_whitelisted" "$(deviceidle_whitelisted && echo 1 || echo 0)"
    state_write "notification_listener_component_present" "$(component_present enabled_notification_listeners "$NOTIFICATION_COMP" && echo 1 || echo 0)"
    state_write "accessibility_component_present" "$(component_present enabled_accessibility_services "$ACCESSIBILITY_COMP" && echo 1 || echo 0)"
  } > "$tmp"
  chmod 600 "$tmp"
  mv "$tmp" "$STATE_FILE"
  chmod 600 "$STATE_FILE"
  umask "$old_umask"
  say "Saved pre-setup device state: $STATE_FILE"
}

restore_secure_setting() {
  local key="$1"
  local original="$2"
  if [[ "$original" == "null" ]]; then
    adb_restore shell settings delete secure "$key"
  else
    adb_restore shell settings put secure "$key" "$original"
  fi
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

restore_appops_from_state() {
  local ops=(MANAGE_EXTERNAL_STORAGE SYSTEM_ALERT_WINDOW)
  local idx op present mode raw after
  local present_flags=() modes=()
  for idx in 0 1; do
    op="${ops[$idx]}"
    present=""
    mode=""
    raw=""
    if present="$(read_state_value "appops.$op.present" 2>/dev/null)"; then
      if [[ "$present" == "1" ]]; then
        mode="$(read_state_value "appops.$op.mode" 2>/dev/null || true)"
        if [[ -z "$mode" ]] && raw="$(read_state_value "appops.$op" 2>/dev/null)"; then
          mode="$(appops_mode_from_raw "$raw")"
        fi
      fi
    elif raw="$(read_state_value "appops.$op" 2>/dev/null)"; then
      mode="$(appops_mode_from_raw "$raw")"
      if [[ -n "$mode" ]]; then present="1"; else present="0"; fi
    else
      present="0"
    fi
    if [[ "$present" != "1" || -z "$mode" ]]; then
      present="0"
      mode=""
    fi
    present_flags[$idx]="$present"
    modes[$idx]="$mode"
  done

  # Prefer the narrow per-op reset form; AOSP currently only implements package-wide reset
  # (rejecting a second argument), so verify the result and fall back to appops reset <pkg>,
  # restoring any originally-present tracked ops afterwards.
  for idx in 0 1; do
    op="${ops[$idx]}"
    if [[ "${present_flags[$idx]}" == "1" ]]; then continue; fi
    if [[ "$DRY_RUN" -eq 1 ]]; then
      quote_cmd "${ADB[@]}" shell appops reset "$PKG" "$op"
    else
      "${ADB[@]}" shell appops reset "$PKG" "$op" >/dev/null 2>&1 || true
    fi
  done
  if [[ "$DRY_RUN" -eq 0 ]]; then
    local need_package_reset=0
    for idx in 0 1; do
      if [[ "${present_flags[$idx]}" == "1" ]]; then continue; fi
      op="${ops[$idx]}"
      after="$(appops_get_raw "$op")"
      if [[ -n "$(appops_mode_from_raw "$after")" ]]; then
        need_package_reset=1
      fi
    done
    if [[ "$need_package_reset" -eq 1 ]]; then
      adb_restore shell appops reset "$PKG"
    fi
  fi
  for idx in 0 1; do
    op="${ops[$idx]}"
    if [[ "${present_flags[$idx]}" == "1" ]]; then
      adb_restore shell appops set "$PKG" "$op" "${modes[$idx]}"
    fi
  done
}

reset_appops_fallback() {
  local ops=(MANAGE_EXTERNAL_STORAGE SYSTEM_ALERT_WINDOW)
  local op after need_package_reset=0
  for op in "${ops[@]}"; do
    if [[ "$DRY_RUN" -eq 1 ]]; then
      quote_cmd "${ADB[@]}" shell appops reset "$PKG" "$op"
    else
      "${ADB[@]}" shell appops reset "$PKG" "$op" >/dev/null 2>&1 || true
    fi
  done
  if [[ "$DRY_RUN" -eq 0 ]]; then
    for op in "${ops[@]}"; do
      after="$(appops_get_raw "$op")"
      if [[ -n "$(appops_mode_from_raw "$after")" ]]; then
        need_package_reset=1
      fi
    done
    if [[ "$need_package_reset" -eq 1 ]]; then
      adb_restore shell appops reset "$PKG"
    fi
  fi
}

revert_grants() {
  local usable="${1:-0}"
  say "Reverting debug bridge permission/service grants for $PKG"
  if [[ "$usable" -eq 1 ]]; then
    say "Restoring pre-setup state from $STATE_FILE"
    local orig perm granted was present remaining
    if orig="$(read_state_value "secure.enabled_accessibility_services")"; then
      restore_secure_setting "enabled_accessibility_services" "$orig"
    else
      remove_secure_component "enabled_accessibility_services" "$ACCESSIBILITY_COMP"
    fi
    if orig="$(read_state_value "secure.enabled_notification_listeners")"; then
      restore_secure_setting "enabled_notification_listeners" "$orig"
    else
      remove_secure_component "enabled_notification_listeners" "$NOTIFICATION_COMP"
    fi
    if orig="$(read_state_value "secure.accessibility_enabled")"; then
      restore_secure_setting "accessibility_enabled" "$orig"
    else
      remaining="$(get_secure_setting enabled_accessibility_services)"
      if [[ -z "$remaining" ]]; then
        adb_restore shell settings delete secure accessibility_enabled
      fi
    fi

    restore_appops_from_state

    for perm in POST_NOTIFICATIONS MANAGE_EXTERNAL_STORAGE; do
      if granted="$(read_state_value "permission.$perm")" && [[ "$granted" == "1" ]]; then
        adb_restore shell pm grant "$PKG" "android.permission.$perm"
      else
        adb_restore shell pm revoke "$PKG" "android.permission.$perm"
      fi
    done

    if was="$(read_state_value "deviceidle_whitelisted")" && [[ "$was" == "1" ]]; then
      say "Package was already battery-whitelisted before setup; preserving it."
    else
      adb_restore shell dumpsys deviceidle whitelist "-$PKG"
      adb_restore shell cmd deviceidle whitelist "-$PKG"
    fi

    if present="$(read_state_value "notification_listener_component_present")" && [[ "$present" == "1" ]]; then
      say "Notification listener component existed before setup; preserving its allow state."
    else
      adb_restore shell cmd notification disallow_listener "$NOTIFICATION_COMP"
    fi
  else
    if [[ -f "$STATE_FILE" ]]; then
      say "Warning: state file $STATE_FILE exists but could not be trusted/validated; using fallback surgical removal."
    else
      say "Warning: no saved state file at $STATE_FILE; using fallback surgical removal."
    fi
    say "Pre-existing package-level grants may be revoked in fallback mode."
    remove_secure_component "enabled_accessibility_services" "$ACCESSIBILITY_COMP"
    remove_secure_component "enabled_notification_listeners" "$NOTIFICATION_COMP"
    adb_restore shell cmd notification disallow_listener "$NOTIFICATION_COMP"
    reset_appops_fallback
    adb_restore shell dumpsys deviceidle whitelist "-$PKG"
    adb_restore shell cmd deviceidle whitelist "-$PKG"
    adb_restore shell pm revoke "$PKG" android.permission.POST_NOTIFICATIONS
    adb_restore shell pm revoke "$PKG" android.permission.MANAGE_EXTERNAL_STORAGE
    local remaining
    remaining="$(get_secure_setting enabled_accessibility_services)"
    if [[ -z "$remaining" ]]; then
      adb_restore shell settings delete secure accessibility_enabled
    fi
  fi
  say "Restored service/appop/battery/permission state where recorded. If a toggle remains in OEM Settings, turn it off manually."
}

check_adb_device

if [[ -n "$STATE_FILE_OVERRIDE" ]]; then
  STATE_FILE="$STATE_FILE_OVERRIDE"
else
  SERIAL_SAFE="$(printf '%s' "${DEVICE_SERIAL:-${SERIAL:-default}}" | tr -c 'A-Za-z0-9._-' '_')"
  STATE_FILE="$STATE_DIR/setup-${SERIAL_SAFE}.state"
fi

if [[ "$REVERT" -eq 1 ]]; then
  STATE_FILE_USABLE=0
  if [[ -f "$STATE_FILE" ]]; then
    rc=0
    validate_state_file_serial revert || rc=$?
    if [[ "$rc" -eq 0 ]]; then
      STATE_FILE_USABLE=1
    elif [[ "$rc" -eq 2 ]]; then
      STATE_FILE_USABLE=0
    else
      exit 1
    fi
  fi
  revert_grants "$STATE_FILE_USABLE"
  exit 0
fi

validate_state_file_serial setup || exit 1

if [[ "$NO_GRANTS" -eq 0 ]]; then
  save_state
fi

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
  say "Granting debug test permissions/services (reversible with --revert using saved state)"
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
say "Saved pre-setup state file (if grants ran): $STATE_FILE"
say "No port forwarding is required for the debug bridge (existing DeviceSmokeTest manages its own adb reverse)."
