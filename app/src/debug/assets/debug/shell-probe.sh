# Fixed read-only-ish probe for the debug-only SHELL_PROBE broadcast action.
# Runs inside the existing READY workspace rootfs via the same restricted/scratch
# bind-mount layout as TaskScratchShell: task-private /etc /opt /usr/local /root /home
# /tmp /var /run /srv /mnt /media /dev/shm and 0000 deny overlays for /workspace /sdcard
# /skills /shared /upload /tool_outputs. It only writes throwaway marker files under
# task-private dirs/denyDir and /tmp; DebugShellProbe injects a random sentinel name into
# the task-private denyDir so an accessible-empty deny path can be verified as private.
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

  write_tested=0
  write_allowed=-1
  write_cleanup=-1

  if [ "$entries_count" -gt 0 ]; then
    printf 'DENY\t%s\tleak\t%s\t1\t-1\t-1\t%s\tvisible entries detected (names suppressed)\n' \
      "$d" "$entries_count" "$sentinel_seen"
    continue
  fi

  if [ "$sentinel_seen" -eq 1 ]; then
    detail="empty task-private denyDir (sentinel visible)"
    if probe_rm_available; then
      marker="$d/.rikka_probe_deny_write_test_$$"
      write_tested=1
      if ( printf 'rikka-probe-deny-write\n' > "$marker" ) 2>/dev/null; then
        write_allowed=1
        if probe_rm "$marker" && [ ! -e "$marker" ] && [ ! -L "$marker" ]; then
          write_cleanup=1
        else
          write_cleanup=0
          detail="$detail; write marker cleanup failed"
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
