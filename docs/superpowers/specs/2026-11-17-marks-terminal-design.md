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
