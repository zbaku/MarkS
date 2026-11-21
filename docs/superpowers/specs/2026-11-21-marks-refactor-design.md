# MarkS 终端全量重构设计规格书（v3.0 定稿）

> 日期：2026-11-21
> 状态：已通过阶段 0 技术可行性审查并获用户最终批准
> 重构基线：`d57bef8`
> 核心底座：`libghostty-vt 1.0.1` + `Ubuntu 26.04.1 LTS` + `marks-rootd` / `marks-pty`
> 关联文档：[已核实事实.md](../../已核实事实.md) · [阶段 0 技术可行性审查报告](2026-11-21-stage0-feasibility-audit.md) · [锁定界面原型](../../../.superpowers/brainstorm/3336-1795251713/content/13-marks-locked-spec.html)

---

## 1. 产品定位与总体目标

MarkS 是一套运行在 Android Root 环境中的**独立 Ubuntu Linux 原生开发终端**（并非轻量 SSH/Shell 壳），服务于：完整 Linux Shell、AI 命令行工具与交互式 TUI、Python/Node.js/C++/Rust/Java 开发构建、Git/SSH/tmux、Root 双向 Android 交互、多会话后台保活恢复与数据持久化。

### 四大产品支柱
- **A. 专业终端**：Ghostty VT 1.0.1 引擎、完整 ANSI/VT 序列、有界滚屏历史 + 二进制快照恢复、终端搜索、虚拟/物理键盘全键位、TUI/鼠标/中文 IME 兼容。
- **B. 完整 Linux 开发环境**：Ubuntu 26.04.1 LTS、APT/dpkg、Python/uv/pip、Node.js/npm/pnpm、GCC/Clang/CMake/Make、Rust/Cargo、Java/Gradle、Git/SSH/tmux 兼容能力（不预装重型工具，但保证基础环境可正常安装运行）。
- **C. Android 系统桥接**：真双向文字与图片剪贴板、文件打开/系统分享/SAF 文件选择传输、媒体库刷新、CLI 系统通知、动态 DNS、网络代理同步、受限设备信息、网络诊断、可关闭 CLI 震动、`asu` 宿主机 Root 桥接。
- **D. 稳定性与安全**：双进程托管会话生命周期（跨 App 回收与守护重启恢复）、分层持久化与带校验回滚的备份恢复、Root 权限与 Socket 身份安全边界、健康检查与资源监控。

---

## 2. 继承原则与锁定 UI 边界（用户终审 7 条修订已固化）

### 2.1 全栈模块化重构原则（方案 A）
- 从干净基线 `d57bef8` 重新构建（原有 7 个未提交改动先归档至 `99-备份/`）。
- **硬性代码规模规则**：所有 Kotlin 与 C 业务源文件目标 **≤ 350 行**，绝对上限 **400 行**；单一职责、接口清晰，严禁为凑行数制造循环依赖碎片。
- 彻底清除死代码：`binderfix.c` / `libbinderfix.so`、`edit` / 未修改默认 `nanorc`/`.vimrc`、`TopWorkbenchBar`、`QuickWorkbenchDialog`、硬编码 AI 工具启动项、闲置 Manifest 权限与多余容器环境变量。

### 2.2 锁定极简界面规范（严格对照 `13-marks-locked-spec.html`）
1. **主界面**：纯黑 `#000000` 零顶栏终端，仅 `statusBarsPadding()` 避让状态栏，**绝不增加任何主界面常驻按钮**。支持双指缩放字号（`10.0sp`～`20.0sp`）与 `WindowInsetsAnimationCompat` 80ms 防抖原子 resize。
2. **底部固定两行 14 键（`ExtraKeysBar`）**：无翻页、无圆点。行 1：`ESC / - HOME ↑ END PGUP`；行 2：`⇆ CTRL ALT ← ↓ → PGDN`。方向键支持长按连发，矢量图标绘制。
3. **左侧无顶栏动态标题抽屉（`SessionDrawer`）**：顶部清空无品牌/无版本号/无「会话」字样；无 `1-2-3` 编号；动态标题优先级 `自定义重命名 > 显式 OSC 0/2 > 精简工作目录 — 前台进程`（`bootstrap-marks.sh` 去掉 Ubuntu 默认 `root@ubuntu:` `OSC 0` 并改为 `OSC 7`，守护提供 `TIOCGPGRP` + `/proc` 实时查询）；底栏固定 **`设置`** 与 **`新建`** 双按钮。
4. **设置首页严格 3 项（`SettingsSheet`，绝不增加第四项）**：
   - ① **终端字号**（`−` / 值 / `+`，与双指缩放同步持久化）；
   - ② **切换系统键盘**（强切 IME，解决 TUI 鼠标捕获时的输入法唤起）；
   - ③ **重置 Ubuntu 容器** → 点击后进入**二级容器管理界面（`ContainerManageSheet`）**，提供明确区分的 **三种重置操作**（重建 Ubuntu 基础根文件系统 / 恢复默认环境 / 清除用户数据）以及 **可视化备份与恢复入口**（备份列表、创建备份、校验并恢复）。
5. **选择复制与无侵入交互入口**：
   - 对称小水滴手柄（`12×14dp`，`#5BA8FF` + `1.3dp` 黑边，`36dp` 热区）+ 跟随选区上下自动翻转的 **`复制`｜`粘贴`｜`更多`** 悬浮条；
   - **`更多`** 子菜单含 `全选 / 清屏 / 重置终端 / 搜索`；**终端搜索**同时支持「更多」入口与物理键盘 **`Ctrl+Shift+F`**，激活时临时浮现极简搜索条，退出后完全消失；
   - **快速回到底部**：支持 `Shift+End` / 键盘输入自动回底，并仅在滚屏位置**不在底部**时于右下角临时浮现一颗极简半透明 `↓` 回底圆钮，回到底部立即自动隐藏；
   - **震动反馈默认关闭**：所有震动（含终端 `BEL` 铃声与 `marks-vibrate` CLI）默认关闭，通过 CLI 开关及持久化配置控制。

---

## 3. 核心架构与 P0 系统设计（含阶段 0 真机核验定论）

### 3.1 终端历史滚屏系统（`TerminalScrollbackManager`，VT 历史与 PTY 缓冲分离）
- **VT 历史层**：基于 `libghostty-vt 1.0.1` 配置有界容量（`32 MiB` / `20,000 行`，按目标机实测调优），空闲时调度 `ghostty_terminal_compress(..., INCREMENTAL)` 压缩老页，通过 `GHOSTTY_TERMINAL_DATA_MEMORY_USAGE` 监控物理内存并按 FIFO 淘汰。
- **滚屏交互**：支持触摸惯性滑动与 `onGenericMotionEvent` 鼠标滚轮；严格区分 Primary Screen（滚动本地 VT 历史）与 Alternate Screen / 鼠标协议程序（`vim`/`tmux`/`less` 转发滚轮或方向键）；视口滚离底部时自动锁定阅读位置不被新输出打断。
- **PTY 重连缓冲与 VT 快照分离**：会话托管进程维护有界 **2 MiB** 原始字节重连环形缓冲 + 单调 `byte_seq`；App 退后台/切会话时调用 `ghostty_snapshot_encode` 异步落盘压缩二进制 VT 快照及 `snap_byte_seq`。重连时若 `current_seq - snap_byte_seq <= 2 MiB`，先用 `ghostty_snapshot_decoder_decode`（启用 `COMPRESS_HISTORY`）完整恢复数千行历史再补播精确差量字节；超过 2 MiB 时明确回退并标注历史保留边界。

### 3.2 双进程会话生命周期管理（`SessionLifecycleManager` + `marks-pty`）
- **状态机**：`CREATED` / `STARTING` / `RUNNING` / `IDLE` / `DETACHED` / `EXITED` / `FAILED` / `CLOSING`。
- **双进程托管架构（用户已批准 A2）**：
  - `marks-rootd` 为控制面与挂载命名空间总管；每个会话由极简独立子进程（`libmarks_rootd.so --session-worker`，`setsid()` 独立会话、不设 `PDEATHSIG`）托管 PTY master FD、2 MiB 环形缓冲、控制套接字 `<filesDir>/run/sessions/sess-<uuid>.sock` 与元数据 JSON（uuid、pid、cwd、shell、退出码/信号）。
  - Activity 销毁、息屏或 App 被系统回收时，所有 `marks-pty` 会话持续运行；**`marks-rootd` 崩溃或升级重启时，存活的 `marks-pty` 不受影响**，新 `marks-rootd` 复用存活挂载命名空间并扫描 `sess-*.sock` 重新纳管全部真实存活会话（以真实 PTY/进程为准，绝不迷信 SharedPreferences 历史状态）。
  - 精确识别正常退出码与信号终止；关闭会话时递归遍历宿主机 `/proc` 子树彻底清理整个进程树（覆盖调用 `setsid()` 脱离原进程组的子进程）并 `waitpid` 回收；防止并发重连重复创建僵尸会话。

### 3.3 终端内容搜索（`TerminalSearchController`）
- 入口：选区「更多 → 搜索」及物理键盘 `Ctrl+Shift+F`，搜索时终端持续正常运行，退出后彻底清除高亮与覆盖层。
- 引擎：调用 `libghostty-vt` 原生增量 `ghostty_search_*`（`feed`/`tick`/`select_next`/`select_prev`/`VIEWPORT_MATCHES`）实现大历史无阻塞搜索与高亮定位；由于 `search.h` 原生仅做 ASCII 不敏感匹配，开启「大小写敏感」选项时由 `ghostty_formatter` 对候选匹配做精确字节复核，完整支持中英文、数字与精确大小写匹配。

### 3.4 完整物理键盘与输入统一层（`HardwareKeyboardController` + `TerminalImeBridge`）
- 支持 USB / 蓝牙键盘：`Ctrl`/`Alt`/`Shift` 修饰键、`F1~F12`、`Esc`/`Tab`、`Insert`/`Delete`、`Home`/`End`、`PageUp`/`PageDown`、方向键、`Ctrl+C`/`D`/`Z`、`Ctrl+Shift+F`、`Shift+End` 及 Kitty 键盘协议。
- 物理键盘、底部 14 键、中文 IME 统一走 `TerminalInputTranslator` → `ghostty_key_encoder` / `ghostty_terminal_paste(SOURCE_TEXT)`，杜绝重复发送或吞控制字符，且 TUI 鼠标捕获不阻止系统输入法唤起。

### 3.5 容器数据持久化布局与三类重置（`RootfsInstaller` + `ContainerBackupManager`）
- **四层目录策略**（实测 Ubuntu 26.04.1 镜像验证零覆盖冲突）：
  - `A. 基础根文件系统`：`<filesDir>/rootfs/`；
  - `B. 用户持久化数据`：`<filesDir>/persist/{root,home,usr_local}`（首次为空从刚解压的 `rootfs` 初始化种子，每次挂载 `MS_BIND` 到 `/root`、`/home`、`/usr/local`，持久化 SSH 密钥、Git、Python/Node/AI CLI 配置与用户工具）；
  - `C. 临时运行数据`：容器 `/run`、`tmpfs`、`/tmp`、`<filesDir>/run/`；
  - `D. Android 共享目录`：`/sdcard`、`<filesDir>/shared` → `/tmp/marks-shared`、`<filesDir>/run/net` → `/run/marks/net`。
- **备份与恢复（二级 UI 界面 + `marks-backup` CLI 双入口）**：
  - 支持完整持久化备份与独立配置备份、备份列表、导出至 Android 存储；
  - 强制包含 **磁盘空间预检**、**SHA-256 独立清单完整性校验**、**不中断运行中容器的安全快照策略**、以及 **恢复到临时暂存目录校验通过后再原子切换 + 失败自动回滚**。
- **三类重置清晰区分（二级容器管理界面提供独立流程与确认提示）**：
  1. **重建 Ubuntu 基础根文件系统**：仅优雅停机并重解 `rootfs/` + 重跑 `bootstrap-marks.sh`，**完整保护 `persist/` 与 `/sdcard`**；
  2. **恢复默认环境**：仅重置 MarkS 管理的默认配置与软链（保留用户项目与自定义数据）；
  3. **清除用户数据**：二次强确认（提示可先备份），重建 `rootfs/` 并清空 `persist/`（**永不触碰 `/sdcard`**）。

---

## 4. Root 权限安全、健康诊断与性能监控（P0）

### 4.1 Root 安全边界（`RootSecurityManager` + C 侧强校验）
- **Socket 物理隔离与身份校验**：`app-bridge.sock` 置于独立目录 `<filesDir>/run/bridge/` 并以**目录形式** `MS_BIND` 到 `/run/marks/bridge/`（彻底隔离 `rootd.sock` 与 `host-exec.sock`，且 App 重启重建套接字时容器自动无感重连）；`AndroidBridgeServer` 通过 JNI 绑定文件系统 `AF_UNIX` 交由 `LocalServerSocket(FileDescriptor)`，用 `getPeerCredentials()` 校验 `uid == 0 || uid == app_uid`；`host-exec.sock` 校验 `SO_PEERCRED` 必须 `uid == 0` 且 `/proc/<pid>/ns/mnt` 属于 MarkS 容器命名空间。
- **路径、参数与禁区防线**：所有文件桥接强制 `realpath()` + `O_NOFOLLOW` 防穿越与符号链接逃逸，拒绝越权读取其他 App 私有目录；`asu` 与 17 个安卓包装命令通过 `--` 零 shell 拼接直传 `execvp`；`rootd_hostexec.c` 硬拦截触碰 `/dev/block/*`、`mkfs`、`dd of=/dev/...`、改写/删除 `/system|/vendor|/product|/odm|/apex|/data` 等破坏性命令。
- **审计与脱敏**：高危 `asu` 与敏感桥接操作写入独立轮转审计日志 `<filesDir>/run/audit.log`；所有普通日志与诊断报告严禁输出 SSH 私钥、Token、代理账号密码与剪贴板敏感内容。

### 4.2 健康诊断与资源管理（`TerminalHealthMonitor` + `ResourceMonitor`）
- **健康巡检**：检测 `marks-rootd` / `marks-pty` / PTY / VT / `AndroidBridgeServer` / `rootfs` / 前台服务 / Socket / 僵尸进程状态；记录最近异常与启动失败原因；支持 `marks-doctor` CLI 导出脱敏诊断报告；后台自愈严格实施**指数退避与最大重试上限**，绝不无限死循环拉起。
- **资源与功耗治理**：监控会话数（硬上限如 16）、进程数、VT 内存（`GHOSTTY_TERMINAL_DATA_MEMORY_USAGE`）、PTY 缓冲、磁盘空间与桥接并发数；批量渲染防输出风暴卡死 UI；JNI 零主线程阻塞；仅在存在活跃后台任务/活跃会话时按需持有 `WakeLock`（无活跃会话自动释放以降低功耗）。

---

## 5. Android 双向桥接、RPC 协议升级与开发环境兼容（P0 + P1）

### 5.1 统一版本化反向 RPC 协议（`app-bridge.sock`）
- **请求头字段**：`protocol_version`（当前 `2`）、`request_id`、`operation`、`payload_length`、`payload_type`、`timeout_ms` + 可选二进制载荷。
- **响应头字段**：`protocol_version`、`request_id`、`status`、`error_code`、`payload_length` + 可选二进制载荷。
- **安全与并发保证**：独立后台 IO 线程池（最大并发限流、单请求超时与取消、版本不匹配明确拒绝、非幂等操作基于 `request_id` 去重、单载荷硬上限：文本 4 MiB / 图片 16 MiB / 文件流分块传输）、连接断开即时清理、慢客户端绝不影响 `marks-rootd` 与 PTY 主循环。

### 5.2 全量桥接能力（零依赖原生 C 客户端 `marks-bridge` 统一分流）
- **A. 真双向文字 + 图片剪贴板**：`marks-clip`（`pbcopy`/`pbpaste`/`xclip`/`xsel`/`wl-copy`/`wl-paste`/`termux-clipboard-set`/`termux-clipboard-get`），主线程安全读写 `ClipboardManager`，支持 `--image` `image/png`；终端点「粘贴」截图时优先走 Mode 5522 原生传图，普通命令行自动转存 `/tmp/marks-shared/clip-<ts>.png` 并粘贴容器路径。
- **B. 本地文件打开与单向「分享到 MarkS」**：`marks-open`（`xdg-open`/`open`/`termux-open-url`）与 `marks-share`（`termux-share`）；保留 `MANAGE_EXTERNAL_STORAGE`（引导期 Root `appops` 静默授予）使 `/sdcard/*` 零拷贝走 `FileProvider`，容器私有文件由 `marks-bridge` 流式中转至 `<cacheDir>/shared/`（LRU 清理）。`MainActivity` **仅注册 `ACTION_SEND`**（不注册 `ACTION_VIEW`）；收到外部 App 分享后只写剪贴板（图片/文件先存 `/tmp/marks-shared/` 再把路径放剪贴板）并弹轻提示，不擅自向终端输入字符。
- **C. 媒体库刷新**：`marks-media-scan`（`termux-media-scan`）调用 `MediaScannerConnection.scanFile()`。
- **D. CLI 系统通知**：`marks-notify`（`notify-send`/`termux-notification`），支持 `BigTextStyle`、`--id` 防刷屏、点击通知直达对应会话。
- **E. 手机 DNS 动态同步**：`NetworkDnsSync`（增补 `ACCESS_NETWORK_STATE`）监听 `ConnectivityManager.NetworkCallback`，向 App 可写目录 `<filesDir>/run/net/` 原子 `rename()` 更新 `resolv.conf`（容器 `/etc/resolv.conf` 软链指向 `/run/marks/net/resolv.conf`，顶部 `options timeout:1 attempts:2` + 公共 DNS 兜底），零 `su` 调用。
- **F. SAF 文件管理互通（P1）**：扩展 `marks-file-pick`、`marks-file-copy`、`marks-file-info`，通过 Android SAF 支持单选/多选文件、选目录、导入/导出大文件、中文及特殊字符文件名、进度与失败反馈、临时文件 + 原子 `rename()`，绝不未经授权访问任意 Android 私有目录。
- **G. 受限设备信息 / 网络诊断 / 震动桥接（P1）**：
  - `marks-device-info`：仅暴露 Android 版本、机型、CPU ABI、可用存储、电量/充电状态、当前网络类型与连接态；
  - `marks-net-diag`：查询当前网络连接、DNS 配置与解析结果、IPv4/IPv6 连通性、HTTP 探测、代理状态（不读敏感隐私）；
  - `marks-vibrate`：提供轻量震动与持久化开关（`--enable`/`--disable`/`--status`），**默认关闭**。
- **H. `asu` 宿主机 Root 桥接加固**：保留 `/usr/bin/su` 原样；修复默认异常退出码 `127`、`MARKS_FRAME_SIGNAL` 转发与进程组清理、`/sdcard` CWD 同步、非阻塞双工管道、`--` 参数直传、完整宿主机 `PATH`、以及 `apk-install`（`2>&1`）、`ui-dump`（`$$` 隔离）、`app-crash`（tombstone/native/ANR）。

### 5.3 开发环境与代理同步（P1）
- **Linux 基础兼容**：保障 `apt`/`dpkg`/`deb`、`procfs`/`sysfs`/`devpts`/`/dev`、用户切换、常见 Shell（`bash`/`zsh`）及 `bwrap`/`uv`/`git`/`tmux`；后台保活由 `TerminalForegroundService` 承担，容器守护与命名空间由 `marks-rootd` 承担（不模拟完整 `systemd`）。
- **开发语言与 Git/SSH 兼容矩阵**：支持安装运行 Python（`pip`/`uv`/venv）、Node.js（`npm`/`pnpm`/REPL）、C/C++（GCC/Clang/CMake/Make）、Rust（`rustc`/`cargo`）、Java（JDK/Gradle）、Git（HTTPS/SSH）、SSH（密钥持久化、`known_hosts`、`ssh-agent`、脱敏不进日志）、`tmux`。
- **网络代理同步（`ProxyEnvironmentManager`，与 DNS 同步解耦）**：支持 `HTTP_PROXY`/`HTTPS_PROXY`/`ALL_PROXY`/`NO_PROXY`、IPv4/IPv6 与代理连通状态；区分临时、会话级、用户持久化三级配置（本地加密/受限存储，日志自动脱敏认证凭据），通过 `marks-proxy` 与 profile 钩子生效。

---

## 6. 全栈模块化拆分蓝图（每文件目标 ≤ 350 行，上限 400 行）

### 6.1 Kotlin 层模块拆分（`com.marks.terminal`）

| 模块路径 | 唯一职责 | 目标行数 |
|---|---|---|
| `MainActivity.kt` | 生命周期、edge-to-edge、`ACTION_SEND` 分享接收、通知跳会话、SAF ActivityResult 桥接、顶层组装 | ≤ 200 |
| `state/TerminalAppState.kt` | 应用主状态协调：容器就绪、活跃会话、字号、粘滞键、搜索开关与错误提示 | ≤ 300 |
| `state/SessionLifecycleManager.kt` | 8 态会话状态机、真实 PTY/进程对账恢复、快照协调、防重复僵尸会话、持久化元数据 | ≤ 320 |
| `state/TerminalScrollbackManager.kt` | 滚屏位置状态、暂停自动跟随、快速回底策略、VT 压缩调度与快照保存/恢复编排 | ≤ 260 |
| `state/TerminalSearchController.kt` | 增量搜索状态机、`ghostty_search` 驱动、大小写敏感二次校验、上下项跳转与高亮坐标 | ≤ 240 |
| `ui/TerminalScreen.kt` | 纯组合壳：零顶栏 `ModalNavigationDrawer` + 画布 + 临时搜索条 + 临时回底圆钮 + `SelectionPopup` + `ExtraKeysBar` + 弹层 | ≤ 240 |
| `ui/ExtraKeysBar.kt` | 固定 2×7 14 键、矢量图标、方向键长按连发、粘滞 `CTRL`/`ALT` | ≤ 220 |
| `ui/SessionDrawer.kt` | 无顶栏/无编号动态标题列表、状态点（含异常退出态）、关闭/重命名、底栏「设置 / 新建」 | ≤ 240 |
| `ui/SettingsSheet.kt` | 严格 3 项设置首页（字号 / 切换系统键盘 / 重置 Ubuntu 容器入口） | ≤ 160 |
| `ui/ContainerManageSheet.kt` | 二级容器管理界面：三类重置独立流程 + 备份创建/列表/校验恢复/导出 | ≤ 300 |
| `ui/SelectionPopup.kt` | 跟随选区浮动的 `复制｜粘贴｜更多`（含 `全选/清屏/重置终端/搜索`）+ 锚点上下翻转 | ≤ 220 |
| `ui/SearchOverlayBar.kt` | 仅搜索激活时浮现的极简搜索条（输入框、大小写敏感开关、计数、上/下、关闭） | ≤ 160 |
| `ui/terminal/GhosttyTerminalView.kt` | 轻量自定义 View 外壳：测算、`WindowInsetsAnimationCompat` 80ms 防抖 resize、委托协作者 | ≤ 260 |
| `ui/terminal/TerminalCanvasRenderer.kt` | 纯 Canvas 绘制：单元格、光标、搜索匹配高亮、内联 IME 预览、选区与对称水滴手柄 | ≤ 330 |
| `ui/terminal/BoxDrawingRenderer.kt` | `U+2500..U+259F` 无缝几何直绘 | ≤ 340 |
| `ui/terminal/TerminalGestureController.kt` | 手势仲裁：左滑抽屉、双指缩放、滚屏/惯性/鼠标滚轮/鼠标协议分流、长按选字与水滴拖拽 | ≤ 320 |
| `ui/terminal/HardwareKeyboardController.kt` | USB/蓝牙物理键盘全键位映射（F1~F12/功能键/组合键/`Ctrl+Shift+F`/`Shift+End`）与统一输入转换 | ≤ 260 |
| `ui/terminal/TerminalImeBridge.kt` | `InputConnection`、中文 IME 组词提交、软键盘强切控制 | ≤ 240 |
| `ui/terminal/TerminalSelectionController.kt` | 选字状态机、词扩展、文本提取、向 UI 暴露选区锚点矩形 | ≤ 220 |
| `vt/GhosttyNative.kt` | JNI 声明（扩展 MIME+字节剪贴板、搜索、快照编解码、压缩、内存查询、Unix Socket 绑定） | ≤ 280 |
| `vt/GhosttySession.kt` | PTY 会话封装、Mode 2026 40ms 看门狗、渲染快照解析 | ≤ 340 |
| `service/RootfsInstaller.kt` | 离线解压校验、分层持久化种子初始化、三类重置流程、`bootstrap-marks.sh` 与 `appops` 授权 | ≤ 280 |
| `service/RootDaemonManager.kt` | 拉起/重连 `marks-rootd`、协议版本握手、会话控制 RPC（含 `FGINFO`/`HEALTH`/快照序号） | ≤ 280 |
| `service/TerminalForegroundService.kt` | 前台保活、按需 `WakeLock`/`WifiLock`、大文本通知（点击跳指定会话）与 `AndroidBridgeServer` 宿主 | ≤ 240 |
| `service/AndroidBridgeServer.kt` | 版本化 RPC 服务端：线程池限流、身份校验、超时/去重、路由剪贴板/文件/媒体/通知/设备/网络/震动 | ≤ 320 |
| `service/BridgeFileHandlers.kt` | `FileProvider` 打开/分享、容器私有文件中转（LRU）、SAF 选文件/目录与原子传输 | ≤ 300 |
| `service/BridgeClipboardAndInfo.kt` | 双向文字/PNG 剪贴板（主线程安全 + Mode 5522 兜底）、受限设备信息、网络诊断、可关闭震动 | ≤ 280 |
| `service/NetworkDnsSync.kt` | `NetworkCallback` 实时原子更新 `<filesDir>/run/net/resolv.conf` | ≤ 150 |
| `service/ProxyEnvironmentManager.kt` | 临时/会话/持久化代理配置管理（与 DNS 解耦，凭据脱敏） | ≤ 200 |
| `service/ContainerBackupManager.kt` | 完整持久化/独立配置备份、SHA-256 校验、空间检查、暂存验证原子恢复与失败回滚 | ≤ 320 |
| `service/RootSecurityManager.kt` | 路径规范化与防穿越检查、载荷/并发策略、审计日志读写与敏感字段脱敏 | ≤ 240 |
| `service/TerminalHealthMonitor.kt` | 守护/PTY/VT/桥接/Rootfs/僵尸进程健康巡检、退避自愈、CLI 诊断报告生成 | ≤ 280 |
| `service/ResourceMonitor.kt` | 会话/进程/VT 物理内存/缓冲/磁盘/桥接并发采样与动态阈值告警 | ≤ 220 |

### 6.2 C / Native 层模块拆分（`app/src/main/cpp/`）

| 模块路径 | 唯一职责 | 目标行数 |
|---|---|---|
| `marks_proto.h` | 帧协议（`EXEC_V2` 含 CWD、`SIGNAL`、错误码）与 `app-bridge` 二进制头常量 | ≤ 120 |
| `vt/marks_vt_internal.h` | `marks_vt_session_t` 内部结构与跨文件声明 | ≤ 110 |
| `vt/marks_vt_session.c` | 会话创建/销毁/重连、PTY 后台读线程、Mode 2026 看门狗、Unix Server Socket JNI 绑定 | ≤ 320 |
| `vt/marks_vt_callbacks.c` | `libghostty-vt` 全回调（含 MIME+字节剪贴板、标题/目录/通知/状态/铃声/设备属性） | ≤ 320 |
| `vt/marks_vt_snapshot.c` | 两阶段渲染快照打包 + `ghostty_snapshot_encode/decode` 二进制历史快照 + 内存/压缩 JNI | ≤ 340 |
| `vt/marks_vt_input.c` | 键盘/鼠标/粘贴/滚屏/选字手势 JNI | ≤ 300 |
| `vt/marks_vt_search.c` | `ghostty_search_*` 异步增量搜索、匹配高亮坐标提取与大小写敏感字节复核 JNI | ≤ 280 |
| `rootd/rootd_internal.h` | `marks_rootd` 与 `marks-pty` 共享结构、常量与接口 | ≤ 130 |
| `rootd/rootd_main.c` | 守护化、主 `poll` 循环、`VERSION`/`HEALTH`/控制面路由、重启扫描复用存活命名空间与 `sess-*.sock` | ≤ 320 |
| `rootd/rootd_mount.c` | 独立挂载命名空间（`PR_SET_PDEATHSIG` 或复用存活会话 ns）、`persist/{root,home,usr_local}` 与 `run/{bridge,net,shared}` 目录绑定 | ≤ 310 |
| `rootd/rootd_session.c` | 控制面会话注册表、拉起/重连独立 `marks-pty` 进程、`TIOCGPGRP`/`/proc` 前台信息与递归进程树清理 | ≤ 330 |
| `rootd/rootd_pty_worker.c` | 极简独立每会话托管进程（`--session-worker`）：持 PTY master FD + 2 MiB 带 `byte_seq` 环形缓冲 + `sess-<uuid>.sock` + 元数据 JSON | ≤ 340 |
| `rootd/rootd_hostexec.c` | `host-exec.sock` 宿主机执行 worker：`SO_PEERCRED`+命名空间验证、高危禁区拦截、审计日志、进程组信号与非阻塞双工管道 | ≤ 340 |
| `rootd/rootd_tar.c` | 原生 C tar 解压与备份归档辅助 | ≤ 280 |
| `asu_client.c` | 宿主机 Root 桥接客户端：`--` 直传、默认退出码 `127`、CWD 透传、`SIGINT/SIGTERM` 转发与 tty 恢复 | ≤ 300 |
| `marks_bridge_cli.c` | 零依赖原生 C 客户端（`libmarks_bridge.so` → `/usr/local/bin/marks-bridge`），按 `argv[0]` 分流全部桥接/代理/诊断/震动/备份/SAF CLI | ≤ 340 |
| *(删除)* `binderfix.c` | 彻底移除闲置源码与构建目标 | 0 |

---

## 7. 明确不纳入范围（Non-Goals）

图形化 Linux 桌面、VNC/RDP、多窗口分屏、内置 AI 工具启动市场、内置软件商店、主题商店、复杂插件市场、内置代码编辑器、内置浏览器、完整 `systemd` 替代系统、多设备远控平台、任何未经批准的 UI 按钮与快捷功能。

---

## 8. 分阶段实施路线与硬性验收门槛

严格遵循 **「单阶段独立提交 + 验收通过后才进入下一阶段」** 与 **全局硬性验收规则**（单文件目标 ≤ 350 行 / 上限 400 行、全新增功能带测试、跨进程异常全覆盖、严禁伪造成功、严禁触碰宿主机系统分区、严禁模拟点击/滑动屏幕）：

- **阶段 0（已完成审查，待归档提交）**：基线核对、7 个未提交补丁归档至 `99-备份/`、清回干净基线 `d57bef8`、提交阶段 0 审查报告与 v3.0 定稿。
- **阶段 1（底层架构重构）**：Kotlin/C 全栈模块化拆分（含 `marks-pty` 双进程托管骨架、目录级 Socket 挂载、分层持久化挂载）、删 `binderfix.c`；通过行数审计、编译、单测与核心 PTY 真机测试。
- **阶段 2（终端 UI 重构）**：零顶栏终端、固定 14 键、`SessionDrawer`、`SettingsSheet`（严格 3 项）、`ContainerManageSheet`、`SelectionPopup`、对称水滴手柄、物理键盘、字号缩放、IME；逐项截屏对照 `13-marks-locked-spec.html`。
- **阶段 3（会话与终端能力）**：`TerminalScrollbackManager`（10,000+ 行与二进制快照无损重连）、`TerminalSearchController`（中英文/大小写敏感）、`SessionLifecycleManager`（3 会话并跑 + 退 Activity/杀 App/重启 `marks-rootd` 真机恢复 + 进程树彻底清理）。
- **阶段 4（Android 双向桥接）**：版本化 `app-bridge.sock`、`marks-bridge`、文字+图片剪贴板（含 Mode 5522 兜底）、文件打开/SAF/单向分享、媒体库刷新、通知、DNS、代理、设备信息、网络诊断、默认关闭震动、`asu` 全修；全部真机交互实测。
- **阶段 5（容器管理与安全）**：分层持久化、`ContainerBackupManager`（校验 + 失败回滚演练）、三类重置区分演练、`RootSecurityManager`（Socket 身份 + 路径防穿越 + 高危拦截 + 脱敏审计）、`TerminalHealthMonitor`、`ResourceMonitor`。
- **阶段 6（开发环境兼容与最终验收）**：`apt`/Python/Node/C++/Rust/Java/Git/SSH/`tmux`/AI TUI 兼容矩阵实测、长时间与资源压力测试、全量回归、输出严格区分「已实现/已编译/已单测/已集成/已真机验证/尚未验证」的最终交付报告与 Debug APK。
