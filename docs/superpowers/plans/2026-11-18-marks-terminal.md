# MarkS Terminal (`com.marks.terminal`) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build and verify the MarkS native Android Ubuntu 26.04.1 LTS terminal app (`com.marks.terminal`) powered by `libghostty-vt` 1.0.1, with a persistent root container daemon (`marks-rootd`), full Android control suite (`asu`, `apk-install`, `am`, `pm`, `input`, `screencap`, `logcat`, `getprop`), and deep compatibility for AI coding CLIs (Claude Code, Codex, Gemini CLI) and TUI/`tmux`.

**Architecture:** Four-layer native architecture:
1. **Persistent Root Container Daemon (`marks-rootd`)**: Runs under `init` (PID 1) in the root cgroup (`uid=0`, `CapEff=000001ffffffffff`, `Seccomp=0`), manages a single isolated mount namespace (`CLONE_NEWNS` + `MS_SLAVE` + self-bound `rootfs`), allocates PTYs inside the container's `/dev/pts`, buffers 256KB of VT output per session for zero-loss UI reattachment, and bridges `asu` to the host Android root namespace.
2. **Native VT Engine (`libghostty-vt` 1.0.1 + `libmarks_vt.so`)**: Zig 0.17.1-compiled `libghostty-vt` wrapped via JNI, handling Synchronized Output (`DECSET 2026` + 40ms watchdog), Grapheme Clusters (`DECSET 2027`), Kitty Keyboard Protocol, SGR Mouse Protocol, OSC 52/5522/9/777/7501, and sub-0.1ms synchronous C-thread query replies (`CSI 6 n`, `DECRQM`, `OSC 10/11`, `DA1`).
3. **144Hz Native Terminal View (`GhosttyTerminalView`)**: Custom Android `View` with pixel-exact procedural Box-Drawing/Braille rendering, Chinese IME `InputConnection` (`deleteSurroundingText` sentinel buffer + inline composing overlay + `GHOSTTY_PASTE_SOURCE_TEXT`), debounced keyboard resize (`WindowInsetsAnimationCompat`), and smart Primary/Alternate screen touch gesture routing.
4. **Layout B Compose Shell (`MainActivity` + `TerminalForegroundService`)**: Left-swipe session drawer + 2-row customizable extra-keys bar with sticky modifiers and dedicated `⌨` IME toggle.

**Tech Stack:** Kotlin 2.2.10, Jetpack Compose BOM 2026.09.00, AGP 9.5.0, Android SDK 37.2 (`buildToolsVersion = "37.0.0"`, `minSdk = 31`, `targetSdk = 36`), NDK 30.0.16248370, CMake 4.1.2, Zig 0.17.1, `libghostty-vt` v1.0.1, Ubuntu Base 26.04.1 LTS (`arm64`).

**Spec:** `/sdcard/Claude/03-代码项目/MarkS/docs/superpowers/specs/2026-11-17-marks-terminal-design.md`

## Global Constraints

- **Package & App Name:** `MarkS`, `applicationId = "com.marks.terminal"`, project path `/sdcard/Claude/03-代码项目/MarkS`.
- **Toolchain Environment:** Always source `. /root/android/env.sh` before running `gradle`; only one Gradle invocation at a time; use `buildToolsVersion = "37.0.0"`, `compileSdk = 37`, `compileSdkMinor = 2`.
- **Native Engine:** `ghostty-org/ghostty` tag `vt-1.0.1` built with Zig `0.17.1` (`aarch64-linux-android.29`, 16KB page size aligned).
- **Bundled Rootfs:** `ubuntu-base-26.04.1-base-arm64.tar.gz` (`35092106` bytes, SHA-256 `5a1906794ced63a71a8119c3f211ef5f0bbe0a243001b4bbd41fdf80c5b219fd`), timezone `Asia/Taipei`, `su` untouched, Android root bridge named `asu`.
- **System Safety:** Never modify Android host `/system`, `/vendor`, `/data` (outside `/data/data/com.marks.terminal`), `/apex`, `/dev`, `/proc`, `/sys`; all mounts must stay inside `marks-rootd`'s `CLONE_NEWNS` with `MS_REC | MS_SLAVE`.
- **Device Testing:** Install release APK (`app-release.apk` signed with debug key) via `bash /root/dev/apk-installer/apk-install.sh` + `droid cmd package compile -m speed-profile -f com.marks.terminal`. Do NOT simulate screen taps/swipes on the live screen while the user is in Termux.

## Review Focus

1. **Unfinished `DECSET 2026` Synchronized Output stream:** If a CLI crashes after sending `\x1b[?2026h` without `\x1b[?2026l`, the 40ms watchdog must release the render hold and flush the frame so the terminal never freezes.
2. **Chinese IME Backspace on empty composing text:** When Sogou/Gboard calls `InputConnection.deleteSurroundingText(1, 0)` instead of `sendKeyEvent(KEYCODE_DEL)`, `GhosttyInputConnection` must translate it into `GHOSTTY_KEY_BACKSPACE` (`0x7f`).
3. **Bubblewrap (`bwrap --unshare-user`) inside Ubuntu rootfs:** When `codex` or `claude` runs `bwrap` with `--unshare-user` on an Android kernel without `CONFIG_USER_NS`, `/usr/local/bin/bwrap` must strip userns flags and succeed (`exit 0`) on the self-bound `/` mount point.
4. **Fast DSR Cursor Position Query (`\x1b[6n`) under load:** When `codex` (`crossterm`) writes `\x1b[6n` to the PTY slave, the C I/O thread must write `\x1b[row;colR` back to the PTY master synchronously within `< 5ms` without waiting for the Android UI thread.
5. **UI Process Death & Reattachment:** If `com.marks.terminal` UI process is killed (`am force-stop` is NOT used; rather UI process kill or Activity recreation) while a shell process is running in `marks-rootd`, re-opening the App must reconnect to `rootd.sock` and restore the live session content from the 256KB ring buffer.

---

### Task 1: Zig 0.17.1 + `libghostty-vt` 1.0.1 Native Build & Gradle Project Scaffolding

**Files:**
- Create: `/sdcard/Claude/03-代码项目/MarkS/settings.gradle.kts`
- Create: `/sdcard/Claude/03-代码项目/MarkS/build.gradle.kts`
- Create: `/sdcard/Claude/03-代码项目/MarkS/gradle.properties`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/build.gradle.kts`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/cpp/include/ghostty/vt.h` (and `vt/*.h` from `vt-1.0.1`)
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/jniLibs/arm64-v8a/libghostty-vt.so`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/assets/ubuntu-base-26.04.1-base-arm64.tar.gz`

**Interfaces:**
- Produces:
  - Prebuilt `app/src/main/jniLibs/arm64-v8a/libghostty-vt.so` exporting the `ghostty_terminal_*`, `ghostty_render_state_*`, `ghostty_key_encoder_*`, `ghostty_mouse_encoder_*`, `ghostty_selection_gesture_*` C ABI (`vt-1.0.1`).
  - Verified `app/src/main/assets/ubuntu-base-26.04.1-base-arm64.tar.gz` (SHA-256 `5a1906794ced63a71a8119c3f211ef5f0bbe0a243001b4bbd41fdf80c5b219fd`).

- [ ] **Step 1: Download Zig 0.17.1 (`aarch64-linux`) and compile `libghostty-vt.so` (`vt-1.0.1`) for `aarch64-linux-android`**
  - Download `https://ziglang.org/download/0.17.1/zig-aarch64-linux-0.17.1.tar.xz` into `/root/android/zig-0.17.1`.
  - Clone/fetch `https://github.com/ghostty-org/ghostty` tag `vt-1.0.1` in `/root/dev/ghostty-build` and build `libghostty-vt.so` targeting `aarch64-linux-android` with `-Doptimize=ReleaseFast`.
  - Verify exported symbols with `nm -D libghostty-vt.so | grep ghostty_terminal_new`.

- [ ] **Step 2: Download and verify `ubuntu-base-26.04.1-base-arm64.tar.gz`**
  - Download `https://cdimage.ubuntu.com/ubuntu-base/releases/26.04.1/release/ubuntu-base-26.04.1-base-arm64.tar.gz` to `app/src/main/assets/ubuntu-base-26.04.1-base-arm64.tar.gz`.
  - Verify `sha256sum` equals `5a1906794ced63a71a8119c3f211ef5f0bbe0a243001b4bbd41fdf80c5b219fd`.

- [ ] **Step 3: Create Gradle project configuration (`settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `app/build.gradle.kts`)**
  - Configure `namespace = "com.marks.terminal"`, `applicationId = "com.marks.terminal"`, `compileSdk = 37`, `compileSdkMinor = 2`, `buildToolsVersion = "37.0.0"`, `minSdk = 31`, `targetSdk = 36`, `ndkVersion = "30.0.16248370"`, `cmake { version = "4.1.2" }`, and `androidResources { noCompress += listOf("gz", "tgz", "so") }`.

- [ ] **Step 4: Verify CMake & Gradle configuration compiles**
  - Run: `. /root/android/env.sh && cd /sdcard/Claude/03-代码项目/MarkS && gradle help`
  - Expected: `BUILD SUCCESSFUL`

- [ ] **Step 5: Commit Task 1**
  - Commit project build files and headers (keep large `.tar.gz` tracked or documented cleanly).

---

### Task 2: Root Container Daemon (`marks-rootd`), `libbinderfix.so`, `asu` Client & Ubuntu Provisioning Suite

**Files:**
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/cpp/CMakeLists.txt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/cpp/binderfix.c`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/cpp/marks_rootd.c`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/cpp/asu_client.c`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/assets/bootstrap-marks.sh`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/assets/xterm-ghostty.terminfo`

**Interfaces:**
- Produces:
  - `libbinderfix.so`: `LD_PRELOAD` shim mapping `/dev/{,hw,vnd}binder` -> `/dev/binderfs/{,hw,vnd}binder` and answering `servicemanager.ready=true`.
  - `libmarks_rootd.so` (PIE executable packaged as `.so` for `extractNativeLibs="true"`):
    - Daemonizes (`fork` + `setsid` + `fork`), writes PID to `/sys/fs/cgroup/cgroup.procs` and `-900` to `/proc/self/oom_score_adj`.
    - Creates container mount namespace holder (`unshare(CLONE_NEWNS)` -> `mount(NULL, "/", NULL, MS_REC | MS_SLAVE, NULL)` -> `mount(rootfs, rootfs, NULL, MS_BIND, NULL)` -> mounts `/proc`, `/sys`, `/dev`, `/dev/pts`, `/dev/shm`, `/run`, `/dev/binderfs`, `/dev/__properties__`, `/dev/socket`, Android system dirs, `/storage`, `/sdcard`, `/mnt/sdcard`).
    - Listens on `<appFilesDir>/run/rootd.sock` (protocol: `LIST\n`, `NEW <cols> <rows> <title>\n`, `ATTACH <id> <cols> <rows>\n`, `RESIZE <id> <cols> <rows> <w_px> <h_px>\n`, `KILL <id>\n`, `EXEC <cmd>\n`) and `<appFilesDir>/run/host-exec.sock` (for `asu`).
    - Each session allocates its PTY inside the container's `/dev/pts/ptmx`, calls `setgroups([0, 1007, 1015, 1023, 1028, 3001, 3002, 3003, 3004, 9997])`, and maintains a 256KB ring buffer.
  - `libmarks_asu.so` (installed into Ubuntu `/usr/local/bin/asu`): connects to `/run/marks/host-exec.sock` to run interactive or `-c` commands in the host Android root namespace (`u:r:magisk:s0`).
  - `bootstrap-marks.sh`: Configures `Asia/Taipei`, `/etc/hosts`, `/etc/resolv.conf`, `/etc/apt/apt.conf.d/99marks-android`, `/etc/gitconfig`, `/etc/tmux.conf`, `/etc/profile.d/marks-compat.sh`, `xterm-ghostty` terminfo, and `/usr/local/bin/{bwrap,uv,sudo,xdg-open,open,termux-open-url,marks-clip,pbcopy,pbpaste,xclip,xsel,wl-copy,wl-paste,termux-clipboard-get,termux-clipboard-set,apk-install,app-crash,ui-dump,top-activity,droid,am,pm,cmd,input,screencap,screenrecord,settings,dumpsys,wm,logcat,getprop,setprop,service,appops,ime,monkey,uiautomator}`.

- [ ] **Step 1: Implement `binderfix.c`, `asu_client.c`, and `marks_rootd.c`**
  - Implement the Unix domain socket protocol, container namespace setup (including self-bind `mount(rootfs, rootfs, NULL, MS_BIND, NULL)` and `/dev/fd` symlinks), 256KB session ring buffer, and host root command execution bridge.

- [ ] **Step 2: Implement `bootstrap-marks.sh` and `xterm-ghostty.terminfo`**
  - Write idempotent first-boot setup script covering all 7 low-level compatibility layers, TUI/`tmux` config, and Android control wrappers.

- [ ] **Step 3: Compile native binaries via Gradle/CMake and test `marks-rootd` + `bwrap` + `asu` in a scratch rootfs on device**
  - Run: `. /root/android/env.sh && cd /sdcard/Claude/03-代码项目/MarkS && gradle externalNativeBuildRelease`
  - Verify `libmarks_rootd.so`, `libmarks_asu.so`, and `libbinderfix.so` compile cleanly with zero errors.

- [ ] **Step 4: Commit Task 2**

---

### Task 3: `libghostty-vt` 1.0.1 JNI Bridge & Synchronous Query Engine (`libmarks_vt.so` + `GhosttySession.kt`)

**Files:**
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/cpp/marks_vt_jni.c`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/java/com/marks/terminal/vt/GhosttyNative.kt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/java/com/marks/terminal/vt/GhosttySession.kt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/test/java/com/marks/terminal/vt/GhosttyProtocolTest.kt`

**Interfaces:**
- Consumes: `libghostty-vt.so` (`ghostty/vt.h`), `rootd.sock` stream.
- Produces:
  - `GhosttyNative`: JNI bindings for creating/destroying a session, connecting a socket FD to the native C reader thread, resizing, encoding keys (`encodeKey`), encoding mouse events (`encodeMouse`), pasting (`pasteText` with `isClipboard: Boolean`), scrolling (`scrollViewport`), selection gestures (`selectionGesture`), and packing dirty/full render snapshots into a direct `ByteBuffer`.
  - Synchronous C-level `on_write_pty` callback that writes DSR (`\x1b[6n`), DECRQM, DA1/DA2, XTWINOPS, and OSC 10/11 replies directly to the session socket FD on the reader thread in `< 0.1ms`.
  - `on_render_hold` callback implementing Mode 2026 Synchronized Output with a 40ms watchdog timer.

- [ ] **Step 1: Write unit tests in `GhosttyProtocolTest.kt` covering Review Focus items (Mode 2026 40ms watchdog, DSR cursor reply, cell packing layout)**
- [ ] **Step 2: Implement `marks_vt_jni.c`, `GhosttyNative.kt`, and `GhosttySession.kt`**
  - Pack each cell in the render snapshot buffer with `(codepoint/utf8 offset, fg_rgb, bg_rgb, flags: bold/italic/underline/strikethrough/inverse/wide/selected)` plus cursor state (`x, y, visible, style, wide_tail`) and scrollbar state (`total, offset, len`).
- [ ] **Step 3: Build JNI library and run unit tests**
  - Run: `. /root/android/env.sh && cd /sdcard/Claude/03-代码项目/MarkS && gradle testReleaseUnitTest assembleRelease`
  - Expected: `BUILD SUCCESSFUL`
- [ ] **Step 4: Commit Task 3**

---

### Task 4: 144Hz Native Terminal View, Procedural Box-Drawing & Chinese IME (`GhosttyTerminalView.kt`)

**Files:**
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/java/com/marks/terminal/ui/BoxDrawingRenderer.kt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/java/com/marks/terminal/ui/GhosttyTerminalView.kt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/test/java/com/marks/terminal/ui/BoxDrawingRendererTest.kt`

**Interfaces:**
- Consumes: `GhosttySession` render snapshot buffer and input methods.
- Produces:
  - `GhosttyTerminalView(context)`: Custom `View` with:
    - 144Hz `Canvas` renderer drawing background spans, procedurally aligned Box-Drawing (`U+2500..U+257F`), Block Elements (`U+2580..U+259F`), 1-cell Braille spinners (`U+2800..U+28FF`), CJK/Emoji/ASCII text, selection highlights, inline IME composing bubble, and cursor.
    - `GhosttyInputConnection` handling Chinese IME `commitText` (`GHOSTTY_PASTE_SOURCE_TEXT`), `setComposingText`, and `deleteSurroundingText` sentinel backspace translation.
    - Touch gesture handling: pinch-to-zoom font size, smart scroll/mouse routing (Primary scrollback vs Alternate Mode 1007 arrow scroll vs SGR 1006 mouse wheel/tap without hiding IME), long-press selection + URL detection popup, `WindowInsetsAnimationCompat` 80ms resize debouncing, and `setSystemGestureExclusionRects` for left drawer swipe.

- [ ] **Step 1: Write unit tests in `BoxDrawingRendererTest.kt` and IME backspace tests**
- [ ] **Step 2: Implement `BoxDrawingRenderer.kt` and `GhosttyTerminalView.kt`**
- [ ] **Step 3: Run unit tests**
  - Run: `. /root/android/env.sh && cd /sdcard/Claude/03-代码项目/MarkS && gradle testReleaseUnitTest`
  - Expected: `BUILD SUCCESSFUL`
- [ ] **Step 4: Commit Task 4**

---

### Task 5: Foreground Service, Rootfs Installer & Layout B Compose UI (`MainActivity.kt`, `ExtraKeysBar.kt`, `SessionDrawer.kt`)

**Files:**
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/java/com/marks/terminal/service/RootfsInstaller.kt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/java/com/marks/terminal/service/RootDaemonManager.kt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/java/com/marks/terminal/service/TerminalForegroundService.kt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/java/com/marks/terminal/ui/ExtraKeysBar.kt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/java/com/marks/terminal/ui/SessionDrawer.kt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/java/com/marks/terminal/MainActivity.kt`
- Create: `/sdcard/Claude/03-代码项目/MarkS/app/src/main/AndroidManifest.xml`

**Interfaces:**
- Consumes: `GhosttyTerminalView`, `GhosttySession`, `libmarks_rootd.so`, `ubuntu-base-26.04.1-base-arm64.tar.gz`, `bootstrap-marks.sh`.
- Produces:
  - Complete installable Android App (`com.marks.terminal`) with:
    - Offline first-boot Ubuntu 26.04.1 extractor & provisioner with progress screen;
    - Automatic `marks-rootd` startup via system `su` and live session discovery/reattachment;
    - `TerminalForegroundService` holding `PARTIAL_WAKE_LOCK` + `WifiLock` and posting OSC 9/777/7501 notifications;
    - Layout B UI: Left `ModalNavigationDrawer` (session list, CWD, AI status badge, new/rename/kill session, container reset) + `GhosttyTerminalView` + 2-row `ExtraKeysBar` (`Esc`, `/`, `-`, `Home`, `↑`, `End`, `PgUp`, `⌫` / `Tab`, `Ctrl`, `Alt`, `←`, `↓`, `→`, `PgDn`, `⌨`, plus swipeable page 2 with `☰`, `Paste`, `|`, `~`, `F1`-`F12`).

- [ ] **Step 1: Implement `RootfsInstaller.kt`, `RootDaemonManager.kt`, and `TerminalForegroundService.kt`**
- [ ] **Step 2: Implement `ExtraKeysBar.kt`, `SessionDrawer.kt`, `MainActivity.kt`, and `AndroidManifest.xml`**
- [ ] **Step 3: Build Release APK**
  - Run: `. /root/android/env.sh && cd /sdcard/Claude/03-代码项目/MarkS && gradle assembleRelease`
  - Expected: `BUILD SUCCESSFUL` with `app/build/outputs/apk/release/app-release.apk` generated.
- [ ] **Step 4: Commit Task 5**

---

### Task 6: Real-Device Installation, End-to-End Verification & Stress Testing

**Files:**
- Modify: Any files requiring fixes discovered during live device verification.

- [ ] **Step 1: Silently install `app-release.apk` and run `speed-profile` compilation**
  - Run:
    ```bash
    bash /root/dev/apk-installer/apk-install.sh /sdcard/Claude/03-代码项目/MarkS/app/build/outputs/apk/release/app-release.apk
    droid cmd package compile -m speed-profile -f com.marks.terminal
    ```
  - Expected: `Success`

- [ ] **Step 2: Grant storage/notification/battery permissions via `droid` and launch `com.marks.terminal/.MainActivity`**
  - Run:
    ```bash
    droid appops set com.marks.terminal MANAGE_EXTERNAL_STORAGE allow
    droid pm grant com.marks.terminal android.permission.POST_NOTIFICATIONS
    droid cmd deviceidle whitelist +com.marks.terminal
    droid am start -W -n com.marks.terminal/.MainActivity
    ```
  - Wait for first-boot extraction to complete, take a verification screenshot (`droid screencap -p`), inspect visual quality, and clean up temporary screenshot files.

- [ ] **Step 3: Execute End-to-End Container & AI Compatibility Test Suite inside MarkS Ubuntu**
  - Verify via `marks-rootd` exec / session:
    1. Ubuntu version (`26.04.1 LTS`), timezone (`Asia/Taipei`), UTF-8 locale;
    2. Capabilities & Seccomp (`CapEff: 000001ffffffffff`, `Seccomp: 0`);
    3. Bubblewrap sandbox (`bwrap --unshare-user --ro-bind /usr /usr --symlink usr/lib /lib --proc /proc --dev /dev /usr/bin/true` returns `0`);
    4. PTY device node (`tty` returns `/dev/pts/0`, `/dev/fd/0` valid) & sub-millisecond DSR `\x1b[6n` response;
    5. `asu -c id` returns `uid=0(root) ... context=u:r:magisk:s0`;
    6. Android control commands inside Ubuntu (`getprop ro.build.version.release`, `logcat -d -t 5`, `top-activity`, `ui-dump`, `screencap -p`, `apk-install`);
    7. Bidirectional `/sdcard` file read/write + `/sdcard` `uv` / `git` / `cargo` compatibility;
    8. `tmux` session startup, box-drawing rendering, and UI process restart session survival (`kill` UI process -> relaunch `MainActivity` -> session still running);
    9. Host mount namespace cleanliness (`findmnt` outside MarkS container shows zero leaked mounts).

- [ ] **Step 4: Final git commit and clean up temporary test artifacts**
