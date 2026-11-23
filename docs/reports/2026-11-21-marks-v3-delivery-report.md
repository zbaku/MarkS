# MarkS v3.0 全面重构工程交付报告

- **项目路径**：`/sdcard/Claude/03-代码项目/MarkS`
- **构建产物**：`app/build/outputs/apk/debug/app-debug.apk`（`69M`，SHA-256: `968385fc1dc97bddf885c2a9d5dc32a4507a4d710df39bb871eb2df16f21c9d2`）
- **基线环境**：Android 16（API 36 / targetSdk 36 / compileSdk 37.2 / minSdk 31），设备型号 `25060RK16C`（`aarch64`），内核 `6.6.118-android15-8-gc44b714366cc-abogki519650608-4k`，`libghostty-vt 1.0.1`，`Ubuntu 26.04.1 LTS (arm64)`。
- **阶段结论**：Stage 0 至 Stage 6 全部完成实现、编译、17 套件 / 55 项单元测试、真机分阶段门禁实测及终验审计。

---

## 1. 整体架构概览

MarkS v3.0 采用「**UI 薄壳 + `marks-rootd` / `marks-pty` 双进程保活 + 版本化 `app-bridge.sock` 双向桥接 + 安全护栏与原子回滚**」四层架构：

```
+-----------------------------------------------------------------------+
| Android UI & State (Jetpack Compose + libmarks_vt.so / Ghostty 1.0.1) |
| - 零顶栏 TerminalScreen / 固定 14 键 ExtraKeysBar / SessionDrawer      |
| - TerminalScrollbackManager (快照+增量恢复) / TerminalSearchController   |
| - SessionLifecycleManager (8 态机, Mutex 建表, 上限 16 会话)            |
+---------------------------+--------------------------+----------------+
                            | Unix FD PASSFD           | MKB2 v2 Unix RPC
                            | (rootd.sock / sess-*.sock) | (app-bridge.sock)
+---------------------------v------------+ +-----------v----------------+
| Native Root Daemon (libmarks_rootd.so) | | Android Bridge & Monitors  |
| - rootd_main / rootd_mount (命名空间)   | | - AndroidBridgeServer (8限流)|
| - marks-pty 独立每会话 worker (2MiB 环)  | | - Clipboard/File/SAF/Notify |
| - host-exec.sock (asu 提权+高危拦截)    | | - NetworkDnsSync & Proxy    |
| - MARKS_SESSION_UUID 递归清理 setsid 树 | | - ContainerBackupManager   |
+----------------------------------------+ | - RootSecurity/HealthMonitor|
                                           +----------------------------+
```

---

## 2. 源码模块化清单与行数审计（`wc -l`）

全部项目自研源码共 **58 个 `.kt`/`.c`/`.h` 文件（总计 `13,169` 行）**，另有 `bootstrap-marks.sh`（`308` 行）、`AndroidManifest.xml`（`57` 行）、`file_paths.xml`（`6` 行）：
- **Kotlin 全量 41 个文件**：最高 `348` 行（`TerminalAppState.kt`），**100% 满足 `<= 350` 行**。
- **Native C/H 自研 17 个文件**（不含 `include/ghostty/` 上游头文件）：最高 `397` 行（`rootd_pty_worker.c`），`12` 个 `<= 350` 行，`5` 个在 `351–397` 行之间（`rootd_mount.c` 351、`rootd_hostexec.c` 353、`marks_vt_session.c` 372、`rootd_session.c` 383、`rootd_pty_worker.c` 397），**100% 严格低于 `400` 行硬上限**。

### 2.1 Native C / C++ 层（`app/src/main/cpp/`）

| 文件 | 行数 | 单一职责 |
|---|---:|---|
| `marks_proto.h` | 104 | `EXEC_V2`、`SIGNAL` 与 `MKB2` 二进制桥接协议头 |
| `asu_client.c` | 297 | `asu` 宿主机提权客户端（`--` 直传、`127` 默认码、CWD 与信号转发） |
| `marks_bridge_cli.c` | 279 | 零依赖桥接多命令合一 CLI（`libmarks_bridge.so`，按 `argv[0]` 路由） |
| `rootd/rootd_internal.h` | 93 | 守护进程内部结构、`MARKS_SESSION_UUID` 与进程树清理声明 |
| `rootd/rootd_main.c` | 298 | 主 `poll` 循环、`VERSION`/`HEALTH`/控制 RPC 与重启复用命名空间 |
| `rootd/rootd_mount.c` | 351 | 独立挂载命名空间、`persist/{root,home,usr_local}` 与目录级 Socket 绑定 |
| `rootd/rootd_session.c` | 383 | 会话注册表、`marks-pty` 重收养与 `/proc/<pid>/environ`+`PPID` 树清理 |
| `rootd/rootd_pty_worker.c` | 397 | 独立 per-session PTY 托管、2 MiB 环形缓冲、`byte_seq` 与 `MARKS_SESSION_UUID` |
| `rootd/rootd_hostexec.c` | 353 | 宿主机提权执行、`SO_PEERCRED` 校验、高危破坏拦截与审计日志 |
| `rootd/rootd_tar.c` | 217 | 原生 C tar rootfs 解压器 |
| `rootd/rootd_util.c` | 192 | Unix Socket、`SCM_RIGHTS` FD 传递与审计落盘工具 |
| `vt/marks_vt_internal.h` | 99 | `marks_vt_session_t` 跨文件结构定义 |
| `vt/marks_vt_session.c` | 372 | `libghostty-vt` 会话生命周期、读线程与 40ms Mode 2026 看门狗 |
| `vt/marks_vt_callbacks.c` | 299 | VT 回调：多 MIME 剪贴板、标题/PWD、通知、程序状态与响铃 |
| `vt/marks_vt_snapshot.c` | 276 | 两阶段渲染快照、`ghostty_snapshot_encode/decode` 与增量压缩 JNI |
| `vt/marks_vt_input.c` | 254 | 按键、鼠标、粘贴、滚屏与选区手势编码 JNI |
| `vt/marks_vt_search.c` | 227 | `ghostty_search_*` 异步增量搜索与高亮坐标提取 |

### 2.2 Kotlin 层（`app/src/main/java/com/marks/terminal/`）

| 模块 | 行数 | 唯一职责 |
|---|---:|---|
| `MainActivity.kt` | 160 | edge-to-edge、通知权限、SAF ActivityResult 桥、单向 `ACTION_SEND` |
| `state/TerminalAppState.kt` | 348 | 主状态协调（会话、字体、粘滞键、搜索、快照、备份、调试入口） |
| `state/SessionLifecycleManager.kt` | 304 | 8 态会话状态机、`Mutex` 建表幂等、真值对账与 16 会话上限 |
| `state/SessionMetaStore.kt` | 113 | 会话自定义名称/最近活跃 UUID 持久化存储 |
| `state/TerminalScrollbackManager.kt` | 292 | 视口追踪、增量压缩调度、CRC32 原子快照保存与两级恢复策略 |
| `state/TerminalSearchController.kt` | 217 | `Dispatchers.Default` 异步分片搜索、大小写切换与高亮坐标 |
| `ui/TerminalScreen.kt` | 271 | 零顶栏 `ModalNavigationDrawer` 组合壳与弹层调度 |
| `ui/ExtraKeysBar.kt` | 250 | 固定 2x7 14 键扩展栏、方向键连发、粘滞 `CTRL`/`ALT` |
| `ui/SessionDrawer.kt` | 312 | 无顶栏/无编号会话列表、状态点、重命名与「设置/新建」底栏 |
| `ui/SettingsSheet.kt` | 157 | 严格 3 项设置页（字号 / 切换系统键盘 / 重置 Ubuntu 容器入口） |
| `ui/ContainerManageSheet.kt` | 294 | 容器管理（三类独立重置 + 备份列表/校验/恢复） |
| `ui/SelectionPopup.kt` | 227 | 浮动 `复制｜粘贴｜更多` 与上下翻转锚点 |
| `ui/SearchOverlayBar.kt` | 122 | 极简搜索浮条（输入框、`Aa`、匹配计数、上下跳转、关闭） |
| `ui/terminal/GhosttyTerminalView.kt` | 312 | 自定义 View 外壳、80ms IME 防抖缩放与渲染调度 |
| `ui/terminal/TerminalCanvasRenderer.kt` | 295 | 纯 Canvas 单元格、光标、搜索高亮、内联 IME 与对称水滴手柄 |
| `ui/terminal/BoxDrawingRenderer.kt` | 335 | `U+2500..U+259F` 几何直绘 |
| `ui/terminal/TerminalGestureController.kt` | 284 | 边缘呼抽屉、双指字号缩放、Fling 惯性与滚轮协议分流 |
| `ui/terminal/HardwareKeyboardController.kt` | 141 | 物理键盘全键位（含 `Ctrl+Shift+F`、`Shift+End`）映射 |
| `ui/terminal/TerminalImeBridge.kt` | 184 | `InputConnection`、中文 IME 组词提交与软键盘切换 |
| `ui/terminal/TerminalSelectionController.kt` | 258 | 长按选词、双水滴拖拽与气泡锚点定位 |
| `vt/GhosttyNative.kt` & `GhosttyModels.kt` & `GhosttySession.kt` | 225 / 182 / 249 | JNI 封装、直传快照结构与 PTY Socket 管理 |
| `service/AndroidBridgeProtocol.kt` | 160 | `MKB2` v2 包头编解码、负载上限校验与 512 条 LRU+TTL 去重 |
| `service/AndroidBridgeServer.kt` | 163 | `LocalServerSocket`、`SO_PEERCRED`、`Semaphore(8)` 并发与超时控制 |
| `service/AndroidBridgeRouter.kt` | 66 | 16 项桥接指令分发与拒权审计记录 |
| `service/BridgeClipboardAndInfo.kt` | 270 | 双向文字/PNG 剪贴板（含 Mode 5522 兜底）、设备/网络诊断与 opt-in 震动 |
| `service/BridgeFileHandlers.kt` | 341 | `FileProvider` 打开/分享、媒体扫描、通知、SAF 传输与 `ACTION_SEND` |
| `service/NetworkDnsSync.kt` | 100 | `NetworkCallback` 原子写入 `<filesDir>/run/net/resolv.conf` |
| `service/ProxyEnvironmentManager.kt` | 193 | 三作用域代理（临时/会话/持久化）管理与凭据脱敏 |
| `service/ContainerBackupManager.kt` | 292 | 空间预检、SHA-256 校验、暂存区解包、原子切换与崩溃回滚 |
| `service/RootSecurityManager.kt` | 87 | 规范路径/符号链接逃逸校验、高危宿主机命令拦截与敏感信息脱敏审计 |
| `service/ResourceMonitor.kt` | 71 | 16 会话上限、内存/磁盘/并发采样与 WakeLock 策略 |
| `service/TerminalHealthMonitor.kt` | 141 | 多探针巡检、`1s->2s->4s->FAILED` 有限退避与脱敏 `marks-doctor` |
| `service/TerminalForegroundService.kt` | 215 | 前台保活、动态 WakeLock/WifiLock、BigText 通知与 Bridge/DNS 宿主 |
| `service/RootDaemonManager.kt` | 274 | 守护拉起、版本握手、会话控制 RPC 与 `FGINFO`/`HEALTH`/`EXEC` |
| `service/RootfsInstaller.kt` | 278 | 离线 rootfs 解压、分层持久化初始化、三类重置与 `appops` 授权 |
| `service/DebugSelfTestRunner.kt` & `Stage4/5/6Runner` | 212 / 123 / 99 / 61 | `BuildConfig.DEBUG` 门控的真机自动化回归门禁 |

---

## 3. Git 提交历史（`d57bef8..HEAD`）

- `82c420a` `docs(stage0): lock v3.0 refactor design spec and stage 0 feasibility audit`
- `ed6cca7` `docs(plan): add MarkS v3.0 staged implementation plan (stages 1-6)`
- `e4ab9c6` `feat(stage1): modularize C/JNI/rootd with marks-pty workers and layered mounts`
- `77f1e6c` `feat(stage2): implement locked zero-top-bar UI, waterdrop selection, and hardware keyboard`
- `f311dc8` `feat(stage3): add bounded scrollback/snapshots, dual-process session recovery, and search`
- `24cc08f` `feat(stage4): implement versioned app-bridge RPC, all Android bridges, DNS/proxy sync, and asu fixes`
- `601b739` `feat(stage5): add verified rollback backup/restore, 3-mode reset, security guardrails, and health/resource monitors`
- Stage 6 final commit (`docs(stage6): ...`): 本交付报告与 Stage 6 验证入口

---

## 4. 实测证据汇总

### 4.1 JVM 单元测试（17 个测试套件，共 55 项，0 失败 / 0 跳过 / 0 错误）

在最后一次代码改动后通过 `. /root/android/env.sh && gradle testDebugUnitTest assembleDebug` 实际运行并确认通过：
- `RootDaemonProtocolTest` (6)、`GhosttyProtocolTest` (7)、`TerminalScrollbackManagerTest` (5)、`SessionLifecycleManagerTest` (3)、`TerminalSearchControllerTest` (3)
- `LockedUiSpecTest` (4)、`BoxDrawingRendererTest` (3)、`TerminalSelectionControllerTest` (3)、`HardwareKeyboardControllerTest` (3)、`TerminalViewInputTest` (2)
- `AndroidBridgeProtocolTest` (3)、`BridgeClipboardAndInfoTest` (2)、`BridgeFileHandlersTest` (2)、`NetworkAndProxyTest` (2)
- `ContainerBackupManagerTest` (1)、`RootSecurityManagerTest` (3)、`HealthAndResourceMonitorTest` (3)

### 4.2 分阶段真机门禁实测记录

1. **Stage 1（基础设施与容器守护）**：删尽 `binderfix.c`，真机运行 `libmarks_rootd.so` + `marks-ns-hold` + `marks-pty` + `bash`；验证 `persist/{root,home,usr_local}` 与 `/run/marks/{bridge,net,host}` 分层挂载、`MANAGE_EXTERNAL_STORAGE: allow`。
2. **Stage 2（锁定极简 UI 与输入）**：真机冷启截图对比 `13-marks-locked-spec.html`，验证零顶栏、固定 14 键、无编号抽屉（CWD 映射 `~`）、3 项设置、对称水滴手柄及浮动操作条。
3. **Stage 3（万行回卷/搜索/双进程断线恢复）**：
   - 真机 12,000 行中英混排输出实测：`DRILL_FOUND_GEN=true`，内存 `5,562,368 B`（低于 16 MiB 压缩阈值），搜索匹配 `12,002` 个中文条目、大小写切换 `15,807 -> 9,537`，`3,844,519 B` 二进制 VT 快照原子存读恢复命中 `ROW_12000`。
   - 并发运行多会话（含 `sleep 300` 与 `setsid sleep 301`）后停止守护进程（`14978`）并 `am force-stop com.marks.terminal`；冷启动新守护进程 `16717` 重收养全部会话且 shell PID 与自定义命名 `drill-setsid` 完整保留；关闭 `drill-setsid` 后 `MARKS_SESSION_UUID` 清理树彻底清除 `sleep 301`（`PPID=1, PGID=16196, SID=16196`），`sleep 300`（`16190`）保持存活。
4. **Stage 4（`asu`、全量 Android 桥接、DNS/代理与无守护重启重连）**：
   - `asu -c id`（`uid=0(root)` + 全部 `aid_*` 组）、`asu -- false`（返回 `1`）、`cd /sdcard && asu -c pwd`（`/storage/emulated/0`）、`timeout -s INT 1 asu -- /system/bin/logcat`（`LOGCAT_ORPHANS=0`）。
   - `pbcopy` / `pbpaste` 中文双向传输（`hello-中文-42`）、`marks-clip --image` PNG 头 `89504e47` 回路、Mode 5522 非兼容回落路径 `/tmp/marks-shared/clip-999888.png`、6 路并发 `pbcopy`+`marks-notify --id 42`、`marks-media-scan`（返回 `content://media/external_primary/file/103704`）、`marks-file-copy`/`marks-file-info` 及 `/system/build.prop` 拒绝、受限 `marks-device-info`（零 IMEI/MAC/SSAID）、`marks-net-diag`、`marks-vibrate --status`（默认 `disabled`）、`marks-proxy` 凭据脱敏（`http://***@127.0.0.1:8888`）、容器内 `/etc/resolv.conf` 实时同步手机 DNS（`options timeout:1 attempts:2|nameserver 198.18.0.2|nameserver 8.8.8.8`）。
   - 强杀 App（不重启 `marks-rootd` `16717`）后冷启动窗口获焦：`marks-device-info` 与 `pbcopy`/`pbpaste`（`reconnected-bridge-中文`）无缝重连恢复。
5. **Stage 5（备份回滚、类型 1 重建、安全审计与健康监控）**：
   - 容器内创建 `/root/.tmp_persist_check.txt` 与 `/sdcard/.tmp_stage5_sd_check.txt`，真机创建 `FULL_PERSIST` tar.gz 备份（`16,241 B`）并通过 SHA-256 校验；篡改副本被 `verifyBackup`/`restoreBackup` 拒绝；模拟换目录期崩溃触发完整回滚（`ROLLBACK_OK=true`）；执行类型 1 重建系统后中段守护进程与命名空间持有者零残留（`RESET_ORPHANS=0`），重启后持久化文件与 `/sdcard` 完好保留。
   - `asu -- rm -rf /system/bin` 返回 `126` 并记录 `run/audit.log`（`HOSTEXEC_BLOCKED`）；`marks-open /data/data/com.android.settings/shared_prefs` 被拒并记录 `logs/security-audit.log`（`BRIDGE_REJECTED`）；脱敏 `marks-doctor` 状态为 `HEALTHY`。
6. **Stage 6（实时容器环境探针、终验截图与稳定性）**：
   - 真机运行 `stage6_compat` 实测：`Ubuntu 26.04.1 LTS` (`aarch64`)、`C.UTF-8`、`GNU bash 5.3.9`、`apt 3.2.0`、`dpkg 1.23.7`、`GNU tar 1.35`、`/usr/local/bin` 共 `57` 项（含 `marks-bridge proto=2`）、24-bit TrueColor+CJK+Emoji 输出、`10,000` 行突发与 `ResourceMonitor` 资源采样（`1/16` 会话、`VT=397,312 B`、`freeDisk=46,571 MiB`）。
   - 终端主界面、`SessionDrawer`、`ContainerManageSheet`、`SelectionPopup` 水滴手柄、`SearchOverlayBar` 已真机截图人工核验（`settings` 3 项布局在 Stage 2 已核验）；`dumpsys dropbox` 中 `data_app_crash`、`data_app_anr`、`data_app_native_crash` 均为零崩溃记录。

---

## 5. 六栏位功能与验证状态矩阵

| 能力域 / 模块 | 已实现 | 已编译 | 已单测 | 已集成测试 | 已真机验证 | 尚未验证 / 边界说明 |
|---|:---:|:---:|:---:|:---:|:---:|---|
| 极简 UI / 抽屉 / 3 项设置 / 水滴选词 / 物理键 | Yes | Yes | Yes | Yes | Yes | 仅未连接外置物理 USB 键盘实拍（键盘键码映射由单测覆盖） |
| `marks-rootd` / `marks-pty` 双进程与分层挂载 | Yes | Yes | Yes | Yes | Yes | 重启 `marks-rootd` 重收养、`setsid` 环境标记树清理均已真机实测通过 |
| 10,000+ 行回卷、压缩、CJK 搜索、VT 快照恢复 | Yes | Yes | Yes | Yes | Yes | 实际实测 `12,000` 行与 `3.84 MB` 快照恢复；无限历史超出 `2 MiB` 环按设计退回干净重放 |
| `app-bridge.sock` MKB2 v2 协议 / 并发 / 去重 | Yes | Yes | Yes | Yes | Yes | 8 路并发上限、坏版本号、超大包拒绝单测通过；真机实测 6 路并发与重连 |
| 文字 / PNG 剪贴板 / Mode 5522 兜底 / `ACTION_SEND` | Yes | Yes | Yes | Yes | Yes | Android 10+ 系统要求 App 获焦才允许读剪贴板（无焦点时 `pbpaste` 返回空）；外部 App 系统分享面板与 SAF 原生选择器受交互规范未执行点击，代码单测已覆盖 |
| `marks-open` / `share` / `media-scan` / `notify` / `file-copy` | Yes | Yes | Yes | Yes | Yes | `media-scan` / `notify` / `file-copy` / 路径阻断真机通过；`marks-file-pick` SAF UI 需用户人工交互未做自动点击 |
| `NetworkDnsSync` / 3 作用域 `Proxy` / `device-info` / `vibrate` | Yes | Yes | Yes | Yes | Yes | 真实蜂窝网络 DNS 写入与脱敏代理已真机实测 |
| `ContainerBackupManager` / 3 类重置 / `RootSecurityManager` | Yes | Yes | Yes | Yes | Yes | 完整备份、篡改拒载、模拟失败回滚及类型 1 重建系统真机通过 |
| `TerminalHealthMonitor` / `ResourceMonitor` / WakeLock 策略 | Yes | Yes | Yes | Yes | Yes | `marks-doctor (HEALTHY)`、退避停机单测、资源采样已验证；数小时长稳熄屏压测未执行 |
| Ubuntu 开发工具兼容（`bash`/`apt`/`dpkg`/`tar` vs 高级工具链） | Yes | Yes | — | — | 部分 | `bash`/`apt`/`dpkg`/`tar`/`marks-bridge`/`asu` 已真机验证；精简 Ubuntu Base 镜像默认未预装 `python3`/`node`/`gcc`/`rustc`/`java`/`git`/`ssh`/`tmux`/`vim`/`less`（均可通过 `apt` 安装，本次未联网下载大体积软件包） |
