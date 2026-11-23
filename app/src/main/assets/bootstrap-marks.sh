#!/bin/sh
# Idempotent provisioning script for MarkS Ubuntu 26.04.1 LTS rootfs.
# Args: [ROOTFS] [NATIVE_LIB_DIR] [PERSIST_DIR]
set -eu

ROOTFS="${1:-}"
NATIVE_LIB_DIR="${2:-}"
PERSIST_DIR="${3:-}"

if [ -n "$ROOTFS" ] && [ "$ROOTFS" != "/" ]; then
    R="${ROOTFS%/}"
else
    R=""
fi

mkdir -p "$R/etc" "$R/etc/apt/apt.conf.d" "$R/etc/profile.d" \
         "$R/usr/local/bin" "$R/usr/local/lib" "$R/usr/share/terminfo" \
         "$R/root/.local/bin" "$R/root/.venvs" "$R/root/.cache/cargo-target" \
         "$R/tmp" "$R/tmp/marks-shared" "$R/run/lock" "$R/run/user/0" \
         "$R/run/tmux" "$R/run/marks/bridge" "$R/run/marks/net" \
         "$R/storage" "$R/sdcard" "$R/mnt/sdcard"
chmod 1777 "$R/tmp" "$R/run/lock" "$R/run/tmux" || true

# Clean legacy dead code remnants if present
rm -f "$R/usr/local/bin/edit" "$R/etc/profile.d/marks-env.sh"
if [ -n "$PERSIST_DIR" ] && [ -d "$PERSIST_DIR/usr_local" ]; then
    rm -f "$PERSIST_DIR/usr_local/bin/edit"
fi

# 1. Timezone, hostname, hosts, dynamic DNS symlink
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
ln -sf /run/marks/net/resolv.conf "$R/etc/resolv.conf"

# 2. Android permission groups in /etc/group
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

# 3. APT, Git, tmux, and shell compatibility profile (with OSC 7)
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
if [ -n "${BASH_VERSION:-}" ]; then
    __marks_osc7() {
        printf '\033]7;file://%s%s\033\\' "${HOSTNAME:-ubuntu}" "$PWD"
    }
    case ";${PROMPT_COMMAND:-};" in
        *";__marks_osc7;"*) ;;
        *) PROMPT_COMMAND="__marks_osc7${PROMPT_COMMAND:+; $PROMPT_COMMAND}" ;;
    esac
fi
EOF
chmod 0644 "$R/etc/profile.d/marks-compat.sh"

if [ -f "$R/etc/bash.bashrc" ] && ! grep -q "marks-compat.sh" "$R/etc/bash.bashrc"; then
    printf '\n[ -f /etc/profile.d/marks-compat.sh ] && . /etc/profile.d/marks-compat.sh\n' >> "$R/etc/bash.bashrc"
fi

# Strip stock Ubuntu OSC 0 title-setting PS1 so dynamic drawer titles reflect real foreground state
for rcfile in "$R/root/.bashrc" "$PERSIST_DIR/root/.bashrc"; do
    if [ -n "$rcfile" ] && [ -f "$rcfile" ]; then
        sed -i -E 's/(\\\[)?(\\e|\\033)\]0;[^"]*(\\a|\\007)(\\\])?//g' "$rcfile" 2>/dev/null || true
    fi
done

# 4. Install native binaries & MarkS-managed wrappers into /usr/local/bin (and persist/usr_local/bin)
install_bin_dir() {
    BIN_DIR="$1"
    mkdir -p "$BIN_DIR"

    if [ -n "$NATIVE_LIB_DIR" ]; then
        if [ -f "$NATIVE_LIB_DIR/libmarks_asu.so" ]; then
            cp -f "$NATIVE_LIB_DIR/libmarks_asu.so" "$BIN_DIR/asu"
            chmod 0755 "$BIN_DIR/asu"
        fi
        if [ -f "$NATIVE_LIB_DIR/libmarks_bridge.so" ]; then
            cp -f "$NATIVE_LIB_DIR/libmarks_bridge.so" "$BIN_DIR/marks-bridge"
            chmod 0755 "$BIN_DIR/marks-bridge"
        fi
    fi

    cat > "$BIN_DIR/bwrap" <<'EOF'
#!/bin/sh
REAL_BWRAP=""
for p in /usr/bin/bwrap /bin/bwrap; do
    if [ -x "$p" ]; then REAL_BWRAP="$p"; break; fi
done
[ -n "$REAL_BWRAP" ] || { echo "bwrap: /usr/bin/bwrap not found" >&2; exit 127; }
if [ "$(id -u)" -eq 0 ] && [ ! -e /proc/self/ns/user ]; then
    skip_next=0; filtered=""; i=1; n=$#
    while [ "$i" -le "$n" ]; do
        eval "arg=\${$i}"
        if [ "$skip_next" -eq 1 ]; then skip_next=0; i=$((i + 1)); continue; fi
        case "$arg" in
            --unshare-user|--unshare-user-try|--disable-userns|--assert-userns-disabled) ;;
            --uid|--gid|--userns|--userns2) skip_next=1 ;;
            *) escaped=$(printf "%s" "$arg" | sed "s/'/'\\\\''/g"); filtered="$filtered '$escaped'" ;;
        esac
        i=$((i + 1))
    done
    eval "set -- $filtered"
fi
exec "$REAL_BWRAP" "$@"
EOF

    cat > "$BIN_DIR/uv" <<'EOF'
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

    cat > "$BIN_DIR/sudo" <<'EOF'
#!/bin/sh
if [ -x /usr/bin/sudo ]; then exec /usr/bin/sudo "$@"; fi
if [ "$(id -u)" -ne 0 ]; then echo "sudo: /usr/bin/sudo not installed and uid != 0" >&2; exit 1; fi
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

    cat > "$BIN_DIR/xdg-open" <<'EOF'
#!/bin/sh
[ $# -ge 1 ] || { echo "Usage: xdg-open <url-or-path>" >&2; exit 2; }
exec /usr/local/bin/asu -- /system/bin/am start -a android.intent.action.VIEW -d "$1" >/dev/null
EOF
    ln -sf xdg-open "$BIN_DIR/open"
    ln -sf xdg-open "$BIN_DIR/sensible-browser"
    ln -sf xdg-open "$BIN_DIR/termux-open-url"

    cat > "$BIN_DIR/marks-clip" <<'EOF'
#!/bin/sh
name=$(basename "$0")
mode="auto"
case "$name" in
    pbpaste|termux-clipboard-get|wl-paste) mode="get" ;;
    pbcopy|termux-clipboard-set|wl-copy)   mode="set" ;;
esac
for a in "$@"; do
    case "$a" in
        -o|--out|--output|get) mode="get" ;;
        -i|--in|--input|set)   mode="set" ;;
    esac
done
[ "$mode" = "auto" ] && { [ -t 0 ] && mode="get" || mode="set"; }
if [ "$mode" = "set" ]; then
    data_b64=$(base64 | tr -d '\n')
    [ -t 1 ] && printf '\033]52;c;%s\007' "$data_b64"
fi
EOF
    for alias in pbcopy pbpaste xclip xsel wl-copy wl-paste termux-clipboard-get termux-clipboard-set; do
        ln -sf marks-clip "$BIN_DIR/$alias"
    done

    cat > "$BIN_DIR/apk-install" <<'EOF'
#!/bin/sh
set -eu
launch=0; apk=""
for a in "$@"; do
    case "$a" in --launch) launch=1 ;; *) apk="$a" ;; esac
done
[ -n "$apk" ] && [ -f "$apk" ] || { echo "Usage: apk-install <apk_path> [--launch]" >&2; exit 2; }
size=$(stat -c %s "$apk")
out=$(cat "$apk" | /usr/local/bin/asu -- /system/bin/cmd package install -r -S "$size" 2>&1)
printf '%s\n' "$out"
case "$out" in *Success*) ;; *) exit 1 ;; esac
pkg=""
if command -v aapt2 >/dev/null 2>&1; then
    pkg=$(aapt2 dump badging "$apk" 2>/dev/null | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -n1 || true)
fi
if [ -n "$pkg" ]; then
    /usr/local/bin/asu -- /system/bin/cmd package compile -m speed-profile -f "$pkg" >/dev/null 2>&1 || true
    if [ "$launch" -eq 1 ]; then
        act=$(/usr/local/bin/asu -- /system/bin/cmd package resolve-activity --brief "$pkg" | tail -n1 || true)
        [ -n "$act" ] && /usr/local/bin/asu -- /system/bin/am start -n "$act" >/dev/null
    fi
fi
EOF

    cat > "$BIN_DIR/app-crash" <<'EOF'
#!/bin/sh
pkg="${1:-}"
if [ -n "$pkg" ]; then
    /usr/local/bin/asu -- /system/bin/dumpsys dropbox --print data_app_crash | grep -A 60 -B 5 "$pkg" | tail -n 120 || true
    echo '--- LOGCAT CRASH ---'
    /usr/local/bin/asu -- /system/bin/logcat -b crash -d -t 80 | grep -A 20 -B 2 "$pkg" || true
else
    /usr/local/bin/asu -- /system/bin/dumpsys dropbox --print data_app_crash | tail -n 120 || true
    echo '--- LOGCAT CRASH ---'
    /usr/local/bin/asu -- /system/bin/logcat -b crash -d -t 80 || true
fi
EOF

    cat > "$BIN_DIR/ui-dump" <<'EOF'
#!/bin/sh
tmp="/data/local/tmp/marks_ui_dump_$$.xml"
exec /usr/local/bin/asu -c "uiautomator dump '$tmp' >/dev/null && cat '$tmp' && rm -f '$tmp'"
EOF

    cat > "$BIN_DIR/top-activity" <<'EOF'
#!/bin/sh
exec /usr/local/bin/asu -c "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity|mFocusedApp'; dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'"
EOF

    cat > "$BIN_DIR/droid" <<'EOF'
#!/bin/sh
[ $# -ge 1 ] || { echo "Usage: droid <android_cmd> [args...]" >&2; exit 2; }
exec /usr/local/bin/asu -- "$@"
EOF

    cat > "$BIN_DIR/.marks-android-wrap" <<'EOF'
#!/bin/sh
prog=$(basename "$0")
case "$prog" in
    /*) bin="$prog" ;;
    *)  bin="/system/bin/$prog" ;;
esac
exec /usr/local/bin/asu -- "$bin" "$@"
EOF

    chmod 0755 "$BIN_DIR/bwrap" "$BIN_DIR/uv" "$BIN_DIR/sudo" "$BIN_DIR/xdg-open" \
        "$BIN_DIR/marks-clip" "$BIN_DIR/apk-install" "$BIN_DIR/app-crash" "$BIN_DIR/ui-dump" \
        "$BIN_DIR/top-activity" "$BIN_DIR/droid" "$BIN_DIR/.marks-android-wrap"

    for cmd in am pm cmd input screencap screenrecord settings dumpsys wm logcat getprop setprop service appops ime monkey uiautomator; do
        ln -sf .marks-android-wrap "$BIN_DIR/$cmd"
    done
}

install_bin_dir "$R/usr/local/bin"
if [ -n "$PERSIST_DIR" ] && [ -d "$PERSIST_DIR/usr_local" ]; then
    install_bin_dir "$PERSIST_DIR/usr_local/bin"
fi

# 5. Compile xterm-ghostty terminfo if source & tic are available
if [ -f "$R/usr/share/terminfo/xterm-ghostty.terminfo" ] && [ -x /usr/bin/tic ]; then
    if [ -z "$R" ]; then
        /usr/bin/tic -x -o /usr/share/terminfo /usr/share/terminfo/xterm-ghostty.terminfo || true
    else
        /usr/bin/tic -x -o "$R/usr/share/terminfo" "$R/usr/share/terminfo/xterm-ghostty.terminfo" || true
    fi
fi
