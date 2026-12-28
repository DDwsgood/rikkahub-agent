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
                         verifies --serial via read-only adb -s SERIAL get-state, or otherwise reads
                         the reachable device serial with get-serialno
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
STATE_REQUIRED_KEYS=(
  "version"
  "serial"
  "package"
  "secure.enabled_accessibility_services"
  "secure.enabled_notification_listeners"
  "secure.accessibility_enabled"
  "appops.MANAGE_EXTERNAL_STORAGE"
  "appops.MANAGE_EXTERNAL_STORAGE.present"
  "appops.MANAGE_EXTERNAL_STORAGE.mode"
  "appops.SYSTEM_ALERT_WINDOW"
  "appops.SYSTEM_ALERT_WINDOW.present"
  "appops.SYSTEM_ALERT_WINDOW.mode"
  "permission.POST_NOTIFICATIONS"
  "permission.MANAGE_EXTERNAL_STORAGE"
  "deviceidle_whitelisted"
  "notification_listener_component_present"
  "accessibility_component_present"
)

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

adb_output_has_error() {
  local out="${1//$'\r'/}"
  [[ -n "${out//[[:space:]]/}" ]] || return 1
  printf '%s\n' "$out" | grep -Eiq \
    '^[[:space:]]*(error|exception|java\.|android\.os\.|securityexception|permission denial|can.t find service|unknown command|usage:|failed|failure|not found|no such file)'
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
    if [[ -n "$SERIAL" ]]; then
      # Verify the explicitly selected serial actually exists via a read-only query.
      local dry_state
      dry_state="$("${ADB[@]}" get-state 2>/dev/null | tr -d '\r' || true)"
      if [[ "$dry_state" != "device" ]]; then
        echo "Requested --serial '$SERIAL' is not an available adb device in 'device' state (got '${dry_state:-none}')." >&2
        exit 1
      fi
      local dry_requested_serial
      dry_requested_serial="$("${ADB[@]}" get-serialno 2>/dev/null | tr -d '\r\n' || true)"
      case "$dry_requested_serial" in
        ""|unknown|*"error"*|*"not found"*) ;;
        *)
          if [[ "$dry_requested_serial" != "$SERIAL" ]]; then
            echo "Requested --serial '$SERIAL' but adb reports connected device serial '$dry_requested_serial'." >&2
            exit 1
          fi
          ;;
      esac
      DEVICE_SERIAL="$SERIAL"
      say "[dry-run] connected device serial: $DEVICE_SERIAL"
      return 0
    fi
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
  local line stripped lower
  while IFS= read -r line; do
    line="${line//$'\r'/}"
    stripped="$line"
    stripped="${stripped#"${stripped%%[![:space:]]*}"}"
    stripped="${stripped%"${stripped##*[![:space:]]}"}"
    # Android 15/16 may prefix lines with "Uid mode:" or "Default mode:" and print both
    # Uid mode and package mode lines. Strip those prefixes and take the first valid mode.
    lower="${stripped,,}"
    while [[ "$lower" =~ ^(uid|default)[[:space:]]+mode:[[:space:]]* ]]; do
      stripped="${stripped#*:}"
      stripped="${stripped#"${stripped%%[![:space:]]*}"}"
      lower="${stripped,,}"
    done
    if [[ "$lower" =~ (^|[^a-z])(allow|deny|ignore|foreground|default)([^a-z]|$) ]]; then
      printf '%s' "${BASH_REMATCH[2]}"
      return 0
    fi
  done <<< "$raw"
  return 0
}

appops_output_is_no_operations() {
  local trimmed="${1//$'\r'/}"
  trimmed="${trimmed#"${trimmed%%[![:space:]]*}"}"
  trimmed="${trimmed%"${trimmed##*[![:space:]]}"}"
  [[ "$trimmed" == "No operations." ]]
}

appops_get_raw() {
  local op="$1" out
  if ! out="$("${ADB[@]}" shell appops get "$PKG" "$op" 2>/dev/null)"; then
    return 1
  fi
  printf '%s' "${out//$'\r'/}"
}

appops_get_raw_snapshot() {
  local op="$1" out
  if ! out="$("${ADB[@]}" shell appops get "$PKG" "$op" 2>/dev/null)"; then
    echo "Failed to read appops $op from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  out="${out//$'\r'/}"
  if [[ -z "${out//[[:space:]]/}" ]]; then
    echo "Empty appops output for $op from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  if adb_output_has_error "$out"; then
    echo "Error reading appops $op from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  printf '%s' "$out"
}

get_secure_setting_snapshot() {
  local key="$1" value
  if ! value="$("${ADB[@]}" shell settings get secure "$key" 2>/dev/null)"; then
    echo "Failed to read secure setting $key from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  value="${value//$'\r'/}"
  if [[ -z "${value//[[:space:]]/}" ]]; then
    echo "Empty secure setting output for $key from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  if adb_output_has_error "$value"; then
    echo "Error reading secure setting $key from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  printf '%s' "$value"
}

permission_state_snapshot() {
  local perm="$1" out
  if ! out="$("${ADB[@]}" shell dumpsys package "$PKG" 2>/dev/null)"; then
    echo "Failed to read package permissions for $PKG from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  out="${out//$'\r'/}"
  if [[ -z "${out//[[:space:]]/}" ]]; then
    echo "Empty package permission output for $PKG from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  if [[ "$out" == *"Unable to find package"* ]]; then
    printf '0'
    return 0
  fi
  if adb_output_has_error "$out"; then
    echo "Error reading package permissions for $PKG from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  if [[ "$out" != *"Package ["* && "$out" != *"android.permission."* ]]; then
    echo "Unexpected package permission output for $PKG from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  if printf '%s\n' "$out" | grep -qF "android.permission.${perm}: granted=true"; then
    printf '1'
  else
    printf '0'
  fi
}

deviceidle_whitelisted_snapshot() {
  local out pkg_re
  if ! out="$("${ADB[@]}" shell dumpsys deviceidle whitelist 2>/dev/null)"; then
    echo "Failed to read deviceidle whitelist from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  out="${out//$'\r'/}"
  if [[ -z "${out//[[:space:]]/}" ]]; then
    echo "Empty deviceidle whitelist output from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  if adb_output_has_error "$out"; then
    echo "Error reading deviceidle whitelist from $DEVICE_SERIAL; aborting state snapshot." >&2
    return 1
  fi
  pkg_re="${PKG//./\\.}"
  if printf '%s\n' "$out" | grep -Eq "(^|[^A-Za-z0-9_.])${pkg_re}([^A-Za-z0-9_.]|$)"; then
    printf '1'
  else
    printf '0'
  fi
}

normalize_path_lexical() {
  local raw="$1"
  if [[ -z "$raw" ]]; then
    printf '%s' ""
    return 0
  fi
  if command -v realpath >/dev/null 2>&1; then
    realpath -ms -- "$raw"
    return 0
  fi
  local path="$raw"
  [[ "$path" == /* ]] || path="$PWD/$path"
  local -a parts out_parts=()
  local IFS='/'
  read -r -a parts <<< "$path"
  local part
  for part in "${parts[@]}"; do
    case "$part" in
      ""|".") continue ;;
      "..")
        if [[ "${#out_parts[@]}" -gt 0 ]]; then
          unset 'out_parts[${#out_parts[@]}-1]'
        fi
        ;;
      *) out_parts+=("$part") ;;
    esac
  done
  local result=""
  for part in "${out_parts[@]}"; do
    result="${result}/${part}"
  done
  [[ -n "$result" ]] || result="/"
  printf '%s' "$result"
}

validate_path_no_symlink_ancestors() {
  local raw="$1" label="$2"
  local normalized raw_abs current="" part
  normalized="$(normalize_path_lexical "$raw")"
  # First walk the raw components so a symlink before a ".." segment is still rejected.
  raw_abs="$raw"
  [[ "$raw_abs" == /* ]] || raw_abs="$PWD/$raw_abs"
  local IFS='/'
  local -a raw_parts
  read -r -a raw_parts <<< "$raw_abs"
  for part in "${raw_parts[@]}"; do
    if [[ -z "$part" || "$part" == "." ]]; then
      continue
    fi
    if [[ "$part" == ".." ]]; then
      current="$(dirname "$current")"
      continue
    fi
    current="${current}/${part}"
    if [[ -L "$current" ]]; then
      echo "Refusing $label path with a symlink ancestor: $current" >&2
      return 1
    fi
  done
  # Then walk the lexically normalized path, identifying the final segment by index so paths
  # containing ".", ".." or repeated slashes do not misclassify the final file as an ancestor.
  local -a parts
  read -r -a parts <<< "$normalized"
  current=""
  local index last_index=-1
  for ((index=0; index<${#parts[@]}; index++)); do
    if [[ -n "${parts[$index]}" && "${parts[$index]}" != "." ]]; then
      last_index=$index
    fi
  done
  for ((index=0; index<${#parts[@]}; index++)); do
    part="${parts[$index]}"
    if [[ -z "$part" || "$part" == "." ]]; then
      continue
    fi
    current="${current}/${part}"
    if [[ -L "$current" ]]; then
      echo "Refusing $label path with a symlink ancestor: $current" >&2
      return 1
    fi
    if [[ "$index" -ne "$last_index" && -e "$current" && ! -d "$current" ]]; then
      echo "Refusing $label path with a non-directory ancestor: $current" >&2
      return 1
    fi
  done
}

validate_state_file_path() {
  # Check the raw path (including any symlink before "..") before lexically normalizing it.
  if ! validate_path_no_symlink_ancestors "$STATE_FILE" "--state-file"; then
    exit 1
  fi
  local normalized
  normalized="$(normalize_path_lexical "$STATE_FILE")"
  if [[ -z "$normalized" || "$normalized" != /* ]]; then
    echo "Refusing invalid --state-file path: $STATE_FILE" >&2
    exit 1
  fi
  STATE_FILE="$normalized"
  if [[ -L "$STATE_FILE" ]]; then
    echo "Refusing --state-file path that is a symlink: $STATE_FILE" >&2
    exit 1
  fi
  if [[ -d "$STATE_FILE" ]]; then
    echo "Refusing --state-file path that is a directory: $STATE_FILE" >&2
    exit 1
  fi
  if [[ -e "$STATE_FILE" && ! -f "$STATE_FILE" ]]; then
    echo "Refusing --state-file path that is not a regular file: $STATE_FILE" >&2
    exit 1
  fi
  local parent
  parent="$(dirname "$STATE_FILE")"
  if [[ -L "$parent" || ( -e "$parent" && ! -d "$parent" ) ]]; then
    echo "Refusing --state-file parent that is a symlink or not a directory: $parent" >&2
    exit 1
  fi
}

state_file_corrupt() {
  local action="$1" reason="$2"
  if [[ "$action" == "revert" ]]; then
    say "Warning: state file $STATE_FILE $reason; ignoring it and using surgical fallback."
    return 2
  fi
  echo "Refusing: state file $STATE_FILE $reason." >&2
  return 1
}

state_value_in_set() {
  local value="$1"
  shift
  local candidate
  for candidate in "$@"; do
    if [[ "$value" == "$candidate" ]]; then
      return 0
    fi
  done
  return 1
}

validate_state_file_integrity() {
  local action="$1"
  [[ -f "$STATE_FILE" ]] || return 0
  local line seen_key key
  local -A seen_keys=()
  while IFS= read -r line || [[ -n "$line" ]]; do
    [[ -z "$line" ]] && continue
    if [[ "$line" != *$'\t'* ]]; then
      state_file_corrupt "$action" "contains a malformed line" || return $?
    fi
    seen_key="${line%%$'\t'*}"
    if [[ -z "$seen_key" ]]; then
      state_file_corrupt "$action" "contains an empty field name" || return $?
    fi
    if [[ -n "${seen_keys[$seen_key]+x}" ]]; then
      state_file_corrupt "$action" "contains duplicate field '$seen_key'" || return $?
    fi
    seen_keys[$seen_key]=1
  done < "$STATE_FILE"
  local version
  if ! version="$(read_state_value "version" 2>/dev/null)" || [[ "$version" != "1" ]]; then
    if [[ "$action" == "revert" ]]; then
      say "Warning: state file $STATE_FILE has missing or unsupported version; ignoring it and using surgical fallback."
      return 2
    fi
    echo "Refusing: state file $STATE_FILE has missing or unsupported version (expected version=1)." >&2
    return 1
  fi
  for key in "${STATE_REQUIRED_KEYS[@]}"; do
    if ! read_state_value "$key" >/dev/null 2>&1; then
      if [[ "$action" == "revert" ]]; then
        say "Warning: state file $STATE_FILE is missing required field '$key'; ignoring it and using surgical fallback."
        return 2
      fi
      echo "Refusing: state file $STATE_FILE is missing required field '$key'." >&2
      return 1
    fi
  done
  local package serial secure_value op raw present mode perm perm_value
  package="$(read_state_value "package" 2>/dev/null || true)"
  if [[ "$package" != "$PKG" ]]; then
    state_file_corrupt "$action" "has unexpected package field" || return $?
  fi
  serial="$(read_state_value "serial" 2>/dev/null || true)"
  if [[ -z "$serial" ]]; then
    state_file_corrupt "$action" "has an empty serial field" || return $?
  fi
  for key in \
    secure.enabled_accessibility_services \
    secure.enabled_notification_listeners \
    secure.accessibility_enabled; do
    secure_value="$(read_state_value "$key" 2>/dev/null || true)"
    if [[ -z "$secure_value" ]]; then
      state_file_corrupt "$action" "has an empty field '$key'" || return $?
    fi
  done
  for op in MANAGE_EXTERNAL_STORAGE SYSTEM_ALERT_WINDOW; do
    raw="$(read_state_value "appops.$op" 2>/dev/null || true)"
    if [[ -z "${raw//[[:space:]]/}" ]]; then
      state_file_corrupt "$action" "has an empty appops snapshot for $op" || return $?
    fi
    present="$(read_state_value "appops.$op.present" 2>/dev/null || true)"
    if ! state_value_in_set "$present" "0" "1"; then
      state_file_corrupt "$action" "has invalid appops presence for $op" || return $?
    fi
    mode="$(read_state_value "appops.$op.mode" 2>/dev/null || true)"
    if ! state_value_in_set "$mode" "" "allow" "deny" "ignore" "foreground" "default"; then
      state_file_corrupt "$action" "has invalid appops mode for $op" || return $?
    fi
    if [[ "$present" == "1" && -z "$mode" ]]; then
      state_file_corrupt "$action" "has missing appops mode for $op" || return $?
    fi
  done
  for perm in POST_NOTIFICATIONS MANAGE_EXTERNAL_STORAGE; do
    perm_value="$(read_state_value "permission.$perm" 2>/dev/null || true)"
    if ! state_value_in_set "$perm_value" "0" "1"; then
      state_file_corrupt "$action" "has invalid permission state for $perm" || return $?
    fi
  done
  for key in \
    deviceidle_whitelisted \
    notification_listener_component_present \
    accessibility_component_present; do
    secure_value="$(read_state_value "$key" 2>/dev/null || true)"
    if ! state_value_in_set "$secure_value" "0" "1"; then
      state_file_corrupt "$action" "has invalid flag field '$key'" || return $?
    fi
  done
  return 0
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
  if ! validate_path_no_symlink_ancestors "$STATE_FILE" "--state-file"; then
    return 1
  fi
  if [[ -f "$STATE_FILE" ]]; then
    chmod 600 "$STATE_FILE" 2>/dev/null || true
    say "Keeping existing pre-setup state file: $STATE_FILE"
    return 0
  fi
  # Read every critical value strictly before creating the temp/state file. A transient adb
  # failure must abort instead of writing an incomplete snapshot that later reverts wrong state.
  local secure_accessibility secure_notification secure_enabled
  secure_accessibility="$(get_secure_setting_snapshot enabled_accessibility_services)" || return 1
  secure_notification="$(get_secure_setting_snapshot enabled_notification_listeners)" || return 1
  secure_enabled="$(get_secure_setting_snapshot accessibility_enabled)" || return 1
  local manage_raw alert_raw manage_mode alert_mode manage_present alert_present
  manage_raw="$(appops_get_raw_snapshot MANAGE_EXTERNAL_STORAGE)" || return 1
  alert_raw="$(appops_get_raw_snapshot SYSTEM_ALERT_WINDOW)" || return 1
  manage_mode="$(appops_mode_from_raw "$manage_raw")"
  if [[ -n "$manage_mode" ]]; then manage_present=1; else manage_present=0; fi
  alert_mode="$(appops_mode_from_raw "$alert_raw")"
  if [[ -n "$alert_mode" ]]; then alert_present=1; else alert_present=0; fi
  local perm_post perm_manage whitelisted listener_present accessibility_present
  perm_post="$(permission_state_snapshot POST_NOTIFICATIONS)" || return 1
  perm_manage="$(permission_state_snapshot MANAGE_EXTERNAL_STORAGE)" || return 1
  whitelisted="$(deviceidle_whitelisted_snapshot)" || return 1
  case ":${secure_notification}:" in
    *":${NOTIFICATION_COMP}:"*) listener_present=1 ;;
    *) listener_present=0 ;;
  esac
  case ":${secure_accessibility}:" in
    *":${ACCESSIBILITY_COMP}:"*) accessibility_present=1 ;;
    *) accessibility_present=0 ;;
  esac

  local old_umask tmpdir tmp tmp_ok=1
  old_umask="$(umask)"
  umask 077
  if ! mkdir -p "$STATE_DIR" "$(dirname "$STATE_FILE")"; then
    umask "$old_umask"
    echo "Cannot create state directory" >&2
    return 1
  fi
  chmod 700 "$STATE_ROOT" "$STATE_DIR" 2>/dev/null || true
  if ! tmpdir="$(mktemp -d "${STATE_FILE}.tmp.XXXXXX")"; then
    umask "$old_umask"
    echo "Failed to create temporary state directory" >&2
    return 1
  fi
  tmp="${tmpdir}/state"
  if ( set -C; {
      state_write "version" "1"
      state_write "serial" "$DEVICE_SERIAL"
      state_write "package" "$PKG"
      state_write "secure.enabled_accessibility_services" "$secure_accessibility"
      state_write "secure.enabled_notification_listeners" "$secure_notification"
      state_write "secure.accessibility_enabled" "$secure_enabled"
      state_write "appops.MANAGE_EXTERNAL_STORAGE" "$manage_raw"
      state_write "appops.MANAGE_EXTERNAL_STORAGE.present" "$manage_present"
      state_write "appops.MANAGE_EXTERNAL_STORAGE.mode" "$manage_mode"
      state_write "appops.SYSTEM_ALERT_WINDOW" "$alert_raw"
      state_write "appops.SYSTEM_ALERT_WINDOW.present" "$alert_present"
      state_write "appops.SYSTEM_ALERT_WINDOW.mode" "$alert_mode"
      state_write "permission.POST_NOTIFICATIONS" "$perm_post"
      state_write "permission.MANAGE_EXTERNAL_STORAGE" "$perm_manage"
      state_write "deviceidle_whitelisted" "$whitelisted"
      state_write "notification_listener_component_present" "$listener_present"
      state_write "accessibility_component_present" "$accessibility_present"
    } > "$tmp" ); then
    if [[ -L "$tmp" || ! -f "$tmp" ]]; then
      echo "Refusing unsafe temporary state file" >&2
      tmp_ok=0
    elif ! chmod 600 "$tmp"; then
      echo "Failed to secure temporary state file" >&2
      tmp_ok=0
    elif ! mv -T "$tmp" "$STATE_FILE"; then
      echo "Failed to install state file" >&2
      tmp_ok=0
    elif [[ ! -f "$STATE_FILE" || -L "$STATE_FILE" ]]; then
      echo "Refusing unsafe installed state file" >&2
      tmp_ok=0
    elif ! chmod 600 "$STATE_FILE"; then
      echo "Failed to secure state file" >&2
      tmp_ok=0
    fi
  else
    echo "Failed to write temporary state file" >&2
    tmp_ok=0
  fi
  rm -rf -- "$tmpdir"
  umask "$old_umask"
  if [[ "$tmp_ok" -ne 1 ]]; then
    return 1
  fi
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

accessibility_dumpsys_output() {
  local out
  if ! out="$("${ADB[@]}" shell dumpsys accessibility 2>/dev/null)"; then
    return 1
  fi
  out="${out//$'\r'/}"
  if [[ -z "${out//[[:space:]]/}" ]]; then
    return 1
  fi
  if adb_output_has_error "$out"; then
    return 1
  fi
  printf '%s' "$out"
}

accessibility_bound_block() {
  awk '
    index($0, "Enabled services:") { grab = 0; next }
    index($0, "Bound services:{") { grab = 1 }
    grab { print }
  '
}

accessibility_crashed_block() {
  awk '
    index($0, "Client list info:") { grab = 0 }
    index($0, "Crashed services:") { grab = 1 }
    grab { print }
  '
}

accessibility_service_crashed() {
  local out="$1" block
  block="$(printf '%s\n' "$out" | accessibility_crashed_block)"
  printf '%s\n' "$block" | grep -Fq "$ACCESSIBILITY_COMP" ||
    printf '%s\n' "$block" | grep -Fq "RikkaAccessibilityService"
}

accessibility_service_bound() {
  local out="$1" block
  block="$(printf '%s\n' "$out" | accessibility_bound_block)"
  printf '%s\n' "$block" | grep -Fq "$ACCESSIBILITY_COMP" ||
    printf '%s\n' "$block" | grep -Fq "RikkaAccessibilityService" ||
    printf '%s\n' "$block" | grep -Fq "label=Rikkahub Bot"
}

# Verify the Rikka accessibility service is actually bound (not crashed/stale) after setup.
# Only the Rikka entry is toggled in enabled_accessibility_services; other user services are
# preserved untouched. Skipped with --no-grants/--dry-run.
ensure_accessibility_service_bound() {
  if [[ "${NO_GRANTS:-0}" -ne 0 ]]; then
    say "Skipping accessibility bind check (--no-grants)"
    return 0
  fi
  if [[ "$DRY_RUN" -eq 1 ]]; then
    say "[dry-run] adb shell dumpsys accessibility (verify Rikka service is bound, not crashed; reconnect only the Rikka entry if needed)"
    return 0
  fi
  local enabled out crashed bound waits state_detail
  enabled="$(get_secure_setting enabled_accessibility_services)"
  case ":${enabled}:" in
    *":${ACCESSIBILITY_COMP}:"*) ;;
    *)
      echo "Warning: Rikka accessibility service is not listed in enabled_accessibility_services; re-adding only the Rikka entry." >&2
      append_secure_component "enabled_accessibility_services" "$ACCESSIBILITY_COMP"
      adb_best_effort shell settings put secure accessibility_enabled 1
      ;;
  esac
  waits=0
  while true; do
    if ! out="$(accessibility_dumpsys_output)"; then
      echo "Warning: could not read dumpsys accessibility; skipping Rikka bind/crash verification." >&2
      return 0
    fi
    crashed=0
    bound=0
    if accessibility_service_crashed "$out"; then crashed=1; fi
    if accessibility_service_bound "$out"; then bound=1; fi
    if [[ "$crashed" -eq 0 && "$bound" -eq 1 ]]; then
      return 0
    fi
    # Binding can be asynchronous right after settings/launch; wait briefly unless the OS
    # already reported the service as crashed.
    if [[ "$crashed" -eq 1 || "$waits" -ge 4 ]]; then
      break
    fi
    waits=$((waits + 1))
    sleep 0.5
  done
  state_detail="not bound"
  if [[ "$crashed" -eq 1 ]]; then
    state_detail="crashed"
  fi
  echo "Warning: Rikka accessibility service is enabled but ${state_detail}; reconnecting by toggling only the Rikka entry in enabled_accessibility_services." >&2
  remove_secure_component "enabled_accessibility_services" "$ACCESSIBILITY_COMP"
  append_secure_component "enabled_accessibility_services" "$ACCESSIBILITY_COMP"
  adb_best_effort shell settings put secure accessibility_enabled 1
  waits=0
  while true; do
    if out="$(accessibility_dumpsys_output)"; then
      if accessibility_service_bound "$out" && ! accessibility_service_crashed "$out"; then
        say "Reconnected Rikka accessibility service (bound and not crashed)."
        return 0
      fi
    fi
    if [[ "$waits" -ge 6 ]]; then
      break
    fi
    waits=$((waits + 1))
    sleep 0.5
  done
  echo "Warning: Rikka accessibility service is still not bound after reconnect; toggle RikkaHub off/on in Settings → Accessibility or rerun setup." >&2
  return 0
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
    local need_package_reset=0 after_mode
    for idx in 0 1; do
      if [[ "${present_flags[$idx]}" == "1" ]]; then continue; fi
      op="${ops[$idx]}"
      if ! after="$(appops_get_raw "$op")"; then
        echo "Warning: failed to verify appops reset for $op; using package-wide reset fallback." >&2
        need_package_reset=1
        continue
      fi
      after_mode="$(appops_mode_from_raw "$after")"
      if [[ -n "$after_mode" ]]; then
        need_package_reset=1
      elif ! appops_output_is_no_operations "$after"; then
        echo "Warning: unexpected appops verification output for $op; using package-wide reset fallback." >&2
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
    local after_mode
    for op in "${ops[@]}"; do
      if ! after="$(appops_get_raw "$op")"; then
        echo "Warning: failed to verify appops reset for $op; using package-wide reset fallback." >&2
        need_package_reset=1
        continue
      fi
      after_mode="$(appops_mode_from_raw "$after")"
      if [[ -n "$after_mode" ]]; then
        need_package_reset=1
      elif ! appops_output_is_no_operations "$after"; then
        echo "Warning: unexpected appops verification output for $op; using package-wide reset fallback." >&2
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

if [[ "${SETUP_DEVICE_TEST_SOURCE_ONLY:-0}" == "1" ]]; then
  return 0 2>/dev/null || exit 0
fi

check_adb_device

if [[ -n "$STATE_FILE_OVERRIDE" ]]; then
  STATE_FILE="$STATE_FILE_OVERRIDE"
else
  SERIAL_SAFE="$(printf '%s' "${DEVICE_SERIAL:-${SERIAL:-default}}" | tr -c 'A-Za-z0-9._-' '_')"
  STATE_FILE="$STATE_DIR/setup-${SERIAL_SAFE}.state"
fi
validate_state_file_path

if [[ "$REVERT" -eq 1 ]]; then
  STATE_FILE_USABLE=0
  if [[ -f "$STATE_FILE" ]]; then
    rc=0
    validate_state_file_integrity revert || rc=$?
    if [[ "$rc" -eq 0 ]]; then
      validate_state_file_serial revert || rc=$?
    fi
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

validate_state_file_integrity setup || exit 1
validate_state_file_serial setup || exit 1

if [[ "$NO_GRANTS" -eq 0 ]]; then
  save_state || exit 1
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

ensure_accessibility_service_bound

say ""
say "Next:"
say "  1. Complete PRoot workspace onboarding in the app if needed (workspace hub)."
say "  2. Run: python3 scripts/device-debug/push_config.py --dry-run"
say "     then: python3 scripts/device-debug/push_config.py"
say "  3. Trigger STATUS/SHELL_PROBE via the scripts or documented adb broadcast commands."
say "Reverse grants later with: scripts/device-debug/setup_device.sh --revert"
say "Saved pre-setup state file (if grants ran): $STATE_FILE"
say "No port forwarding is required for the debug bridge (existing DeviceSmokeTest manages its own adb reverse)."
