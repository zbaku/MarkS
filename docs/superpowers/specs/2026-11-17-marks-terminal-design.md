# MarkS 终端（`com.marks.terminal`）设计规格书

> 日期：2026-11-17
> 状态：待用户审批
> 关联核实记录：[已核实事实.md](../../已核实事实.md)

---

## 1. 意图与背景（Intent & Why）

在已 Root 的 ARM64 安卓手机上运行 Claude Code、Codex、Gemini CLI、agy 等现代 AI 编程工具时，现有的「Termux + chroot-distro」组合存在两大痛点：
1. **终端渲染与交互缺陷**：AI CLI 工具（尤其是基于 Ink.js 的工具）高频全屏/局部重绘，Termux 旧终端引擎对同步输出（DEC Mode 2026）、宽字符/Emoji 簇（Mode 2027）、Kitty 键盘协议支持不完整，导致画面闪烁、跳动、中文错位、残影与卡顿；且当 AI 工具开启鼠标协议（Mode 1000/1002/1003）后，点击终端无法正常弹出中文输入法。
2. **容器与安卓底层割裂**：Ubuntu chroot 内缺少 `/dev/__properties__` 与 `/dev/socket/logd*`，导致 `getprop`、`logcat` 失效，Magisk `su` 无法直接在容器内连接守护进程，每次调用安卓系统能力都需手动拼接 `LD_PRELOAD` 和管道。

**MarkS（`com.marks.terminal`）** 的目标是打造一款专为 AI 时代设计的原生安卓 Ubuntu 终端 App：
- **底层终端引擎**采用 `libghostty-vt` v1.0.1（Zig 0.17.1 编译为 `aarch64-linux-android` 原生库），配合 144Hz 原生渲染视图，从根源上解决 AI 工具闪烁、错位、按键与输入法冲突；
- **容器与系统桥接层**在 App 私有目录内运行 Ubuntu 26.04.1 LTS，通过独立挂载命名空间（Mount Namespace）保证绝不污染安卓系统，同时内置 `asu`（安卓 Root 桥接）与全套安卓操控命令（`am`/`pm`/`cmd`/`input`/`screencap`/`screenrecord`/`logcat`/`getprop`/`apk-install` 等），让 AI 工具在 Ubuntu 内即可全自动编译、静默安装、截屏、触控与调试手机。

---

## 2. 目标、非目标与反目标（Goals, Non-Goals, Anti-Goals）

### 2.1 第一版验收目标（Goals）
1. **离线首启即用**：APK 内置官方 `ubuntu-base-26.04.1-base-arm64.tar.gz`（约 33.5 MiB），首次打开无需联网即可自动解压并初始化至 `/data/data/com.marks.terminal/files/rootfs`，直接进入 Ubuntu 26.04.1 root bash。
2. **AI 工具底层完美兼容**：安装运行 Claude Code、Codex 等工具连续使用 1 小时：
   - 同步输出（Mode 2026）生效，重绘零闪烁、零撕裂；
   - 中文、全角符号、Emoji、Box-drawing 边框宽度精准对齐，无残影；
   - 24-bit 真彩色、Kitty 键盘协议（`Shift+Enter` 换行、`Ctrl`/`Alt` 组合键）完整支持；
   - OSC 52 / OSC 5522 剪贴板读写与安卓系统剪贴板双向打通；
   - OSC 9 / OSC 777 桌面通知与 OSC 7501 程序状态（AI 任务完成/等待确认）自动转化为安卓系统通知与会话状态角标；
   - 中文输入法随时可呼出、正常组词上屏，不受终端鼠标捕获阻塞。
3. **完整鼠标协议**：支持 X10、Normal (1000)、Button (1002)、Any (1003)、SGR (1006)、SGR-Pixels (1016) 与 Alternate Scroll (1007)。单指点按映射左键点击，单指上下滑动映射滚轮（或拖拽），长按进入原生选字复制，同時兼容外接蓝牙/USB 鼠标。
4. **后台常驻不掉线**：通过前台服务（ForegroundService + Partial WakeLock + WifiLock）与持久化的 Root 容器守护进程，切后台或锁屏 30 分钟以上，Ubuntu 内的任务与 PTY 会话持续运行。
5. **完整 `asu` 与安卓操控命令集**：
   - Ubuntu 原生 `/usr/bin/su` 保持原样，不破坏 `apt`/脚本的用户切换；
   - 提供 `asu` 命令（支持 `asu` 交互式进入安卓 Host Root Shell、`asu -c "<cmd>"` 执行单条命令，完整支持管道与二进制流）；
   - 在 Ubuntu `/usr/local/bin` 预置全套透明包装命令：`am`、`pm`、`cmd`、`input`、`screencap`、`screenrecord`、`settings`、`dumpsys`、`wm`、`logcat`、`getprop`、`setprop`、`service`、`appops`、`ime`、`monkey`、`uiautomator`、`apk-install`、`droid`，无需加前缀即可直接调用。
6. **安卓存储双向实时互通**：`/storage/emulated/0` 绑定挂载至 Ubuntu 的 `/sdcard` 与 `/mnt/sdcard`，两边读写同一份文件。
7. **零系统目录污染**：所有挂载均在 App 专属的独立挂载命名空间（`CLONE_NEWNS` + `MS_REC | MS_SLAVE`）内完成；关闭 App 并退出后台服务后，系统全局命名空间与其他 App 看不到任何残留挂载。
8. **B 方案经典界面**：左滑抽屉管理多会话（新建、切换、重命名、关闭、显示当前目录与运行状态）+ 底部两行可定制快捷键栏 + 双指缩放字号。

### 2.2 非目标（Non-Goals，第一版不做）
- 不支持未 Root 手机（不做 proot 模式）；
- 不考虑上架 Google Play 或国内应用商店；
- 不做多用户权限隔离、平板分屏多窗口、在线主题商店或插件市场。

### 2.3 反目标（Anti-Goals，出现即算失败）
- **绝不触碰系统分区**：任何情况下不得修改、删除、覆盖 `/system`、`/vendor`、`/product`、`/odm`、`/system_ext`、`/apex` 或宿主机的 `/dev`、`/proc`、`/sys`；
- **绝不因鼠标协议锁死输入法**：AI 工具开启鼠标模式后，用户必须依然能顺畅呼出中文输入法打字；
- **绝不渲染半成品帧**：同步输出（Mode 2026）锁定期间（超时前）不得将擦除一半的画面刷上屏幕。

---

## 3. 方案对比与选型结论（Approaches）

| 方案 | 做法 | 优点 | 缺点与取舍 | 结论 |
|---|---|---|---|---|
| **A. WebView + xterm.js 6.0** | 内嵌 Android WebView 运行 xterm.js | 现成组件成熟，已支持 Mode 2026 | WebView 内存占用高，移动端输入法与 DOM 焦点冲突多，非纯原生手感 | 不选 |
| **B. `libghostty-vt` 1.0.1 + 原生渲染** | 用 Zig 0.17.1 将 Ghostty 官方终端核心编译为 Android ARM64 C 库，JNI 桥接至原生 144Hz 渲染层 | 纯原生极速渲染、官方 Tier 1 支持 Android、内置 Mode 2026 `render_hold`、Mode 2027 宽字符簇、Kitty 键盘、SGR 鼠标、OSC 52/5522/7501 与选字手势状态机 | 需自行编写 JNI 桥接、Canvas 行级脏区绘制与 Android `InputConnection` 对接 | **已选定** |
| **C. 修补 Termux `terminal-emulator`** | Fork Termux 终端引擎修补协议 | 可复用旧 View 代码 | 底层架构陈旧，缺同步输出、Kitty 键盘与现代序列，修补易产生新 Bug | 排除 |

---

## 4. 架构与详细技术设计（Architecture & How It Works）

### 4.1 整体四层架构
1. **UI 与原生交互层（Kotlin / Jetpack Compose + Custom Android View）**
   - 外框采用 Jetpack Compose 实现 B 方案：**左侧抽屉（ModalNavigationDrawer）** + **顶部极简状态条（可选隐藏）** + **中央原生终端视图（`GhosttySurfaceView`）** + **底部两行快捷键栏（ExtraKeysBar）**。
   - 终端画布采用继承自 `View` 的原生自定义视图（通过 `AndroidView` 嵌入 Compose），直接重写 `onCheckIsTextEditor()`、`onCreateInputConnection()` 与 `onDraw(Canvas)`，确保中文输入法（`BaseInputConnection`）零延迟焦点响应与 144Hz 硬件加速绘制。
2. **JNI 终端状态与渲染桥接层（`libmarks_vt.so` + `libghostty-vt.so`）**
   - 使用 Zig 0.17.1 编译 `ghostty-org/ghostty`（tag `vt-1.0.1`）生成 `aarch64-linux-android` 的 `libghostty-vt.so`（支持 Android 15/16 的 16KB 页对齐）。
   - CMake / NDK 30 编译 `libmarks_vt.so`，封装：
     - **终端实例管理**：`ghostty_terminal_new`、默认开启 `GHOSTTY_MODE_GRAPHEME_CLUSTER`（Mode 2027）、设置 `GHOSTTY_TERMINAL_OPT_TERMINFO_NAME` 为 `"xterm-256color"`，滚动缓冲区设为 10,000 行 / 16 MiB（空闲时调 `ghostty_terminal_compress` 增量压缩）。
     - **同步输出防闪烁（Mode 2026）**：注册 `GHOSTTY_TERMINAL_OPT_RENDER_HOLD` 回调。当 `held == true` 时暂停向 UI 触发重绘，并启动 40ms 看门狗定时器（防止程序异常崩溃未发送 `CSI ? 2026 l` 导致画面卡死）；当 `held == false` 或超时到达时，立即触发一次原子重绘。
     - **两阶段无锁渲染快照**：渲染线程仅在 `ghostty_render_state_begin_update(render_state, terminal)` 期间持有会话互斥锁（微秒级），释放锁后执行 `ghostty_render_state_end_update(render_state)`，随后遍历 `ghostty_render_state_row_iterator_next_dirty` 将脏行转换为紧凑的原语缓冲区（或离屏行级 Bitmap 缓存），绘制完成后调用 `ghostty_render_state_clean(render_state)`。
     - **宽字符与字体度量**：通过 `ghostty_cell_get(cell, GHOSTTY_CELL_DATA_WIDE, &wide)` 精确区分 `NARROW(1格)`、`WIDE(2格)` 与 `SPACER_TAIL(跳过)`；内置等宽编程字体（JetBrains Mono）叠加系统 CJK（Noto Sans CJK TC/SC）与 Color Emoji 回退，严格按网格宽度定位绘制，杜绝中英文混排错位。
3. **输入法、键盘协议与鼠标/选字协议**
   - **按键编码**：硬件按键、软键盘特殊键与底部两行快捷键统一经由 `ghostty_key_encoder_set_from_terminal` + `ghostty_key_encoder_encode` 编码后写入 PTY Master，原生支持 Kitty Keyboard Protocol（包括 `Shift+Enter`、`Ctrl+Alt` 组合键）。
   - **中文输入法（IME）**：软键盘组词上屏（`commitText`）调用 `ghostty_terminal_paste`（设置 `source = GHOSTTY_PASTE_SOURCE_TEXT`、`allow_unsafe = true`）；组合词预览（`setComposingText`）在光标位置上方绘制原生内联浮动预览气泡，绝不干扰终端内 TUI 的重绘。
   - **鼠标与输入法共存策略**：
     - 通过 `ghostty_terminal_get(terminal, GHOSTTY_TERMINAL_DATA_MOUSE_TRACKING, &tracking)` 检测当前程序是否开启鼠标捕获。
     - 若开启鼠标捕获：单指轻点通过 `ghostty_mouse_encoder_encode` 发送左键 Press + Release；单指垂直滑动转换为滚轮事件（Up/Down）；但**轻点不会收起已弹出的输入法**，且底部两行快捷键栏右下角/左上角常驻 **「⌨ 键盘」** 按钮，无论 AI 工具如何接管鼠标，用户一键即可强制弹出/收起中文输入法。
     - 若未开启鼠标捕获：单指上下滑动直接调用 `ghostty_terminal_scroll_viewport` 丝滑回滚历史记录；单指轻点呼出输入法。
     - **长按选字**：无论是否开启鼠标捕获，长按屏幕均触发 `ghostty_selection_gesture_event` 进入选字模式，拖拽两端手柄实时高亮选区，松手弹出「复制 / 粘贴 / 全选」悬浮条，通过 `ghostty_formatter_terminal_new` 提取纯文本写入安卓剪贴板。
4. **Root 容器守护进程与安卓全操控桥接（`marks-rootd` + Ubuntu 26.04.1 + `asu`）**
   - **私有目录布局**：所有文件均位于 `/data/data/com.marks.terminal/files/` 下：
     - `rootfs/`：Ubuntu 26.04.1 LTS 根目录；
     - `bin/`：`marks-rootd`（C 原生守护进程）、`libbinderfix.so`、`asu` 客户端；
     - `run/`：控制套接字 `/data/data/com.marks.terminal/files/run/rootd.sock`（权限 `0600`，且校验调用方 UID 为 MarkS App UID 或 `0`）。
   - **独立挂载命名空间（不污染系统）**：
     - App 启动时通过系统 Root（按顺序探测 `/debug_ramdisk/su`、`/system/bin/su`、`su`）拉起 `marks-rootd`。
     - `marks-rootd` 创建容器命名空间持有进程（调用 `unshare(CLONE_NEWNS)` + `mount(NULL, "/", NULL, MS_REC | MS_SLAVE, NULL)`），在该私有命名空间内挂载：
       - 伪文件系统：`proc` (`/proc`)、`sysfs` (`/sys`, ro)、`tmpfs` (`/dev`, 64M，创建 `null/zero/full/random/urandom/tty` 设备节点)、`devpts` (`/dev/pts`, `newinstance,ptmxmode=0666,gid=5,mode=620` 并软链 `/dev/ptmx -> pts/ptmx`)、`tmpfs` (`/dev/shm`, 256M)；
       - 安卓底层通信节点（绑定进容器 `/dev`）：`/dev/binderfs`（并创建软链 `/dev/binder -> /dev/binderfs/binder`、`/dev/hwbinder`、`/dev/vndbinder`）、`/dev/__properties__`（若宿主机存在）、`/dev/socket`（含 `logdr`/`logdw`，使容器内 `logcat` 原生可用）；
       - 安卓系统只读运行库与分区：`/system`、`/system_ext`、`/product`、`/vendor`、`/odm`、`/apex`、`/linkerconfig/ld.config.txt`、`/data/app`、`/data/dalvik-cache`、`/data/misc/apexdata/com.android.art/dalvik-cache`；
       - 存储互通：`/storage` → `/storage`，`/storage/emulated/0` → `/sdcard` 与 `/mnt/sdcard`；
       - 桥接套接字：将宿主机 Root 守护进程的 `host-exec.sock` 绑定至容器内 `/run/marks/host-exec.sock`。
   - **首启自动化配置（Ubuntu 26.04.1 LTS）**：
     - 解压 `assets/ubuntu-base-26.04.1-base-arm64.tar.gz`（校验 SHA-256）；
     - 配置台湾时区：`/etc/localtime -> /usr/share/zoneinfo/Asia/Taipei`，`/etc/timezone` 写入 `Asia/Taipei`；
     - 配置语言与终端环境：`LANG=C.UTF-8`、`LC_ALL=C.UTF-8`、`TERM=xterm-256color`、`COLORTERM=truecolor`、`HOME=/root`；
     - 配置 DNS：`/etc/resolv.conf` 写入 `nameserver 8.8.8.8`、`nameserver 8.8.4.4` 与 `nameserver 223.5.5.5`；
     - 配置安卓网络用户组：将 root 加入 `aid_inet (3003)`、`aid_net_raw (3004)`、`aid_sdcard_rw (1015)`、`aid_everybody (9997)` 附加组，确保容器内网络与存储访问无阻碍。
   - **`asu` 与全套安卓操控命令**：
     - Ubuntu 自带 `/usr/bin/su` 原封不动；
     - `/usr/local/bin/asu`：通过 `/run/marks/host-exec.sock` 请求宿主机 Root 守护进程在**宿主机原生安卓 Root 命名空间**（`u:r:magisk:s0`，完整 `BOOTCLASSPATH` 与 `/system/bin/sh`）下分配 PTY 或管道执行命令，支持 `asu`（交互式安卓 Root Shell）、`asu -c "..."`（命令模式，支持标准输入流式喂入与标准输出二进制流式读取）；
     - `/usr/local/bin/` 下预置透明包装命令：`am`、`pm`、`cmd`、`input`、`screencap`、`screenrecord`、`settings`、`dumpsys`、`wm`、`logcat`、`getprop`、`setprop`、`service`、`appops`、`ime`、`monkey`、`uiautomator`、`droid`（内部通过 `asu -c` 或 `LD_PRELOAD=libbinderfix.so` 执行对应 `/system/bin/<cmd>`），以及 `apk-install`（支持一键静默安装 APK 并返回 `Success`）。

### 4.5 各 AI 工具与开发工具链底层深度兼容（7 大安卓容器底层陷阱根治）

针对本机实测排查出的 `chroot-distro` 历史顽疾（如 Codex 必须套 `script`、Bubblewrap 沙箱报错、缺少 `SYS_PTRACE`/`io_uring`、`/sdcard` 无法建软链与执行编译脚本等），MarkS 在底层一次性根治：

1. **Codex / Claude Code 的 Bubblewrap (`bwrap`) 沙箱原生兼容**
   - **病根（本机已实测复现）**：旧环境直接对目录 `chroot(rootfs)`，导致容器内 `/` 不是挂载点（`dentry != mnt->mnt_root`），`bwrap` 调用 `mount(NULL, "/", NULL, MS_SLAVE | MS_REC, NULL)` 时内核直接返回 `EINVAL`（`bwrap: Failed to make / slave: Invalid argument`）；同时安卓内核未开启 `CONFIG_USER_NS`，`bwrap --unshare-user` 会失败。
   - **根治方案**：
     - ① `marks-rootd` 在 `chroot(rootfs)` 前，必须先执行 `mount(rootfs, rootfs, NULL, MS_BIND, NULL)` 将 `rootfs` 自身绑定挂载为真正的挂载点（已在本机用 `unshare -m` 实测验证 `bwrap` 100% 通过）；
     - ② 在 `/usr/local/bin/bwrap` 预置兼容层：当检测到内核无 `CONFIG_USER_NS` 且当前为 `uid=0` 时，自动过滤 `--unshare-user` / `--unshare-user-try` 参数，利用 Root 的 `CAP_SYS_ADMIN` 挂载命名空间直接完成沙箱隔离，Codex 与 Claude Code 无需降级即可正常启动沙箱。

2. **Codex / Rust `crossterm` 的 PTY 终端节点与毫秒级握手响应（告别 `codex-tty`）**
   - **病根**：旧环境在宿主机侧分配 PTY 后再进 chroot，而 chroot 内挂载了 `newinstance` 的 `/dev/pts`，导致 `fd 0/1/2` 与容器内 `/dev/pts/N` 不匹配，`ttyname(0)` 与 `/dev/tty` 报错，Codex 读取光标位置（`CSI 6 n`）失败，不得不靠 `script -qefc` 套壳。
   - **根治方案**：
     - ① 每个会话的 PTY 均在**容器挂载命名空间与 chroot 内部**打开 `/dev/pts/ptmx` 分配，使 `tty`、`ttyname(0)`、`/dev/tty`、`/proc/self/fd/0` 100% 指向容器内真实的 `/dev/pts/N`；
     - ② 在 C 原生 PTY 读取线程中直接挂载 `libghostty-vt` 的 `GHOSTTY_TERMINAL_OPT_WRITE_PTY`、`GHOSTTY_TERMINAL_OPT_SIZE`、`GHOSTTY_TERMINAL_OPT_DEVICE_ATTRIBUTES`、`GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND/BACKGROUND`。当 Codex/Claude Code 启动时发送 `CSI 6 n`（光标位置）、`OSC 10/11 ; ?`（深浅色主题探测）、`DECRQM`（Mode 2026/2027/2048 探测）、`CSI ? u`（Kitty 键盘探测）时，C 线程在 **0.1 毫秒内直接写回 PTY Master**，即使手机息屏或切后台也绝不超时崩溃。

3. **全量 Linux 能力位（Capabilities）与零 Seccomp 拦截（释放 `io_uring` / `ptrace` / `keyctl`）**
   - **病根**：本机实测发现，并非内核限制了能力位，而是 `chroot-distro` 的 `capabilities.py` 与 `seccomp.py` 人为丢弃了 `CAP_SYS_PTRACE`、`CAP_NET_ADMIN`、`CAP_MKNOD` 等能力位，并注入了拦截 `io_uring_*`、`keyctl`、`perf_event_open`、`userfaultfd` 的 Seccomp 过滤器，导致 `gdb`/`strace`、Node/Rust 的 `io_uring` 异步 I/O 以及密钥环全部报错。
   - **根治方案**：`marks-rootd` 继承 Magisk Root 完整能力集（`CapEff = 000001ffffffffff`，`Seccomp = 0`），进入 Ubuntu 时**不丢弃任何 Capability、不安装任何 Seccomp 限制**，让调试器、异步运行时、网络抓包与容器工具拥有与真机内核一致的完整能力。

4. **`/sdcard` FUSE 文件系统限制的透明兼容层（`uv` / `cargo` / `git` / `npm`）**
   - **病根**：安卓 `/sdcard`（FUSE）挂载带有 `noexec`、不支持软链接（`EPERM`）、不支持 Unix Socket/FIFO、忽略 `chmod`，导致在 `/sdcard` 下跑 `uv venv`、`cargo test`（编译脚本无执行权限）、`git`（权限变更与安全目录报错）直接失败。
   - **根治方案**：首启自动在 Ubuntu 内预置全套透明适配：
     - **uv / Python**：内置 `/usr/local/bin/uv` 包装器，检测到当前目录在 `/sdcard` 或 `/storage` 下时，自动设置 `UV_LINK_MODE=copy` 并将虚拟环境重定向至 `/root/.venvs/sd-<目录名>`；
     - **Rust / Cargo**：在 `/etc/profile.d/marks-compat.sh` 默认导出 `CARGO_TARGET_DIR=/root/.cache/cargo-target`，在 `/sdcard` 项目里跑 `cargo build/run/test` 时编译产物与构建脚本自动落在有执行权限的 `/root` 分区；
     - **Git**：预置 `/etc/gitconfig`（`safe.directory = *`、`core.fileMode = false`、`core.symlinks = false`），在 `/sdcard` 下任意仓库操作零报错；
     - **临时文件与锁**：固定 `TMPDIR=/tmp`、`XDG_RUNTIME_DIR=/run/user/0`，确保 Codex/Claude 的 SQLite WAL 共享内存锁（`-shm`）与 Unix Socket 全部落在高速 `tmpfs`/`f2fs` 上。

5. **APT 与安卓网络权限组原生打通**
   - **病根**：Ubuntu 的 `apt` 默认降权到 `_apt`（UID 100）下载软件包，但在安卓内核下未加入 `aid_inet (3003)` 组的进程无法创建网络 Socket，导致 `apt update` 报 `Permission denied`。
   - **根治方案**：首启自动写入 `/etc/apt/apt.conf.d/99marks-android`（`APT::Sandbox::User "root";`），并在 `/etc/group` 中注册 `aid_inet (3003)`、`aid_net_raw (3004)`、`aid_sdcard_rw (1015)`、`aid_everybody (9997)`，确保任何子进程联网畅通无阻。

6. **无头浏览器与 MCP 工具链兼容（Playwright / Chromium / Node.js）**
   - 容器默认挂载 512MB `/dev/shm`（`tmpfs,mode=1777`），并在 `/etc/profile.d/marks-compat.sh` 预置 `MOZ_FAKE_NO_SANDBOX=1`、`ELECTRON_DISABLE_SANDBOX=1`、`NODE_PATH=/usr/local/lib/node_modules`，确保 Playwright / `chrome-cdp` 等浏览器自动化 MCP 工具开箱即用。

7. **干净的环境变量隔离（杜绝 Termux 路径污染）**
   - 容器启动时严格使用纯净的 Ubuntu `PATH`（`/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin`），绝不混入 `/data/data/com.termux/...` 路径，防止 AI 工具误调 Bionic libc 二进制导致 `No such file or directory` 崩溃；同时保留 `ANDROID_ROOT=/system`、`ANDROID_DATA=/data`、`ANDROID_ART_ROOT=/apex/com.android.art`、`BOOTCLASSPATH` 供安卓桥接命令使用。

### 4.6 TUI 框架（Ink / Ratatui / Bubbletea / Neovim）与 `tmux` 深度兼容设计

针对手机端跑 TUI 界面与 `tmux` 复用器常见的「按键吞字、输入法弹起时排版错乱、边框断裂、嵌套闪烁、剪贴板失灵」问题，做专门的底层适配：

1. **出厂预置满血版 `/etc/tmux.conf`（解决 `tmux` 嵌套 AI TUI 的 7 大毛病）**
   - 本机实测当前环境无任何 `tmux.conf`，裸跑 `tmux` 会导致 `Esc` 延迟 500ms、拦截 `Shift+Enter` 与同步输出、吞掉剪贴板和通知。MarkS 首启自动写入 `/etc/tmux.conf`：
     - `set -sg escape-time 0`：消除 500ms `Esc` 延迟，防止 `tmux` 内部跑 Codex/Claude 时光标查询（`CSI 6 n`）与按键响应超时；
     - `set -s extended-keys on` 与 `set -as terminal-features ",*:extkeys,*:sync,*:RGB,*:clipboard,*:osc7,*:hyperlinks,*:usstyle"`：完整透传同步输出（Mode 2026）、Kitty/CSI-u 扩展修饰键（使 `Shift+Enter` 在 `tmux` 内的 Claude Code/Codex 中正常换行）、24 位真彩色与波浪下划线；
     - `set -g allow-passthrough on` 与 `set -g set-clipboard on`：允许 `tmux` 内部程序的 OSC 52/5522（复制进手机剪贴板）、OSC 9/777/7501（AI 完成通知与状态）直通到 MarkS 终端层；
     - `set -g mouse on` 与 `set -g focus-events on`：支持手指点击切换 `tmux` 分屏窗格、拖动分割线、单指滑动直接滚屏回看历史，并向内部 TUI 转发焦点事件（Mode 1004）；
     - 固定 `TMUX_TMPDIR=/run/tmux`（位于 `tmpfs`），确保 `tmux` 服务端 Socket 高速稳定。

2. **软键盘升降防抖（消灭 Ink.js / TUI 尺寸风暴错乱）**
   - **病根**：手机软键盘弹出/收起动画期间，视图高度在 200ms 内连续变化十几次。若每一帧都向 PTY 发送 `TIOCSWINSZ`（`SIGWINCH`），Claude Code（Ink.js 主屏模式）会瞬间并发重绘十几次，导致旧行擦除错位、历史记录乱跳。
   - **根治方案**：利用 `WindowInsetsAnimationCompat` 监听输入法动画生命周期，在动画进行中保持终端网格行列数不变，**仅在键盘动画落定后（或 80ms 防抖窗口结束后）原子执行一次** `ghostty_terminal_resize()` 与 `ioctl(pty_fd, TIOCSWINSZ)`；同时开启 DEC Mode 2048（`GHOSTTY_MODE_IN_BAND_SIZE_REPORTS`）带内尺寸报告支持。

3. **像素级自绘 Box-Drawing 边框、块元素与盲文旋转圈（Braille Spinners）**
   - **病根**：AI TUI 的对话框边框（`╭─╮│╰╯`，`U+2500..U+257F`）、进度条块（`█▓▒░`，`U+2580..U+259F`）、`tmux` 分割线以及 AI 思考动画盲文点阵（`⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏`，`U+2800..U+28FF`）如果依赖系统回退字体绘制，会出现 1px 断缝、行高不齐或变成双倍宽导致整行折行错位。
   - **根治方案**：在原生渲染器中对 `U+2500..U+259F`（制表符与块元素）采用基于网格像素坐标的几何直绘（Canvas 线段/矩形精确贴合单元格边界），实现任何字号下 **TUI 边框与 `tmux` 分割线 100% 零断缝闭合**；同时将 `U+2800..U+28FF`（盲文加载圈）严格锁定为单格宽（1 cell）。

4. **备用屏（Alternate Screen）与触屏手势智能分流**
   - 通过 `ghostty_terminal_get(terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &screen)` 实时感知主屏（Primary）与备用屏（Alternate，Mode 1049）：
     - 在主屏且未开鼠标捕获时：单指上下滑动直接丝滑滚动 `libghostty-vt` 历史缓冲区；
     - 在备用屏（如 `less`、`git diff`、`vim`、TUI 菜单）且未开鼠标捕获时：开启 `GHOSTTY_MODE_MOUSE_ALTERNATE_SCROLL`（Mode 1007），单指上下滑动按行高比例自动转为方向键 `↑`/`↓` 发送给程序，手指一划就能翻看 `git diff` 和 TUI 列表；
     - 开启鼠标捕获时（如 `tmux`、Codex、Claude Code、btop、lazygit）：单指滑动通过 `ghostty_mouse_encoder_encode` 编码为 SGR 鼠标滚轮事件（Button 64/65），单指点按编码为左键点击。

5. **括号粘贴（Bracketed Paste Mode 2004）与多行代码安全粘贴**
   - 手机剪贴板粘贴多行提示词或代码进 TUI / `tmux` 时，统一走 `ghostty_terminal_paste`（`GHOSTTY_PASTE_SOURCE_CLIPBOARD`），自动根据当前终端状态包裹 `\x1b[200~ ... \x1b[201~`（或触发 Kitty Mode 5522 粘贴事件），防止多行文本中的换行符被 Claude Code / Codex 当成回车提前发送。

6. **内置 `xterm-ghostty` 与 `tmux-256color` 完整 Terminfo 库**
   - 首启在 Ubuntu `/usr/share/terminfo/` 中预置完整的 `xterm-ghostty`、`xterm-256color` 与 `tmux-256color` 条目，确保 `ncurses`、`notcurses`、`neovim`、`htop`、`btop`、`yazi`、`lazygit` 等所有 TUI 工具能准确识别全部终端能力。

### 4.7 深度审查补漏项（容器不死架构、Android 16 防冻结、Ubuntu Base 缺失项与 AI 调试套件）

经对抗式审查，补充以下 10 项在实机落地中极易踩坑的关键设计：

1. **PTY 与会话状态由 `marks-rootd` 托管（App 强退/重装/升级不断连）**
   - **遗漏风险**：若 PTY Master 文件描述符仅保存在安卓 App UI 进程中，一旦 UI 进程被系统回收或覆盖安装更新，PTY 关闭会触发 `SIGHUP` 直接杀死正在运行的 Claude Code / Codex。
   - **补全方案**：所有会话的 PTY Master FD 及最近 256KB 原始终端流环形缓冲（配合 `libghostty-vt` 快照/续传）均由常驻于 `init (PID 1)` 下的 **`marks-rootd` 守护进程**持有。App UI 进程通过 `/data/data/com.marks.terminal/files/run/rootd.sock` 订阅和写入会话流；哪怕 App 界面被划掉、崩溃或编译新版本覆盖安装，重新打开 App 后自动枚举存活会话并瞬间恢复画面，任务 0 中断。

2. **单容器命名空间持有者 + 多会话 `setns()` 秒级切入**
   - **遗漏风险**：新建第 2、第 3 个终端会话时若重复执行 `unshare(CLONE_NEWNS)` 和挂载，会导致挂载表膨胀且不同 Tab 之间看不到彼此在容器内的实时挂载。
   - **补全方案**：`marks-rootd` 维护唯一的容器命名空间持有进程（打开 `/proc/<holder_pid>/ns/mnt`），所有新建会话及后台命令统一通过 `setns(mnt_ns_fd, CLONE_NEWNS)` + `chroot(rootfs)` 进入**同一个已挂载的 Ubuntu 容器实例**，耗时小于 1ms。

3. **免疫 Android 14/15/16 幻影进程杀手（Phantom Process Killer）与 Cgroup 冻结**
   - **遗漏风险**：Android 14+ 会统计普通 App 子进程数量（超 32 个或后台高负载即强杀，Gradle/Cargo/Node 编译极易触发），且 App 切后台后会被 `cgroup v2` Freezer 冻结。
   - **补全方案**：`marks-rootd` 由 `su` 启动后立即执行双 `fork()` + `setsid()` 脱离 App 进程树（父进程变为 `init` PID 1），并将自身迁移至系统根 cgroup（`/sys/fs/cgroup/cgroup.procs`）、设置 `oom_score_adj = -900`。所有 Ubuntu 子进程均归属 `uid=0` 根 cgroup，完全不受安卓应用层冻结器与幻影进程限制。

4. **内核级 `setgroups()` 注入安卓权限组（而非仅改 `/etc/group`）**
   - **遗漏风险**：安卓内核通过进程 `cred->group_info` 校验网络与存储权限，仅修改 `/etc/group` 文件不会自动生效。
   - **补全方案**：`marks-rootd` 在 `fork` 会话子进程时，必须在 C 层显式调用 `setgroups()` 注入 `[0, 1007(aid_log), 1015(aid_sdcard_rw), 1023(aid_media_rw), 1028(aid_sdcard_r), 3001(aid_net_bt_admin), 3002(aid_net_bt), 3003(aid_inet), 3004(aid_net_raw), 9997(aid_everybody)]`。

5. **Ubuntu Base 精简包首启必补的 4 项系统底层文件**
   - 官方 `ubuntu-base-26.04.1` 仅含最基础文件，首启必须自动补齐：
     - ① **`/dev/fd` 与标准流软链**：在容器 `/dev` 创建 `/dev/fd -> /proc/self/fd`、`/dev/stdin -> /proc/self/fd/0`、`/dev/stdout -> /proc/self/fd/1`、`/dev/stderr -> /proc/self/fd/2`（否则 Bash 进程替换 `<(cmd)` 与 Node/Claude 读取 `/dev/stdin` 会直接报错）；
     - ② **`/run` 与 `/run/lock` 内存挂载**：将 `/run` 挂载为 `tmpfs (size=64M,mode=0755)` 并自动创建 `/run/lock`、`/run/user/0`、`/run/tmux`、`/run/marks`，防止断电重启后残留死锁文件；
     - ③ **`/etc/hosts` 与 `/etc/hostname`**：写入 `127.0.0.1 localhost ubuntu` 与 `::1 localhost ip6-localhost ip6-loopback`，防止 Codex / Claude 本地 OAuth 回调与 MCP 服务解析 `localhost` 失败；
     - ④ **`/usr/local/bin/sudo` 免装透传垫片**：`ubuntu-base` 默认未装 `sudo` 包，许多 AI 脚本硬编码调用 `sudo`。预置智能垫片：若已安装 `/usr/bin/sudo` 则转发，若未安装且当前为 `root` 则自动剥离 `sudo` 参数直接执行目标命令，保证零报错。

6. **容器内 `xdg-open` 与命令行剪贴板工具全打通（OAuth 登录与 CLI 复制命脉）**
   - **网页唤起**：预置 `/usr/local/bin/xdg-open`（并软链 `open`、`sensible-browser`、`termux-open-url`），当 Claude Code / Codex / `gh` 触发浏览器登录或打开本地预览地址时，自动调用安卓 `am start -a android.intent.action.VIEW -d "<URL>"` 弹出手机浏览器；
   - **CLI 剪贴板**：预置 `/usr/local/bin/marks-clip`（并软链 `pbcopy`、`pbpaste`、`xclip`、`xsel`、`wl-copy`、`wl-paste`、`termux-clipboard-get`、`termux-clipboard-set`），通过 `rootd.sock` 与 App 剪贴板实时双向读写。

7. **AI 全自动安卓开发与真机调试高阶命令套件**
   - 除基础 `am`/`pm`/`cmd`/`input`/`screencap`/`logcat` 外，在 `/usr/local/bin/` 额外预置专为 AI 编程代理设计的组合工具：
     - `apk-install <apk> [--launch]`：流式静默安装 APK + 自动执行 `cmd package compile -m speed-profile` 性能优化 + 可选直接启动主界面；
     - `app-crash [包名]`：一键提取 `dumpsys dropbox --print data_app_crash`、`SYSTEM_TOMBSTONE` 与 `logcat -b crash` 最新崩溃堆栈；
     - `ui-dump`：一键调用 `uiautomator` 将当前手机屏幕的控件树（含坐标、文本、resource-id）直接输出到标准输出，供 AI 精准分析界面布局；
     - `top-activity`：一键输出当前前台应用包名、Activity 与窗口焦点状态。

8. **中文输入法退格（`deleteSurroundingText`）哨兵缓冲机制**
   - **遗漏风险**：搜狗、百度、Gboard 等安卓中文输入法在未组词状态下按退格键时，往往不发 `KEYCODE_DEL`，而是调用 `InputConnection.deleteSurroundingText(1, 0)`；若缓冲区为空，退格键会完全失效。
   - **补全方案**：自定义 `GhosttyInputConnection` 拦截 `deleteSurroundingText(before, after)` 与 `sendKeyEvent`，无论输入法走哪条路径，均稳定编码为 `GHOSTTY_KEY_BACKSPACE` (`\x7f`) 发送给 PTY。

9. **Android 16 侧滑返回手势防冲突与快捷抽屉按钮**
   - 在屏幕左侧上半区域设置 `View.setSystemGestureExclusionRects()`，让左滑稳定拉出 MarkS 会话抽屉而不误触系统返回；同时在底部两行快捷键栏提供显著的会话切换入口（长按或点击角标可一键打开会话抽屉），单手操作无死角。

10. **终端内网址识别与一键打开**
    - 长按选字或点按终端内的 `http://` / `https://` 链接（含 OSC 8 超链接）时，悬浮菜单提供「在浏览器打开」，方便一键预览本地起好的网页服务。

---

## 5. 用户已定事项与工程默认决策（Decisions Summary）

### 5.1 用户明确拍板的事项
- **应用名称与包名**：`MarkS`，包名 `com.marks.terminal`。
- **目标范围**：先给自己这台已 Root 的 ARM64 手机使用，跑通、稳定运行。
- **核心终端引擎**：方案 B（`libghostty-vt` 原生引擎 + 原生渲染界面）。
- **Ubuntu 环境**：Ubuntu 26.04.1 LTS，放在 App 内部私有目录，不干扰系统目录；与 `/sdcard` 互通；从零安装（干净精简包，工具由用户自行安装）。
- **区域与时区**：台湾时区 `Asia/Taipei`，UTF-8 中文支持。
- **界面布局**：方案 B（Termux 式：左滑抽屉切换/管理多会话 + 底部两行快捷键栏）。
- **AI 与操控能力**：支持同步输出、鼠标协议、Kitty 键盘协议；Ubuntu 原生 `su` 保留，安卓 Root 命名为 `asu`，并内置完整安卓操控命令集（含静默安装 APK、点击滑动、截屏、调试等）。

### 5.2 我替你补齐的工程默认决策（可在审阅时修改）
1. **Ubuntu 26.04.1 离线内置于 APK `assets/`**（约 33.5 MiB），避免首启因网络波动卡住；同时在设置中提供「重置/重装 Ubuntu 容器」开关。
2. **两行快捷键栏默认排布**：
   - 第一行：`Esc`、`/`、`-`、`Home`、`↑`、`End`、`PgUp`、`⌫`
   - 第二行：`Tab`、`Ctrl`（可锁定）、`Alt`（可锁定）、`←`、`↓`、`→`、`PgDn`、`⌨`（强制开关输入法）
   - 支持左右滑动切换第二页扩展键（`F1`-`F12`、`|`、`~`、`:`、`Paste`）。
3. **同步输出（Mode 2026）40ms 超时看门狗**：当 AI 工具开启同步输出锁屏重绘超过 40ms 未结束时自动刷帧，兼顾零闪烁与防死锁。
4. **构建与安装规格**：遵循本机 ARM64 规范，使用 AGP 9.5.0 + Kotlin 2.2.10 + Compose BOM 2026.09.00 + NDK 30 + Zig 0.17.1 编译 Release 签名包（debug 密钥签名），安装后执行 `cmd package compile -m speed-profile` 保证 144Hz 满帧流畅度。
