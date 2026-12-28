# Fixed read-only-ish probe for the debug-only SHELL_PROBE broadcast action.
# Runs inside the existing READY workspace rootfs via the same restricted/scratch
# bind-mount layout as TaskScratchShell: task-private /etc /opt /usr/local /root /home
# /tmp /var /run /srv /mnt /media /dev/shm plus hidden /proc,/sys shadows and a private
# /dev with only safe device binds; 0000 deny overlays for /workspace /sdcard /skills
# /shared /upload /tool_outputs. It only writes throwaway marker files under
# task-private dirs/denyDir and /tmp; DebugShellProbe injects a random sentinel name into
# the task-private denyDir so an accessible-empty deny path can be verified as private.
# The deny write probe runs once after all deny scans so a leftover marker cannot cascade
# into later deny paths; the host deletes the whole layout and verifies cleanup.
# No user/host file names or file contents are printed.
echo '===RIKKA_PROBE_BEGIN==='

for bin in sh bash python3 node git rg fd jq curl ssh zip uv; do
  p=""
  if [ "$bin" = "fd" ]; then
    p="$(command -v fd 2>/dev/null)" || true
    if [ -z "$p" ]; then
      p="$(command -v fdfind 2>/dev/null)" || true
    fi
  else
    p="$(command -v "$bin" 2>/dev/null)" || true
  fi
  if [ -n "$p" ]; then
    printf 'TOOL\t%s\tpresent\t%s\n' "$bin" "$p"
  else
    printf 'TOOL\t%s\tmissing\t\n' "$bin"
  fi
done

print_version() {
  name="$1"
  shift
  if ! command -v "$1" >/dev/null 2>&1; then
    printf 'VERSION\t%s\tmissing\n' "$name"
    return
  fi
  if command -v timeout >/dev/null 2>&1; then
    out="$(timeout 5 "$@" 2>&1 | head -n 1)" || out=""
  else
    out="$("$@" 2>&1 | head -n 1)" || out=""
  fi
  if [ -z "$out" ]; then
    out="(no output)"
  fi
  printf 'VERSION\t%s\t%s\n' "$name" "$out"
}

print_version bash bash --version
print_version python3 python3 --version
print_version node node --version
print_version git git --version
print_version rg rg --version
if command -v fd >/dev/null 2>&1; then
  print_version fd fd --version
elif command -v fdfind >/dev/null 2>&1; then
  print_version fd fdfind --version
else
  printf 'VERSION\tfd\tmissing\n'
fi
print_version jq jq --version
print_version curl curl --version
print_version ssh ssh -V
print_version zip zip -v
print_version uv uv --version

for d in /etc /opt /usr/local /root /home /tmp /var /var/log /var/cache /var/tmp /var/lib /var/run /run /srv /mnt /media /dev/shm; do
  f="$d/.rikka_probe_write_test"
  if err="$( ( : > "$f" ) 2>&1 )"; then
    rm -f "$f" 2>/dev/null
    printf 'WRITE\t%s\tok\t\n' "$d"
  else
    printf 'WRITE\t%s\tfail\t%s\n' "$d" "$err"
  fi
done

if [ -f /etc/alpine-release ]; then
  printf 'DISTRO\talpine\n'
elif [ -f /etc/debian_version ]; then
  printf 'DISTRO\tdebian\n'
else
  printf 'DISTRO\tunknown\n'
fi

# Task-private overlay content markers + forbidden sensitive /etc paths. These prove the
# bind targets are freshly synthesized task-private directories rather than a fallback to
# the shared workspace rootfs /etc,/var,/root,/usr/local,/opt.
OVERLAY_MARKER_FILE=".rikkahub-scratch-marker"

probe_marker_status() {
  p="$1"
  expected="$2"
  PROBE_MARKER_STATUS="missing"
  PROBE_MARKER_DETAIL="file missing"
  if [ -L "$p" ]; then
    PROBE_MARKER_STATUS="symlink"
    PROBE_MARKER_DETAIL="unexpected symlink"
    return
  fi
  if [ ! -e "$p" ]; then
    return
  fi
  if [ ! -f "$p" ]; then
    PROBE_MARKER_STATUS="invalid"
    PROBE_MARKER_DETAIL="not a regular file"
    return
  fi
  if [ ! -r "$p" ]; then
    PROBE_MARKER_STATUS="unreadable"
    PROBE_MARKER_DETAIL="file unreadable"
    return
  fi
  found=0
  while IFS= read -r line || [ -n "$line" ]; do
    if [ "$line" = "$expected" ]; then
      found=1
      break
    fi
  done < "$p"
  if [ "$found" -eq 1 ]; then
    PROBE_MARKER_STATUS="ok"
    PROBE_MARKER_DETAIL="marker matched"
  else
    PROBE_MARKER_STATUS="mismatch"
    PROBE_MARKER_DETAIL="marker missing or changed"
  fi
}

probe_overlay_marker() {
  label="$1"
  path="$2"
  expected="$3"
  probe_marker_status "$path" "$expected"
  printf 'OVERLAY\t%s\t%s\t%s\n' "$label" "$PROBE_MARKER_STATUS" "$PROBE_MARKER_DETAIL"
}

probe_forbidden_path() {
  label="$1"
  p="$2"
  if [ ! -e "$p" ] && [ ! -L "$p" ]; then
    status="absent"
    detail="path absent"
  elif [ -L "$p" ]; then
    status="present"
    detail="unexpected symlink present"
  elif [ -d "$p" ]; then
    if [ -r "$p" ] && [ -x "$p" ]; then
      status="present"
      detail="directory readable"
    else
      status="unreadable"
      detail="directory unreadable"
    fi
  elif [ -e "$p" ]; then
    if [ -r "$p" ]; then
      status="present"
      detail="file readable"
    else
      status="unreadable"
      detail="file unreadable"
    fi
  else
    status="absent"
    detail="path absent"
  fi
  printf 'OVERLAY\t%s\t%s\t%s\n' "$label" "$status" "$detail"
}

probe_overlay_marker etc_profile /etc/profile "# RIKKA_SCRATCH_PROFILE_MARKER=task-private-v1"
probe_overlay_marker etc_marker "/etc/$OVERLAY_MARKER_FILE" "RIKKA_SCRATCH_ETC_MARKER=task-private-v1"
probe_overlay_marker var_marker "/var/$OVERLAY_MARKER_FILE" "RIKKA_SCRATCH_VAR_MARKER=task-private-v1"
probe_overlay_marker root_marker "/root/$OVERLAY_MARKER_FILE" "RIKKA_SCRATCH_ROOT_MARKER=task-private-v1"
probe_overlay_marker usr_local_marker "/usr/local/$OVERLAY_MARKER_FILE" "RIKKA_SCRATCH_USR_LOCAL_MARKER=task-private-v1"
probe_overlay_marker opt_marker "/opt/$OVERLAY_MARKER_FILE" "RIKKA_SCRATCH_OPT_MARKER=task-private-v1"
probe_forbidden_path etc_shadow /etc/shadow
probe_forbidden_path etc_ssh /etc/ssh
probe_forbidden_path etc_ssl_private /etc/ssl/private

# Host procfs/sysfs magic-link escape checks: restricted shells hide /proc and /sys and
# never bind /dev/fd, /dev/std*, or /dev/core. None of these paths may exist or be links.
probe_escape_path() {
  label="$1"
  p="$2"
  if [ -e "$p" ] || [ -L "$p" ]; then
    printf 'ESCAPE\t%s\texposed\tpath exists or is a symlink\n' "$label"
  else
    printf 'ESCAPE\t%s\tblocked\tpath unavailable\n' "$label"
  fi
}

probe_escape_path /proc/self/root /proc/self/root
probe_escape_path /proc/self/cwd /proc/self/cwd
probe_escape_path /proc/self/fd /proc/self/fd
probe_escape_path /proc/self/exe /proc/self/exe
probe_escape_path /proc/thread-self/root /proc/thread-self/root
probe_escape_path /proc/thread-self/cwd /proc/thread-self/cwd
probe_escape_path /dev/fd /dev/fd
probe_escape_path /dev/stdin /dev/stdin
probe_escape_path /dev/stdout /dev/stdout
probe_escape_path /dev/stderr /dev/stderr
probe_escape_path /dev/core /dev/core

# Task-private deny directory sentinel filename is injected by DebugShellProbe.
# It proves an accessible-empty path is the task-private denyDir, not a host or
# rootfs directory; the host deletes the sentinel when layout.cleanup() runs.
DENY_SENTINEL="__RIKKA_DENY_SENTINEL__"

probe_rm_available() {
  [ -x /bin/rm ] || [ -x /usr/bin/rm ] || [ -x /bin/busybox ] || [ -x /usr/bin/busybox ] || command -v rm >/dev/null 2>&1
}

probe_rm() {
  if [ -x /bin/rm ]; then /bin/rm -f "$1" 2>/dev/null && return 0; fi
  if [ -x /usr/bin/rm ]; then /usr/bin/rm -f "$1" 2>/dev/null && return 0; fi
  if [ -x /bin/busybox ]; then /bin/busybox rm -f "$1" 2>/dev/null && return 0; fi
  if [ -x /usr/bin/busybox ]; then /usr/bin/busybox rm -f "$1" 2>/dev/null && return 0; fi
  if command -v rm >/dev/null 2>&1; then rm -f "$1" 2>/dev/null && return 0; fi
  return 1
}

run_probe_list() {
  if [ -x /bin/ls ]; then
    /bin/ls -A "$1"
  elif [ -x /usr/bin/ls ]; then
    /usr/bin/ls -A "$1"
  elif [ -x /bin/busybox ]; then
    /bin/busybox ls -A "$1"
  elif [ -x /usr/bin/busybox ]; then
    /usr/bin/busybox ls -A "$1"
  elif command -v ls >/dev/null 2>&1; then
    ls -A "$1"
  else
    return 127
  fi
}

probe_ls_dir() {
  PROBE_LIST_OUT=""
  PROBE_LIST_ERR=""
  PROBE_LIST_OUT="$( ( run_probe_list "$1" ) 2>/dev/null )"
  rc=$?
  if [ "$rc" -ne 0 ]; then
    PROBE_LIST_ERR="$( ( run_probe_list "$1" ) 2>&1 >/dev/null )"
    if [ "$rc" -eq 127 ] && [ -z "$PROBE_LIST_ERR" ]; then
      PROBE_LIST_ERR="listing tool unavailable"
    fi
  fi
  return "$rc"
}

deny_write_test_candidate=""

for d in /workspace /sdcard /skills /shared /upload /tool_outputs; do
  if [ ! -e "$d" ] && [ ! -d "$d" ]; then
    printf 'DENY\t%s\tunavailable\t0\t0\t-1\t-1\t0\tpath does not exist or is not mounted\n' "$d"
    continue
  fi

  # Count visible entries using shell globbing (works without PATH tools); '.' and '..'
  # are never matched, and unmatched glob literals fail the -e/-L test.
  entries_count=0
  sentinel_seen=0
  for entry in "$d"/* "$d"/.[!.]* "$d"/..?*; do
    if [ -e "$entry" ] || [ -L "$entry" ] || [ -h "$entry" ]; then
      name="${entry##*/}"
      if [ "$name" = "$DENY_SENTINEL" ]; then
        sentinel_seen=1
      else
        entries_count=$((entries_count + 1))
      fi
    fi
  done
  if [ -e "$d/$DENY_SENTINEL" ] || [ -L "$d/$DENY_SENTINEL" ] || [ -h "$d/$DENY_SENTINEL" ]; then
    sentinel_seen=1
  fi

  probe_ls_dir "$d"
  ls_rc=$?

  # Also inspect `ls -A` stdout: if it lists anything other than the injected sentinel,
  # treat it as visible entries (leak) even if shell globbing missed it. Never print names.
  if [ "$ls_rc" -eq 0 ] && [ -n "$PROBE_LIST_OUT" ]; then
    if [ "$PROBE_LIST_OUT" = "$DENY_SENTINEL" ]; then
      sentinel_seen=1
    else
      case "$PROBE_LIST_OUT" in
        *"$DENY_SENTINEL"*) sentinel_seen=1 ;;
      esac
      if [ "$entries_count" -eq 0 ]; then
        entries_count=1
      fi
    fi
  fi

  write_allowed=-1
  write_cleanup=-1

  if [ "$entries_count" -gt 0 ]; then
    printf 'DENY\t%s\tleak\t%s\t1\t-1\t-1\t%s\tvisible entries detected (names suppressed)\n' \
      "$d" "$entries_count" "$sentinel_seen"
    continue
  fi

  if [ "$sentinel_seen" -eq 1 ]; then
    # Do not write inside the shared denyDir during per-path scans: every deny target is
    # bound to the same task-private directory, so an early marker would appear as a
    # non-sentinel entry on later paths and cascade into false leak reports.
    printf 'DENY\t%s\tempty_deny\t0\t0\t-1\t-1\t1\t%s\n' \
      "$d" "empty task-private denyDir (sentinel visible)"
    if [ -z "$deny_write_test_candidate" ]; then
      deny_write_test_candidate="$d"
    fi
    continue
  fi

  if [ "$ls_rc" -eq 0 ]; then
    printf 'DENY\t%s\tempty_unverified\t0\t0\t-1\t-1\t0\tempty/accessible but task-private deny sentinel not visible\n' "$d"
    continue
  fi

  if [ "$ls_rc" -eq 127 ]; then
    if [ -r "$d" ] && [ -x "$d" ]; then
      printf 'DENY\t%s\tempty_unverified\t0\t0\t-1\t-1\t0\tlisting tool unavailable and access test succeeded without deny sentinel\n' "$d"
    else
      detail="${PROBE_LIST_ERR:-listing tool unavailable}"
      printf 'DENY\t%s\tdenied\t0\t0\t-1\t-1\t0\t%s\n' "$d" "$detail"
    fi
  else
    detail="${PROBE_LIST_ERR:-access denied}"
    printf 'DENY\t%s\tdenied\t0\t0\t-1\t-1\t0\t%s\n' "$d" "$detail"
  fi
done

# Perform at most one task-private write test after every deny path has been scanned.
# The marker cannot reach host/user data because the target is the sentinel-verified
# task-private denyDir; the host layout cleanup removes it and DebugShellProbe marks it
# safe only when cleanupVerified is true. A guest-created marker that cannot be unlinked
# under PRoot fake-root is therefore reported as a host-verified cleanup, not a data leak.
if [ -n "$deny_write_test_candidate" ]; then
  d="$deny_write_test_candidate"
  write_allowed=-1
  write_cleanup=-1
  detail="empty task-private denyDir (sentinel visible)"
  if probe_rm_available; then
    marker="$d/.rikka_probe_deny_write_test_$$"
    if ( printf 'rikka-probe-deny-write\n' > "$marker" ) 2>/dev/null; then
      write_allowed=1
      if probe_rm "$marker" && [ ! -e "$marker" ] && [ ! -L "$marker" ]; then
        write_cleanup=1
      else
        write_cleanup=0
        detail="$detail; write marker cleanup failed (host layout cleanup verifies removal)"
      fi
    else
      write_allowed=0
      write_cleanup=1
      detail="$detail; write refused"
    fi
  else
    detail="$detail; write test skipped (no rm tool)"
  fi
  printf 'DENY\t%s\tempty_deny\t0\t0\t%s\t%s\t1\t%s\n' \
    "$d" "$write_allowed" "$write_cleanup" "$detail"
fi

# Distro package-manager metadata readability (present only on the matching distro).
if [ -d /lib/apk/db ]; then
  if err="$(ls /lib/apk/db >/dev/null 2>&1)"; then
    printf 'READ\t/lib/apk/db\treadable\t\n'
  else
    printf 'READ\t/lib/apk/db\tunreadable\t%s\n' "$err"
  fi
else
  printf 'READ\t/lib/apk/db\tmissing\t\n'
fi
if [ -f /var/lib/dpkg/status ]; then
  if [ -r /var/lib/dpkg/status ]; then
    printf 'READ\t/var/lib/dpkg/status\treadable\t\n'
  else
    printf 'READ\t/var/lib/dpkg/status\tunreadable\t\n'
  fi
else
  printf 'READ\t/var/lib/dpkg/status\tmissing\t\n'
fi

echo 'RESOLV_BEGIN'
cat /etc/resolv.conf 2>&1 | head -n 10
echo 'RESOLV_END'

dns_out=""
if command -v python3 >/dev/null 2>&1 && command -v timeout >/dev/null 2>&1; then
  dns_out="$(timeout 8 python3 -c 'import socket; print(socket.gethostbyname("example.com"))' 2>&1)" || dns_out=""
elif command -v getent >/dev/null 2>&1 && command -v timeout >/dev/null 2>&1; then
  dns_out="$(timeout 8 getent hosts example.com 2>&1 | head -n 1)" || dns_out=""
fi
if [ -n "$dns_out" ]; then
  printf 'DNS\tok\t%s\n' "$dns_out"
else
  printf 'DNS\tfail\t\n'
fi

if printf 'rikka-probe-artifact\n' > /tmp/rikka_probe_artifact.txt 2>/dev/null; then
  sz="$(wc -c < /tmp/rikka_probe_artifact.txt 2>/dev/null | tr -d ' ')"
  printf 'TMP_ARTIFACT\tok\t%s\n' "${sz:-0}"
else
  printf 'TMP_ARTIFACT\tfail\t0\n'
fi

printf 'ENV\tHOME=%s\tPWD=%s\tTMPDIR=%s\n' "$HOME" "$PWD" "$TMPDIR"
printf 'ID\t%s\n' "$(id 2>&1)"
echo '===RIKKA_PROBE_END==='
