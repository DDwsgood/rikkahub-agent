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
if [[ "${1:-}" == "-s" ]]; then shift 2; fi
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
        case "$key" in
          enabled_accessibility_services) printf '%s\n' "${FAKE_SECURE_ACCESSIBILITY:-null}" ;;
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
        if [[ -n "${FAKE_APOPS_RESET_DIR:-}" && -f "$FAKE_APOPS_RESET_DIR/reset_$op" ]]; then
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
      "appops set "*|"settings put "*|"settings delete "*|"pm grant "*|"pm revoke "*|"am start "*|"cmd "*|"dumpsys deviceidle whitelist "*)
        ;;
      "dumpsys package "*)
        if [[ "${FAKE_FAIL_READ:-}" == "permissions" ]]; then exit 1; fi
        if [[ -n "${FAKE_DUMPSYS_PACKAGE:-}" ]]; then
          printf '%s\n' "$FAKE_DUMPSYS_PACKAGE"
        else
          printf 'Package [excp.rikkahub.bot.debug]\n'
        fi
        ;;
      "dumpsys deviceidle whitelist"*)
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

# --- Serial validation / mismatch refusal ---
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

# Dry-run serial mismatch against custom state file is refused.
MISMATCH_STATE="$TMP/state/dry-mismatch.state"
printf 'version\tMQ==\n' > "$MISMATCH_STATE"
printf 'serial\t%s\n' "$(printf '%s' "DEVICE-A" | base64 | tr -d '\n')" >> "$MISMATCH_STATE"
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

# --- P3-5: critical read failure must not create an incomplete snapshot ---
for mode in settings appops permissions; do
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

echo "setup_device fake-adb selftest OK"
