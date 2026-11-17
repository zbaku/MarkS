#!/bin/sh
# Idempotent provisioning script for MarkS Ubuntu 26.04.1 LTS rootfs.
# Can be run offline against $ROOTFS on first boot (or inside the container).
set -eu

ROOTFS="${1:-}"
NATIVE_LIB_DIR="${2:-}"

if [ -n "$ROOTFS" ] && [ "$ROOTFS" != "/" ]; then
    R="${ROOTFS%/}"
else
    R=""
fi

mkdir -p "$R/etc" "$R/etc/apt/apt.conf.d" "$R/etc/profile.d" \
         "$R/usr/local/bin" "$R/usr/local/lib" "$R/usr/share/terminfo" \
         "$R/root/.local/bin" "$R/root/.venvs" "$R/root/.cache/cargo-target" \
         "$R/tmp" "$R/run/lock" "$R/run/user/0" "$R/run/tmux" "$R/run/marks" \
         "$R/storage" "$R/sdcard" "$R/mnt/sdcard"
chmod 1777 "$R/tmp" "$R/run/lock" "$R/run/tmux" || true

# 1. Native binaries from APK nativeLibraryDir (when provided)
if [ -n "$NATIVE_LIB_DIR" ]; then
    if [ -f "$NATIVE_LIB_DIR/libmarks_asu.so" ]; then
        cp -f "$NATIVE_LIB_DIR/libmarks_asu.so" "$R/usr/local/bin/asu"
        chmod 0755 "$R/usr/local/bin/asu"
    fi
    if [ -f "$NATIVE_LIB_DIR/libbinderfix.so" ]; then
        cp -f "$NATIVE_LIB_DIR/libbinderfix.so" "$R/usr/local/lib/libbinderfix.so"
        chmod 0755 "$R/usr/local/lib/libbinderfix.so"
    fi
fi

# 2. Timezone (Asia/Taipei), hostname, hosts, DNS
printf 'Asia/Taipei\n' > "$R/etc/timezone"
if [ -f "$R/usr/share/zoneinfo/Asia/Taipei" ]; then
    ln -sf /usr/share/zoneinfo/Asia/Taipei "$R/etc/localtime"
fi

printf 'ubuntu\n' > "$R/etc/hostname"
cat > "$R/etc/hosts" <<'EOF'
127.0.0.1 localhost ubuntu
::1 localhost ip6-localhost ip6-loopback
EOF

rm -f "$R/etc/resolv.conf"
cat > "$R/etc/resolv.conf" <<'EOF'
nameserver 8.8.8.8
nameserver 8.8.4.4
nameserver 223.5.5.5
EOF

# 3. Android permission groups in /etc/group
add_group() {
    name="$1"; gid="$2"
    if ! grep -q "^${name}:" "$R/etc/group" 2>/dev/null; then
        printf '%s:x:%s:root\n' "$name" "$gid" >> "$R/etc/group"
    fi
}
add_group aid_log 1007
add_group aid_sdcard_rw 1015
add_group aid_media_rw 1023
add_group aid_sdcard_r 1028
add_group aid_net_bt_admin 3001
add_group aid_net_bt 3002
add_group aid_inet 3003
add_group aid_net_raw 3004
add_group aid_everybody 9997

# 4. APT, Git, tmux, and shell compatibility profile
cat > "$R/etc/apt/apt.conf.d/99marks-android" <<'EOF'
APT::Sandbox::User "root";
Acquire::Retries "3";
EOF

cat > "$R/etc/gitconfig" <<'EOF'
[safe]
	directory = *
[core]
	fileMode = false
	symlinks = false
EOF

cat > "$R/etc/tmux.conf" <<'EOF'
set -sg escape-time 0
set -g default-terminal "tmux-256color"
set -s extended-keys on
set -as terminal-features ",*:extkeys,*:sync,*:RGB,*:clipboard,*:osc7,*:hyperlinks,*:usstyle"
set -g allow-passthrough on
set -g set-clipboard on
set -g mouse on
set -g focus-events on
set -g history-limit 50000
set -g base-index 1
setw -g pane-base-index 1
EOF

cat > "$R/etc/profile.d/marks-compat.sh" <<'EOF'
export LANG=C.UTF-8
export LC_ALL=C.UTF-8
export TERM="${TERM:-xterm-256color}"
export COLORTERM=truecolor
if [ -f /usr/share/zoneinfo/Asia/Taipei ]; then
    export TZ=Asia/Taipei
else
    export TZ=CST-8
fi
export TMPDIR=/tmp
export XDG_RUNTIME_DIR=/run/user/0
export TMUX_TMPDIR=/run/tmux
export CARGO_TARGET_DIR=/root/.cache/cargo-target
export MOZ_FAKE_NO_SANDBOX=1
export ELECTRON_DISABLE_SANDBOX=1
export NODE_PATH=/usr/local/lib/node_modules
export PATH="/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
EOF
chmod 0644 "$R/etc/profile.d/marks-compat.sh"

if [ -f "$R/etc/bash.bashrc" ] && ! grep -q "marks-compat.sh" "$R/etc/bash.bashrc"; then
    printf '\n[ -f /etc/profile.d/marks-compat.sh ] && . /etc/profile.d/marks-compat.sh\n' >> "$R/etc/bash.bashrc"
fi

# 5. bwrap compatibility wrapper (strips --unshare-user on root Android kernels without CONFIG_USER_NS)
cat > "$R/usr/local/bin/bwrap" <<'EOF'
#!/bin/sh
REAL_BWRAP=""
for p in /usr/bin/bwrap /bin/bwrap; do
    if [ -x "$p" ]; then REAL_BWRAP="$p"; break; fi
done
[ -n "$REAL_BWRAP" ] || { echo "bwrap: /usr/bin/bwrap not found" >&2; exit 127; }

if [ "$(id -u)" -eq 0 ] && [ ! -e /proc/self/ns/user ]; then
    args=""
    skip_next=0
    set -- "$@"
    # Filter userns flags unsupported when CONFIG_USER_NS is disabled
    filtered=""
    i=1
    n=$#
    while [ "$i" -le "$n" ]; do
        eval "arg=\${$i}"
        if [ "$skip_next" -eq 1 ]; then
            skip_next=0
            i=$((i + 1))
            continue
        fi
        case "$arg" in
            --unshare-user|--unshare-user-try|--disable-userns|--assert-userns-disabled)
                ;;
            --uid|--gid|--userns|--userns2)
                skip_next=1
                ;;
            *)
                escaped=$(printf "%s" "$arg" | sed "s/'/'\\\\''/g")
                filtered="$filtered '$escaped'"
                ;;
        esac
        i=$((i + 1))
    done
    eval "set -- $filtered"
fi
exec "$REAL_BWRAP" "$@"
EOF
chmod 0755 "$R/usr/local/bin/bwrap"

# 6. uv compatibility wrapper for /sdcard FUSE filesystem
cat > "$R/usr/local/bin/uv" <<'EOF'
#!/bin/sh
REAL_UV=""
for p in /root/.local/bin/uv /root/.cargo/bin/uv /usr/bin/uv; do
    if [ -x "$p" ]; then REAL_UV="$p"; break; fi
done
[ -n "$REAL_UV" ] || { echo "uv: binary not found" >&2; exit 127; }

case "${PWD:-}" in
    /sdcard*|/storage*|/mnt/sdcard*)
        export UV_LINK_MODE=copy
        if [ -z "${UV_PROJECT_ENVIRONMENT:-}" ]; then
            base=$(basename "$PWD" | tr -cs 'A-Za-z0-9._-' '_')
            export UV_PROJECT_ENVIRONMENT="/root/.venvs/sd-$base"
        fi
        ;;
esac
exec "$REAL_UV" "$@"
EOF
chmod 0755 "$R/usr/local/bin/uv"

# 7. sudo transparent passthrough shim when sudo package is not installed
cat > "$R/usr/local/bin/sudo" <<'EOF'
#!/bin/sh
if [ -x /usr/bin/sudo ]; then
    exec /usr/bin/sudo "$@"
fi
if [ "$(id -u)" -ne 0 ]; then
    echo "sudo: /usr/bin/sudo not installed and uid != 0" >&2
    exit 1
fi
while [ $# -gt 0 ]; do
    case "$1" in
        -u|-g|-C|-D|-h|-p|-r|-t|-T|-U) shift 2 2>/dev/null || break ;;
        --) shift; break ;;
        -*) shift ;;
        *) break ;;
    esac
done
[ $# -gt 0 ] && exec "$@"
exec /bin/bash -l
EOF
chmod 0755 "$R/usr/local/bin/sudo"

# 8. xdg-open + browser aliases via Android Intent
cat > "$R/usr/local/bin/xdg-open" <<'EOF'
#!/bin/sh
[ $# -ge 1 ] || { echo "Usage: xdg-open <url-or-path>" >&2; exit 2; }
url="$1"
escaped=$(printf "%s" "$url" | sed "s/'/'\\\\''/g")
exec /usr/local/bin/asu -c "am start -a android.intent.action.VIEW -d '$escaped' >/dev/null"
EOF
chmod 0755 "$R/usr/local/bin/xdg-open"
ln -sf xdg-open "$R/usr/local/bin/open"
ln -sf xdg-open "$R/usr/local/bin/sensible-browser"
ln -sf xdg-open "$R/usr/local/bin/termux-open-url"

# 9. marks-clip + clipboard CLI aliases
cat > "$R/usr/local/bin/marks-clip" <<'EOF'
#!/bin/sh
set -eu
name=$(basename "$0")
mode="auto"
case "$name" in
    pbpaste|termux-clipboard-get|wl-paste) mode="get" ;;
    pbcopy|termux-clipboard-set|wl-copy)   mode="set" ;;
esac
for a in "$@"; do
    case "$a" in
        -o|--out|--output) mode="get" ;;
        -i|--in|--input)   mode="set" ;;
        get) mode="get" ;;
        set) mode="set" ;;
    esac
done
[ "$mode" = "auto" ] && { [ -t 0 ] && mode="get" || mode="set"; }

py_clip() {
    python3 -c '
import socket, sys
mode = sys.argv[1]
s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
s.connect("/run/marks/clip.sock")
if mode == "set":
    data = sys.stdin.buffer.read()
    s.sendall(f"CLIP_SET {len(data)}\n".encode() + data)
    s.recv(64)
else:
    s.sendall(b"CLIP_GET\n")
    hdr = b""
    while not hdr.endswith(b"\n"):
        ch = s.recv(1)
        if not ch: break
        hdr += ch
    n = int(hdr.decode().strip().split()[1]) if hdr.startswith(b"OK ") else 0
    out = bytearray()
    while len(out) < n:
        chunk = s.recv(min(65536, n - len(out)))
        if not chunk: break
        out.extend(chunk)
    sys.stdout.buffer.write(out)
' "$mode"
}

if command -v python3 >/dev/null 2>&1 && [ -S /run/marks/clip.sock ]; then
    py_clip
    exit 0
fi

if [ "$mode" = "set" ]; then
    data_b64=$(base64 | tr -d '\n')
    [ -t 1 ] && printf '\033]52;c;%s\007' "$data_b64"
fi
EOF
chmod 0755 "$R/usr/local/bin/marks-clip"
for alias in pbcopy pbpaste xclip xsel wl-copy wl-paste termux-clipboard-get termux-clipboard-set; do
    ln -sf marks-clip "$R/usr/local/bin/$alias"
done

# 10. AI Android dev/debug helper commands
cat > "$R/usr/local/bin/apk-install" <<'EOF'
#!/bin/sh
set -eu
launch=0
apk=""
for a in "$@"; do
    case "$a" in
        --launch) launch=1 ;;
        *) apk="$a" ;;
    esac
done
[ -n "$apk" ] && [ -f "$apk" ] || { echo "Usage: apk-install <apk_path> [--launch]" >&2; exit 2; }
size=$(stat -c %s "$apk")
out=$(cat "$apk" | /usr/local/bin/asu -c "cmd package install -r -S $size")
printf '%s\n' "$out"
case "$out" in
    *Success*) ;;
    *) exit 1 ;;
esac

pkg=""
if command -v aapt2 >/dev/null 2>&1; then
    pkg=$(aapt2 dump badging "$apk" 2>/dev/null | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -n1 || true)
fi
if [ -n "$pkg" ]; then
    /usr/local/bin/asu -c "cmd package compile -m speed-profile -f '$pkg' >/dev/null 2>&1 || true"
    if [ "$launch" -eq 1 ]; then
        act=$(/usr/local/bin/asu -c "cmd package resolve-activity --brief '$pkg' | tail -n1" || true)
        [ -n "$act" ] && /usr/local/bin/asu -c "am start -n '$act' >/dev/null"
    fi
fi
EOF
chmod 0755 "$R/usr/local/bin/apk-install"

cat > "$R/usr/local/bin/app-crash" <<'EOF'
#!/bin/sh
pkg="${1:-}"
if [ -n "$pkg" ]; then
    escaped=$(printf "%s" "$pkg" | sed "s/'/'\\\\''/g")
    /usr/local/bin/asu -c "dumpsys dropbox --print data_app_crash | grep -A 60 -B 5 '$escaped' | tail -n 120; echo '--- LOGCAT CRASH ---'; logcat -b crash -d -t 80 | grep -A 20 -B 2 '$escaped' || true"
else
    /usr/local/bin/asu -c "dumpsys dropbox --print data_app_crash | tail -n 120; echo '--- LOGCAT CRASH ---'; logcat -b crash -d -t 80"
fi
EOF
chmod 0755 "$R/usr/local/bin/app-crash"

cat > "$R/usr/local/bin/ui-dump" <<'EOF'
#!/bin/sh
exec /usr/local/bin/asu -c "uiautomator dump /data/local/tmp/marks_ui_dump.xml >/dev/null && cat /data/local/tmp/marks_ui_dump.xml && rm -f /data/local/tmp/marks_ui_dump.xml"
EOF
chmod 0755 "$R/usr/local/bin/ui-dump"

cat > "$R/usr/local/bin/top-activity" <<'EOF'
#!/bin/sh
exec /usr/local/bin/asu -c "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity|mFocusedApp'; dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'"
EOF
chmod 0755 "$R/usr/local/bin/top-activity"

cat > "$R/usr/local/bin/droid" <<'EOF'
#!/bin/sh
[ $# -ge 1 ] || { echo "Usage: droid <android_cmd> [args...]" >&2; exit 2; }
cmd_str=""
for a in "$@"; do
    escaped=$(printf "%s" "$a" | sed "s/'/'\\\\''/g")
    cmd_str="$cmd_str '$escaped'"
done
exec /usr/local/bin/asu -c "exec $cmd_str"
EOF
chmod 0755 "$R/usr/local/bin/droid"

# 11. Transparent Android /system/bin wrappers via asu
cat > "$R/usr/local/bin/.marks-android-wrap" <<'EOF'
#!/bin/sh
prog=$(basename "$0")
case "$prog" in
    /*) bin="$prog" ;;
    *)  bin="/system/bin/$prog" ;;
esac
cmd_str="'$bin'"
for a in "$@"; do
    escaped=$(printf "%s" "$a" | sed "s/'/'\\\\''/g")
    cmd_str="$cmd_str '$escaped'"
done
exec /usr/local/bin/asu -c "exec $cmd_str"
EOF
chmod 0755 "$R/usr/local/bin/.marks-android-wrap"

for cmd in am pm cmd input screencap screenrecord settings dumpsys wm logcat getprop setprop service appops ime monkey uiautomator; do
    ln -sf .marks-android-wrap "$R/usr/local/bin/$cmd"
done

# 12. Compile xterm-ghostty terminfo if source & tic are available
if [ -f "$R/usr/share/terminfo/xterm-ghostty.terminfo" ]; then
    if [ -z "$R" ] && [ -x /usr/bin/tic ]; then
        /usr/bin/tic -x -o /usr/share/terminfo /usr/share/terminfo/xterm-ghostty.terminfo || true
    elif [ -n "$R" ] && [ -x /usr/bin/tic ]; then
        /usr/bin/tic -x -o "$R/usr/share/terminfo" "$R/usr/share/terminfo/xterm-ghostty.terminfo" || true
    fi
fi
