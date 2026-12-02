# MarkS 红队对抗审计 — 发现汇总（最终）

- 日期：2026-12-02
- 方式：4 个子代理并行（native C / Kotlin service+state / UI+渲染+VT / 真机后台只读取证）+ 主代理交叉验证
- 约束：全程只读，未改 app 源码、未加任何功能；真机侧不干扰用户使用手机
- 状态：四路审计全部完成。代码 finding 共 24 项（service/state 11 + native C 5 + UI/VT 8），真机侧 5 项迹象。5 个 HIGH（4 个已由主代理读源码交叉验证确认）。

## 交叉验证标注说明
- ✅ 已由主代理读源码确认触发路径
- ⏳ 待主代理交叉验证
- 严重性按可触发性/影响定级

---

## 一、Kotlin service/state 层（子代理 Explore-2，11 项，3 HIGH 已全部交叉验证通过）

### [HIGH-1] ✅ 临时/会话级代理从不写入 proxy.env，容器内完全不生效
- 位置：`service/ProxyEnvironmentManager.kt:75-89`
- 触发：容器内 `marks-proxy --set http://host:port --scope session/temporary`，状态命令显示已生效，但新开 shell 中 curl 不走代理
- 根因：`setProxy` 的 TEMPORARY/SESSION 分支只改内存变量，仅 PERSISTENT 调 `syncEnvFile`；而 `bootstrap-marks.sh:110-112` 的 `/etc/profile.d/marks-compat.sh` 每次登录 shell 才 source `/run/marks/net/proxy.env`
- 影响：三优先级设计失效，用户以为挂了代理实则直连；临时代理无法使用
- 交叉验证：主代理读 `ProxyEnvironmentManager.kt:74-89` + `grep syncEnvFile`（仅 83/97/104 行调用）+ `bootstrap-marks.sh:110-126` 确认
- 修复方向：任何 setProxy/clearScope 后按 effectiveConfig() 重写 env 文件，不按 scope 分流

### [HIGH-2] ✅ 恢复备份后 UI 仍绑定已死亡会话，终端卡死
- 位置：`state/TerminalAppState.kt:289-290`、`:751-762`
- 触发：设置里恢复任意备份 → restoreBackup 杀全部会话、重启 rootd，但 sessionMap 未清空 → `attachSessionWithRecovery` 第 290 行 `sessionMap[id]?.let { return it }` 不校验 isSocketAlive 直接复用旧 VT
- 影响：恢复成功后终端指向死 socket，黑屏/无法输入，需切后台再回前台自愈；ID 复用时必现
- 交叉验证：主代理读 289-296 行确认无校验；同文件 354/363/420/461/500 行均有 `isSocketAlive()` 校验，对比鲜明
- 修复方向：restoreBackup 前 closeAllLocalSessions()+clearAllLocal()；attachSessionWithRecovery 入口先判 isSocketAlive

### [HIGH-3] ✅ VPN 无 DNS 时回落到物理网络/公共 DNS，DNS 泄漏
- 位置：`service/NetworkDnsSync.kt:105-106`、`:117-119`
- 触发：VPN 已连接但未下发 DNS → vpnDns 空 → 采用 activeDns（底层网络 DNS）；无网络时 allowFallback 写 8.8.8.8/223.5.5.5
- 影响：容器 DNS 查询绕过 VPN，暴露访问域名；隐私保护/全局代理场景为安全问题
- 交叉验证：主代理读 100-125 行确认 `selectDnsServers` 回落逻辑 + `FALLBACK_DNS` 无条件注入
- 修复方向：VPN 网络禁止用 activeDns，DNS 为空则留空或只写本地回环

### [MEDIUM-4] ⏳ 8 次未响应的 file_pick 可耗尽 bridge 线程池
- 位置：`BridgeFileHandlers.kt:197-217`、`AndroidBridgeServer.kt:105-117`
- 触发：UI 不在前台时并发发起 8 次 marks-file-pick，8 个 worker 各阻塞 110s
- 影响：第 9 个起所有 bridge RPC 返回 ERR_BUSY（剪贴板/通知/备份），持续近 2 分钟
- 修复：pick 请求不入 bridge 工作池，用带超时的回调注册+取消机制

### [MEDIUM-5] ⏳ killSession 后端异常留下永久 CLOSING 僵尸记录
- 位置：`SessionLifecycleManager.kt:271-294`、`:201`
- 触发：KILL RPC 超时/异常，记录已置 CLOSING 但 backend.killSession 失败，reconcile 保留 CLOSING
- 影响：会话残留、计入 visible.size 干扰最后会话保护，无法再杀也不能用
- 修复：killSession 加 try/catch 回滚 CLOSING 或标记 DISPOSED

### [MEDIUM-6] ✅ 保存快照用当前 UI 行列数而非会话自身尺寸
- 位置：`TerminalAppState.kt:783-789`
- 触发：会话 A/B 尺寸不同时，统一写 terminalCols/terminalRows
- 影响：detached 会话快照尺寸错误，restore 时判定不匹配 → CLEAN_RING_REPLAY，回滚行丢失
- 交叉验证：主代理读 780-792 行确认 `saveSnapshot(rec.uuid, terminalCols, terminalRows, seq, payload)` 对所有会话统一用当前 UI 尺寸；且 `sessionMap[rec.id]` 可能含死会话，与 HIGH-2 呼应
- 修复：用 rec.cols/rec.rows

### [MEDIUM-7] ⏳ 代理 env 同步使用固定 .tmp 名，并发写竞态
- 位置：`ProxyEnvironmentManager.kt:267-291`
- 触发：bridge 8 worker 并发执行两条 marks-proxy --set --scope persistent
- 影响：共用临时文件，rename 交错，env 与 SharedPreferences 状态不一致
- 修复：临时名带 UUID 并加文件锁

### [MEDIUM-8] ✅ 启动互斥锁双重解锁竞态
- 位置：`TerminalAppState.kt:202-221`
- 触发：scope 取消与协程 finally 同时发生，job.isCancelled 分支与 finally 都调 unlock()
- 影响：IllegalMonitorStateException，启动流程异常终止
- 交叉验证：主代理读 202-222 行确认 `scope.launch { try{block()}finally{...unlock()} }` 与随后的 `if (job.isCancelled) { ...unlock() }` 两条路径都可能解锁
- 修复：unlock 唯一放在 finally

### [MEDIUM-9] ⏳ 凭据脱敏正则覆盖不全
- 位置：`RootSecurityManager.kt:48-55`、`:744-750`
- 触发：日志含 `Authorization: Basic xxx`、`x-api-key: xxx`、`user:pass@host`
- 影响：敏感头明文落盘
- 修复：扩充 SECRET_ASSIGN_REGEX 词表与 Basic 认证模式

### [LOW-10] ⏳ 审计日志轮转非原子，可能丢日志
- 位置：`RootSecurityManager.kt:752-764`

### [LOW-11] ⏳ 快照 UUID 清洗后碰撞
- 位置：`TerminalScrollbackManager.kt:352`（`a-b` 与 `a_b` 指向同一 snap 文件）

---

## 二、native C 层（子代理 Explore-1，5 项，1 HIGH 代码路径已确认）

### [HIGH-N1] ✅ host-exec 破坏性命令扫描器可被深层嵌套 `sh -c` 绕过
- 位置：`rootd/rootd_hostexec.c:790`（flush_shell_token）、`:844/:858`（双引号内 `$()`/反引号递归）、`:39`（HOSTEXEC_MAX_SHELL_DEPTH=4）
- 触发：容器内执行约 6 层嵌套 `sh -c "..."` 包裹 `su/sudo/magisk/nsenter -t 1 -m sh -c ...`
- 根因：深度达 4 后 `flush_shell_token` 不再递归（第 790 行 `depth < 4` 条件失败），退化为 `inspect_single_token` 把整段内层脚本当普通参数 token；该 token 不以 `/` 开头也不含 `=`，不置 `has_non_readonly_cmd`/`has_protected_ref`，`rootd_is_destructive_command` 返回 false
- 影响：本应无条件阻断的提权/破坏性命令可以 root 身份执行；`nsenter -t 1 -m` 可逃逸 host-exec 子进程挂载命名空间 —— 安全边界失效
- 交叉验证：主代理读 39/783-799/844-862 行确认 fail-open 分支存在；完整绕过需构造 payload 动态验证（静态仅确认代码路径）
- 修复：深度超限 fail-closed（置 immediate_block），不退化为 opaque token

### [MEDIUM-N2] ✅ host-exec pipe worker 可被 `kill -STOP $$` 永久挂死，耗尽 32 worker 配额
- 位置：`rootd_hostexec.c:1326-1447`、`rootd_main.c:308-326`
- 触发：并发 32 次 `asu -c 'kill -STOP $$'`，子进程 SIGSTOP 后 stdout/stderr 永不 EOF，`poll(-1)` 与 `waitpid`（未带 WUNTRACED）永久阻塞
- 影响：后续所有 host-exec 返回 HOSTEXEC_BUSY，root 命令通道整体 DoS
- 交叉验证：主代理 grep 确认 `waitpid(cpid,&st,0)` 在 1322/1446 行无 WUNTRACED，`poll(...,-1)` 在 1279/1370 行无限等待
- 修复：worker 加总超时 + 停止态识别 + SIGKILL 兜底

### [MEDIUM-N3] ⏳ rootd 控制面单线程逐字节读行，慢连接可长时间独占 daemon
- 位置：`rootd_util.c:234-253`、`rootd_main.c:292-302`
- 触发：能连 rootd.sock 的对端每 1.9 秒发 1 字节、永不换行；行上限 8192 → 单连接最长约 4.5 小时
- 影响：主循环卡住，PING/LIST/NEW/ATTACH/KILL 与 host-exec accept 全部停滞
- 修复：整行总超时 + 批量读

### [MEDIUM-N4] ⏳ run_host_pipe 的 STDIN 队列无上限
- 位置：`rootd_hostexec.c:1419-1431`
- 触发：`asu -c 'sleep 300'` 同时持续发 4MB STDIN 帧，`in_q` 只增不减
- 影响：单 worker 内存无限增长至 OOM，可并发放大
- 修复：设队列上限（1–4MB），超限断连

### [LOW-N5] ⏳ 会话树清理按环境变量跨进程匹配，可误杀/被诱导杀任意进程
- 位置：`rootd_session.c:128-182`
- 触发：`collect_tree_pids` 对 /proc 全部进程匹配 `MARKS_SESSION_UUID=<uuid>`，任意进程设同名变量后目标会话被 KILL 时它也被 root 杀
- 修复：仅接受同 mount namespace 或真实父子链上的进程

覆盖：rootd/ 全部 7 个 .c + vt/ 全部 7 个 .c + 3 个自有头（约 6700 行）。复核未发现越界：tar 解压路径校验、UTF-8 编解码、snapshot 容量检查、snprintf 写入点。

## 三、UI/渲染/VT 层（子代理 Explore-3，8 项，1 HIGH 已交叉验证）

### [HIGH-U1] ✅ 鼠标跟踪下滚轮只发 PRESS、从不发 RELEASE
- 位置：`TerminalGestureController.kt:337` `dispatchScrollLines`
- 触发：vim 等开启 mouse tracking (`mouse=a`) 的 TUI 中滚动滚轮
- 根因：mouse tracking 分支 `repeat(abs(lines)) { s.sendMouse(MOUSE_ACTION_PRESS, btn4/5, ...) }` 每次只 encode 按下事件；对照同文件 113-114 行单击路径明确成对发送 PRESS+RELEASE
- 影响：SGR 协议下终端应用收到按键按下却无释放，按钮状态可能卡死/滚动错乱
- 交叉验证：主代理读 333-343 行确认只发 PRESS，对照 108-118 行确认单击成对；`GhosttyNative.kt:88-90` 定义 PRESS=0/RELEASE=1/MOTION=2
- 修复：每个按钮事件补发 `MOUSE_ACTION_RELEASE`

### [MEDIUM-U2] ⏳ 长按拖拽选择全流程不向 native 发送 SEL_RELEASE
- 位置：`TerminalSelectionController.kt:206-222` `endDrag`；调用方 `TerminalGestureController.kt:263/274/293`
- 触发：长按选词后拖动选择手柄最后抬手；走 `updateDrag` 中 `moveSelectionHandle` 返回 0 的 SEL_DRAG 兜底路径（:160）
- 影响：native `marks_vt_input.c:277` 手势状态机永远停在 DRAG 未 finalize，后续点击/手势可能被误判为仍在拖拽
- 修复：`endDrag` 中补发 `SEL_RELEASE`

### [MEDIUM-U3] ⏳ 80ms 去重窗口导致中文输入重复上屏
- 位置：`TerminalImeBridge.kt:561-588` `finishComposingText` / `commitText`
- 触发：IME 先 finishComposingText(pending) 再延迟 >80ms 调 commitText(同一文本)（搜狗/三星输入法、低性能机可复现）
- 影响：去重窗超时后同一段文本发送两次，终端重复字符
- 修复：按 IME 会话序号/更长窗口去重，而非固定 80ms

### [MEDIUM-U4] ⏳ 反向选区传给 Android IME 时 initialSelStart > initialSelEnd
- 位置：`TerminalImeBridge.kt:320-327` `createInputConnection`
- 触发：提示符内从右向左选中文本后重建 InputConnection
- 影响：Gboard/搜狗假定 start<=end，选区显示反向或 IME 状态异常
- 修复：EditorInfo 写 min/max，方向信息仅在 getExtractedText 保留

### [MEDIUM-U5] ⏳ 删除/移动光标强依赖 readline Ctrl+A/Ctrl+E
- 位置：`TerminalPromptInputEditor.kt:536-538, 557-558`
- 触发：输入行含有效尾随空格（`extract()` 用 lastNonSpaceIdx 截断）或 shell 处于 vi 键绑定模式，用 IME 全选删除/点击移动光标
- 影响：Ctrl+E 跳到真实行尾而非 line.text 末尾，后续 backspace 删错字符；非 readline 程序忽略控制码
- 修复：用 CSI 相对移动按 codePointCount 精确定位

### [MEDIUM-U6] ⏳ 大文本粘贴在 session 切换后写进旧会话
- 位置：`TerminalImeBridge.kt:274-295` `commitPlainText`
- 触发：粘贴 >4096 字节触发异步，排队期间用户切换会话
- 影响：`val s = getSession()` 在 dispatchOrdered 前捕获，异步执行时 s 已是旧 session，writeBytes 失败 → 粘贴丢失
- 修复：在异步 action 内部再取 `getSession()`

### [LOW-U7] ✅ BoxDrawingRenderer 圆弧分支污染共享 Paint 的 strokeJoin
- 位置：`BoxDrawingRenderer.kt:176` vs `128-145`；共享 Paint 在 `TerminalCanvasRenderer.kt:186`
- 主代理交叉验证：症状被隔离（decorPaint 后续主要 FILL），LOW 理论隐患

### [LOW-U8] ⏳ attach header 超长时丢弃 replay 数据
- 位置：`GhosttySession.kt:151-156`
- 触发：rootd 返回无换行的 >160 字符畸形 header
- 影响：循环停止后直接 sock.close()，内核缓冲中未读 replay 字节被丢弃，历史丢失

覆盖：ui/terminal/ 下 9 个文件、vt/ 下 3 个、MainActivity/MarksApplication；未覆盖 ui/ 下 ExtraKeysBar/MarksComponents/MarksIcons/MarksTheme/SelectionPopup/SessionTabBar/SettingsScreen/TerminalScreen（按要求收敛未读）；native C 仅交叉验证 mouse/selection JNI 入口。

主代理额外排除的担忧（读源码确认非 bug）：
- `MainActivity.kt:187-190` debug intent 无显式校验，但 `DebugSelfTestRunner.kt:36` 有 `if (!BuildConfig.DEBUG) return` 门禁，release 无法被外部触发
- `marks_vt_session.c:45-62` JNI attach/detach 配对正确；`marks_vt_snapshot.c:24-32` direct buffer 容量校验存在
- `TerminalCanvasRenderer.kt:537` `Character.toChars(cpOrPool)` 对非法码点会抛异常，但码点来自 ghostty-vt 解析、正常合法 → 理论隐患

## 四、真机后台取证（子代理 general-purpose-1，无崩溃，发现测试残留/资源泄漏）

- **全程未干扰用户使用手机**（仅只读命令），声明可信。
- 快照（03:33）：PID 24503 存活未重启，Threads 74 / VmRSS 115MB / FD 212；crash 0 / stall 0；03:00 后唯一 ANR 属微信 `com.tencent.mm:push`、`com.phoenix.read:push`，无 MarkS ANR；data/logs 目录 0700、日志 0600 合规；脱敏生效；无 OOM/LMK。

### [中-高-R1] 测试残留渲染负载仍在跑
- 证据：pid 15450/15663 `python3 /sdcard/raster_color.py`、14553/28850 `bash /sdcard/loop_render.sh` 在 03:33 仍存活（测试 03:26 已结束），CPU 各约 7%
- 判断：压力测试注入脚本未清理，持续占 CPU 并驱动渲染/IO，影响续航；属测试残留，非 app 缺陷

### [中-R2] rootd worker 累积且孤儿化
- 证据：14 个 `libmarks_rootd.so` 均 PPID=1，启动批次与三轮压力测试吻合，结束后未回收
- 判断：会话/守护进程生命周期未收敛，资源泄漏迹象

### [中-R3] 12 个会话全部未关闭
- 证据：会话 json 全 alive:true，worker/shell PID 存活，24 个 sock/json 残留，app FD 212
- 判断：测试用「+」新建会话未销毁，与 R2 互为因果

### [中-R4] MarkS WakeLock 被 Doze 禁用
- 证据：`dumpsys power` 显示 `MarkS:TerminalWakeLock` 03:25:46 ACQ、03:32:12 被 `reason=greeze` REL/DISABLED
- 判断：Doze 下无法维持部分唤醒锁，后台会话/任务可能被冻结；保活设计风险
- 源码交叉验证（主代理）：`TerminalForegroundService.kt:45` 用 `PARTIAL_WAKE_LOCK` + `setReferenceCounted(false)` 在前台服务创建，保活意图明确；`reason=greeze` 为 MIUI 厂商省电策略强制回收，非 app 逻辑错误 → 归类为**设计风险（ROM 限制）而非代码 bug**

### [低-R5] ROOTD RPC 瞬时错误
- 证据：io.log 02:17:30–02:17:40 有 4 条 `rpc_err op=LIST Connection reset by peer / refused`
- 判断：守护进程启动期竞态，早期出现、后续未复现

### 信息级
- io.log 大量 StrictMode DiskReadViolation 全为 `com.mediatek.boostfwk`（MTK/MIUI ROM 噪声），非 MarkS 逻辑
- 系统整体内存吃紧（10779/10890 MB，swap 已用 10317 MB）

**真机侧结论**：app 本身无遗留崩溃/卡死/ANR，进程健康；但存在测试残留与资源泄漏迹象（渲染负载、12 会话、孤儿 rootd worker、Doze 禁用 WakeLock），叠加系统内存接近耗尽。建议人工介入清理（主代理未执行任何清理，遵守只读约束）。

---

## 历史基线（主代理核对）
- guard 第一轮 11 FAIL 为 monkey 启动环境问题，第二/三轮全 PASS，非真 bug
- 资源基线：`pss=136MB / threads=70 / fds=239`（guard-20261201-205637）
- 重型压力测试后 crash/stall/ANR 均为 0（见 heavy-parallel-20261202-0325 报告）


---

## 五、备份功能残留核实（用户指出"我不是移除备份了么"，2026-12-02 追加）

### 结论：备份功能只删了 UI，后端 + CLI 完整保留且 CLI 仍可达

| 层 | 状态 | 证据 |
|---|---|---|
| UI（SettingsScreen/TerminalScreen） | ✅ 已移除 | SettingsScreen 参数已无 backupItems/onCreateBackup/onRestoreBackup；TerminalScreen.kt:235 调用不传备份参数 |
| ContainerBackupManager.kt | ❌ 完整保留（27KB） | create/list/verify/restore/delete/handleCli/recoverInterruptedRestore 全在 |
| AndroidBridgeRouter.kt:54 | ❌ 活入口 | `"backup" -> backupManager.handleCli(request.args)` |
| bootstrap-marks.sh:216-220 | ❌ 仍安装 | `ln -sf marks-bridge "$BIN_DIR/marks-backup"`，容器内可直接执行 |
| marks_bridge_cli.c:142 | ❌ 仍映射 | `marks-backup -> "backup"` op |
| RootfsInstaller.kt:176-178 | ❌ 仍调用 | 启动时 `recoverInterruptedRestore()` |
| TerminalAppState backup 方法（133-134,740-762） | ⚠️ UI 死代码 | 无 UI 调用者，但 CLI 路径不经过它 |

### 关键风险：CLI 恢复会破坏 live 会话，且无法自愈（比原 HIGH-2 更精确）

- CLI 路径：`marks-backup restore <id>` → AndroidBridgeRouter → ContainerBackupManager.restoreBackup → `engine.beforeLiveSwap()`（= RootfsInstaller.gracefulStopDaemon(killSessions=true)，**杀掉所有会话**）→ 目录交换 → `afterLiveSwap()`（重启 rootd）。
- **但 AndroidBridgeRouter 只持有 Context，不持有 TerminalAppState**；全局 `sessionMap.clear()/closeAllLocalSessions()` 只在 TerminalAppState 内部（276、827、839 行）被调用，CLI 路径够不到。
- 结果：容器内执行 `marks-backup restore` 后，UI 的 sessionMap 里全是已死会话对象 → 终端黑屏/无法输入，直到切后台再回前台触发 onAppResumed 的 isSocketAlive 自愈。
- 原 HIGH-2 描述的是 UI 路径（已随 UI 移除失效），但 **CLI 路径让同一后果依然存在，且更隐蔽**（用户无 UI 提示、不知道触发了恢复）。

### 补充细节（子代理 Explore-1 可达性地图）
- 容器进 socket：`/run/marks/bridge` 由 `filesDir/run/bridge` bind-mount（marks_proto.h:13、rootd_mount.c:320-321），accept 放行 peerUid==0；容器 root 直连无阻。
- CLI 全套可用：`marks-backup create/list/verify/restore/delete` 与 `marks-bridge backup ...` 均可达（bootstrap-marks.sh:218、marks_bridge_cli.c:142,198）。
- 凭据泄漏面：`--passphrase` 走 argv 会出现在 `ps` 命令行；`MARKS_BACKUP_PASSPHRASE` 环境变量可被容器内进程读取。
- 死代码可安全删除：TerminalAppState.kt:133-134/740-762（全项目零调用）、SettingsScreen.kt:52 ContainerBackupItemUi、ContainerBackupManager.toUiItems。
- 仅 DEBUG：Stage5（Stage5SelfTestRunner.kt:15 !BuildConfig.DEBUG return，经 intent debug_action=stage5_drill）。
- 开机自愈（RootfsInstaller.kt:176-178）：仅 persist.prev 存在且(!persist 或 journal 存在)时回滚**中断的交换**，不加载旧备份 → 良性，但会静默回退。
- PTY 关闭降级路径：restore 杀会话后，`handleSessionSocketClosed` 会尝试重连，但此刻 rootd 已死，只能落到 Detached/Exited；rootd 重启后无会话，UI 仍绑旧标签 → 黑屏/僵死，直到 onAppResumed 或手动操作。

### 建议
- 若确认备份功能不再需要：删除 ContainerBackupManager、AndroidBridgeRouter 的 backup op（**唯一收口点 Router.kt:54**）、bootstrap 的 marks-backup 软链、marks_bridge_cli.c 映射、TerminalAppState 死方法、SettingsScreen.kt:52、recoverInterruptedRestore 调用、Stage5 备份段。
- 若保留：Router.kt:54 必须加门禁（DEBUG/显式开关/仅应用内调用），restore 与 AppState 的 RESTORING+startOrReconnect 联动，有活跃会话时拒绝或确认。



## 六、Bridge/CLI 隐藏入口横查（子代理 Explore-2 审计 + 主代理核实，2026-12-02）

### 共性门禁
所有 op 走同一道门：`app-bridge.sock` 仅校验 `SO_PEERCRED` 的 uid∈{0, appUid}（AndroidBridgeServer.kt:100-104），**无 per-op 授权、无参数确认、无二次校验**。容器以 root 运行，因此容器内任意进程/脚本都能通过 → "UI 删了"对容器内一律无效。bootstrap 把每个 op 都做成 `/usr/local/bin` 软链，容器内可直接以命令名调用。

### 全部 op 与 UI 入口对照（18 个）
| op | 用途 | UI 入口 | 可达路径 | 门禁 | 风险 |
|---|---|---|---|---|---|
| backup | list/create/verify/restore | 无（仅 state 残留方法） | marks-backup restore <id> | 仅 uid，无确认、成功不审计 | **严重** |
| proxy | 设/清代理(persist/session/temp) | 无 | marks-proxy set/unset | 仅 uid | 高 |
| clip_get | 读系统剪贴板(文本/PNG) | 无 | pbpaste / wl-paste | 仅 uid | 高 |
| file_copy | /sdcard↔/tmp/marks-shared、content:// | 无 | marks-file-copy | uid+路径白名单，无覆盖保护；App 有 MANAGE_EXTERNAL_STORAGE | 高 |
| clip_set | 写剪贴板 | 无 | pbcopy / wl-copy | 仅 uid | 中 |
| logs | tail/io on-off/clear | 有（需弹窗） | marks-logs io on / clear | 仅 uid；audit 不可清 | 中 |
| open/share | 开URL/分享 | 无（系统界面可见） | marks-open / marks-share | uid+chooser | 中 |
| notify | 发通知 | 无 | marks-notify | 仅 uid | 中低 |
| ping/media_scan/file_pick/file_info/device_info/net_diag/vibrate/doctor | 探活/扫描/选文件/元信息/设备信息/网络诊断/震动/健康 | vibrate、logs 有；其余无 | marks-bridge <op> | uid；部分有白名单/脱敏/需用户点选 | 低 |

### 隐藏入口 TOP 5 风险
1. **backup restore**：无 UI 无确认，rm -rf 替换 persist 并强杀会话，失败才回滚，可回滚到旧/被投毒状态（详见第五节）。
2. **proxy**：无 UI，一条命令持久改 HTTP(S)_PROXY 并写 /run/marks/net/proxy.env → 流量劫持/凭据外泄。
3. **clip_get**：无确认读走任意 App 复制的密码/验证码。
4. **file_copy**：App 有 MANAGE_EXTERNAL_STORAGE，全盘可读写，静默覆盖 /sdcard 文档或把任意文件拖入容器。
5. **logs io on**：一条命令开全量 PTY 键盘记录（含明文密码），仅 CLI 能关。

### 同源更大后门：host-exec.sock
`/run/marks/host-exec.sock`（root、0600）经 `asu` 暴露**任意宿主机 root 命令**，只靠"非只读命令 + 受保护路径"的启发式组合拦截；`reboot`、`pm uninstall`、`settings put`、`am force-stop`、`rm -rf /sdcard/...` 都可能绕过（与第二节 HIGH-N1 扫描器绕过同源）。bootstrap 还把 am/pm/settings/input 等软链到它。

### 结论（修正前稿）
"UI 删了后端还在"**不是个例，是系统性模式**：18 个 op 至少 7 个（backup/proxy/clip_get/clip_set/file_copy/file_info/logs 写侧）已无 UI 却完全可达，根因是 bridge 只有 uid 级准入、无 op 级授权与确认。**最该先堵 backup、proxy、file_copy、clip_get 四个写/泄 op**（加 op 级确认或摘掉路由），并把 host-exec 的启发式黑名单改为命令白名单+用户确认；否则容器内任何脚本都能无感毁数据、劫流量、偷剪贴板。

