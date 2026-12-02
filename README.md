# MarkS 架构与功能说明清单

> 编写依据：仅阅读项目源码（Kotlin / C / CMake / Gradle / assets），**未读取任何规划类文档**。
> 文中「文件:行号」指向实现位置，便于按图索骥复核。

---

## 1. 项目概览

| 项目 | 内容 |
| --- | --- |
| 应用名 / 包名 | MarkS / `com.marks.terminal` |
| 版本 | `2.0.0`（versionCode 3） |
| SDK | minSdk 31、targetSdk 36、compileSdk 37（minor 2）、buildTools 37.0.0、NDK 30.0.16248370 |
| 架构 | 仅 `arm64-v8a` |
| 技术栈 | Kotlin 2 + Jetpack Compose (Material3) + C11 + CMake 4.2.3（`cmake.dir=/usr` 原生 arm64）+ JNI |
| 终端引擎 | 预编译 `libghostty-vt.so` 1.0.1（libghostty-vt 模块化 VT 解析器） |
| 核心目标 | 在已 root 的 Android 上运行**原生 glibc Ubuntu 26.04 LTS** 程序，使用方式类似 Termux |
| 明确排除 | AVF 虚拟机、proot、proot-distro、chroot / chroot-distro（源码中无相关实现） |

构建配置见 `app/build.gradle.kts:7-108`，原生构建目标见 `app/src/main/cpp/CMakeLists.txt:12-67`。

---

## 2. 分层架构总览

```
┌─────────────────────────────────────────────────────────────┐
│ 入口层  MainActivity (ComponentActivity, SafHost)           │  edge-to-edge / SAF / ACTION_SEND / 通知路由 / debug intent
├─────────────────────────────────────────────────────────────┤
│ UI 层   TerminalScreen (Compose 主壳)                       │  标签栏 / 画布 / 选择弹窗 / ExtraKeys / 设置页 / 启动报错页
│         GhosttyTerminalView (自定义 View) + 渲染器/手势/IME  │
├─────────────────────────────────────────────────────────────┤
│ 状态层  TerminalAppState（总协调）                           │  SessionLifecycleManager / ScrollbackManager
├─────────────────────────────────────────────────────────────┤
│ 服务层  RootfsInstaller / RootDaemonManager /               │  TerminalForegroundService / AndroidBridgeServer+Router /
│         Proxy / DNS / Security / Health / Resource          │  BridgeFileHandlers / BridgeClipboardAndInfo
├─────────────────────────────────────────────────────────────┤
│ JNI 层  GhosttyNative (external fun) / GhosttySession       │  回调 → Kotlin lambda；native handle + PTY FD
├─────────────────────────────────────────────────────────────┤
│ 原生层  libmarks_rootd.so（守护进程 + PTY worker）           │  libmarks_asu.so / libmarks_bridge.so / libmarks_vt.so
├─────────────────────────────────────────────────────────────┤
│ 系统    Magisk su → Linux namespace + mount bind →           │  Ubuntu 26.04 LTS 完整 rootfs（filesDir/rootfs + persist 分层）
└─────────────────────────────────────────────────────────────┘
```

三条关键通道：

1. **会话数据面**：PTY worker → `rootd.sock` 传递 FD → `nativeAttachSocketFd` → C reader 线程读字节 → ghostty-vt 解析 → `onFrameDirty` → Canvas 重绘。
2. **输入面**：软键盘 / 外接键盘 / ExtraKeys → `sendKey` / `sendMouse` / `pasteText` → `nativeEncodeKey` → 写 PTY FD。
3. **容器反向调用 Android**：容器内 CLI → `app-bridge.sock`（MKB2 帧）→ `AndroidBridgeServer` → `AndroidBridgeRouter` → 具体 handler；系统命令另走 `asu` → `host-exec.sock` → rootd。

---

## 3. 启动与主链路

`TerminalAppState.startOrReconnect()`（`state/TerminalAppState.kt:92-115`）串联全部启动步骤：

1. `RootfsInstaller.ensureInstalled()` 检查/解压 rootfs，失败则提示 Magisk 授权；
2. `RootDaemonManager.ensureDaemonRunning()` 通过 `su` 启动 `marks_rootd`，等待 `rootd.sock` 上 `PING` 成功；
3. `SessionLifecycleManager.ensureInitialSession()` 恢复已有会话或创建首个 bash 会话；
4. 对每个会话 `attachSessionWithRecovery()`：加载 VT 快照 → 判定恢复策略 → `ATTACH ... [fromSeq]` 拿 PTY FD；
5. 同步 UI 会话列表、绑定当前 View、更新前台通知、置 `isReady`。

`onStop()` 时 `saveAllSnapshotsForStop()` 保存 VT 快照（`MainActivity.kt`、`TerminalAppState.kt`）。

---

## 4. 模块功能清单

### 4.1 入口层

| 文件 | 职责与功能 |
| --- | --- |
| `MainActivity.kt` | 薄入口：edge-to-edge、`POST_NOTIFICATIONS` 申请、注册 `SafHost`（含前台状态校验与 4 个 ActivityResult launcher：单文件/多文件/目录/创建）、接收 `ACTION_SEND`、按 `session_id` 路由通知点击、仅 DEBUG 处理 `debug_view` / `debug_action` intent。 |

### 4.2 UI 层

| 文件 | 职责与功能 |
| --- | --- |
| `ui/TerminalScreen.kt` | 主壳层：会话标签栏（`SessionTabBar`）、终端画布、回到底部 FAB、浮动选择弹窗、ExtraKeysBar、设置页（`SettingsScreen`）、启动错误与恢复视图。 |
| `ui/SessionTabBar.kt` | 会话标签栏：多会话切换、关闭（最后会话保护）、重命名、新建会话与状态徽标展示。 |
| `ui/SettingsScreen.kt` | 独立设置页面：终端字号调整、系统软键盘切换、振动/原始 PTY IO 开关、诊断日志摘要/清理、Ubuntu 容器重置（单模式）与健康状态展示。 |
| `ui/SelectionPopup.kt` | 浮动选择条：复制 / 剪切 / 粘贴 / 删除 / 全选 / 重置终端，拖动时自动隐藏。 |
| `ui/ExtraKeysBar.kt` | 固定 2×7=14 键扩展栏：ESC / / / - / HOME / ↑ / END / PGUP / ⇆(Tab) / CTRL / ALT / ← / ↓ / → / PGDN；方向键 320→55ms 连续重复。 |
| `ui/terminal/GhosttyTerminalView.kt` | 自定义 View 外壳：字体度量、WindowInsets 动画、防抖 resize、左边缘手势排除、输入连接、按键/触摸/绘制委托。 |
| `ui/terminal/TerminalCanvasRenderer.kt` | 纯 Canvas 渲染：黑底、宽字素、BoxDrawing、行内 IME、水滴形选择手柄、拖拽放大镜。 |
| `ui/terminal/TerminalGestureController.kt` | 手势仲裁：单指滚动、捏合缩放、鼠标追踪派发（滚轮仅发 PRESS）、水滴手柄拖拽、长按拖拽、边缘自动滚动。 |
| `ui/terminal/TerminalSelectionController.kt` | 选择状态机：水滴手柄命中测试、双向独立拖拽与端点交叉、`SEL_RELEASE` 收尾、本地预览与 `SelectionAnchorRect` 计算。 |
| `ui/terminal/SelectionLoupeRenderer.kt` | 拖动时的硬件加速精度放大镜（1.52× 原生矢量分辨率）。 |
| `ui/terminal/TerminalImeBridge.kt` | IME 桥：`InputConnection`（含 `beginBatchEdit`/`endBatchEdit` 去重与选区边界裁剪）、中文组合/提交（GHOSTTY_PASTE_SOURCE_TEXT）、按发起会话锁定异步写入队列、兼容搜狗/Gboard 空组合缓冲删除、显式软键盘切换。 |
| `ui/terminal/HardwareKeyboardController.kt` | USB/蓝牙键盘与 ExtraKeys 转 Ghostty 键动作，支持 `Shift+End` 回到底部且避免重复派发；不再拦截 `Ctrl+Shift+F`。 |
| `ui/terminal/BoxDrawingRenderer.kt` | 程序化像素渲染 U+2500..257F 制表符、U+2580..259F 块元素、U+2800..28FF 盲文，保留调用方 `Paint` 状态（含 `strokeJoin`）。 |

### 4.3 状态层

| 文件 | 职责与功能 |
| --- | --- |
| `state/TerminalAppState.kt` | 全局 UI 状态与总协调：启动/重连（互斥锁防双解锁）、会话 UUID 校验复用、会话 CRUD、选中/聚焦、粘滞 Ctrl/Alt、字号与按会话精确网格快照尺寸、选择、复制粘贴、单模式容器重置、toast、仅 DEBUG 的 debug 视图/动作。 |
| `state/SessionLifecycleManager.kt` | 双进程会话状态机：8 态（`CREATING/RUNNING/DETACHED/ATTACHING/CLOSING/EXITED_CLEAN/EXITED_ABNORMAL/DISPOSED`），与 rootd 真相对账 `reconcile`、杀死失败时 `CLOSING` 状态回滚、退出分类、初始恢复、创建/杀死、最后会话保护、前台信息刷新。 |
| `state/SessionMetaStore.kt` | 会话元数据持久化（uuid / 自定义名 / 最后 cwd / 最后活动时间），`SharedPreferences` 实现 + 内存实现，支持裁剪。 |
| `state/TerminalScrollbackManager.kt` | 视口跟踪（滚动偏离）、内存压缩策略（软预算 16MiB / 硬上限 32MiB）、防碰撞 UUID 命名空间映射（`u_<sha256>`）、VT 快照原子持久化（CRC32、fsync、临时文件改名）、两种恢复策略 `SNAPSHOT_PLUS_DELTA` / `CLEAN_RING_REPLAY`。 |

### 4.4 服务层

| 文件 | 职责与功能 |
| --- | --- |
| `service/RootfsInstaller.kt` | 从 assets 解压 Ubuntu 26.04 LTS 完整 tar.gz 到 `filesDir/rootfs`；`su` 鉴权；分层持久化目录 `persist`（root/home/usr_local 播种）；执行 `bootstrap-marks.sh`（版本 `r6-b6`）；安装版本标记；容器重置（`resetContainer`）；优雅停守护。 |
| `service/RootDaemonManager.kt` | 控制面 v2 RPC 客户端（`rootd.sock`）：`PING/VERSION/HEALTH/LIST/NEW/ATTACH/RESIZE/FGINFO/KILL/KILL_ALL/SHUTDOWN/EXEC`；v1→v2 一次性优雅升级；terminfo 编译。 |
| `service/TerminalForegroundService.kt` | 前台服务：WakeLock + WifiLock 按会话数持有、常驻通知（含停止动作）、启动时同步有效 `proxy.env`、OSC 9/777/7501 与 `marks-notify` 告警通知、托管 `app-bridge.sock`、DNS 重新绑定。 |
| `service/AndroidBridgeServer.kt` | Unix domain 服务端：`SO_PEERCRED` 仅允许 uid 0 与 App 自身、信号量并发上限 8、非幂等操作按 request_id 去重、短/长操作分级超时（30s/120s）。 |
| `service/AndroidBridgeRouter.kt` | 操作分发：`ping / clip_get / clip_set / open / share / media_scan / notify / file_pick / file_copy / file_info / device_info / net_diag / vibrate / proxy / logs / doctor`；对敏感操作（`proxy`、`file_copy`、`clip_get`、`logs io/clear`）与被拒请求写审计日志，返回精确 `ERR_*` 错误码。 |
| `service/BridgeFileHandlers.kt` | 文件/系统桥：`marks-open/share/media-scan/notify/file-pick/copy/info`；`pickViaSaf` 校验 UI 前台状态 + 单飞互斥 + 有界超时；`ACTION_SEND` 文本入剪贴板、文件落共享目录并回传容器路径；路径白名单与原子写。 |
| `service/BridgeClipboardAndInfo.kt` | 剪贴板文本与 MIME（含图片 PNG 暂存/LRU 淘汰）、设备信息、网络诊断、震动开关与执行。 |
| `service/ProxyEnvironmentManager.kt` | 三级代理 `TEMPORARY > SESSION > PERSISTENT`、CLI 解析、凭据脱敏、互斥锁 + UUID 临时文件 + `fsync` 原子写入有效 `proxy.env`（0600）、shell exports 输出。 |
| `service/NetworkDnsSync.kt` | 监听 Android 默认与 VPN 网络变化，原子同步 DNS 到 `run/net/resolv.conf`（0644）；VPN 激活但无 VPN DNS 时禁止回退物理网络或公共 DNS 以防 DNS 泄漏。 |
| `service/RootSecurityManager.kt` | 路径规范化校验（防 `..` 与符号链接逃逸）、破坏性宿主命令检测（嵌套深度/多参 `eval`/反引号/命令替换在 command 位置 fail-closed 拦截 + 危险逃逸命令黑名单）、增强凭据脱敏（Bearer/Basic/`x-api-key`/复合环境变量与 JSON 键/无协议头 `user:pass@host`）、`Files.move(ATOMIC_MOVE)` 原子轮转审计日志。 |
| `service/ResourceMonitor.kt` | 资源采样与上限：最多 16 会话、VT 内存 128MiB 告警、磁盘 256MiB 告警、bridge 并发饱和告警、WakeLock 策略。 |
| `service/TerminalHealthMonitor.kt` | 健康探针与 `marks-doctor` 报告：rootd/rootfs/命名空间/bridge/resolv/僵尸进程/资源/审计，状态 `HEALTHY/DEGRADED/RECOVERING/FAILED`；指数退避 1→2→4→8s，3 次失败置 FAILED。 |
| `service/DebugSelfTestRunner.kt` 等 | 仅 DEBUG 生效的真机自检：`stage3_*`、`stage4_*`、`stage5_drill`、`stage6_*`，通过 intent 触发，写入 PASS/FAIL 日志。 |

### 4.5 VT / JNI 层

| 文件 | 职责与功能 |
| --- | --- |
| `vt/GhosttyNative.kt` | JNI 声明与常量：会话创建/销毁、FD 附加、字节喂入/写出、resize、快照打包/编码/恢复/压缩、内存用量、键鼠编码、粘贴、滚动、选择、Unix 服务 socket 绑定；`GhosttyListener` 回调接口。 |
| `vt/GhosttySession.kt` | 高层会话封装：持 native handle、最新网格尺寸与 PTY FD，严格换行边界读取的 `ATTACH [fromSeq]` 头行解析与 FD 传递，回调转 Kotlin lambda，快照/输入/选择 API。 |
| `vt/GhosttyModels.kt` | `SyncOutputWatchdog` 渲染节流、`TerminalSnapshot`（ByteBuffer 行列/ cell 解析）、严格格式校验 `AttachHeader`（4 字段与合法 `truncated` 标志）、`VtMemoryUsage`、`GhosttyKeyMapper`（Android 键码→Ghostty）。 |

### 4.6 原生 C 层

| 目标 | 文件 | 职责与功能 |
| --- | --- | --- |
| `marks_rootd` | `cpp/rootd/rootd_main.c` | 守护进程主循环 + 控制命令：`PING/VERSION/HEALTH/LIST/NEW/ATTACH/RESIZE/FGINFO/KILL/KILL_ALL/SHUTDOWN/EXEC`；单实例检测、守护化。 |
| | `cpp/rootd/rootd_mount.c` | 命名空间与挂载：bind `/system`、`/vendor`、`/sdcard` 等，按 uid 补 Android 权限组，持久化目录播种与绑定，resolv.conf 链接，复用已有 namespace holder。 |
| | `cpp/rootd/rootd_session.c` | 会话槽位管理：UUID 生成、校验容器挂载命名空间后收集 env 标记进程树并杀死（附存活 `shell_pid` 防 PID 复用）、spawn/resize/fginfo/kill/kill_all、worker 状态对账与孤儿领养。 |
| | `cpp/rootd/rootd_pty_worker.c` | 每会话 PTY worker：8MiB 环形缓冲与尾部重放、终端模式跟踪、同时注入 `MARKS_SESSION_UUID` 与 `MARKS_SESSION_ID`、meta JSON、前台进程信息、处理控制连接。 |
| | `cpp/rootd/rootd_hostexec.c` | 宿主命令执行后端：与 Kotlin 对齐的 fail-closed 扫描器 + arm64 seccomp-BPF 系统调用拦截 + PTY/pipe 执行 + `SIGSTOP` 停止态子进程 `SIGKILL` 限时回收 + stdin 高水位背压（1MiB 流控 / 5MiB 硬上限）。 |
| | `cpp/rootd/rootd_tar.c` | 自带 tar 解压器（PAX 记录、路径净化、权限保留），用于 rootfs 安装。 |
| | `cpp/rootd/rootd_util.c` | 目录创建、Android 组、干净环境、FD 传递、`MSG_PEEK` + 单调时钟总超时行读取（`rootd_read_line_fd_timeout`，不越过 `\n` 保护 `SCM_RIGHTS`）、Unix listener/connect、peer 凭证校验、审计写。 |
| `marks_asu` | `cpp/asu_client.c` | 容器→Android 宿主 root 桥 CLI（安装为 `/usr/local/bin/asu`）：v2 exec 帧、SIGWINCH/信号转发、TTY 恢复。 |
| `marks_bridge` | `cpp/marks_bridge_cli.c` | 零依赖 App Bridge CLI（安装为 `/usr/local/bin/marks-bridge`）：MKB2 帧构造、程序名→操作映射、严格 `json_ok` 容量校验、本地私有路径拦截。 |
| `marks_vt` | `cpp/vt/marks_vt_session.c` | VT 会话 JNI 实现：reader 线程、回调方法缓存、渲染节流、FD 附加、socket server 绑定。 |
| | `cpp/vt/marks_vt_callbacks.c` | ghostty-vt 回调适配：写 PTY、标题、OSC 7 cwd、Bell、桌面通知、程序状态、剪贴板读写。 |
| | `cpp/vt/marks_vt_snapshot.c` | 快照打包/编码/恢复、滚动压缩、内存用量 JNI。 |
| | `cpp/vt/marks_vt_input.c` | 键鼠编码、粘贴（含 MIME）、选择 JNI。 |
| — | `cpp/marks_proto.h` | 协议 v2 定义：帧类型 1..10、`marks_bridge_hdr_t`（MKB2）、`write==0` 保护的可靠性读写辅助。 |

### 4.7 构建与资产

- `settings.gradle.kts` / `build.gradle.kts`：仓库与插件配置。
- `app/src/main/assets/bootstrap-marks.sh`：幂等 provisioning——同步宿主系统时区、hostname/hosts、resolv.conf 软链、Android 权限组、APT/Git/tmux/兼容 profile（OSC 7、PATH、代理加载）、安装 `asu`/`marks-bridge` 及 25+ 别名命令、`bwrap`/`uv`/`sudo`/`apk-install`/`droid` 等包装器（`bootstrap-marks.sh:1-308`）。
- `app/src/main/assets/ubuntu-26.04-lts-full-arm64.tar.gz`：Ubuntu 26.04 LTS 完整 rootfs（260 个包，含 vim / vi / editor / less / curl；由 LXD 官方 `resolute` arm64 镜像转换）。
- `app/src/main/assets/xterm-ghostty.terminfo` + `jniLibs/arm64-v8a/libghostty-vt.so`。
- `app/src/main/res`：主题、字符串、FileProvider 路径；`AndroidManifest.xml` 声明 9 项权限、singleTask Activity（含 ACTION_SEND）、`specialUse` 前台服务、FileProvider（`AndroidManifest.xml:3-55`）。

---

## 5. 协议与接口清单

### 5.1 rootd 控制协议（v2，`rootd.sock`）

| 命令 | 功能 |
| --- | --- |
| `PING` / `VERSION` / `HEALTH` | 存活探测 / 版本协商 / 健康 JSON（proto/pid/holderPid/sessions/alive/nsOk） |
| `LIST` | 列出会话（id/uuid/pid/cols/rows/alive/exitCode/exitSig/byteSeq/title，`END` 结束） |
| `NEW cols rows title` | 创建会话，返回 `OK id uuid` |
| `ATTACH id cols rows [fromSeq]` | 附加会话并 FD 传递，返回头行（含 truncated 标志）后接环形缓冲 |
| `RESIZE id cols rows wPx hPx` | 调整 PTY 与屏幕尺寸 |
| `FGINFO id` | 查询会话前台 cwd/cmdline/processName |
| `KILL id` / `KILL_ALL` / `SHUTDOWN` | 杀死会话 / 全部会话 / 关闭守护 |
| `EXEC cmd` | 容器内执行命令（15s 超时） |

### 5.2 App Bridge 协议（MKB2 v2，`app-bridge.sock`）

头：`magic=0x4D4B4232`、`version=2`、`flags`、`json_len`、`bin_len`（16 字节大端）。操作见 4.4 `AndroidBridgeRouter`。非幂等操作集合：`clip_set, notify, open, share, vibrate, file_copy`；按 `request_id` 做 5 分钟/512 条去重。

### 5.3 host-exec 帧协议（`host-exec.sock`）

帧类型：`EXEC_PIPE(1) / EXEC_PTY(2) / STDIN(3) / WINCH(4) / STDOUT(5) / STDERR(6) / EXIT(7) / EXEC_PIPE_V2(8) / EXEC_PTY_V2(9) / SIGNAL(10)`（`marks_proto.h:19-30`）。

### 5.4 JNI 接口

见 4.5 `GhosttyNative.kt`：`nativeCreate/Destroy/AttachSocketFd/FeedBytes/WriteBytes/Resize/UpdateAndPackSnapshot/EncodeSnapshot/RestoreSnapshot/CompressScrollback/GetMemoryUsage/EncodeKey/EncodeMouse/PasteText/PasteMime/ScrollViewport/SelectionGesture/GetSelectedText/ClearSelection/SelectWordAt/MoveSelectionHandle/SelectAll/IsRenderHeld/BindUnixServerSocket`。

---

## 6. 容器内可用命令（bootstrap 安装）

- 原生 CLI：`asu`（宿主命令桥）、`marks-bridge`（App 桥）。
- 别名：`marks-clip` / `pbcopy` / `pbpaste` / `xclip` / `xsel` / `wl-copy` / `wl-paste` / `termux-clipboard-*` / `marks-open` / `xdg-open` / `marks-share` / `marks-media-scan` / `marks-notify` / `notify-send` / `marks-file-pick|copy|info` / `marks-device-info` / `marks-net-diag` / `marks-vibrate` / `marks-proxy` / `marks-logs` / `marks-doctor`（已清理历史 `marks-backup` 软链）。
- 便捷脚本：`bwrap`（无 userns 时过滤参数）、`uv`（sdcard 项目环境隔离）、`sudo`、`apk-install`、`app-crash`、`ui-dump`、`top-activity`、`droid`。
- Android 系统命令包装：`am pm cmd input screencap screenrecord settings dumpsys wm logcat getprop setprop service appops ime monkey uiautomator`。

---

## 7. 安全机制清单

| 机制 | 实现 |
| --- | --- |
| 不模拟 chroot/proot | 使用真实 Linux namespace + mount bind（`rootd_mount.c`） |
| Peer 校验 | rootd 校验 App/容器 peer uid + 容器挂载命名空间（`rootd_util.c`）；bridge 仅允许 uid 0 与自身（`AndroidBridgeServer.kt`）；`file_pick` 校验 UI 前台状态与单飞锁（`BridgeFileHandlers.kt`） |
| 受保护分区与宿主执行 | 严格只读命令白名单、`cp` 目标根目录校验、嵌套/动态命令 fail-closed 扫描、arm64 seccomp-BPF 拦截逃逸与内核系统调用、`openat2(..., RESOLVE_BENEATH \| RESOLVE_NO_SYMLINKS)` 与子进程隔离 mount namespace（`RootSecurityManager.kt`、`rootd_hostexec.c`） |
| 路径校验 | 禁 `..`、canonical 路径必须落在允许根目录（`RootSecurityManager.kt`） |
| 凭据脱敏与 DNS 防泄漏 | PEM 私钥、Bearer/Basic、`x-api-key`、代理 URL 与无协议头 `user:pass@host`、复合环境变量/JSON 键脱敏；VPN 无 DNS 时阻断物理与公共 DNS 回退（`RootSecurityManager.kt`、`NetworkDnsSync.kt`） |
| 审计 | 拒绝事件、敏感 bridge 调用与宿主执行事件写日志，512KiB 原子轮转（`Files.move(ATOMIC_MOVE)`，不预删 `.1`）（`RootSecurityManager.kt`） |
| Rootfs 校验 | `ubuntu-26.04-lts-full-arm64.tar.gz` 预检 + 流式 SHA-256 校验（`RootfsInstaller.kt`） |
| 编译与二进制加固 | Native C 目标启用 `-fstack-protector-strong`、`_FORTIFY_SOURCE=2`、Full RELRO（`-z relro -z now`）、`-z noexecstack` 与 PIE（`app/src/main/cpp/CMakeLists.txt`） |
| 权限最小化 | 代理配置与审计日志 `0600`、resolv.conf `0644`、`FileProvider` 仅限 `files/shared` 与 `cache/shared` 临时授权、Release 构建移除 `MANAGE_EXTERNAL_STORAGE` |

---

## 8. 测试与自检

- **单元测试**（`app/src/test`）：JUnit4 + Robolectric，覆盖协议解析（`RootDaemonProtocolTest`、`AndroidBridgeProtocolTest`、`GhosttyProtocolTest`）、Bridge 路由/审计、会话生命周期、滚动恢复、选择手柄、输入法批编辑/异步队列绑定、硬件键盘、UI 锁定规范、健康/资源、网络/代理/DNS、安全策略等。
- **原生 C 单元测试**：针对 `rootd_hostexec.c` / `rootd_util.c` / `rootd_session.c` 的扫描器深度逃逸、`SIGSTOP` 进程回收、`MSG_PEEK` 总超时行读与 `PASSFD` FD 传递、stdin 背压、挂载命名空间隔离验证。
- **真机自检**（仅 DEBUG，intent `debug_action` 触发）：Stage 3 重附着演练、Stage 4 桥接/宿主执行/PNG 回退与守护重连、Stage 5 持久化重置演练、Stage 6 兼容检查；结果以 `STAGE*_DRILL=PASS/FAIL` 写入日志。

---

## 9. 关键限制与常量

| 项 | 值 |
| --- | --- |
| 最大会话数 | 16（`ResourceMonitor.MAX_SESSIONS`） |
| PTY 环形缓冲 / 会话 | 8 MiB（`PTY_RING_BUF_SIZE`） |
| VT 软预算 / 硬上限 | 16 MiB / 32 MiB（`TerminalScrollbackManager`） |
| VT 快照上限 / 头 | 16 MiB / 44 字节（magic `0x4D535631` v3） |
| Bridge JSON / 文本 / 二进制上限 | 256 KiB / 4 MiB / 16 MiB |
| Bridge 并发 / 去重 | 8 / 512 条、TTL 5 分钟 |
| host-exec stdin 流控 | 1 MiB 高水位背压 / 5 MiB 硬上限 |
| 字体大小范围 | 6–20 sp（`GhosttyTerminalView.kt`） |
| 关键超时 | rootd RPC 1–15s（行读总超时 2s）；bridge 短 30s / 长 120s；`file_pick` 30s |

---

*本清单由源码实测梳理，未参考规划文档；如代码更新，请按「文件:行号」复核对应条目。*
