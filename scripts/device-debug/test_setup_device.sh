#!/usr/bin/env bash
# Host-only fake-adb self-tests for setup_device.sh (no real adb/device access).
# Run: bash scripts/device-debug/test_setup_device.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SETUP="$SCRIPT_DIR/setup_device.sh"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/opencode-setup-selftest.XXXXXX")"
cleanup() { rm -rf "$TMP"; }
trap cleanup EXIT
# Non-interactive bash sources BASH_ENV=/etc/environment on this host, which resets PATH and
# could resolve the real adb instead of our fake. Disable it before spawning child scripts.
export BASH_ENV=/dev/null
mkdir -p "$TMP/bin" "$TMP/logs" "$TMP/state" "$TMP/out"

fail() { echo "FAIL: $*" >&2; exit 1; }
check_eq() { [[ "$1" == "$2" ]] || fail "expected [$2], got [$1] ($3)"; }

# Fake adb: deterministic read responses, failure injection, and an invocation log.
cat > "$TMP/bin/adb" <<'ADB'
#!/bin/bash
set -euo pipefail
log="${FAKE_ADB_LOG:?FAKE_ADB_LOG missing}"
printf '%s\n' "$*" >> "$log"
requested_serial=""
if [[ "${1:-}" == "-s" ]]; then
  requested_serial="${2:-}"
  shift 2
fi
connected_serial="${FAKE_ADB_SERIAL:-FAKESERIAL}"
if [[ -n "$requested_serial" && "$requested_serial" != "$connected_serial" ]]; then
  printf "adb: device '%s' not found\n" "$requested_serial" >&2
  exit 1
fi
cmd="${1:-}"; shift || true
case "$cmd" in
  get-state)
    printf 'device\n'
    ;;
  get-serialno)
    printf '%s\n' "${FAKE_ADB_SERIAL:-FAKESERIAL}"
    ;;
  shell)
    joined="$*"
    case "$joined" in
      "settings get secure "*)
        key="${joined##* }"
        if [[ "${FAKE_FAIL_READ:-}" == "settings" ]]; then exit 1; fi
        if [[ -n "${FAKE_SECURE_ERROR:-}" ]]; then
          printf '%s\n' "$FAKE_SECURE_ERROR"
          exit 0
        fi
        case "$key" in
          enabled_accessibility_services)
            if [[ -n "${FAKE_ACCESSIBILITY_SETTING_FILE:-}" ]]; then
              if [[ -f "$FAKE_ACCESSIBILITY_SETTING_FILE" ]]; then
                cat "$FAKE_ACCESSIBILITY_SETTING_FILE"
                printf '\n'
              else
                printf 'null\n'
              fi
            else
              printf '%s\n' "${FAKE_SECURE_ACCESSIBILITY:-null}"
            fi
            ;;
          enabled_notification_listeners) printf '%s\n' "${FAKE_SECURE_NOTIFICATION:-null}" ;;
          accessibility_enabled) printf '%s\n' "${FAKE_SECURE_ACCESSIBILITY_ENABLED:-null}" ;;
          *) printf 'null\n' ;;
        esac
        ;;
      "appops get "*)
        op="${joined##* }"
        if [[ "${FAKE_FAIL_READ:-}" == "appops" || "${FAKE_FAIL_READ:-}" == "appops:$op" ]]; then
          exit 1
        fi
        if [[ -n "${FAKE_APOPS_ERROR:-}" ]]; then
          printf '%s\n' "$FAKE_APOPS_ERROR"
          exit 0
        fi
        if [[ -n "${FAKE_APOPS_RESET_DIR:-}" && -f "$FAKE_APOPS_RESET_DIR/reset_$op" ]]; then
          if [[ "${FAKE_APOPS_VERIFY_FAIL:-}" == "1" ]]; then
            exit 1
          fi
          if [[ -n "${FAKE_APOPS_GET_OVERFLOW:-}" ]]; then
            printf '%s\n' "$FAKE_APOPS_GET_OVERFLOW"
            exit 0
          fi
          if [[ "${FAKE_APOPS_GET_EMPTY:-}" == "1" ]]; then
            exit 0
          fi
          printf 'No operations.\n'
          exit 0
        fi
        case "$op" in
          MANAGE_EXTERNAL_STORAGE) printf '%s\n' "${FAKE_APOPS_MANAGE:-No operations.}" ;;
          SYSTEM_ALERT_WINDOW) printf '%s\n' "${FAKE_APOPS_ALERT:-No operations.}" ;;
          *) printf 'No operations.\n' ;;
        esac
        ;;
      "appops reset "*)
        # Per-op reset is honored only when FAKE_APOPS_RESET_EFFECTIVE=1.
        if [[ "${FAKE_APOPS_RESET_EFFECTIVE:-1}" == "1" && -n "${FAKE_APOPS_RESET_DIR:-}" ]]; then
          last="${*: -1}"
          case "$last" in
            MANAGE_EXTERNAL_STORAGE|SYSTEM_ALERT_WINDOW)
              : > "$FAKE_APOPS_RESET_DIR/reset_$last"
              ;;
            *)
              : > "$FAKE_APOPS_RESET_DIR/reset_MANAGE_EXTERNAL_STORAGE"
              : > "$FAKE_APOPS_RESET_DIR/reset_SYSTEM_ALERT_WINDOW"
              ;;
          esac
        fi
        ;;
      "settings put "*)
        if [[ "$joined" == "settings put secure enabled_accessibility_services "* ]]; then
          if [[ -n "${FAKE_ACCESSIBILITY_SETTING_FILE:-}" ]]; then
            value="${joined#settings put secure enabled_accessibility_services }"
            printf '%s' "$value" > "$FAKE_ACCESSIBILITY_SETTING_FILE"
          fi
          if [[ -n "${FAKE_ACCESSIBILITY_TOGGLE_MARKER:-}" ]]; then
            : > "$FAKE_ACCESSIBILITY_TOGGLE_MARKER"
          fi
        fi
        ;;
      "settings delete "*)
        if [[ "$joined" == "settings delete secure enabled_accessibility_services" && -n "${FAKE_ACCESSIBILITY_SETTING_FILE:-}" ]]; then
          rm -f "$FAKE_ACCESSIBILITY_SETTING_FILE"
        fi
        ;;
      "appops set "*|"pm grant "*|"pm revoke "*|"am start "*|"cmd "*|"dumpsys deviceidle whitelist "*)
        ;;
      "dumpsys package "*)
        if [[ "${FAKE_FAIL_READ:-}" == "permissions" ]]; then exit 1; fi
        if [[ -n "${FAKE_DUMPSYS_PACKAGE:-}" ]]; then
          printf '%s\n' "$FAKE_DUMPSYS_PACKAGE"
        else
          printf 'Package [excp.rikkahub.bot.debug]\n'
        fi
        ;;
      "dumpsys accessibility")
        if [[ "${FAKE_FAIL_READ:-}" == "accessibility" ]]; then exit 1; fi
        if [[ -n "${FAKE_ACCESSIBILITY_TOGGLE_MARKER:-}" && -f "$FAKE_ACCESSIBILITY_TOGGLE_MARKER" && -n "${FAKE_DUMPSYS_ACCESSIBILITY_AFTER:-}" ]]; then
          printf '%s\n' "$FAKE_DUMPSYS_ACCESSIBILITY_AFTER"
        elif [[ -n "${FAKE_DUMPSYS_ACCESSIBILITY:-}" ]]; then
          printf '%s\n' "$FAKE_DUMPSYS_ACCESSIBILITY"
        else
          printf '%s\n' $'ACCESSIBILITY MANAGER (dumpsys accessibility)\nUser state[\n     Bound services:{Service[label=Rikkahub Bot, feedbackType[FEEDBACK_GENERIC], capabilities=161, eventTypes=[TYPE_WINDOW_STATE_CHANGED, TYPE_WINDOW_CONTENT_CHANGED], notificationTimeout=100, requestA11yBtn=false]\n}\n     Enabled services:{{excp.rikkahub.bot.debug/me.rerere.rikkahub.service.RikkaAccessibilityService}}\n     Binding services:{}\n     Crashed services:{}\n     Client list info:{\n}]'
        fi
        ;;
      "dumpsys deviceidle whitelist"*)
        if [[ "${FAKE_FAIL_READ:-}" == "deviceidle" ]]; then exit 1; fi
        printf '%s\n' "${FAKE_DEVICEIDLE:-user,system}"
        ;;
      "dumpsys deviceidle whitelist "*)
        if [[ "${FAKE_FAIL_READ:-}" == "deviceidle" ]]; then exit 1; fi
        printf '%s\n' "${FAKE_DEVICEIDLE:-user,system}"
        ;;
      *)
        ;;
    esac
    ;;
  install)
    printf 'Success\n'
    ;;
  *)
    ;;
esac
ADB
chmod +x "$TMP/bin/adb"
export PATH="$TMP/bin:$PATH"
[[ "$(command -v adb)" == "$TMP/bin/adb" ]] || fail "fake adb is not first in PATH"

# Source setup_device.sh functions without running its main flow.
export SETUP_DEVICE_TEST_SOURCE_ONLY=1
export DEVICE_DEBUG_OUTPUT_ROOT="$TMP/out"
# shellcheck disable=SC1090
source "$SETUP"
unset SETUP_DEVICE_TEST_SOURCE_ONLY

# --- P2-2: Android 15/16 appops output variants ---
check_eq "$(appops_mode_from_raw 'No operations.')" "" "No operations"
check_eq "$(appops_mode_from_raw 'Default mode: allow')" "allow" "Default mode prefix"
check_eq "$(appops_mode_from_raw 'Uid mode: MANAGE_EXTERNAL_STORAGE: allow')" "allow" "Uid mode single line"
check_eq "$(appops_mode_from_raw $'Uid mode: MANAGE_EXTERNAL_STORAGE: ignore\nMANAGE_EXTERNAL_STORAGE: allow')" "ignore" "dual-line first mode"
check_eq "$(appops_mode_from_raw 'MANAGE_EXTERNAL_STORAGE: deny; time=+1s')" "deny" "package mode with time"
check_eq "$(appops_mode_from_raw 'Error: unknown operation')" "" "error output"

# --- Snapshot: Uid mode parsing, presence/mode recording, 0600 state file ---
STATE_DIR="$TMP/state"
STATE_FILE="$TMP/state/save.state"
DRY_RUN=0
DEVICE_SERIAL="DEVICE-A"
export FAKE_ADB_LOG="$TMP/logs/save.log"
export FAKE_ADB_SERIAL="DEVICE-A"
export FAKE_SECURE_ACCESSIBILITY="com.other/Service:$ACCESSIBILITY_COMP"
export FAKE_SECURE_NOTIFICATION="$NOTIFICATION_COMP"
export FAKE_SECURE_ACCESSIBILITY_ENABLED="1"
export FAKE_APOPS_MANAGE=$'Uid mode: MANAGE_EXTERNAL_STORAGE: allow\nMANAGE_EXTERNAL_STORAGE: allow'
export FAKE_APOPS_ALERT="No operations."
export FAKE_DUMPSYS_PACKAGE=$'Package [excp.rikkahub.bot.debug]\nandroid.permission.POST_NOTIFICATIONS: granted=true\nandroid.permission.MANAGE_EXTERNAL_STORAGE: granted=false'
export FAKE_DEVICEIDLE="user,system,excp.rikkahub.bot.debug,1000"
save_state >/dev/null
[[ -f "$STATE_FILE" ]] || fail "save_state did not create state file"
check_eq "$(stat -c %a "$STATE_FILE")" "600" "state file mode"
check_eq "$(read_state_value serial)" "DEVICE-A" "recorded serial"
check_eq "$(read_state_value secure.enabled_accessibility_services)" "com.other/Service:$ACCESSIBILITY_COMP" "secure accessibility"
check_eq "$(read_state_value secure.accessibility_enabled)" "1" "accessibility_enabled"
check_eq "$(read_state_value appops.MANAGE_EXTERNAL_STORAGE.present)" "1" "uid mode present"
check_eq "$(read_state_value appops.MANAGE_EXTERNAL_STORAGE.mode)" "allow" "uid mode mode"
check_eq "$(read_state_value appops.SYSTEM_ALERT_WINDOW.present)" "0" "No operations absent"
check_eq "$(read_state_value appops.SYSTEM_ALERT_WINDOW.mode)" "" "No operations mode empty"
check_eq "$(read_state_value permission.POST_NOTIFICATIONS)" "1" "POST_NOTIFICATIONS granted"
check_eq "$(read_state_value permission.MANAGE_EXTERNAL_STORAGE)" "0" "MANAGE permission false"
check_eq "$(read_state_value deviceidle_whitelisted)" "1" "deviceidle present"
check_eq "$(read_state_value notification_listener_component_present)" "1" "listener present"
check_eq "$(read_state_value accessibility_component_present)" "1" "accessibility present"
grep -q 'shell appops get excp.rikkahub.bot.debug MANAGE_EXTERNAL_STORAGE' "$FAKE_ADB_LOG" \
  || fail "save_state did not read MANAGE_EXTERNAL_STORAGE"
grep -q 'shell appops get excp.rikkahub.bot.debug SYSTEM_ALERT_WINDOW' "$FAKE_ADB_LOG" \
  || fail "save_state did not read SYSTEM_ALERT_WINDOW"

# --- Preset temp symlink must not be followed; failed install cleans temp dir ---
export STATE_ROOT="$TMP/state-root"
export STATE_DIR="$TMP/state-root/device-state"
mkdir -p "$STATE_DIR"
STATE_FILE="$STATE_DIR/preset.state"
VICTIM="$TMP/preset-victim.txt"
printf 'unchanged' > "$VICTIM"
ln -s "$VICTIM" "${STATE_FILE}.tmp.$$"
save_state >/dev/null
check_eq "$(cat "$VICTIM")" "unchanged" "preset temp symlink target was modified"
[[ -f "$STATE_FILE" && ! -L "$STATE_FILE" ]] || fail "save_state failed with preset temp symlink"
check_eq "$(stat -c %a "$STATE_FILE")" "600" "preset state file mode"
rm -f "${STATE_FILE}.tmp.$$"

FAIL_TARGET="$STATE_DIR/fail-target"
mkdir -p "$FAIL_TARGET"
STATE_FILE="$FAIL_TARGET"
if save_state >"$TMP/logs/save-fail.out" 2>&1; then
  fail "save_state overwrote a directory target"
fi
leftover_tmp="$(find "$STATE_DIR" -maxdepth 1 -name 'fail-target.tmp.*' | wc -l)"
check_eq "$leftover_tmp" "0" "temporary state directory left behind on failure"

# Restore test state locations for subsequent main/function tests.
export STATE_ROOT="${DEVICE_DEBUG_OUTPUT_ROOT}"
export STATE_DIR="$TMP/state"

# --- Serial validation / mismatch and state integrity ---
write_complete_state() {
  local file="$1" serial="${2:-DEVICE-A}"
  {
    state_write "version" "1"
    state_write "serial" "$serial"
    state_write "package" "$PKG"
    state_write "secure.enabled_accessibility_services" "null"
    state_write "secure.enabled_notification_listeners" "null"
    state_write "secure.accessibility_enabled" "null"
    state_write "appops.MANAGE_EXTERNAL_STORAGE" "No operations."
    state_write "appops.MANAGE_EXTERNAL_STORAGE.present" "0"
    state_write "appops.MANAGE_EXTERNAL_STORAGE.mode" "allow"
    state_write "appops.SYSTEM_ALERT_WINDOW" "No operations."
    state_write "appops.SYSTEM_ALERT_WINDOW.present" "0"
    state_write "appops.SYSTEM_ALERT_WINDOW.mode" "allow"
    state_write "permission.POST_NOTIFICATIONS" "0"
    state_write "permission.MANAGE_EXTERNAL_STORAGE" "0"
    state_write "deviceidle_whitelisted" "0"
    state_write "notification_listener_component_present" "0"
    state_write "accessibility_component_present" "0"
  } > "$file"
  chmod 600 "$file"
}

replace_state_value() {
  local file="$1" key="$2" value="$3"
  local encoded tmp
  encoded="$(printf '%s' "$value" | base64 | tr -d '\n')"
  tmp="${file}.tmp.$$"
  awk -F '\t' -v k="$key" -v v="$encoded" 'BEGIN { OFS="\t" } $1 == k { print k, v; next } { print }' "$file" > "$tmp"
  mv "$tmp" "$file"
  chmod 600 "$file"
}

STATE_FILE="$TMP/state/mismatch.state"
{
  state_write "version" "1"
  state_write "serial" "DEVICE-A"
} > "$STATE_FILE"
DEVICE_SERIAL="DEVICE-B"
if validate_state_file_serial setup >"$TMP/logs/mismatch.out" 2>&1; then
  fail "serial mismatch was accepted"
fi
grep -q "Refusing" "$TMP/logs/mismatch.out" || fail "serial mismatch did not explain refusal"
DEVICE_SERIAL="DEVICE-A"
validate_state_file_serial setup || fail "matching serial was rejected"
STATE_FILE="$TMP/state/noserial.state"
printf 'version\tMQ==\n' > "$STATE_FILE"
DEVICE_SERIAL="DEVICE-A"
rc=0
validate_state_file_serial revert >/dev/null 2>&1 || rc=$?
check_eq "$rc" "2" "unreadable serial revert fallback code"

STATE_FILE="$TMP/state/complete.state"
write_complete_state "$STATE_FILE" "DEVICE-A"
validate_state_file_integrity setup || fail "complete state file was rejected"
validate_state_file_integrity revert || fail "complete state file rejected for revert"

BAD_VERSION_STATE="$TMP/state/bad-version.state"
{
  grep -v $'^version\t' "$STATE_FILE" || true
  printf 'version\t%s\n' "$(printf '2' | base64 | tr -d '\n')"
} > "$BAD_VERSION_STATE"
chmod 600 "$BAD_VERSION_STATE"
STATE_FILE="$BAD_VERSION_STATE"
if validate_state_file_integrity setup >"$TMP/logs/bad-version-setup.out" 2>&1; then
  fail "unsupported state version accepted for setup"
fi
grep -q "unsupported version" "$TMP/logs/bad-version-setup.out" || fail "unsupported version refusal missing"
rc=0
validate_state_file_integrity revert >"$TMP/logs/bad-version-revert.out" 2>&1 || rc=$?
check_eq "$rc" "2" "corrupt state revert fallback code"
grep -q "using surgical fallback" "$TMP/logs/bad-version-revert.out" || fail "corrupt state revert fallback warning missing"

MISSING_KEY_STATE="$TMP/state/missing-key.state"
{
  grep -v $'^package\t' "$TMP/state/complete.state" || true
} > "$MISSING_KEY_STATE"
chmod 600 "$MISSING_KEY_STATE"
STATE_FILE="$MISSING_KEY_STATE"
if validate_state_file_integrity setup >"$TMP/logs/missing-key-setup.out" 2>&1; then
  fail "state file missing required key accepted for setup"
fi
grep -q "missing required field" "$TMP/logs/missing-key-setup.out" || fail "missing key refusal missing"
rc=0
validate_state_file_integrity revert >"$TMP/logs/missing-key-revert.out" 2>&1 || rc=$?
check_eq "$rc" "2" "missing key revert fallback code"

# Main flow refuses an incomplete existing state file and reverts corrupt ones via fallback.
if PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/integrity-out" \
  FAKE_ADB_LOG="$TMP/logs/integrity-setup.log" FAKE_ADB_SERIAL="DEVICE-A" \
  bash "$SETUP" --skip-install --no-grants --serial DEVICE-A --state-file "$MISSING_KEY_STATE" \
  >"$TMP/logs/integrity-setup.out" 2>&1; then
  fail "setup accepted incomplete existing state file"
fi
grep -q "Refusing" "$TMP/logs/integrity-setup.out" || fail "incomplete state refusal missing in setup"

if ! PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/integrity-out" \
  FAKE_ADB_LOG="$TMP/logs/integrity-revert.log" FAKE_ADB_SERIAL="DEVICE-A" \
  bash "$SETUP" --revert --state-file "$BAD_VERSION_STATE" \
  >"$TMP/logs/integrity-revert.out" 2>&1; then
  fail "revert with corrupt state file did not fall back cleanly"
fi
grep -q "using surgical fallback" "$TMP/logs/integrity-revert.out" \
  || fail "revert corrupt-state fallback warning missing in main flow"

# --- Appops restore: Uid-mode-present op restored; absent op reset (per-op, fallback path) ---
make_restore_state() {
  local file="$1"
  STATE_FILE="$file"
  {
    state_write "version" "1"
    state_write "serial" "DEVICE-A"
    state_write "appops.MANAGE_EXTERNAL_STORAGE.present" "1"
    state_write "appops.MANAGE_EXTERNAL_STORAGE.mode" "allow"
    state_write "appops.SYSTEM_ALERT_WINDOW.present" "0"
    state_write "appops.SYSTEM_ALERT_WINDOW.mode" ""
  } > "$file"
}
STATE_FILE="$TMP/state/restore.state"
make_restore_state "$STATE_FILE"
export FAKE_ADB_LOG="$TMP/logs/restore.log"
export FAKE_APOPS_MANAGE="MANAGE_EXTERNAL_STORAGE: allow"
export FAKE_APOPS_ALERT="SYSTEM_ALERT_WINDOW: allow"
export FAKE_APOPS_RESET_DIR="$TMP/reset-state"
mkdir -p "$FAKE_APOPS_RESET_DIR"
rm -f "$FAKE_APOPS_RESET_DIR"/reset_*
export FAKE_APOPS_RESET_EFFECTIVE=1
DRY_RUN=0
restore_appops_from_state
grep -q 'shell appops reset excp.rikkahub.bot.debug SYSTEM_ALERT_WINDOW' "$FAKE_ADB_LOG" \
  || fail "restore did not request per-op reset for absent appop"
grep -q 'shell appops set excp.rikkahub.bot.debug MANAGE_EXTERNAL_STORAGE allow' "$FAKE_ADB_LOG" \
  || fail "restore did not restore originally-present appop mode"
if grep -q 'shell appops reset excp.rikkahub.bot.debug$' "$FAKE_ADB_LOG"; then
  fail "restore unexpectedly used package-wide reset when per-op reset worked"
fi

# AOSP rejects per-op reset: script verifies and falls back to package-wide reset.
export FAKE_ADB_LOG="$TMP/logs/restore-fallback.log"
rm -f "$FAKE_APOPS_RESET_DIR"/reset_*
export FAKE_APOPS_RESET_EFFECTIVE=0
restore_appops_from_state
grep -q 'shell appops reset excp.rikkahub.bot.debug$' "$FAKE_ADB_LOG" \
  || fail "restore did not fall back to package-wide appops reset"
grep -q 'shell appops set excp.rikkahub.bot.debug MANAGE_EXTERNAL_STORAGE allow' "$FAKE_ADB_LOG" \
  || fail "restore did not re-apply present appop after package reset"

# Verification reads that return non-No-operations error text (exit 0) or adb failure must
# trigger the package-wide reset fallback instead of being mistaken for a successful reset.
export FAKE_APOPS_RESET_EFFECTIVE=1
export FAKE_ADB_LOG="$TMP/logs/restore-verify-overflow.log"
rm -f "$FAKE_APOPS_RESET_DIR"/reset_*
export FAKE_APOPS_GET_OVERFLOW="Error: transient appops read failure"
restore_appops_from_state >"$TMP/logs/restore-verify-overflow.out" 2>&1
grep -q 'shell appops reset excp.rikkahub.bot.debug$' "$FAKE_ADB_LOG" \
  || fail "unexpected appops verification output did not trigger package-wide reset"
grep -q "unexpected appops verification output" "$TMP/logs/restore-verify-overflow.out" \
  || fail "missing verification overflow warning"
unset FAKE_APOPS_GET_OVERFLOW

export FAKE_ADB_LOG="$TMP/logs/restore-verify-adb-fail.log"
rm -f "$FAKE_APOPS_RESET_DIR"/reset_*
export FAKE_APOPS_VERIFY_FAIL=1
restore_appops_from_state >"$TMP/logs/restore-verify-adb-fail.out" 2>&1
grep -q 'shell appops reset excp.rikkahub.bot.debug$' "$FAKE_ADB_LOG" \
  || fail "appops verification adb failure did not trigger package-wide reset"
grep -q "failed to verify appops reset" "$TMP/logs/restore-verify-adb-fail.out" \
  || fail "missing verification adb failure warning"
unset FAKE_APOPS_VERIFY_FAIL

# --- Dry-run: read-only serial query, no state write, no device mutation ---
DRY_STATE="$TMP/state/dry.state"
DRY_LOG="$TMP/logs/dry.log"
DRY_OUT="$TMP/logs/dry.out"
PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/dry-out" \
  FAKE_ADB_LOG="$DRY_LOG" FAKE_ADB_SERIAL="DRYSERIAL" \
  bash "$SETUP" --dry-run --skip-install --state-file "$DRY_STATE" >"$DRY_OUT" 2>&1
[[ ! -e "$DRY_STATE" ]] || fail "dry-run created state file"
grep -q '\[dry-run\]' "$DRY_OUT" || fail "dry-run did not print preview commands"
if grep -Eq 'install|settings put|appops set|pm grant|pm revoke|am start' "$DRY_LOG" 2>/dev/null; then
  fail "dry-run invoked mutating adb commands"
fi
grep -q 'get-serialno' "$DRY_LOG" || fail "dry-run did not perform read-only serial check"

# Dry-run validates --serial against the reachable device serial even without a state file.
if PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/dry-out" \
  FAKE_ADB_LOG="$TMP/logs/dry-serial-mismatch.log" FAKE_ADB_SERIAL="DRYSERIAL" \
  bash "$SETUP" --dry-run --skip-install --no-grants --serial OTHER \
  >"$TMP/logs/dry-serial-mismatch.out" 2>&1; then
  fail "dry-run accepted mismatched --serial"
fi
grep -q "Requested --serial 'OTHER'" "$TMP/logs/dry-serial-mismatch.out" \
  || fail "dry-run --serial mismatch refusal missing"

# Dry-run serial mismatch against custom state file is refused.
MISMATCH_STATE="$TMP/state/dry-mismatch.state"
write_complete_state "$MISMATCH_STATE" "DEVICE-A"
if PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/dry-out" \
  FAKE_ADB_LOG="$TMP/logs/dry-mismatch.log" FAKE_ADB_SERIAL="DEVICE-B" \
  bash "$SETUP" --dry-run --skip-install --no-grants --state-file "$MISMATCH_STATE" \
  >"$TMP/logs/dry-mismatch.out" 2>&1; then
  fail "dry-run accepted mismatched state serial"
fi
grep -q "Refusing" "$TMP/logs/dry-mismatch.out" || fail "dry-run mismatch refusal missing"

# --- P3-5: --state-file rejects symlink/directory ---
DIR_STATE="$TMP/state/state-dir"
mkdir "$DIR_STATE"
if PATH="$TMP/bin:$PATH" FAKE_ADB_LOG="$TMP/logs/dir-state.log" FAKE_ADB_SERIAL="DRYSERIAL" \
  bash "$SETUP" --dry-run --skip-install --no-grants --state-file "$DIR_STATE" \
  >"$TMP/logs/dir-state.out" 2>&1; then
  fail "--state-file accepted a directory"
fi
grep -q "directory" "$TMP/logs/dir-state.out" || fail "directory state-file refusal missing"
ln -s "$TMP/state/target.state" "$TMP/state/link.state"
if PATH="$TMP/bin:$PATH" FAKE_ADB_LOG="$TMP/logs/link-state.log" FAKE_ADB_SERIAL="DRYSERIAL" \
  bash "$SETUP" --dry-run --skip-install --no-grants --state-file "$TMP/state/link.state" \
  >"$TMP/logs/link-state.out" 2>&1; then
  fail "--state-file accepted a symlink"
fi
grep -q "symlink" "$TMP/logs/link-state.out" || fail "symlink state-file refusal missing"

# --- Ancestor symlink above the state file's direct parent is refused ---
mkdir -p "$TMP/real-parent/sub"
ln -s "$TMP/real-parent" "$TMP/link-parent"
if PATH="$TMP/bin:$PATH" FAKE_ADB_LOG="$TMP/logs/ancestor-state.log" FAKE_ADB_SERIAL="DRYSERIAL" \
  bash "$SETUP" --dry-run --skip-install --no-grants --state-file "$TMP/link-parent/sub/state.state" \
  >"$TMP/logs/ancestor-state.out" 2>&1; then
  fail "--state-file accepted an ancestor symlink"
fi
grep -q "symlink ancestor" "$TMP/logs/ancestor-state.out" || fail "ancestor symlink refusal missing"

# --- P3-5: critical read failure must not create an incomplete snapshot ---
for mode in settings appops permissions deviceidle; do
  FAIL_STATE="$TMP/state/fail-$mode.state"
  FAIL_LOG="$TMP/logs/fail-$mode.log"
  FAIL_OUT="$TMP/logs/fail-$mode.out"
  if PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/fail-out" \
    FAKE_ADB_LOG="$FAIL_LOG" FAKE_ADB_SERIAL="FAILSERIAL" FAKE_FAIL_READ="$mode" \
    bash "$SETUP" --skip-install --state-file "$FAIL_STATE" >"$FAIL_OUT" 2>&1; then
    fail "setup succeeded despite $mode read failure"
  fi
  [[ ! -e "$FAIL_STATE" ]] || fail "incomplete state file created after $mode read failure"
  grep -q "aborting state snapshot" "$FAIL_OUT" || fail "missing snapshot failure message for $mode"
done

# Non-empty error text with exit code 0 must abort snapshots instead of recording false state.
ERR_PKG_STATE="$TMP/state/fail-pkg-error-text.state"
if PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/fail-out" \
  FAKE_ADB_LOG="$TMP/logs/fail-pkg-error.log" FAKE_ADB_SERIAL="FAILSERIAL" \
  FAKE_DUMPSYS_PACKAGE="Error: binder transaction failed" \
  bash "$SETUP" --skip-install --state-file "$ERR_PKG_STATE" >"$TMP/logs/fail-pkg-error.out" 2>&1; then
  fail "setup accepted non-empty dumpsys package error text"
fi
[[ ! -e "$ERR_PKG_STATE" ]] || fail "state file created after permission error text"
grep -q "aborting state snapshot" "$TMP/logs/fail-pkg-error.out" || fail "missing permission error-text abort message"

ERR_IDLE_STATE="$TMP/state/fail-idle-error-text.state"
if PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/fail-out" \
  FAKE_ADB_LOG="$TMP/logs/fail-idle-error.log" FAKE_ADB_SERIAL="FAILSERIAL" \
  FAKE_DEVICEIDLE="Error: Can't find service deviceidle" \
  bash "$SETUP" --skip-install --state-file "$ERR_IDLE_STATE" >"$TMP/logs/fail-idle-error.out" 2>&1; then
  fail "setup accepted non-empty deviceidle error text"
fi
[[ ! -e "$ERR_IDLE_STATE" ]] || fail "state file created after deviceidle error text"
grep -q "aborting state snapshot" "$TMP/logs/fail-idle-error.out" || fail "missing deviceidle error-text abort message"

# --- P3-8: existing state paths containing ./, ../ or // validate and revert normally ---
for variant in \
  "$TMP/state/./complete.state" \
  "$TMP/state/../state/complete.state" \
  "$TMP//state//complete.state"; do
  SAFE_VARIANT="$(printf '%s' "$variant" | tr -c 'A-Za-z0-9' '_')"
  if ! PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/pathnorm-out" \
    FAKE_ADB_LOG="$TMP/logs/pathnorm-setup-${SAFE_VARIANT}.log" FAKE_ADB_SERIAL="DEVICE-A" \
    bash "$SETUP" --skip-install --no-grants --serial DEVICE-A --state-file "$variant" \
    >"$TMP/logs/pathnorm-setup-${SAFE_VARIANT}.out" 2>&1; then
    fail "setup rejected existing state path variant: $variant"
  fi
  if grep -q "Refusing" "$TMP/logs/pathnorm-setup-${SAFE_VARIANT}.out"; then
    fail "setup refused existing state path variant: $variant"
  fi
  if ! PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/pathnorm-out" \
    FAKE_ADB_LOG="$TMP/logs/pathnorm-revert-${SAFE_VARIANT}.log" FAKE_ADB_SERIAL="DEVICE-A" \
    bash "$SETUP" --revert --serial DEVICE-A --state-file "$variant" \
    >"$TMP/logs/pathnorm-revert-${SAFE_VARIANT}.out" 2>&1; then
    fail "revert rejected existing state path variant: $variant"
  fi
done

# --- P3-10: state integrity validates values, enums, package and duplicate keys ---
DUP_STATE="$TMP/state/duplicate.state"
write_complete_state "$DUP_STATE" "DEVICE-A"
printf 'package\t%s\n' "$(printf '%s' "$PKG" | base64 | tr -d '\n')" >> "$DUP_STATE"
chmod 600 "$DUP_STATE"
STATE_FILE="$DUP_STATE"
if validate_state_file_integrity setup >"$TMP/logs/dup-setup.out" 2>&1; then
  fail "duplicate state key accepted for setup"
fi
grep -q "duplicate field" "$TMP/logs/dup-setup.out" || fail "duplicate field refusal missing"
rc=0
validate_state_file_integrity revert >"$TMP/logs/dup-revert.out" 2>&1 || rc=$?
check_eq "$rc" "2" "duplicate field revert fallback code"

EMPTY_SERIAL_STATE="$TMP/state/empty-serial.state"
write_complete_state "$EMPTY_SERIAL_STATE" "DEVICE-A"
replace_state_value "$EMPTY_SERIAL_STATE" "serial" ""
STATE_FILE="$EMPTY_SERIAL_STATE"
if validate_state_file_integrity setup >"$TMP/logs/empty-serial-setup.out" 2>&1; then
  fail "empty serial state accepted for setup"
fi
grep -q "empty serial" "$TMP/logs/empty-serial-setup.out" || fail "empty serial refusal missing"

BAD_PACKAGE_STATE="$TMP/state/bad-package.state"
write_complete_state "$BAD_PACKAGE_STATE" "DEVICE-A"
replace_state_value "$BAD_PACKAGE_STATE" "package" "wrong.package"
STATE_FILE="$BAD_PACKAGE_STATE"
if validate_state_file_integrity setup >"$TMP/logs/bad-package-setup.out" 2>&1; then
  fail "wrong package state accepted for setup"
fi
grep -q "package field" "$TMP/logs/bad-package-setup.out" || fail "package refusal missing"

BAD_PERMISSION_STATE="$TMP/state/bad-permission.state"
write_complete_state "$BAD_PERMISSION_STATE" "DEVICE-A"
replace_state_value "$BAD_PERMISSION_STATE" "permission.POST_NOTIFICATIONS" "2"
STATE_FILE="$BAD_PERMISSION_STATE"
if validate_state_file_integrity setup >"$TMP/logs/bad-permission-setup.out" 2>&1; then
  fail "invalid permission state accepted for setup"
fi
grep -q "invalid permission" "$TMP/logs/bad-permission-setup.out" || fail "invalid permission refusal missing"

BAD_APPOPS_STATE="$TMP/state/bad-appops.state"
write_complete_state "$BAD_APPOPS_STATE" "DEVICE-A"
replace_state_value "$BAD_APPOPS_STATE" "appops.MANAGE_EXTERNAL_STORAGE.present" "1"
replace_state_value "$BAD_APPOPS_STATE" "appops.MANAGE_EXTERNAL_STORAGE.mode" ""
STATE_FILE="$BAD_APPOPS_STATE"
if validate_state_file_integrity setup >"$TMP/logs/bad-appops-setup.out" 2>&1; then
  fail "missing appops mode accepted for setup"
fi
grep -q "missing appops mode" "$TMP/logs/bad-appops-setup.out" || fail "missing appops mode refusal missing"

BAD_FLAG_STATE="$TMP/state/bad-flag.state"
write_complete_state "$BAD_FLAG_STATE" "DEVICE-A"
replace_state_value "$BAD_FLAG_STATE" "deviceidle_whitelisted" "yes"
STATE_FILE="$BAD_FLAG_STATE"
rc=0
validate_state_file_integrity revert >"$TMP/logs/bad-flag-revert.out" 2>&1 || rc=$?
check_eq "$rc" "2" "invalid flag revert fallback code"
grep -q "invalid flag" "$TMP/logs/bad-flag-revert.out" || fail "invalid flag refusal missing"

# --- P3-10: appops verification requires exact trimmed "No operations." ---
export FAKE_APOPS_RESET_EFFECTIVE=1
export FAKE_APOPS_RESET_DIR="$TMP/reset-state"
mkdir -p "$FAKE_APOPS_RESET_DIR"
export FAKE_APOPS_MANAGE="MANAGE_EXTERNAL_STORAGE: allow"
export FAKE_APOPS_ALERT="SYSTEM_ALERT_WINDOW: allow"
for mode in empty error-no-ops; do
  STATE_FILE="$TMP/state/restore.state"
  make_restore_state "$STATE_FILE"
  rm -f "$FAKE_APOPS_RESET_DIR"/reset_*
  unset FAKE_APOPS_GET_EMPTY FAKE_APOPS_GET_OVERFLOW
  if [[ "$mode" == "empty" ]]; then
    export FAKE_APOPS_GET_EMPTY=1
  else
    export FAKE_APOPS_GET_OVERFLOW="Error: No operations."
  fi
  export FAKE_ADB_LOG="$TMP/logs/restore-verify-${mode}.log"
  restore_appops_from_state >"$TMP/logs/restore-verify-${mode}.out" 2>&1
  grep -q 'shell appops reset excp.rikkahub.bot.debug$' "$FAKE_ADB_LOG" \
    || fail "appops verification '$mode' did not trigger package-wide reset"
  grep -q "unexpected appops verification output" "$TMP/logs/restore-verify-${mode}.out" \
    || fail "appops verification '$mode' warning missing"
done
unset FAKE_APOPS_GET_EMPTY FAKE_APOPS_GET_OVERFLOW

# --- P3-10: exit-0 error text in secure/appops snapshots aborts before state write ---
ERR_SECURE_STATE="$TMP/state/fail-secure-error-text.state"
if PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/fail-out" \
  FAKE_ADB_LOG="$TMP/logs/fail-secure-error.log" FAKE_ADB_SERIAL="FAILSERIAL" \
  FAKE_SECURE_ERROR="Error: settings provider unavailable" \
  bash "$SETUP" --skip-install --state-file "$ERR_SECURE_STATE" >"$TMP/logs/fail-secure-error.out" 2>&1; then
  fail "setup accepted exit-0 error text for secure setting snapshot"
fi
[[ ! -e "$ERR_SECURE_STATE" ]] || fail "state file created after secure error text"
grep -q "aborting state snapshot" "$TMP/logs/fail-secure-error.out" \
  || fail "missing secure error-text abort message"

ERR_APPOPS_STATE="$TMP/state/fail-appops-error-text.state"
if PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/fail-out" \
  FAKE_ADB_LOG="$TMP/logs/fail-appops-error.log" FAKE_ADB_SERIAL="FAILSERIAL" \
  FAKE_APOPS_ERROR="Error: appops service unavailable" \
  bash "$SETUP" --skip-install --state-file "$ERR_APPOPS_STATE" >"$TMP/logs/fail-appops-error.out" 2>&1; then
  fail "setup accepted exit-0 error text for appops snapshot"
fi
[[ ! -e "$ERR_APPOPS_STATE" ]] || fail "state file created after appops error text"
grep -q "aborting state snapshot" "$TMP/logs/fail-appops-error.out" \
  || fail "missing appops error-text abort message"

# --- P3-9: dry-run --serial verifies the selected device exists via adb -s get-state ---
if ! PATH="$TMP/bin:$PATH" DEVICE_DEBUG_OUTPUT_ROOT="$TMP/dry-out" \
  FAKE_ADB_LOG="$TMP/logs/dry-serial-ok.log" FAKE_ADB_SERIAL="DRYSERIAL" \
  bash "$SETUP" --dry-run --skip-install --no-grants --serial DRYSERIAL \
  >"$TMP/logs/dry-serial-ok.out" 2>&1; then
  fail "dry-run rejected a matching connected --serial"
fi
grep -q -- '-s DRYSERIAL get-state' "$TMP/logs/dry-serial-ok.log" \
  || fail "dry-run did not verify selected serial with adb -s get-state"
grep -q "connected device serial: DRYSERIAL" "$TMP/logs/dry-serial-ok.out" \
  || fail "dry-run matching serial output missing"

# --- P1-1: accessibility bind/crashed detection and safe reconnect ---
ACCESS_FIXTURE_BOUND=$'ACCESSIBILITY MANAGER (dumpsys accessibility)\nUser state[\n     Bound services:{Service[label=Rikkahub Bot, feedbackType[FEEDBACK_GENERIC], capabilities=161, eventTypes=[TYPE_WINDOW_STATE_CHANGED, TYPE_WINDOW_CONTENT_CHANGED], notificationTimeout=100, requestA11yBtn=false]\n}\n     Enabled services:{{com.other/Service}, {excp.rikkahub.bot.debug/me.rerere.rikkahub.service.RikkaAccessibilityService}}\n     Binding services:{}\n     Crashed services:{}\n     Client list info:{\n}]'
ACCESS_FIXTURE_CRASHED=$'ACCESSIBILITY MANAGER (dumpsys accessibility)\nUser state[\n     Bound services:{Service[label=Rikkahub Bot, feedbackType[FEEDBACK_GENERIC], capabilities=161, eventTypes=[TYPE_WINDOW_STATE_CHANGED, TYPE_WINDOW_CONTENT_CHANGED], notificationTimeout=100, requestA11yBtn=false]\n}\n     Enabled services:{{com.other/Service}, {excp.rikkahub.bot.debug/me.rerere.rikkahub.service.RikkaAccessibilityService}}\n     Binding services:{}\n     Crashed services:{{excp.rikkahub.bot.debug/me.rerere.rikkahub.service.RikkaAccessibilityService}}\n     Client list info:{\n}]'
ACCESS_FIXTURE_UNBOUND=$'ACCESSIBILITY MANAGER (dumpsys accessibility)\nUser state[\n     Bound services:{}\n     Enabled services:{{com.other/Service}, {excp.rikkahub.bot.debug/me.rerere.rikkahub.service.RikkaAccessibilityService}}\n     Binding services:{}\n     Crashed services:{}\n     Client list info:{\n}]'
if accessibility_service_crashed "$ACCESS_FIXTURE_BOUND"; then
  fail "bound fixture was misdetected as crashed"
fi
accessibility_service_bound "$ACCESS_FIXTURE_BOUND" || fail "bound fixture was not detected as bound"
accessibility_service_crashed "$ACCESS_FIXTURE_CRASHED" || fail "crashed fixture was not detected as crashed"
accessibility_service_bound "$ACCESS_FIXTURE_CRASHED" || fail "crashed fixture bound entry was not detected"
if accessibility_service_bound "$ACCESS_FIXTURE_UNBOUND"; then
  fail "unbound fixture was misdetected as bound"
fi

export FAKE_SECURE_ACCESSIBILITY="com.other/Service:${ACCESSIBILITY_COMP}"
export FAKE_SECURE_ACCESSIBILITY_ENABLED="1"
NO_GRANTS=0
DRY_RUN=0

# Bound service: no settings mutation and no warning.
export FAKE_ADB_LOG="$TMP/logs/access-bound.log"
export FAKE_ACCESSIBILITY_SETTING_FILE="$TMP/accessibility-setting-bound"
printf '%s' "com.other/Service:${ACCESSIBILITY_COMP}" > "$FAKE_ACCESSIBILITY_SETTING_FILE"
export FAKE_DUMPSYS_ACCESSIBILITY="$ACCESS_FIXTURE_BOUND"
unset FAKE_DUMPSYS_ACCESSIBILITY_AFTER FAKE_ACCESSIBILITY_TOGGLE_MARKER
ensure_accessibility_service_bound >"$TMP/logs/access-bound.out" 2>&1
if grep -q 'settings put secure enabled_accessibility_services' "$FAKE_ADB_LOG"; then
  fail "bound accessibility service triggered a settings write"
fi
if grep -q 'Warning: Rikka accessibility service' "$TMP/logs/access-bound.out"; then
  fail "bound accessibility service emitted a reconnect warning"
fi

# Crashed service: reconnect by toggling ONLY the Rikka entry, preserving other services.
export FAKE_ADB_LOG="$TMP/logs/access-crashed.log"
export FAKE_ACCESSIBILITY_SETTING_FILE="$TMP/accessibility-setting-crashed"
printf '%s' "com.other/Service:${ACCESSIBILITY_COMP}" > "$FAKE_ACCESSIBILITY_SETTING_FILE"
export FAKE_DUMPSYS_ACCESSIBILITY="$ACCESS_FIXTURE_CRASHED"
export FAKE_DUMPSYS_ACCESSIBILITY_AFTER="$ACCESS_FIXTURE_BOUND"
export FAKE_ACCESSIBILITY_TOGGLE_MARKER="$TMP/accessibility-toggle-crashed"
rm -f "$FAKE_ACCESSIBILITY_TOGGLE_MARKER"
ensure_accessibility_service_bound >"$TMP/logs/access-crashed.out" 2>&1
grep -q 'Warning: Rikka accessibility service is enabled but crashed; reconnecting' "$TMP/logs/access-crashed.out" \
  || fail "crashed accessibility reconnect warning missing"
grep -q 'Reconnected Rikka accessibility service (bound and not crashed).' "$TMP/logs/access-crashed.out" \
  || fail "crashed accessibility reconnect success message missing"
check_eq "$(cat "$FAKE_ACCESSIBILITY_SETTING_FILE")" "com.other/Service:${ACCESSIBILITY_COMP}" "crashed reconnect preserved other services"
grep -q 'shell settings put secure enabled_accessibility_services com.other/Service$' "$FAKE_ADB_LOG" \
  || fail "crashed reconnect did not remove only the Rikka entry first"
grep -q "shell settings put secure enabled_accessibility_services com.other/Service:${ACCESSIBILITY_COMP}$" "$FAKE_ADB_LOG" \
  || fail "crashed reconnect did not re-append the Rikka entry"
grep -q 'shell settings put secure accessibility_enabled 1' "$FAKE_ADB_LOG" \
  || fail "crashed reconnect did not re-assert accessibility_enabled"

# Unbound (enabled but not in dumpsys Bound services): same safe reconnect path.
export FAKE_ADB_LOG="$TMP/logs/access-unbound.log"
export FAKE_ACCESSIBILITY_SETTING_FILE="$TMP/accessibility-setting-unbound"
printf '%s' "com.other/Service:${ACCESSIBILITY_COMP}" > "$FAKE_ACCESSIBILITY_SETTING_FILE"
export FAKE_DUMPSYS_ACCESSIBILITY="$ACCESS_FIXTURE_UNBOUND"
export FAKE_DUMPSYS_ACCESSIBILITY_AFTER="$ACCESS_FIXTURE_BOUND"
export FAKE_ACCESSIBILITY_TOGGLE_MARKER="$TMP/accessibility-toggle-unbound"
rm -f "$FAKE_ACCESSIBILITY_TOGGLE_MARKER"
ensure_accessibility_service_bound >"$TMP/logs/access-unbound.out" 2>&1
grep -q 'Warning: Rikka accessibility service is enabled but not bound; reconnecting' "$TMP/logs/access-unbound.out" \
  || fail "unbound accessibility reconnect warning missing"
grep -q 'Reconnected Rikka accessibility service (bound and not crashed).' "$TMP/logs/access-unbound.out" \
  || fail "unbound accessibility reconnect success message missing"
check_eq "$(cat "$FAKE_ACCESSIBILITY_SETTING_FILE")" "com.other/Service:${ACCESSIBILITY_COMP}" "unbound reconnect preserved other services"

# Missing Rikka entry (e.g. Android 16 am force-stop cleared it): re-add only Rikka.
export FAKE_ADB_LOG="$TMP/logs/access-missing.log"
export FAKE_ACCESSIBILITY_SETTING_FILE="$TMP/accessibility-setting-missing"
printf '%s' "com.other/Service" > "$FAKE_ACCESSIBILITY_SETTING_FILE"
export FAKE_DUMPSYS_ACCESSIBILITY="$ACCESS_FIXTURE_BOUND"
unset FAKE_DUMPSYS_ACCESSIBILITY_AFTER FAKE_ACCESSIBILITY_TOGGLE_MARKER
ensure_accessibility_service_bound >"$TMP/logs/access-missing.out" 2>&1
grep -q 'Warning: Rikka accessibility service is not listed in enabled_accessibility_services; re-adding only the Rikka entry.' "$TMP/logs/access-missing.out" \
  || fail "missing accessibility entry warning missing"
check_eq "$(cat "$FAKE_ACCESSIBILITY_SETTING_FILE")" "com.other/Service:${ACCESSIBILITY_COMP}" "missing entry re-added without removing other services"

# --no-grants and --dry-run skip device mutation.
export FAKE_ADB_LOG="$TMP/logs/access-skip.log"
NO_GRANTS=1
ensure_accessibility_service_bound >"$TMP/logs/access-no-grants.out" 2>&1
grep -q 'Skipping accessibility bind check (--no-grants)' "$TMP/logs/access-no-grants.out" \
  || fail "--no-grants accessibility check skip message missing"
NO_GRANTS=0
DRY_RUN=1
ensure_accessibility_service_bound >"$TMP/logs/access-dry-run.out" 2>&1
grep -q '\[dry-run\] adb shell dumpsys accessibility' "$TMP/logs/access-dry-run.out" \
  || fail "dry-run accessibility check preview missing"
if [[ -s "$FAKE_ADB_LOG" ]]; then
  fail "accessibility check invoked adb under --no-grants/--dry-run"
fi
DRY_RUN=0
unset FAKE_ACCESSIBILITY_SETTING_FILE FAKE_DUMPSYS_ACCESSIBILITY FAKE_DUMPSYS_ACCESSIBILITY_AFTER FAKE_ACCESSIBILITY_TOGGLE_MARKER FAKE_SECURE_ACCESSIBILITY FAKE_SECURE_ACCESSIBILITY_ENABLED

echo "setup_device fake-adb selftest OK"
