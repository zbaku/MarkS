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
| 技术栈 | Kotlin 2 + Jetpack Compose (Material3) + C11 + CMake 4.1.2 + JNI |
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
│ UI 层   TerminalScreen (Compose 主壳)                       │  抽屉 / 画布 / 搜索条 / 选择弹窗 / ExtraKeys / 底部面板
│         GhosttyTerminalView (自定义 View) + 渲染器/手势/IME  │
├─────────────────────────────────────────────────────────────┤
│ 状态层  TerminalAppState（总协调）                           │  SessionLifecycleManager / ScrollbackManager / SearchController
├─────────────────────────────────────────────────────────────┤
│ 服务层  RootfsInstaller / RootDaemonManager /               │  TerminalForegroundService / AndroidBridgeServer+Router /
│         Backup / Proxy / DNS / Security / Health / Resource │  BridgeFileHandlers / BridgeClipboardAndInfo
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

`onStop()` 时 `saveAllSnapshotsAsync()` 保存 VT 快照（`MainActivity.kt:113-116`、`TerminalAppState.kt:295-308`）。

---

## 4. 模块功能清单

### 4.1 入口层

| 文件 | 职责与功能 |
| --- | --- |
| `MainActivity.kt` | 薄入口：edge-to-edge、`POST_NOTIFICATIONS` 申请、注册 `SafHost`（4 个 ActivityResult launcher：单文件/多文件/目录/创建）、接收 `ACTION_SEND`、按 `session_id` 路由通知点击、处理 `debug_view` / `debug_action` intent（`MainActivity.kt:34-161`）。 |

### 4.2 UI 层

| 文件 | 职责与功能 |
| --- | --- |
| `ui/TerminalScreen.kt` | 零顶栏 Compose 主壳：实时跟手会话抽屉、终端画布、瞬时搜索条、回到底部 FAB、选择弹窗、ExtraKeysBar、设置/容器面板、启动错误屏（`TerminalScreen.kt:60-65, 306`）。 |
| `ui/SessionDrawer.kt` | 会话抽屉：74% 宽（max 284dp）、18dp 右圆角、动态标题、底部「设置 + 新建」；列表项展示自定义名/OSC 标题/cwd/前台进程/程序状态（`SessionDrawer.kt:55-105`）。 |
| `ui/SettingsSheet.kt` | 锁定的 3 项设置：终端字号 stepper、切换系统键盘、重置 Ubuntu 容器（`SettingsSheet.kt:27-40`）。 |
| `ui/ContainerManageSheet.kt` | 三种容器重置（重建基础系统 / 恢复默认环境 / 清除全部数据）+ 备份创建/校验/恢复入口（`ContainerManageSheet.kt:47-52`）。 |
| `ui/SearchOverlayBar.kt` | 仅搜索激活时显示的增量搜索条（`SearchOverlayBar.kt:27-31`）。 |
| `ui/SelectionPopup.kt` | 浮动选择条：复制 / 粘贴 / 更多（全选、清屏、重置终端、搜索），拖动时自动隐藏（`SelectionPopup.kt:77-81`）。 |
| `ui/ExtraKeysBar.kt` | 固定 2×7=14 键扩展栏：ESC / / / - / HOME / ↑ / END / PGUP / ⇆(Tab) / CTRL / ALT / ← / ↓ / → / PGDN；方向键 320→55ms 连续重复（`ExtraKeysBar.kt:62-88`）。 |
| `ui/terminal/GhosttyTerminalView.kt` | 自定义 View 外壳：字体度量、WindowInsets 动画、80ms 防抖 resize、左边缘手势排除、输入连接、按键/触摸/绘制委托（`GhosttyTerminalView.kt:27-30, 132-323`）。 |
| `ui/terminal/TerminalCanvasRenderer.kt` | 纯 Canvas 渲染：黑底、宽字素、BoxDrawing、搜索高亮、行内 IME、水滴形选择手柄、拖拽放大镜（`TerminalCanvasRenderer.kt:16-20`）。 |
| `ui/terminal/TerminalGestureController.kt` | 手势仲裁：单指滚动、捏合缩放、左半屏实时抽屉拉出、鼠标追踪派发、水滴手柄拖拽、长按拖拽、边缘自动滚动（`TerminalGestureController.kt:20-23`）。 |
| `ui/terminal/TerminalSelectionController.kt` | 选择状态机：水滴手柄命中测试、双向独立拖拽与端点交叉、`SelectionAnchorRect` 计算（`TerminalSelectionController.kt:41-44`）。 |
| `ui/terminal/SelectionLoupeRenderer.kt` | 拖动时的硬件加速精度放大镜（1.52× 原生矢量分辨率）（`SelectionLoupeRenderer.kt:15-18`）。 |
| `ui/terminal/TerminalImeBridge.kt` | IME 桥：`InputConnection`、中文组合/提交（GHOSTTY_PASTE_SOURCE_TEXT）、兼容搜狗/Gboard 空组合缓冲删除、TUI 鼠标捕获下显式软键盘切换（`TerminalImeBridge.kt:14-17, 68-71`）。 |
| `ui/terminal/HardwareKeyboardController.kt` | USB/蓝牙键盘与 ExtraKeys 转 Ghostty 键动作，拦截 Ctrl+Shift+F、Shift+End 且避免重复派发（`HardwareKeyboardController.kt:8-11`）。 |
| `ui/terminal/BoxDrawingRenderer.kt` | 程序化像素渲染 U+2500..257F 制表符、U+2580..259F 块元素、U+2800..28FF 盲文，消除 1px 接缝与双宽偏移（`BoxDrawingRenderer.kt:9-13`）。 |

### 4.3 状态层

| 文件 | 职责与功能 |
| --- | --- |
| `state/TerminalAppState.kt` | 全局 UI 状态与总协调：启动/重连、会话 CRUD、选中/聚焦、粘滞 Ctrl/Alt、字号与网格尺寸、搜索、选择、复制粘贴、视口未读、备份/恢复、三种重置、toast、debug 视图/动作（`TerminalAppState.kt:41-361`）。 |
| `state/SessionLifecycleManager.kt` | 双进程会话状态机：8 态（`CREATING/RUNNING/DETACHED/ATTACHING/CLOSING/EXITED_CLEAN/EXITED_ABNORMAL/DISPOSED`），与 rootd 真相对账 `reconcile`、退出分类、初始恢复、创建/杀死、最后一个会话保护、前台信息刷新（`SessionLifecycleManager.kt:13-303`）。 |
| `state/SessionMetaStore.kt` | 会话元数据持久化（uuid / 自定义名 / 最后 cwd / 最后活动时间），`SharedPreferences` 实现 + 内存实现，支持裁剪（`SessionMetaStore.kt:9-107`）。 |
| `state/TerminalScrollbackManager.kt` | 视口跟踪（滚动偏离/未读行数）、内存压缩策略（软预算 16MiB / 硬上限 32MiB）、VT 快照原子持久化（CRC32、fsync、临时文件改名）、两种恢复策略 `SNAPSHOT_PLUS_DELTA` / `CLEAN_RING_REPLAY`（`TerminalScrollbackManager.kt:16-291`）。 |
| `state/TerminalSearchController.kt` | 增量搜索控制器：开/关、查询、大小写、上/下一个、去重与高亮发布、状态快照（`TerminalSearchController.kt:14-208`）。 |

### 4.4 服务层

| 文件 | 职责与功能 |
| --- | --- |
| `service/RootfsInstaller.kt` | 从 assets 解压 Ubuntu 26.04 LTS 完整 tar.gz 到 `filesDir/rootfs`；`su` 鉴权；分层持久化目录 `persist`（root/home/usr_local 播种）；执行 `bootstrap-marks.sh`；安装版本标记；三种重置；优雅停守护（`RootfsInstaller.kt:14-278`）。 |
| `service/RootDaemonManager.kt` | 控制面 v2 RPC 客户端（`rootd.sock`）：`PING/VERSION/HEALTH/LIST/NEW/ATTACH/RESIZE/FGINFO/KILL/KILL_ALL/SHUTDOWN/EXEC`；v1→v2 一次性优雅升级；terminfo 编译（`RootDaemonManager.kt:42-274`）。 |
| `service/TerminalForegroundService.kt` | 前台服务：WakeLock + WifiLock 按会话数持有、常驻通知（含停止动作）、OSC 9/777/7501 与 `marks-notify` 告警通知、托管 `app-bridge.sock`、DNS 重新绑定（`TerminalForegroundService.kt:22-213`）。 |
| `service/AndroidBridgeServer.kt` | Unix domain 服务端：`SO_PEERCRED` 仅允许 uid 0 与 App 自身、信号量并发上限 8、非幂等操作按 request_id 去重、短/长操作分级超时（30s/120s）（`AndroidBridgeServer.kt:23-162`）。 |
| `service/AndroidBridgeProtocol.kt` | MKB2 v2 帧编解码：16 字节大端头（magic/version/flags/json_len/bin_len）、JSON 元数据 + 二进制负载、大小上限（JSON 256KiB / 文本 4MiB / 二进制 16MiB）、LRU+TTL 幂等缓存（`AndroidBridgeProtocol.kt:50-159`）。 |
| `service/AndroidBridgeRouter.kt` | 操作分发：`ping / clip_get / clip_set / open / share / media_scan / notify / file_pick / file_copy / file_info / device_info / net_diag / vibrate / proxy / backup / doctor`，拒绝项写审计（`AndroidBridgeRouter.kt:17-55`）。 |
| `service/BridgeFileHandlers.kt` | 文件/系统桥：`marks-open/share/media-scan/notify/file-pick/copy/info`；`ACTION_SEND` 文本入剪贴板、文件落共享目录并回传容器路径；路径白名单与原子写（`BridgeFileHandlers.kt:34-341`）。 |
| `service/BridgeClipboardAndInfo.kt` | 剪贴板文本与 MIME（含图片 PNG 暂存/LRU 淘汰）、设备信息、网络诊断、震动开关与执行（`BridgeClipboardAndInfo.kt:67-249`）。 |
| `service/ProxyEnvironmentManager.kt` | 三级代理 `TEMPORARY > SESSION > PERSISTENT`、CLI 解析、凭据脱敏、`proxy.env` 原子写（0600）、shell exports 输出（`ProxyEnvironmentManager.kt:11-191`）。 |
| `service/NetworkDnsSync.kt` | 监听 Android 默认网络变化，原子同步 DNS 到 `run/net/resolv.conf`（含 fallback 8.8.8.8 / 223.5.5.5，0644）（`NetworkDnsSync.kt:13-99`）。 |
| `service/ContainerBackupManager.kt` | 备份/恢复：磁盘预算预检、SHA-256 独立校验、暂存解包、原子目录交换、失败自动回滚；`CONFIG_ONLY` 覆盖还原（`ContainerBackupManager.kt:41-291`）。 |
| `service/RootSecurityManager.kt` | 路径规范化校验（防 `..` 与符号链接逃逸）、破坏性宿主命令检测（受保护分区 + 危险动词）、密钥/Bearer/代理凭据脱敏、512KiB 轮转审计日志（`RootSecurityManager.kt:8-86`）。 |
| `service/ResourceMonitor.kt` | 资源采样与上限：最多 16 会话、VT 内存 128MiB 告警、磁盘 256MiB 告警、bridge 并发饱和告警、WakeLock 策略（`ResourceMonitor.kt:21-70`）。 |
| `service/TerminalHealthMonitor.kt` | 健康探针与 `marks-doctor` 报告：rootd/rootfs/命名空间/bridge/resolv/僵尸进程/资源/审计，状态 `HEALTHY/DEGRADED/RECOVERING/FAILED`；指数退避 1→2→4→8s，3 次失败置 FAILED（`TerminalHealthMonitor.kt:6-140`）。 |
| `service/DebugSelfTestRunner.kt` 等 | 仅 DEBUG 生效的真机自检：`stage3_*`、`stage4_*`、`stage5_drill`、`stage6_*`，通过 intent 触发，写入 PASS/FAIL 日志（`DebugSelfTestRunner.kt:29-44`、`Stage4SelfTestRunner.kt:10-20`、`Stage5SelfTestRunner.kt:9-15`）。 |

### 4.5 VT / JNI 层

| 文件 | 职责与功能 |
| --- | --- |
| `vt/GhosttyNative.kt` | JNI 声明与常量：会话创建/销毁、FD 附加、字节喂入/写出、resize、快照打包/编码/恢复/压缩、内存用量、键鼠编码、粘贴、滚动、选择、搜索、Unix 服务 socket 绑定；`GhosttyListener` 回调接口（`GhosttyNative.kt:8-227`）。 |
| `vt/GhosttySession.kt` | 高层会话封装：持 native handle 与 PTY FD，`ATTACH [fromSeq]` 头行解析与 FD 传递，回调转 Kotlin lambda，快照/输入/选择/搜索 API（`GhosttySession.kt:16-257`）。 |
| `vt/GhosttyModels.kt` | `SyncOutputWatchdog` 渲染节流、`TerminalSnapshot`（ByteBuffer 行列/ cell 解析）、`AttachHeader`（含 `historyTruncated`）、`VtMemoryUsage`、`GhosttyKeyMapper`（Android 键码→Ghostty）（`GhosttyModels.kt:11-161`）。 |

### 4.6 原生 C 层

| 目标 | 文件 | 职责与功能 |
| --- | --- | --- |
| `marks_rootd` | `cpp/rootd/rootd_main.c` | 守护进程主循环 + 控制命令：`PING/VERSION/HEALTH/LIST/NEW/ATTACH/RESIZE/FGINFO/KILL/KILL_ALL/SHUTDOWN/EXEC`；单实例检测、守护化（`rootd_main.c:45-178`）。 |
| | `cpp/rootd/rootd_mount.c` | 命名空间与挂载：bind `/system`、`/vendor`、`/sdcard` 等，按 uid 补 Android 权限组，持久化目录播种与绑定，resolv.conf 链接，复用已有 namespace holder（`rootd_mount.c:23-341`）。 |
| | `cpp/rootd/rootd_session.c` | 会话槽位管理：UUID 生成、按 env 标记收集进程树并杀死、spawn/resize/fginfo/kill/kill_all、worker 状态对账与孤儿领养（`rootd_session.c:23-376`）。 |
| | `cpp/rootd/rootd_pty_worker.c` | 每会话 PTY worker：2MiB 环形缓冲与尾部重放、终端模式跟踪、meta JSON、前台进程信息、处理控制连接（`rootd_pty_worker.c:48-218`）。 |
| | `cpp/rootd/rootd_hostexec.c` | 宿主命令执行后端：受保护分区/破坏性命令拦截、PTY 与 pipe 两种模式、退出状态回传（`rootd_hostexec.c:25-287`）。 |
| | `cpp/rootd/rootd_tar.c` | 自带 tar 解压器（PAX 记录、路径净化、权限保留），用于 rootfs 安装（`rootd_tar.c:16-115`）。 |
| | `cpp/rootd/rootd_util.c` | 目录创建、Android 组、干净环境、FD 传递、Unix listener/connect、peer 凭证校验、审计写（`rootd_util.c:21-172`）。 |
| `marks_asu` | `cpp/asu_client.c` | 容器→Android 宿主 root 桥 CLI（安装为 `/usr/local/bin/asu`）：v2 exec 帧、SIGWINCH/信号转发、TTY 恢复（`asu_client.c:28-117`）。 |
| `marks_bridge` | `cpp/marks_bridge_cli.c` | 零依赖 App Bridge CLI（安装为 `/usr/local/bin/marks-bridge`）：MKB2 帧构造、程序名→操作映射、本地私有路径拦截（`marks_bridge_cli.c:25-148`）。 |
| `marks_vt` | `cpp/vt/marks_vt_session.c` | VT 会话 JNI 实现：reader 线程、回调方法缓存、渲染节流、FD 附加、socket server 绑定（`marks_vt_session.c:14-387`）。 |
| | `cpp/vt/marks_vt_callbacks.c` | ghostty-vt 回调适配：写 PTY、标题、OSC 7 cwd、Bell、桌面通知、程序状态、剪贴板读写（`marks_vt_callbacks.c:7-284`）。 |
| | `cpp/vt/marks_vt_snapshot.c` | 快照打包/编码/恢复、滚动压缩、内存用量 JNI（`marks_vt_snapshot.c:8-256`）。 |
| | `cpp/vt/marks_vt_input.c` | 键鼠编码、粘贴（含 MIME）、选择 JNI（`marks_vt_input.c:12-319`）。 |
| | `cpp/vt/marks_vt_search.c` | 增量搜索与高亮 JNI（`marks_vt_search.c:7-216`）。 |
| — | `cpp/marks_proto.h` | 协议 v2 定义：帧类型 1..10、`marks_bridge_hdr_t`（MKB2）、可靠性读写辅助（`marks_proto.h:11-104`）。 |

### 4.7 构建与资产

- `settings.gradle.kts` / `build.gradle.kts`：仓库与插件配置。
- `app/src/main/assets/bootstrap-marks.sh`：幂等 provisioning——时区 `Asia/Taipei`、hostname/hosts、resolv.conf 软链、Android 权限组、APT/Git/tmux/兼容 profile（OSC 7、PATH、代理加载）、安装 `asu`/`marks-bridge` 及 25+ 别名命令、`bwrap`/`uv`/`sudo`/`apk-install`/`droid` 等包装器（`bootstrap-marks.sh:1-308`）。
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

头：`magic=0x4D4B4232`、`version=2`、`flags`、`json_len`、`bin_len`（16 字节大端）。操作见 4.4 `AndroidBridgeRouter`。非幂等操作集合：`clip_set, notify, open, share, vibrate, file_copy, backup`；按 `request_id` 做 5 分钟/512 条去重。

### 5.3 host-exec 帧协议（`host-exec.sock`）

帧类型：`EXEC_PIPE(1) / EXEC_PTY(2) / STDIN(3) / WINCH(4) / STDOUT(5) / STDERR(6) / EXIT(7) / EXEC_PIPE_V2(8) / EXEC_PTY_V2(9) / SIGNAL(10)`（`marks_proto.h:19-30`）。

### 5.4 JNI 接口

见 4.5 `GhosttyNative.kt`：`nativeCreate/Destroy/AttachSocketFd/FeedBytes/WriteBytes/Resize/UpdateAndPackSnapshot/EncodeSnapshot/RestoreSnapshot/CompressScrollback/GetMemoryUsage/EncodeKey/EncodeMouse/PasteText/PasteMime/ScrollViewport/SelectionGesture/GetSelectedText/ClearSelection/SelectWordAt/MoveSelectionHandle/SelectAll/IsRenderHeld/Search*/BindUnixServerSocket`。

---

## 6. 容器内可用命令（bootstrap 安装）

- 原生 CLI：`asu`（宿主命令桥）、`marks-bridge`（App 桥）。
- 别名：`marks-clip` / `pbcopy` / `pbpaste` / `xclip` / `xsel` / `wl-copy` / `wl-paste` / `termux-clipboard-*` / `marks-open` / `xdg-open` / `marks-share` / `marks-media-scan` / `marks-notify` / `notify-send` / `marks-file-pick|copy|info` / `marks-device-info` / `marks-net-diag` / `marks-vibrate` / `marks-proxy` / `marks-backup` / `marks-doctor`（`bootstrap-marks.sh:210-218`）。
- 便捷脚本：`bwrap`（无 userns 时过滤参数）、`uv`（sdcard 项目环境隔离）、`sudo`、`apk-install`、`app-crash`、`ui-dump`、`top-activity`、`droid`（`bootstrap-marks.sh:150-293`）。
- Android 系统命令包装：`am pm cmd input screencap screenrecord settings dumpsys wm logcat getprop setprop service appops ime monkey uiautomator`（`bootstrap-marks.sh:291-293`）。

---

## 7. 安全机制清单

| 机制 | 实现 |
| --- | --- |
| 不模拟 chroot/proot | 使用真实 Linux namespace + mount bind（`rootd_mount.c`） |
| Peer 校验 | rootd 校验 App/容器 peer uid（`rootd_util.c:131-138`）；bridge 仅允许 uid 0 与自身（`AndroidBridgeServer.kt:89-93`） |
| 受保护分区 | `/system /vendor /product /odm /apex /system_ext /data/... /dev/block /proc /sys` 等拦截（`RootSecurityManager.kt:13-16`、`rootd_hostexec.c:25-43`） |
| 破坏性命令检测 | `rm/mv/chmod/chown/truncate/shred/dd of=/dev/*/mkfs/remount rw`（同上） |
| 路径校验 | 禁 `..`、canonical 路径必须落在允许根目录（`RootSecurityManager.kt:29-39`） |
| 凭据脱敏 | PEM 私钥、Bearer、代理 URL 凭据、`*_API_KEY/TOKEN/PASSWORD` 赋值（`RootSecurityManager.kt:20-27, 59-65`） |
| 审计 | 拒绝事件、宿主执行事件写日志，512KiB 自动轮转（`RootSecurityManager.kt:67-79`） |
| 备份安全 | SHA-256 校验、原子交换、失败完整回滚（`ContainerBackupManager.kt:156-218`） |
| 权限最小化 | 代理配置 0600、resolv.conf 0644、FileProvider 临时授权、SAF 代替广域文件权限 |

---

## 8. 测试与自检

- **单元测试**（`app/src/test`）：JUNIT4 + Robolectric，覆盖协议解析（`RootDaemonProtocolTest`、`AndroidBridgeProtocolTest`、`GhosttyProtocolTest`）、会话生命周期、滚动恢复、搜索、选择、硬件键盘、UI 锁定规范、备份、健康/资源、网络代理等。
- **真机自检**（仅 DEBUG，intent `debug_action` 触发）：Stage 3 重附着演练、Stage 4 桥接/宿主执行/PNG 回退与守护重连、Stage 5 备份+篡改拒绝+原子回滚+持久化重置、Stage 6 兼容检查；结果以 `STAGE*_DRILL=PASS/FAIL` 写入日志。

---

## 9. 关键限制与常量

| 项 | 值 |
| --- | --- |
| 最大会话数 | 16（`ResourceMonitor.MAX_SESSIONS`） |
| PTY 环形缓冲 / 会话 | 2 MiB（`PTY_RING_BYTES_PER_SESSION`） |
| VT 软预算 / 硬上限 | 16 MiB / 32 MiB（`TerminalScrollbackManager`） |
| VT 快照上限 / 头 | 16 MiB / 44 字节（magic `0x4D535631` v2） |
| Bridge JSON / 文本 / 二进制上限 | 256 KiB / 4 MiB / 16 MiB |
| Bridge 并发 / 去重 | 8 / 512 条、TTL 5 分钟 |
| 字体大小范围 | 10–20 sp（`TerminalAppState.kt:258`） |
| 搜索/超时 | rootd RPC 1–15s；bridge 短 30s / 长 120s |

---

*本清单由源码实测梳理，未参考规划文档；如代码更新，请按「文件:行号」复核对应条目。*
