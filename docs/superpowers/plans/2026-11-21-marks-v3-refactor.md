# MarkS v3.0 Full Refactor Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Rebuild MarkS cleanly from baseline `d57bef8` into a strictly modular (≤350 lines/file, hard cap 400) Android Root Ubuntu 26.04.1 LTS development terminal with locked zero-top-bar UI, bounded VT scrollback + binary snapshot recovery, dual-process `marks-rootd` + `marks-pty` session resilience, incremental search, hardware keyboard, full bidirectional Android bridge (`app-bridge.sock` / `marks-bridge` / `asu`), layered persistence + verified rollback backup, and Stage 1→6 on-device verification.

**Architecture:** Clean split into 4 native libraries/binaries (`libmarks_rootd.so` with `--session-worker` per-session PTY holder, `libmarks_asu.so`, `libmarks_bridge.so`, `libmarks_vt.so`) and focused Kotlin layers (`vt/`, `service/`, `state/`, `ui/`, `ui/terminal/`). Directory-level Unix socket bind-mounts (`run/bridge`, `run/net`, `shared`) decouple bridge RPCs from `rootd.sock` and survive App restarts.

**Tech Stack:** Kotlin 2.2.10, Jetpack Compose BOM `2026.09.00`, AGP 9.5.0, `compileSdk = 37` (`minor = 2`), `targetSdk = 36`, `minSdk = 31`, `buildToolsVersion = "37.0.0"`, NDK `30.0.16248370`, CMake `4.1.2`, C11, `libghostty-vt 1.0.1`, JUnit 4 + Robolectric 4.18.

**Spec:** `docs/superpowers/specs/2026-11-21-marks-refactor-design.md` (plus `docs/superpowers/specs/2026-11-21-stage0-feasibility-audit.md` and `docs/已核实事实.md`).

## Global Constraints

- Baseline: clean `d57bef8` + Stage 0 commit `82c420a`; `versionCode = 3`, `versionName = "2.0.0"`.
- Line cap: every Kotlin and C source file target `≤ 350` lines, absolute max `400` lines (verify via `wc -l` at every stage gate).
- UI lock: exact parity with `.superpowers/brainstorm/3336-1795251713/content/13-marks-locked-spec.html`; zero top bar, zero extra permanent main-screen buttons, fixed 2×7 14 keys, top-blank numberless dynamic-title drawer (`设置`/`新建`), strictly 3 items on Settings home (`终端字号`/`切换系统键盘`/`重置 Ubuntu 容器`), secondary `ContainerManageSheet` for 3 resets + backup/restore, `SelectionPopup` (`复制|粘贴|更多` with `全选/清屏/重置终端/搜索`), `Ctrl+Shift+F` search, transient scroll-to-bottom button only when scrolled off bottom, vibration default OFF.
- Toolchain & safety: always `. /root/android/env.sh`, direct download (no mirror), single Gradle process at a time, install via `bash /root/dev/apk-installer/apk-install.sh app/build/outputs/apk/debug/app-debug.apk`; never modify `/system|/vendor|/data|/apex|/product|/odm|/system_ext|/dev|/proc|/sys|/mnt`; never simulate screen taps/swipes/keystrokes.
- Stage gate rule: each Stage (1→6) ends with unit/integration/device verification + independent git commit; never start Stage N+1 before Stage N passes.

## Review Focus

1. **App kill + `marks-rootd` restart recovery**: socket inode rebind on `run/bridge/` after App kill must not leave container clients with `ECONNREFUSED`, and `marks-rootd` restart must re-adopt live `marks-pty` workers without duplicating sessions or breaking the mount namespace. (Pinned in Tasks 2, 10, 12.)
2. **Oversized or bursty VT output**: >10,000 lines burst must stay within bounded memory via `GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES/LINES` + incremental compression, never block UI thread, and cleanly fall back to 2 MiB replay ring when background output exceeds snapshot delta window. (Pinned in Tasks 3, 9, 19.)
3. **Hostile bridge inputs & path traversal**: `../` segments, symlink escapes into `/data/data/<other>`, oversized payloads (>4 MiB text / >16 MiB PNG), slow/hung socket peers, and destructive `asu` commands touching `/dev/block` or `/system` must be rejected without wedging PTY I/O. (Pinned in Tasks 1, 12, 17.)
4. **Partial/interrupted backup & restore**: disk-full or corrupted SHA-256 archive during restore must leave existing `persist/{root,home,usr_local}` completely untouched via staging-and-atomic-swap rollback. (Pinned in Task 16.)
5. **TUI / IME / Mouse / Hardware keyboard conflicts**: mouse-capture TUI (`vim`/`tmux`/AI CLI) must route wheel events properly, keep IME toggleable, avoid duplicate key emission on hardware keyboards, and honor case-sensitive vs ASCII-insensitive search with CJK text. (Pinned in Tasks 7, 8, 11.)

---

## Stage 1: Underlying Architecture Refactor (C & Kotlin Modular Base)

### Task 1: Protocol v2 Header, `asu` Hardening & Delete Dead `binderfix.c`
**Files:**
- Delete: `app/src/main/cpp/binderfix.c`
- Modify: `app/src/main/cpp/marks_proto.h`, `app/src/main/cpp/asu_client.c`, `app/src/main/cpp/CMakeLists.txt`, `app/build.gradle.kts`
- Test: `app/src/test/java/com/marks/terminal/vt/ProtocolAndSecurityPolicyTest.kt`

**Interfaces:**
- Produces in `marks_proto.h`: `MARKS_PROTO_VERSION = 2`, `MARKS_FRAME_EXEC_PIPE_V2 = 8` (`[u16 cwd_len][cwd][u32 argc][cstr argv...]`), `MARKS_FRAME_EXEC_PTY_V2 = 9` (`[u16 cols][u16 rows][u16 cwd_len][cwd][u32 argc][cstr argv...]`), `MARKS_FRAME_SIGNAL = 10` (`[i32 signo]`), `MARKS_BRIDGE_SOCK_CONTAINER = "/run/marks/bridge/app-bridge.sock"`, `MARKS_BRIDGE_MAGIC = 0x4D4B4232u`, `marks_bridge_hdr_t`.
- Produces in `asu_client.c`: `--` option terminator, default `exit_code = 127` until `MARKS_FRAME_EXIT`, `SIGINT`/`SIGTERM` forwarding via `MARKS_FRAME_SIGNAL`, CWD forwarding, `SIGTERM`/`SIGHUP` tty restore.

- [ ] **Step 1:** Update `app/build.gradle.kts` (`versionCode = 3`, `versionName = "2.0.0"`) and delete `app/src/main/cpp/binderfix.c`.
- [ ] **Step 2:** Write `marks_proto.h` (≤120L) with v2 exec/signal framing + bridge binary frame header structs.
- [ ] **Step 3:** Update `asu_client.c` (≤300L) for `--` passthrough, CWD packing, `exit_code = 127` default, `MARKS_FRAME_SIGNAL` forwarding, and tty restore on `SIGTERM`/`SIGHUP`.
- [ ] **Step 4:** Update `CMakeLists.txt` removing `binderfix`, splitting `marks_rootd` into `rootd/*.c`, splitting `marks_vt` into `vt/*.c`, and adding executable `marks_bridge` (`libmarks_bridge.so`).

### Task 2: Split `marks_rootd` into Modular Daemon + `marks-pty` Per-Session Worker
**Files:**
- Delete: `app/src/main/cpp/marks_rootd.c`
- Create: `app/src/main/cpp/rootd/rootd_internal.h`, `rootd_main.c`, `rootd_mount.c`, `rootd_session.c`, `rootd_pty_worker.c`, `rootd_hostexec.c`, `rootd_tar.c`

**Interfaces:**
- `rootd_main.c` control RPC on `rootd.sock`: `PING`→`PONG`, `VERSION`→`VERSION 2`, `HEALTH`→JSON status, `LIST`→`SESSION <id> <uuid> <pid> <cols> <rows> <alive> <exit_code> <sig> <seq> <title>`, `FGINFO <id>`→`OK <cwd>\t<cmdline>`, `NEW <cols> <rows> <title>`→`OK <id> <uuid>`, `ATTACH <id> [from_seq]`→FD stream (2 MiB delta replay), `RESIZE <id> <cols> <rows> <wpx> <hpx>`, `KILL <id>`, `SHUTDOWN` (graceful stop).
- `rootd_pty_worker.c` (`libmarks_rootd.so --session-worker ...`): detached `setsid()` worker holding PTY master FD + 2 MiB ring buffer with monotonic `uint64_t byte_seq` + `<filesDir>/run/sessions/sess-<uuid>.sock` + `<filesDir>/run/sessions/sess-<uuid>.json`.
- `rootd_mount.c`: `PR_SET_PDEATHSIG(SIGKILL)` on holder, reuse existing live worker `/proc/<pid>/ns/mnt` on daemon restart, bind-mount `<filesDir>/persist/{root,home,usr_local}` → `/root`, `/home`, `/usr/local`, `<filesDir>/run/bridge` → `/run/marks/bridge`, `<filesDir>/run/net` → `/run/marks/net`, `<filesDir>/shared` → `/tmp/marks-shared`, `<filesDir>/run/host` → `/run/marks/host`.
- `rootd_hostexec.c`: `SO_PEERCRED` (`uid == 0` + matching container `ns/mnt`), destructive host-partition argv blocklist (`/dev/block`, `mkfs`, `dd of=/dev/`, `rm` on `/system|/vendor|/data|/product|/odm|/apex`), `/sdcard` CWD chdir, full Android `PATH`, `kill(-cpid)` process-group cleanup on EOF/signal, non-blocking bidirectional pipe I/O, append-only rotated `<filesDir>/run/audit.log`.

- [ ] **Step 1:** Create `rootd_internal.h` (≤130L) and `rootd_tar.c` (≤280L, preserving native tar extraction + adding archive create helper for backups).
- [ ] **Step 2:** Create `rootd_mount.c` (≤310L) with layered persistence seeding/bind-mounts, directory-level socket mounts, and `PR_SET_PDEATHSIG` + live-namespace reuse.
- [ ] **Step 3:** Create `rootd_pty_worker.c` (≤340L) with detached PTY ownership, 2 MiB `byte_seq` ring buffer, mode tracking, metadata JSON persistence, and clean `EXIT`/`SIG` recording.
- [ ] **Step 4:** Create `rootd_session.c` (≤330L) for session registry, worker spawn/adopt scan on startup, `TIOCGPGRP`+`/proc` `FGINFO`, and recursive `/proc` process-tree kill.
- [ ] **Step 5:** Create `rootd_hostexec.c` (≤340L) with security checks, audit logging, non-blocking pipe/PTY forwarding, and `MARKS_FRAME_SIGNAL` handling.
- [ ] **Step 6:** Create `rootd_main.c` (≤320L) with daemonization, non-blocking `poll` loop, `--extract-tar` / `--session-worker` CLI dispatch, and `SHUTDOWN` handling.

### Task 3: Split `marks_vt_jni.c` into Modular Native VT Bridge (Search + Snapshot + Socket Bind)
**Files:**
- Delete: `app/src/main/cpp/marks_vt_jni.c`
- Create: `app/src/main/cpp/vt/marks_vt_internal.h`, `marks_vt_session.c`, `marks_vt_callbacks.c`, `marks_vt_snapshot.c`, `marks_vt_input.c`, `marks_vt_search.c`
- Modify: `app/src/main/java/com/marks/terminal/vt/GhosttyNative.kt`, `app/src/main/java/com/marks/terminal/vt/GhosttySession.kt`
- Test: `app/src/test/java/com/marks/terminal/vt/GhosttyProtocolTest.kt`

**Interfaces:**
- `GhosttyNative.kt` (≤280L): adds `nativePasteMime(handle, mime, bytes, isClipboard): Boolean`, `nativeEncodeSnapshot(handle): ByteArray?`, `nativeRestoreSnapshot(handle, data): Boolean`, `nativeCompressScrollback(handle, full): Int`, `nativeGetMemoryUsage(handle): LongArray`, `nativeSearchStart/Tick/Select/Clear/GetViewportMatches(...)`, `nativeBindUnixServerSocket(path, mode): Int`, and `onClipboardReadMime(mimes): ByteArray?` + `onClipboardWriteMime(mime, bytes)` listener callbacks.
- `GhosttySession.kt` (≤340L): exposes `isScrolledOffBottom`, `scrollbarTotal/Offset/Len`, `memoryResidentBytes`, `encodeSnapshot()`, `restoreSnapshot()`, `compressIncremental()`, and Mode 2026 40ms watchdog.

- [ ] **Step 1:** Create `vt/marks_vt_internal.h` (≤110L) and `vt/marks_vt_session.c` (≤320L, setting `#000000` bg, `#E2E6ED` fg/cursor, `32 MiB` / `20,000` scrollback limits, plus `nativeBindUnixServerSocket`).
- [ ] **Step 2:** Create `vt/marks_vt_callbacks.c` (≤320L) with thread-safe MIME+bytes clipboard callbacks, title/pwd/notification/status/bell/DA/size callbacks.
- [ ] **Step 3:** Create `vt/marks_vt_snapshot.c` (≤340L) for two-phase render snapshot packing + `ghostty_snapshot_encode_alloc` / `ghostty_snapshot_decoder_decode` (`COMPRESS_HISTORY=true`) + `ghostty_terminal_compress` + `GHOSTTY_TERMINAL_DATA_MEMORY_USAGE`.
- [ ] **Step 4:** Create `vt/marks_vt_input.c` (≤300L) and `vt/marks_vt_search.c` (≤280L, wrapping `ghostty_search_*` + `ghostty_formatter` exact-case verification when `caseSensitive=true`).
- [ ] **Step 5:** Update `GhosttyNative.kt` and `GhosttySession.kt` and run unit test suite.

### Task 4: Stage 1 Kotlin Service Base, `RootDaemonManager` v2 & Stage 1 Gate
**Files:**
- Modify: `app/src/main/java/com/marks/terminal/service/RootDaemonManager.kt`, `RootfsInstaller.kt`, `TerminalForegroundService.kt`, `app/src/main/assets/bootstrap-marks.sh`
- Create: `app/src/main/cpp/marks_bridge_cli.c` (initial stub for CMake compile, expanded in Stage 4)
- Test: `app/src/test/java/com/marks/terminal/service/RootDaemonProtocolTest.kt`

- [ ] **Step 1:** Write unit tests in `RootDaemonProtocolTest.kt` covering `SESSION` v2 line parsing (alive, exited with code, signaled with signo, `byte_seq`), `VERSION` negotiation, and `FGINFO` parsing.
- [ ] **Step 2:** Update `RootDaemonManager.kt` (≤280L) with `VERSION` handshake (one-time graceful `SIGTERM` upgrade from v1), `LIST`/`FGINFO`/`ATTACH(fromSeq)`/`HEALTH`/`SHUTDOWN`.
- [ ] **Step 3:** Update `RootfsInstaller.kt` (≤280L) with graceful stop (no `kill -9` orphan leak), `persist/` seeding, `appops set com.marks.terminal MANAGE_EXTERNAL_STORAGE allow`, and clean `bootstrap-marks.sh` (remove `binderfix`, `edit`, `marks-env.sh`, stock `root@ubuntu:` OSC 0, add OSC 7).
- [ ] **Step 4:** Stage 1 Verification Gate:
  - Check `wc -l` on all Stage 1 files (`≤ 350` target, `≤ 400` cap) & confirm `binderfix.c` deleted.
  - Run `. /root/android/env.sh && gradle testDebugUnitTest assembleDebug`.
  - Install via `bash /root/dev/apk-installer/apk-install.sh app/build/outputs/apk/debug/app-debug.apk` → expect `Success`.
  - Verify launch + zero crash (`droid dumpsys dropbox --print data_app_crash`) + core PTY session running on device.
  - Commit: `git commit -m "feat(stage1): modularize C/JNI/rootd with marks-pty workers and layered mounts"`.

---

## Stage 2: Terminal UI & Input Refactor (Exact Parity with Locked Prototype)

### Task 5: Split `GhosttyTerminalView` into 6 Single-Responsibility Terminal Modules
**Files:**
- Delete: `app/src/main/java/com/marks/terminal/ui/GhosttyTerminalView.kt`, `app/src/main/java/com/marks/terminal/ui/BoxDrawingRenderer.kt`
- Create: `app/src/main/java/com/marks/terminal/ui/terminal/GhosttyTerminalView.kt`, `TerminalCanvasRenderer.kt`, `BoxDrawingRenderer.kt`, `TerminalGestureController.kt`, `TerminalImeBridge.kt`, `TerminalSelectionController.kt`
- Test: `app/src/test/java/com/marks/terminal/ui/BoxDrawingRendererTest.kt`, `app/src/test/java/com/marks/terminal/ui/TerminalViewInputTest.kt`, `app/src/test/java/com/marks/terminal/ui/TerminalSelectionControllerTest.kt`

**Interfaces:**
- `GhosttyTerminalView` (≤260L): owns `WindowInsetsAnimationCompat` + 80ms debounce resize, font-size metrics (`10.0sp..20.0sp`), `systemGestureExclusionRects` for left drawer edge, and delegates rendering/gestures/IME/selection/hardware-keys.
- `TerminalCanvasRenderer` (≤330L): draws pure `#000000` bg, `#E2E6ED` fg/cursor, wide graphemes, `BoxDrawingRenderer` (`U+2500..U+259F`), search match highlights, inline IME preview, and crisp symmetric waterdrop handles (`12dp×14dp`, `#5BA8FF` fill, `1.3dp` `#000000` outline, `2dp` stem).
- `TerminalSelectionController` (≤220L): exposes `SelectionAnchorRect(startX, startY, endX, endY, isDragging, hasSelection)` for `SelectionPopup` positioning; handles word expansion, handle drag (`36dp` hit target), copy/selectAll/clear.
- `TerminalGestureController` (≤320L): arbitrates left-edge drawer pass-through, pinch zoom, primary vs alt-screen/mouse-tracking touch scroll + fling, `ACTION_SCROLL` (`AXIS_VSCROLL`) mouse wheel, long-press selection + waterdrop drag.
- `TerminalImeBridge` (≤240L): `InputConnection`, CJK composing/commit via `GHOSTTY_PASTE_SOURCE_TEXT`, explicit IME show/hide toggle even under TUI mouse capture.

- [ ] **Step 1:** Write unit tests in `TerminalSelectionControllerTest.kt` verifying handle hit-testing (`36dp` radius), anchor rect clamping, drag-hide popup flag, and word-selection bounds.
- [ ] **Step 2:** Move & trim `BoxDrawingRenderer.kt` (≤340L) to `ui/terminal/` and update `BoxDrawingRendererTest.kt`.
- [ ] **Step 3:** Implement `TerminalCanvasRenderer.kt`, `TerminalSelectionController.kt`, `TerminalImeBridge.kt`, `TerminalGestureController.kt`, and `GhosttyTerminalView.kt` (all ≤330L).
- [ ] **Step 4:** Run unit tests and confirm PASS.

### Task 6: Hardware Keyboard Controller & Unified Input Translation
**Files:**
- Create: `app/src/main/java/com/marks/terminal/ui/terminal/HardwareKeyboardController.kt`
- Test: `app/src/test/java/com/marks/terminal/ui/HardwareKeyboardControllerTest.kt`

**Interfaces:**
- `HardwareKeyboardController` (≤260L): `onKeyDown(keyCode, event): Boolean` / `onKeyUp(keyCode, event): Boolean` / `translateExtraKey(keyId, ctrlActive, altActive)`; routes USB/Bluetooth keys (`F1..F12`, `ESC`, `TAB`, `INSERT`, `FORWARD_DEL`, `HOME`, `END`, `PAGE_UP`, `PAGE_DOWN`, arrows, `Ctrl+C/D/Z`, `Ctrl+Shift+F` → search callback, `Shift+End` → jump-to-bottom callback) through `GhosttyNative.nativeEncodeKey` without duplicate IME dispatch.

- [ ] **Step 1:** Write failing unit tests in `HardwareKeyboardControllerTest.kt` covering `F1..F12`, `Ctrl+C`/`Ctrl+D`/`Ctrl+Z`, `Ctrl+Shift+F` interception, `Shift+End` scroll-to-bottom interception, `Insert`/`Delete`/`Home`/`End`/`PgUp`/`PgDn`, and duplicate key suppression.
- [ ] **Step 2:** Implement `HardwareKeyboardController.kt` and wire it into `GhosttyTerminalView.kt`.
- [ ] **Step 3:** Run unit tests and confirm PASS.

### Task 7: Locked UI Components (`ExtraKeysBar`, `SessionDrawer`, `SettingsSheet`, `SelectionPopup`, `SearchOverlayBar`, `ContainerManageSheet` Shell)
**Files:**
- Rewrite: `app/src/main/java/com/marks/terminal/ui/ExtraKeysBar.kt`, `SessionDrawer.kt`
- Create: `app/src/main/java/com/marks/terminal/ui/SettingsSheet.kt`, `ContainerManageSheet.kt`, `SelectionPopup.kt`, `SearchOverlayBar.kt`, `TerminalScreen.kt`
- Test: `app/src/test/java/com/marks/terminal/ui/LockedUiSpecTest.kt`

**Interfaces:**
- `ExtraKeysBar` (≤220L): strictly 2×7 = 14 keys (`ESC / - HOME ↑ END PGUP` / `⇆ CTRL ALT ← ↓ → PGDN`), `41dp` height, `5dp` gap, `7dp` radius, `#0E0F12` bar, `#1B1D23` keys, `#22252D` arrow cluster, `#2F6FEB` active `CTRL`/`ALT`, custom Canvas vectors for arrows & `⇆`, `320ms`→`55ms` arrow repeat.
- `SessionDrawer` (≤240L): zero top header/brand/title, width `min(74%, 284dp)`, `18dp` right radius, `#121318`, numberless dynamic titles (`customName > oscTitle > "$shortCwd — $fgProc"`), `44dp` rows with state dot (green/amber/gray/red-exited) + `×` close + long-press rename dialog, bottom docked `设置` + `新建`.
- `SettingsSheet` (≤160L): strictly 3 items (`终端字号` `−/val/+`, `切换系统键盘`, `重置 Ubuntu 容器` → opens `ContainerManageSheet`).
- `SelectionPopup` (≤220L): follows `SelectionAnchorRect` horizontally clamped & flips above/below with centered triangle pointer; hides while dragging handles; fixed 3 actions `复制 | 粘贴 | 更多` (`全选 / 清屏 / 重置终端 / 搜索`).
- `SearchOverlayBar` (≤160L): rendered ONLY while search active; input + case-sensitive toggle + `k/n` count + prev/next + close.
- `TerminalScreen` (≤240L): pure zero-top-bar shell assembling drawer, `GhosttyTerminalView`, `SearchOverlayBar`, transient scroll-to-bottom FAB (ONLY visible when `isScrolledOffBottom == true`), `SelectionPopup`, `ExtraKeysBar`, `SettingsSheet`, `ContainerManageSheet`.

- [ ] **Step 1:** Write `LockedUiSpecTest.kt` (Robolectric) verifying exact 14-key count & labels, Settings home item count == 3, dynamic title formatter never prepends `1-2-3`/`#1`, and `SelectionPopup` above/below flip geometry.
- [ ] **Step 2:** Implement `ExtraKeysBar.kt`, `SessionDrawer.kt`, `SettingsSheet.kt`, `ContainerManageSheet.kt` (UI + callbacks, backed by Stage 5 manager), `SelectionPopup.kt`, `SearchOverlayBar.kt`, `TerminalScreen.kt`.
- [ ] **Step 3:** Run unit tests and confirm PASS.

### Task 8: Rewrite `MainActivity` + `TerminalAppState` & Stage 2 Visual/UI Gate
**Files:**
- Rewrite: `app/src/main/java/com/marks/terminal/MainActivity.kt`
- Create: `app/src/main/java/com/marks/terminal/state/TerminalAppState.kt`

- [ ] **Step 1:** Extract state coordination into `state/TerminalAppState.kt` (≤300L) and slim `MainActivity.kt` to ≤200L (edge-to-edge, `ACTION_SEND` stub, notification session-id routing, debug intent flags for screenshot verification of drawer/settings/selection without simulated clicks).
- [ ] **Step 2:** Stage 2 Verification Gate:
  - Run `wc -l` across all Kotlin/C files (`≤ 350` target, `≤ 400` cap); verify zero `TopWorkbenchBar`/`QuickWorkbenchDialog`/OpenCode references.
  - Build (`gradle testDebugUnitTest assembleDebug`) + install via `apk-install.sh` → `Success`.
  - Capture device screenshots of main screen, drawer, 3-item settings, and selection popup via debug intent entry + inspect via `read_file` against `13-marks-locked-spec.html`, then delete temporary screenshots.
  - Commit: `git commit -m "feat(stage2): implement locked zero-top-bar UI, waterdrop selection, and hardware keyboard"`.

---

## Stage 3: Session Lifecycle, Bounded Scrollback & Search

### Task 9: `TerminalScrollbackManager` (VT Scrollback + Snapshot Persistence Separation)
**Files:**
- Create: `app/src/main/java/com/marks/terminal/state/TerminalScrollbackManager.kt`
- Test: `app/src/test/java/com/marks/terminal/state/TerminalScrollbackManagerTest.kt`

**Interfaces:**
- `TerminalScrollbackManager` (≤260L): tracks `isPinnedToBottom`, `retainedHistoryBoundary`, triggers `GhosttySession.compressIncremental()` when idle or above memory threshold, persists compressed VT snapshots (`<filesDir>/run/snapshots/sess-<uuid>.snap` + `snap_byte_seq`) on `onStop`/session-switch, and decides lossless snapshot+delta restore vs 2 MiB replay fallback on attach.

- [ ] **Step 1:** Write unit tests in `TerminalScrollbackManagerTest.kt` verifying scroll-off-bottom pauses auto-follow, typing/`Shift+End`/FAB jumps to bottom, delta window `<= 2 MiB` chooses snapshot+delta restore, `> 2 MiB` falls back with explicit retained-boundary metadata, and alt-screen suppresses local scrollback UI.
- [ ] **Step 2:** Implement `TerminalScrollbackManager.kt` and wire into `TerminalAppState` & `GhosttyTerminalView`.
- [ ] **Step 3:** Run unit tests and confirm PASS.

### Task 10: `SessionLifecycleManager` (8-State Machine + Dual-Process Recovery + Tree Kill)
**Files:**
- Create: `app/src/main/java/com/marks/terminal/state/SessionLifecycleManager.kt`
- Test: `app/src/test/java/com/marks/terminal/state/SessionLifecycleManagerTest.kt`

**Interfaces:**
- `enum class SessionState { CREATED, STARTING, RUNNING, IDLE, DETACHED, EXITED, FAILED, CLOSING }`
- `SessionLifecycleManager` (≤320L): reconciles UI tabs strictly against live `RootDaemonManager.listSessions()` (never trusting stale `SharedPreferences` alone), persists custom rename/order/active UUID, deduplicates concurrent startup `NEW` calls (zero zombie/duplicate sessions), refreshes live `FGINFO` when drawer opens, distinguishes normal exit `0` / non-zero exit / signal termination, and triggers full process-tree cleanup on close.

- [ ] **Step 1:** Write unit tests in `SessionLifecycleManagerTest.kt` covering all 8 state transitions, reconciliation when persisted tab no longer exists in daemon, adoption of daemon-only live session after App wipe, exit code vs signal classification, and concurrent `ensureInitialSession()` idempotency.
- [ ] **Step 2:** Implement `SessionLifecycleManager.kt` and integrate into `TerminalAppState` & `SessionDrawer`.
- [ ] **Step 3:** Run unit tests and confirm PASS.

### Task 11: `TerminalSearchController` & Stage 3 Real-Device Gate
**Files:**
- Create: `app/src/main/java/com/marks/terminal/state/TerminalSearchController.kt`
- Test: `app/src/test/java/com/marks/terminal/state/TerminalSearchControllerTest.kt`

**Interfaces:**
- `TerminalSearchController` (≤240L): drives `GhosttyNative.nativeSearch*` incrementally without blocking UI thread, toggles `caseSensitive` (exact UTF-8 / CJK / ASCII verification via `ghostty_formatter`), exposes `query`, `caseSensitive`, `currentIndex`, `totalMatches`, `viewportHighlights`, `nextMatch()`, `prevMatch()`, `close()`.

- [ ] **Step 1:** Write unit tests in `TerminalSearchControllerTest.kt` covering ASCII case-insensitive vs case-sensitive toggle, CJK + numeric queries, empty/no-match state, wrap-around next/prev, and clean reset on close.
- [ ] **Step 2:** Implement `TerminalSearchController.kt` and wire to `SearchOverlayBar`, `SelectionPopup`「更多 → 搜索」, `HardwareKeyboardController` (`Ctrl+Shift+F`), and `TerminalCanvasRenderer`.
- [ ] **Step 3:** Stage 3 Real-Device Verification Gate:
  - Check `wc -l` (`≤ 350` target, `≤ 400` cap) + `gradle testDebugUnitTest assembleDebug` + `apk-install.sh`.
  - Real-device tests inside MarkS:
    1. Output 10,000+ lines (`seq 1 12000`), verify scrollback browsing, bounded `GHOSTTY_TERMINAL_DATA_MEMORY_USAGE`, scroll-off-bottom pauses follow, search CJK/ASCII/case-sensitive matches.
    2. Create 3 sessions running distinct tasks, kill Activity / force-stop App, reopen → verify all 3 live sessions reattach with preserved history & zero cross-talk.
    3. Restart `marks-rootd` (`SIGTERM` + relaunch) → verify `marks-pty` workers survive and `marks-rootd` re-adopts all 3 sessions cleanly.
    4. Close 1 session running nested `setsid` background subshell → verify entire process tree is gone in `ps` while other 2 sessions keep running.
  - Commit: `git commit -m "feat(stage3): add bounded scrollback/snapshots, dual-process session recovery, and search"`.

---

## Stage 4: Android Bidirectional Bridge & Versioned RPC (`app-bridge.sock`)

### Task 12: Versioned `AndroidBridgeServer` + Zero-Dependency `marks-bridge` Native CLI
**Files:**
- Create: `app/src/main/java/com/marks/terminal/service/AndroidBridgeServer.kt`
- Rewrite: `app/src/main/cpp/marks_bridge_cli.c`
- Modify: `app/src/main/java/com/marks/terminal/service/TerminalForegroundService.kt`, `app/src/main/AndroidManifest.xml`, `app/src/main/res/xml/file_paths.xml`
- Test: `app/src/test/java/com/marks/terminal/service/AndroidBridgeProtocolTest.kt`

**Interfaces:**
- `AndroidBridgeServer` (≤320L): binds `<filesDir>/run/bridge/app-bridge.sock` via `GhosttyNative.nativeBindUnixServerSocket` → `LocalServerSocket(FileDescriptor)`, validates `LocalSocket.getPeerCredentials().uid in setOf(0, Process.myUid())`, parses versioned header (`protocol_version=2`, `request_id`, `operation`, `payload_length`, `payload_type`, `timeout_ms`), enforces max concurrency (`8` via `Semaphore`), payload caps (`4 MiB` text / `16 MiB` PNG / chunked file stream), request timeout, and bounded `request_id` idempotency cache (`512` entries, 5-min TTL).
- `marks_bridge_cli.c` (≤340L): single zero-dependency C binary (`libmarks_bridge.so` → `/usr/local/bin/marks-bridge`), dispatches by `argv[0]` symlink: `marks-clip`/`pbcopy`/`pbpaste`/`xclip`/`xsel`/`wl-copy`/`wl-paste`/`termux-clipboard-{get,set}`, `marks-open`/`xdg-open`/`open`/`termux-open-url`, `marks-share`/`termux-share`, `marks-media-scan`/`termux-media-scan`, `marks-notify`/`notify-send`/`termux-notification`, `marks-file-{pick,copy,info}`, `marks-device-info`, `marks-net-diag`, `marks-vibrate`, `marks-proxy`, `marks-backup`, `marks-doctor`.
- `AndroidManifest.xml`: drop `READ_EXTERNAL_STORAGE`/`WRITE_EXTERNAL_STORAGE`/`REQUEST_INSTALL_PACKAGES`; keep `MANAGE_EXTERNAL_STORAGE` (root `appops` auto-grant); add `ACCESS_NETWORK_STATE`, `FileProvider` (`com.marks.terminal.fileprovider`), and **`ACTION_SEND` ONLY** (`text/plain`, `image/*`, `*/*`; NO `ACTION_VIEW`).

- [ ] **Step 1:** Write unit tests in `AndroidBridgeProtocolTest.kt` verifying protocol v2 framing, mismatched version rejection (`ERR_VERSION`), oversized payload rejection (`ERR_PAYLOAD_TOO_LARGE`), duplicate `request_id` non-idempotent deduplication, and slow-client timeout cleanup.
- [ ] **Step 2:** Implement `AndroidBridgeServer.kt`, `marks_bridge_cli.c`, `file_paths.xml`, and `AndroidManifest.xml` updates; host `AndroidBridgeServer` inside `TerminalForegroundService`.
- [ ] **Step 3:** Run unit tests and confirm PASS.

### Task 13: Clipboard (Text + PNG + Mode 5522 Fallback), Device Info, Net Diag & Opt-In Vibrate
**Files:**
- Create: `app/src/main/java/com/marks/terminal/service/BridgeClipboardAndInfo.kt`
- Test: `app/src/test/java/com/marks/terminal/service/BridgeClipboardAndInfoTest.kt`

**Interfaces:**
- `BridgeClipboardAndInfo` (≤280L):
  - Main-thread-safe `ClipboardManager` read/write for `text/plain` & `image/png` (via `FileProvider` URI for Android image clips) + `OnPrimaryClipChangedListener`.
  - Paste helper: tries `GhosttyNative.nativePasteMime("image/png", ...)` first; when terminal returns `false` (non-Mode-5522 program), writes PNG to `<filesDir>/shared/clip-<ts>.png` (LRU capped at 50 files / 100 MiB) and pastes `/tmp/marks-shared/clip-<ts>.png`.
  - Restricted device info (`androidVersion`, `model`, `abi`, `freeStorageBytes`, `batteryPct`, `charging`, `networkType`, `connected`), network diagnostics (active net, DNS config/lookup, IPv4/IPv6 reachability, HTTP probe, proxy state — zero private PII), and vibration (`defaultEnabled = false`, persisted pref toggled only via `marks-vibrate --enable/--disable`; gates both CLI vibrate and terminal `onBell`).

- [ ] **Step 1:** Write unit tests verifying default vibration == `false`, non-Mode-5522 PNG paste fallback creates `/tmp/marks-shared/clip-*.png` path, shared cache LRU eviction, and device-info schema excludes sensitive identifiers (IMEI/MAC/SSAID).
- [ ] **Step 2:** Implement `BridgeClipboardAndInfo.kt` and register handlers in `AndroidBridgeServer`.
- [ ] **Step 3:** Run unit tests and confirm PASS.

### Task 14: File Open/Share (`FileProvider`), Incoming `ACTION_SEND` & SAF File Management
**Files:**
- Create: `app/src/main/java/com/marks/terminal/service/BridgeFileHandlers.kt`
- Modify: `app/src/main/java/com/marks/terminal/MainActivity.kt`, `app/src/main/java/com/marks/terminal/service/TerminalForegroundService.kt`
- Test: `app/src/test/java/com/marks/terminal/service/BridgeFileHandlersTest.kt`

**Interfaces:**
- `BridgeFileHandlers` (≤300L):
  - `marks-open` / `marks-share`: URLs → `ACTION_VIEW`; `/sdcard/*` zero-copy `FileProvider` URI when `Environment.isExternalStorageManager()`; container-private paths streamed by `marks-bridge` into `<cacheDir>/shared/` (LRU evicted) → `FileProvider` + MIME derivation.
  - `marks-media-scan`: `MediaScannerConnection.scanFile()`.
  - `marks-notify`: `BigTextStyle` + `--id` overwrite + `PendingIntent` carrying `EXTRA_SESSION_ID` to focus that session in `MainActivity`.
  - `marks-file-pick` / `marks-file-copy` / `marks-file-info`: launches SAF (`ACTION_OPEN_DOCUMENT` single/multi, `ACTION_OPEN_DOCUMENT_TREE`, `ACTION_CREATE_DOCUMENT`) via `MainActivity` ActivityResult bridge; streams large files with progress, full UTF-8/CJK filenames, temp-file + atomic `rename()`, rejecting unauthorized Android private paths.
  - Incoming `ACTION_SEND` in `MainActivity`: copies shared text/URL to clipboard + Toast; saves shared image/file to `<filesDir>/shared/` and copies `/tmp/marks-shared/<name>` to clipboard + Toast (**never auto-types into PTY**).

- [ ] **Step 1:** Write unit tests covering incoming `ACTION_SEND` (text/URL/image never calls PTY write, always copies to clipboard), MIME inference, atomic temp-file-then-rename transfer, and CJK/special-character filename sanitization.
- [ ] **Step 2:** Implement `BridgeFileHandlers.kt` and wire `ACTION_SEND` + SAF launchers in `MainActivity.kt`.
- [ ] **Step 3:** Run unit tests and confirm PASS.

### Task 15: `NetworkDnsSync`, `ProxyEnvironmentManager`, `bootstrap-marks.sh` Wrappers & Stage 4 Gate
**Files:**
- Create: `app/src/main/java/com/marks/terminal/service/NetworkDnsSync.kt`, `ProxyEnvironmentManager.kt`
- Modify: `app/src/main/assets/bootstrap-marks.sh`
- Test: `app/src/test/java/com/marks/terminal/service/NetworkAndProxyTest.kt`

**Interfaces:**
- `NetworkDnsSync` (≤150L): `ConnectivityManager.registerDefaultNetworkCallback` writing temp file + atomic `rename()` to `<filesDir>/run/net/resolv.conf` (`options timeout:1 attempts:2`, active DNS first, `8.8.8.8`/`223.5.5.5` fallback).
- `ProxyEnvironmentManager` (≤200L): decoupled from DNS; manages `HTTP_PROXY`/`HTTPS_PROXY`/`ALL_PROXY`/`NO_PROXY` across temporary, session, and persistent scopes (`0600` private storage); redacts `user:pass@` in all logs/status output.
- `bootstrap-marks.sh`: installs `libmarks_bridge.so` → `/usr/local/bin/marks-bridge` + all symlinks, symlinks `/etc/resolv.conf` → `/run/marks/net/resolv.conf`, fixes 17 transparent Android wrappers + `droid` to `exec /usr/local/bin/asu -- /system/bin/$prog "$@"`, fixes `apk-install` (`2>&1`), `ui-dump` (`$$` temp), `app-crash` (tombstone/native/ANR), and cleans dirty-build remnants safely.

- [ ] **Step 1:** Write unit tests in `NetworkAndProxyTest.kt` verifying DNS file formatting & atomic rename, proxy credential redaction (`http://u:secret@h:8080` → `http://***@h:8080`), and 3-scope precedence.
- [ ] **Step 2:** Implement `NetworkDnsSync.kt`, `ProxyEnvironmentManager.kt`, and finalize `bootstrap-marks.sh`.
- [ ] **Step 3:** Stage 4 Real-Device Verification Gate:
  - `wc -l` audit (`≤ 350` target, `≤ 400` cap) + `gradle testDebugUnitTest assembleDebug` + `apk-install.sh`.
  - Real-device interactive tests:
    - `asu -c id`, `asu -- false` (rc!=0), `cd /sdcard && asu -c pwd` (`/sdcard`), `logcat` + `Ctrl+C` (zero orphan host process);
    - `pbcopy` → Android clipboard & Android clipboard → `pbpaste`; `marks-clip --image` PNG round-trip; concurrent clipboard + notify stress test;
    - `marks-open /sdcard/...`, `marks-media-scan`, `marks-notify --id 42` (real notification), `marks-device-info`, `marks-net-diag`, `marks-vibrate --status` (default OFF), `marks-proxy`, live `/etc/resolv.conf` dynamic DNS check, and **force-stop + relaunch App (without restarting `marks-rootd`) → verify `marks-device-info` / `pbcopy` reconnects cleanly over `/run/marks/bridge/app-bridge.sock`**.
  - Commit: `git commit -m "feat(stage4): implement versioned app-bridge RPC, all Android bridges, DNS/proxy sync, and asu fixes"`.

---

## Stage 5: Container Management, Backup/Restore, Security & Health

### Task 16: `ContainerBackupManager` (Integrity Verification + Atomic Rollback) & 3-Mode Reset UI
**Files:**
- Create: `app/src/main/java/com/marks/terminal/service/ContainerBackupManager.kt`
- Modify: `app/src/main/java/com/marks/terminal/ui/ContainerManageSheet.kt`, `app/src/main/java/com/marks/terminal/service/RootfsInstaller.kt`
- Test: `app/src/test/java/com/marks/terminal/service/ContainerBackupManagerTest.kt`

**Interfaces:**
- `ContainerBackupManager` (≤320L):
  - `createBackup(scope: FULL_PERSIST | CONFIG_ONLY, exportDir: File?): BackupManifest` — checks `StatFs` free space (requires ≥ 2× estimated size + 128 MiB margin), snapshots without killing live container, writes tar + independent SHA-256 manifest (`manifest.json` + `.sha256`).
  - `listBackups(): List<BackupRecord>`, `verifyBackup(id): VerifyResult`.
  - `restoreBackup(id)` — verifies SHA-256 before touching data, extracts into `<filesDir>/persist.staging/`, verifies extracted file count & checksums, atomically swaps `persist` ↔ `persist.prev` ↔ `persist.staging`; on ANY failure rolls back `persist.prev` → `persist` and cleans staging.
- `ContainerManageSheet` (≤300L): wired to both 3 distinct reset flows (`重建基础系统[保留用户数据]` / `恢复默认环境` / `清除全部用户数据` with distinct warnings) AND visual Backup/List/Verify/Restore UI (plus `marks-backup` CLI route in `AndroidBridgeServer`).

- [ ] **Step 1:** Write unit tests in `ContainerBackupManagerTest.kt` verifying disk-space pre-check failure, SHA-256 tamper detection, successful restore, and **forced mid-restore failure triggers full rollback leaving original data bit-identical**.
- [ ] **Step 2:** Implement `ContainerBackupManager.kt`, complete 3-mode reset logic in `RootfsInstaller.kt`, and wire `ContainerManageSheet.kt` + `marks-backup` RPC.
- [ ] **Step 3:** Run unit tests and confirm PASS.

### Task 17: `RootSecurityManager` (Path Traversal, Symlink Escape, Destructive Blocklist & Redacted Audit)
**Files:**
- Create: `app/src/main/java/com/marks/terminal/service/RootSecurityManager.kt`
- Test: `app/src/test/java/com/marks/terminal/service/RootSecurityManagerTest.kt`

**Interfaces:**
- `RootSecurityManager` (≤240L): `validateReadablePath(path, allowedRoots)`, `isDestructiveHostCommand(argv): Boolean`, `redactSensitive(text): String` (strips SSH private key headers, `Bearer ...`, `http://user:pass@`, `ANTHROPIC_API_KEY`/`OPENAI_API_KEY`/`GH_TOKEN` values), `recordAudit(event)`, `readRecentAudit(limit)`.

- [ ] **Step 1:** Write unit tests in `RootSecurityManagerTest.kt` verifying `../` traversal rejection, symlink-to-`/data/data/other` escape rejection, destructive host command blocking (`dd of=/dev/block/...`, `rm -rf /system`), and secret redaction across audit/diagnostic outputs.
- [ ] **Step 2:** Implement `RootSecurityManager.kt` and integrate across `AndroidBridgeServer`, `BridgeFileHandlers`, `ProxyEnvironmentManager`, and `TerminalHealthMonitor`.
- [ ] **Step 3:** Run unit tests and confirm PASS.

### Task 18: `TerminalHealthMonitor`, `ResourceMonitor` & Stage 5 Real-Device Gate
**Files:**
- Create: `app/src/main/java/com/marks/terminal/service/TerminalHealthMonitor.kt`, `ResourceMonitor.kt`
- Modify: `app/src/main/java/com/marks/terminal/service/TerminalForegroundService.kt`
- Test: `app/src/test/java/com/marks/terminal/service/HealthAndResourceMonitorTest.kt`

**Interfaces:**
- `TerminalHealthMonitor` (≤280L): probes `marks-rootd`, `marks-pty`, PTYs, VT sessions, `AndroidBridgeServer`, `rootfs`, foreground service, sockets, zombie process count; exponential backoff (`1s → 2s → 4s → 8s`, max `3` retries before surfacing `FAILED` — never infinite restart); exports redacted report for `marks-doctor`.
- `ResourceMonitor` (≤220L): samples session count (hard cap `16`), process count, VT resident/compressed RAM, PTY ring total, disk free space, bridge in-flight requests; coordinates `TerminalForegroundService` on-demand `WakeLock` release when active session count drops to `0`.

- [ ] **Step 1:** Write unit tests verifying retry backoff stops at max 3 attempts, report redacts SSH keys/proxy passwords/tokens, session cap blocks >16 sessions cleanly, and WakeLock releases when idle/zero sessions.
- [ ] **Step 2:** Implement `TerminalHealthMonitor.kt`, `ResourceMonitor.kt`, and wire `marks-doctor` + WakeLock gating.
- [ ] **Step 3:** Stage 5 Real-Device Verification Gate:
  - `wc -l` audit (`≤ 350` target, `≤ 400` cap) + `gradle testDebugUnitTest assembleDebug` + `apk-install.sh`.
  - Real-device drills:
    1. Create marker file in `/root/persist-check.txt`, run Backup → verify SHA-256 → tamper test backup copy & verify restore rejects + rolls back intact → run Reset Type 1 (Rebuild Base Rootfs) → confirm `/root/persist-check.txt` & `/sdcard` survive AND zero orphan `marks_rootd`/`marks-pty`/ns-holder processes in `ps`.
    2. Test `asu -- rm -rf /system/bin` (blocked & audited), `marks-open /data/data/com.android.settings/...` (rejected), `marks-doctor` report verified clean of secrets.
  - Commit: `git commit -m "feat(stage5): add verified rollback backup/restore, 3-mode reset, security guardrails, and health/resource monitors"`.

---

## Stage 6: Dev Environment Compatibility Matrix, Soak Test & Final Delivery

### Task 19: Real-Device Dev Environment & Terminal Compatibility Test Suite
**Files:**
- Create: `docs/reports/2026-11-21-marks-v3-delivery-report.md` (strictly separating: 已实现 / 已编译 / 已单测 / 已集成测试 / 已真机验证 / 尚未验证)
- Test: run full unit + integration suite + automated container-side compatibility harness inside live MarkS container.

- [ ] **Step 1:** Run full terminal compatibility matrix on real device: `bash`, `tmux` (create/detach/reattach), `less`, `vim`/`man` (if installed via `apt`), Python REPL / `uv` venv, Node.js REPL / `npm`, C/C++ compile test, `git` (`init`/`commit`/HTTPS), `ssh-keygen` + persistence across base rebuild, CJK + Emoji + 256-color + True Color + Kitty keyboard + mouse tracking + resize + 12,000-line output burst + `ResourceMonitor` memory measurements.
- [ ] **Step 2:** Run long-running & resilience check: screen-off / background soak with running process, App force-stop & reattach, `marks-rootd` restart & `marks-pty` adoption, concurrent bridge load, zero `data_app_crash` / ANR in `dumpsys dropbox`.
- [ ] **Step 3:** Verify all final visual states via screenshots compared against `13-marks-locked-spec.html` and delete all temporary screenshots.

### Task 20: Final Audit, Line-Count Report & Delivery Package
- [ ] **Step 1:** Run final `wc -l` across ALL Kotlin and C source files in `app/src/main/` confirming 100% comply with `≤ 350` target (zero files `> 400`).
- [ ] **Step 2:** Run final `. /root/android/env.sh && gradle testDebugUnitTest assembleDebug` + `bash /root/dev/apk-installer/apk-install.sh app/build/outputs/apk/debug/app-debug.apk` → `Success`.
- [ ] **Step 3:** Generate `docs/reports/2026-11-21-marks-v3-delivery-report.md` covering all 15 v3.0 §12 deliverables (architecture diagram, module responsibility table, `wc -l` audit, git log, unit/integration/device/compat/bridge/backup/security/resource test evidence, Debug APK path, known limitations, and explicit 6-column verification status matrix).
- [ ] **Step 4:** Commit: `git commit -m "docs(stage6): add final v3.0 verification and delivery report"`.
