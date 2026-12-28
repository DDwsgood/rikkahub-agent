# Fixed read-only-ish probe for the debug-only SHELL_PROBE broadcast action.
# Runs inside the existing READY workspace rootfs via the same restricted/scratch
# bind-mount layout as TaskScratchShell: task-private /etc /opt /usr/local /root /home
# /tmp /var /run /srv /mnt /media /dev/shm and 0000 deny overlays for /workspace /sdcard
# /skills /shared /upload /tool_outputs. It only writes throwaway marker files under
# task-private dirs and /tmp.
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

for d in /workspace /sdcard /skills /shared /upload /tool_outputs; do
  err="$( (cd "$d") 2>&1 )"
  rc=$?
  if [ "$rc" -eq 0 ]; then
    printf 'DENY\t%s\taccessible\t\n' "$d"
  else
    case "$err" in
      *[Pp]ermission*denied*) printf 'DENY\t%s\tdenied\t%s\n' "$d" "$err" ;;
      *) printf 'DENY\t%s\tunavailable\t%s\n' "$d" "$err" ;;
    esac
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
