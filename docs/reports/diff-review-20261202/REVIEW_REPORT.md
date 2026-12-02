# MarkS 全量 diff 只读审查报告（子代理发现汇总）

## 背景与范围
- 基线：git HEAD `6d5fbff1dc982788f6bc0e12d4464653076be6fa`（2026-11-28），审查 working-tree 全量 diff。
- 规模：215 个变更路径（75 修改 / 130 新增 / 10 删除），+14,203 / -3,897 行，包含 2026-11-18 至 12-02 的全部未提交改动。
- 方式：9 个只读子代理按 4 组并行审查（native/root/build、terminal core、ui/services、docs/tooling）。原 opencode 主会话在 2026-12-02 14:38 因两次「继续」空回复卡死，未产出汇总报告；本报告由只读汇总各子代理候选发现整理。
- 标记约定：**已核实**＝本次对照当前源码确认行号；**待确认**＝子代理记录但未经运行时/精确行号验证。全部为静态审查，未运行构建、测试或真机（设备内存压力 + 只读约束）。

---

## P0 / Critical

### 1. hostexec 命令扫描器可绕过 → 容器内 root 获得宿主任意命令执行
- 位置：`app/src/main/cpp/rootd/rootd_hostexec.c:66`（`is_readonly_cmd_tok`）、`:575-606`（`saw_shell`/`expect_shell_script` 状态机）、`:1063`（`rootd_is_destructive_command`）、`:1091-1093`（shell 脚本分支）、`:1834`（调用点）；保护根列表 `:1301-1305`（待确认）。
- 触发：裸 `sh` / `bash` / `bash -s` 未带 `-c` 时只置 `saw_shell`，不置 `has_non_readonly_cmd`；`run_host_pipe` 把 stdin 接到 app，脚本内容从 stdin 进入，扫描器完全看不到。变体：`xargs rm` 把受保护路径经 stdin 延迟传入；`sh -creboot` 这类粘连 token 不扫同 token 余下内容。
- 影响：容器内任意 uid 0 进程可借 host-exec 在宿主执行任意命令；`/data/adb`、`/sys`、`/proc/sys` 不在保护/只读列表，可破坏 Magisk root 持久化、写 sysctl（如 `core_pattern`）实现宿主持久化。子进程未丢弃 capabilities（保留 CAP_SYS_ADMIN），seccomp 仅拦 mount/module。
- 建议：裸 shell 一律视为非只读并扫描 stdin 脚本；扩展保护根；drop capabilities + `no_new_privs` + 收紧 seccomp；bind-mount `/proc/sys`、`/sys` 只读。
- 状态：**候选 P0/P1**（行号部分已核实，绕过逻辑为子代理推理，未做运行时 PoC）。

---

## P1 / High

### 2. 快照保存与 dispose 竞态 → 主线程阻塞 + 快照丢失
- 位置：`MainActivity.kt:169-171`（`onStop` 调 `saveAllSnapshotsForStop`）、`TerminalAppState.kt:855`（`waitTimeoutMs=450L`）、`:865-873`（byteSeq 取 daemon）。
- 触发：`onStop` 在主线程 `runBlocking` 最多 450ms；超时后 `snapshotSaveScope` 任务继续且未在 `dispose` 取消；`dispose`/`closeAllLocalSessions` 不取 `snapshotIoMutex`，`encodeSnapshot` 持 read lock 期间 close 在 main 等写锁。
- 影响：切后台/Activity 销毁时 ANR；快照与 close 竞态导致最后一批 scrollback 丢失。
- 建议：取消/等待保存任务后再 close；把保存完全移出主线程；`!isSocketAlive()` 时仍尽量抢救快照。

### 3. `attachOrReuseSession` check-then-act 竞态 → 双 attach / FD 泄漏
- 位置：`TerminalAppState.kt:53`（定义）、`:294`、`:349`、`:372`、`:455`、`:505`、`:553`、`:599`。
- 触发：`startOrReconnectLocked` 的 attach 循环不持 `sessionAttachMutex`，而 `handleSessionSocketClosed` / `reattachSessionIfStale` 持有；两者可同时为同一 id 走到 `attachNew`，后写覆盖 map，泄漏一个 session/FD，view 指向被关闭会话。
- 建议：所有 attach 路径统一加 `sessionAttachMutex`；用 `putIfAbsent` 语义替代先查后放。
- 状态：**已核实行号**，竞态为静态推理。

### 4. `run_host_pipe` 后台孙进程可永久挂住 worker → DoS
- 位置：`rootd_hostexec.c:48`（`HOSTEXEC_PIPE_MAX_WALL_MS` 15 分钟）、`:1634`（超时检查只在 `if (!child_reaped)` 内）。
- 触发：子进程被回收后，孙进程继承 stdout/stderr 不关，循环跳过 wall-timeout，一直挂到客户端断开；叠加 `rootd_main.c:42` 的 32 worker 上限可耗尽槽位。
- 建议：超时检查移出 `child_reaped` 条件；对管道组设独立 deadline。

### 5. `SessionLifecycleManager.killSession` 回滚对真实失败无效
- 触发：回滚仅在 backend 抛异常时生效，但生产 `RootDaemonManager.killSession` 吞掉 RPC 失败、从不抛异常；测试用 fake `failNextKill` 制造虚假覆盖。真实 kill 超时仍会删除 record/meta/snapshot。
- 建议：以 RPC 返回码判定失败；测试改用真实返回路径。

---

## P2 / Medium

6. **byteSeq 与 VT snapshot 不同步**（`TerminalAppState.kt:865-873`）：用 daemon `byteSeq` 搭配 VT `encodeSnapshot`，VT 可能落后，恢复时按较新 seq 请求 delta 漏字节（基线已存在，风险仍在）。
7. **`SessionMetaStore.apply()` 异步落盘**：put/markActive/setLastActiveUuid 进程快速死亡丢元数据；remove/pruneExcept 仍在锁内同步 commit。
8. **`GhosttySession.resize` 顺序错误**：先更新 `currentCols/currentRows` 再调 native resize，关闭/失败时快照头 dims 与实际 payload 不一致。
9. **默认光标动画长驻耗电**：`TerminalTheme.kt:120` MIDNIGHT 默认 `BREATHE`，`GhosttyTerminalView.scheduleCursorTick` 每 33ms invalidate 全屏重绘（系统动画开时约 30fps 常驻）。
10. **`NetworkDnsSync.syncCurrent()` 网络回调做 fsync 写文件**（`NetworkDnsSync.kt:31-45`）：回调线程待确认，若回退主 Looper 则主线程 I/O。
11. **容器重置功能回退**：`SettingsScreen` 仅剩「重置 Ubuntu 容器」→ `resetUbuntuContainer()`（`TerminalAppState.kt:853`）→ `clearPersist=true`，原有「保留 persist / 恢复默认 / 清空全部」三种模式丢失。
12. **无障碍缺失**：`ExtraKeysBar` 仅 `pointerInput`、`SessionTabBar` 加号/更多按钮无 `contentDescription`/语义角色，TalkBack/Switch Access 无法操作。
13. **主题页逐帧重组**：`ThemeSettingsScreen.rememberLiveCursorVisual` 对 glow/breathe/rainbow 用 `withFrameNanos`，state 在 716 行顶层读取，整屏每帧重组（仅主题页打开时）。
14. **`TerminalThemeTest` 断言与实现不符**：测试期望 `resolve("builtin:tokyo-night") == TOKYO_NIGHT`，但实现 `TerminalTheme.kt:173-174` 仅 `it.id == id`（id 为 `tokyo-night`），会返回 DEFAULT → 测试失败（测试行号约 2903，待确认）。
15. **IME 重复提交**：`finishComposingText` 的 150ms 去重窗口外，部分 IME 延迟 commit 同文本会双发（待确认，IME 相关）。
16. **文档/报告与代码不一致**：
   - README 写 `r6-b6`，`RootfsInstaller.kt:158` 为 `3-r6-b7`；verify 报告（09:24）早于当前源码（12:39），25/25 不覆盖当前工作树。
   - README 声称「原生 C 单元测试」不存在（`app/src/test` 仅 Kotlin，无 CTest 入口）。
   - README「严格只读命令白名单」表述过强，实际只拦「非只读命令 + 受保护路径」。
   - concurrency 报告称 8 张会话截图各异，实际 4 对 SHA-256 重复。
   - guard-20261201-190130 的 `resources@r1 PASS` 基线为 `pss=0 threads=0 fds=0`，进程不存在仍判 PASS。
   - heavy 报告「5 种负载全部 DONE」与 `loop_render.sh` 无限循环无 DONE 标记矛盾；raster 报告行列数与实际脚本不符。

---

## P3 / Low

- `rootd_util.c` audit 日志多 worker 并发 rotate（stat→rename→open）有丢失/错位竞态。
- `marks_bridge_cli.c` socket 无 `SO_RCVTIMEO/SO_SNDTIMEO`，bridge 卡住时 CLI 永久挂起；`realpath/stat→open` TOCTOU；`MARKS_BRIDGE_SOCK` 环境可覆写。
- `marks_vt_session.c` reader 线程无锁读 `s->sock_fd` 与 destroy 竞态（疑似既有）；`nativeAttachSocketFd` pthread_create 失败未 close fd。
- `marks_vt_snapshot.c` `u8tmp[256]` 对超长 grapheme 静默丢字（非越界，GhosttyBuffer 契约已核实安全）。
- `marks_vt_session.c` nativeCreate 部分初始化失败泄漏 ghostty 对象/互斥量。
- iolog 路径由 Java 传入，`open(O_APPEND)` 跟随符号链接 + `fchmod(0600)`。
- `BridgeFileHandlers.processIncomingShare` 无大小上限，先复制后 LRU，可短时撑爆磁盘；LRU 可能删外部应用正在读的 staged 文件。
- `atomicCopyStreamToFile` 先 delete 旧目标再 rename，rename 失败丢旧文件。
- 剪贴板图片 `FileProvider` URI 经 `ClipData.newUri` 可能缺 `grantUriPermission`（待确认）。
- `MarksDiagnostics.readTail` 整文件读入，无硬上限；读端新实例与写端不共享锁，轮转瞬间可能读半行。
- 代理凭据明文 JSON 存 SharedPreferences；`ProxyEnvironmentManager.setProxy` 先写 env 再持久化，失败时状态不一致。
- `NetworkDnsSync` 无 IPv4 DNS 时回退 `8.8.8.8/223.5.5.5`，即使有 IPv6 DNS 也注入第三方 DNS（隐私）。
- `marks-logs io on` 可经 bridge 开原始 PTY 录制，日志可能含密钥；`tail` 仅启发式脱敏。
- `TerminalForegroundService.updateStatus()` 后台 `startForegroundService` 未捕获 `ForegroundServiceStartNotAllowedException`。
- `RootDaemonManager.ensureDaemonRunning` 无互斥可重复启动；`parseVersionResponse` 失败返回 0 被判兼容。
- `RootfsInstaller` 先解包后校验 SHA-256，不匹配不回滚；`runSuCommand`/`killOrphanRootd` 无超时/按路径匹配可能误杀。
- `MarksSwitch` 高 24dp，低于 48dp 触控目标；`MarksSettingRow` 嵌套 clickable 双焦点。
- `SessionMetaStore` `sanitizeUuid` 正则拒绝 `_`，旧版含下划线快照文件无法命中/清理。
- 测试质量：`MainThreadStallWatchdogTest` 首次报告即 break 未验 cooldown；`BridgeFileHandlersTest` 缺 canonical/symlink 穿越用例；多项测试用 `Unsafe.allocateInstance` + 反射 final 字段（脆弱）；无主题持久化跨重启测试。

---

## 待确认清单（未定级）
1. hostexec 扫描器绕过的运行时 PoC 与精确行号（scanner L574-607 / L1063-1128 / L1301-1305）。
2. `run_host_pipe` / `spawn` ready 管道精确行号；PTY worker 控制连接无 peer 校验。
3. `FGINFO` 在 shell 退出后用 stale `shell_pid` 读 `/proc/<reused>/cwd|cmdline`。
4. `RootfsInstaller.kt:391` `versionTag` 单引号插值进 `printf`，来源未追踪 → 注入候选。
5. `rootd_mount.c` 删除 `recover_interrupted_persist` 后，persist 替换中断的数据丢失风险（`persist.prev` 无任何引用）。
6. `NetworkDnsSync` 回调实际线程（无 Looper 注册是否回退主 Looper）。
7. 剪贴板 `FileProvider` URI 授权、字号入口是否仍存在、Session 重命名长度校验。
8. `recordAudit` 是否对所有 detail 调用 `redactSensitive`。
9. 当前 `/dev/marks-build` APK（236,717,735 B）与 verify 报告（235,754,638 B）大小不一致。

---

## 覆盖情况
- 已审（子代理自报）：9 个子代理覆盖 4 组共约 215 个变更路径中的主体；native 组读完整 `rootd_hostexec.c`、`rootd_main/util/session/pty_worker/mount.c`、VT 核心；core 组读 29 patch 与主要源码/测试；ui/services 组读服务层与 UI 主体；docs 组读 README/报告/脚本。
- 部分/未审：native 组 `RootSecurityManager.kt` 仅读部分、`marks_vt_callbacks.c` 全文与 `marks_vt_input.c` 全文、删除的 `marks_vt_search.c`、部分 Kotlin service 与测试未读；ui/services 组 `DebugSelfTestRunner.kt`/`Stage5SelfTestRunner.kt` 及对应测试、部分 patch 尾部未读；docs 组 HTML 尾部、部分脚本与 gfxinfo/PNG 哈希未逐项核对。
- 无子代理产出「已审/部分/未审」逐文件清单——原始报告在 compaction 时中断，此处按组概述。

## 总体结论
未发现已确认的 Critical。最高风险是 **hostexec 扫描器绕过（候选 P0/P1，可致宿主 root 命令执行）** 与 **会话 attach / 快照保存竞态（P1，可致 ANR、FD 泄漏、数据丢失）**。其余以并发健壮性、功能回退、无障碍、文档与测试一致性为主。所有条目均为静态审查候选，未做编译/真机验证；建议优先复核第 1、2、3 项并补运行时 PoC。
