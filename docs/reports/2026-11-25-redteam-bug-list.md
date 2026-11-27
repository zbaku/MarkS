## BUG 清单（按严重度降序）

### [P0] host-exec 破坏性命令扫描器被 `sh -c` 包装绕过（含 `$VAR` 变量赋值）
- 位置：`app/src/main/cpp/rootd/rootd_hostexec.c:264-308`、`:369-396`、`:443-447`；Kotlin 同构 `service/RootSecurityManager.kt:115-156`、`:208-241`、`:286-289`
- 前置：容器内可调用 `asu`（`MARKS_FRAME_EXEC_PIPE_V2`→host-exec.sock），rootd 以 Android root 运行，`argv[0]=sh, argv[1]=-c`
- 操作序列：`asu -c 'P=/system; rm -rf $P'`；对照基线 `asu -- rmdir /system/x`（direct_exec）
- 实际表现：`scan_shell_string` 把命令位 `P=/system` 判为 env assignment 不解析右侧，参数位 `$P` 未计入 `has_protected_ref`；`rootd_is_destructive_command` 返回 false 放行，子进程以 root 删除 `/system`。基线 direct_exec 同一路径返回 RC=126 并写审计。
- 证据点：`rootd_hostexec.c:721` 写 `HOSTEXEC_BLOCKED`、`:728` 写 `HOSTEXEC_ALLOW`；`:297` 仅 `tok[0]=='/'` 才查路径；`:287-293` env-assignment 早退；`:381-385` 仅处理 `$(` 不展开 `$VAR`；`:446` `has_destructive_verb && has_protected_ref` 合取。
- 自证伪结论：两个扫描器只有 `$(` 替换逻辑、无 `$VAR` 展开或引号 token 重拼；`RootSecurityManagerTest.kt:45-56` 只覆盖字面路径与 wrapper；无上游 shell 展开二次校验，故非设计如此。
- 修复方向：对 `sh -c` 脚本递归展开变量赋值并在参数位解析 `$VAR` 指向的绝对路径，统一拦截任何引用受保护路径的 shell 构造。

### [P0] 备份恢复窗口被 SIGKILL 后 `persist` 消失，`persist.prev` 无启动回收
- 位置：`app/src/main/java/com/marks/terminal/service/ContainerBackupManager.kt:223-247`（`:223`/`:226`/`:238`/`:246`）；`service/RootfsInstaller.kt:277`；`cpp/rootd/rootd_mount.c:110-113`
- 前置：`persist` 含 v2 用户数据，`persist.prev` 不存在，`beforeLiveSwap()` 已执行（`:219`）
- 操作序列：触发 `restoreBackup(id)` 停在 `:226` `moveDir(persist→prev)` 完成、`:227` `failHookForTest` 前 → SIGKILL → 重开 App 或再次 restore
- 实际表现：SIGKILL 不进入 `:238` catch 与 `:246` finally；`persist` 消失、`persist.prev` 成唯一 v2 副本。再次恢复时 `:223` `deleteDir(prevDir)` 删掉唯一副本，`hadPersist=false` 跳过备份，v2 数据永久丢失。
- 证据点：`:226` `if (hadPersist) check(engine.moveDir(persistDir, prevDir))`；`:223` `engine.deleteDir(prevDir)` 无条件且在 `hadPersist` 计算前；全仓 grep `persist.prev` 仅 7 处命中、无启动 rename-back 分支，`RootfsInstaller.kt:277`/`rootd_mount.c:110` 仅写/查 marker。
- 自证伪结论：grep `.marks-seeded` 仅命中 `RootfsInstaller.kt:277,281` 与 `rootd_mount.c:105,110`，无启动回收或 prev 清理分支，故非设计如此。
- 修复方向：在 swap 前写 journal 标记，启动时若检出 `persist.prev` 存在且 `persist` 缺失则自动 rename 回滚，并将 delete+move 改为原子替换。

### [P1] Bridge 幂等缓存 TTL 被 access-order LRU 击穿，过期结果仍被复用
- 位置：`app/src/main/java/com/marks/terminal/service/AndroidBridgeProtocol.kt:134`、`:137-142`、`:156-157`、`:193-207`
- 前置：条目 X（`clip_set`）在 t0 写入，条目 Y 在 t0 后写入且更少被访问
- 操作序列：t0 写 X；t0~t0+5min 内多次 `entries[X]` 因 accessOrder 把 X 移到尾、`savedAtMs` 不变，并在 t1≈t0+5min 写 Y；t0+6min 再发 `request_id=X`
- 实际表现：`:206` `pruneExpired` 从迭代头遍历先遇未过期的 Y 即 `break`，尾部的 X 虽已过期不被检查，`:157` 返回 6 分钟前旧 outcome，`clip_set/notify/backup` 副作用不再执行。
- 证据点：`:134` `LinkedHashMap(64,0.75f,true)` accessOrder=true；`:206` `if (nowMs - it.next().value.savedAtMs > ttlMs) it.remove() else break`；`:132` `savedAtMs` 仅 `:196` 赋值。
- 自证伪结论：grep `ttlMs/savedAtMs/pruneExpired` 全部引用，三处 prune 共用 `:203-207`，无第二套 TTL 或定时清理线程，故非设计如此。
- 修复方向：TTL 判定改用按 `savedAtMs` 排序的独立结构并遍历全部条目不 break，get 时刷新 access 顺序但不改变过期比较基准。

### [P1] `desiredPtyResize` 读取—清空非原子，连续两次尺寸变化只生效第一次
- 位置：`app/src/main/java/com/marks/terminal/state/TerminalAppState.kt:56-57`、`:281`、`:286-289`
- 前置：存活会话且 `activeSessionId!=null`；flusher 在 `:288` 取到 specA 未执行 `:289`
- 操作序列：布局变化 A 写 specA 并 launch flusher；窗口期 UI 线程写 `desiredPtyResize=specB`（`:281` 不持锁）；flusher `:289` 置 null 覆盖 specB
- 实际表现：rootd 只收 A 的 RESIZE；`:301` 的 `markPtySizeSynced` 因 `desiredPtyResize!=null` 被跳过，UI 按 B 行列渲染而 PTY 仍是 A 行列，长行按错误宽度折行。
- 证据点：`:57` `@Volatile private var desiredPtyResize`；`:281` 写入无锁；`:288` 读/`:289` 无条件写 null；全仓无 `getAndSet/compareAndSet`。
- 自证伪结论：`ptyResizeMutex` 仅 flusher `:286` 持有，`markPtySizeSynced`（GhosttyTerminalView.kt:285）不回调 writer，无上游纳入同锁逻辑，故非设计如此。
- 修复方向：flusher 用 `desiredPtyResize.getAndSet(null)` 原子取清，或让 writer 也持有 `ptyResizeMutex`。

### [P1] `saveAllSnapshotsNow` 与 `killSession` 竞态，已销毁会话快照被重新写回
- 位置：`app/src/main/java/com/marks/terminal/state/TerminalAppState.kt:253-256`、`:393-404`；`state/SessionLifecycleManager.kt:262-283`
- 前置：至少两个会话，目标已有 `.snap`
- 操作序列：协程 A `:394` 取 daemonList、`:397` 取 records 副本；`:402` 前协程 B `killSessionAwait` 删除记录与快照；A 继续 `:402` 写回、`:404` 用旧集合 prune
- 实际表现：会话已销毁但 `<uuid>.snap` 被重新写入并因旧 uuid 集合被保留，磁盘残留已销毁会话的完整 VT 快照，`saveSnapshot` 返回 true。
- 证据点：`:394`/`:397`/`:402`/`:404` 与 `:256` 删除；`killSession` 的 `sessionMutex` 不覆盖 `scrollbackManager`。
- 自证伪结论：两者各自 launch/withContext(IO)，唯一互斥 `bootOpMutex` 仅覆盖容器操作，`ConcurrentHashMap` 不保护文件系统路径，故非设计如此。
- 修复方向：将 saveAllSnapshotsNow 与 killSession 纳入同一互斥锁，并在写盘前重新校验 uuid 仍在 records 中。

### [P1] 最后会话保护被残存 EXITED 记录绕过，可杀死唯一存活会话
- 位置：`app/src/main/java/com/marks/terminal/state/SessionLifecycleManager.kt:114`、`:124`、`:264-267`、`:275-278`
- 前置：`records`={id=1 RUNNING alive；id=2 EXITED_CLEAN 未删}，`activeSessionId=1`
- 操作序列：`killSession(1)`
- 实际表现：`snapshotRecords()` 只过滤 DISPOSED，size=2 使 `currentCount<=1` 不成立，返回 `SessionKilled`；执行后无存活记录，`activeSessionId` 经 `:278` 指向已退出 id=2，`setActiveSession(2)` 因 `:124` 只排除 DISPOSED 而接受。
- 证据点：`:114` `filter { it.state != SessionState.DISPOSED }`；`:264` `currentCount = snapshotRecords().size`；`:153` markExited 只 copy 不删；grep `SessionState.DISPOSED` 全仓仅 `:114/:120/:124` 三处引用均为过滤条件、无赋值。
- 自证伪结论：DISPOSED 为死枚举、`reconcile` 仅启动时调用无周期对账，故非设计如此。
- 修复方向：用 `records.values.count { it.isAlive }` 替代 `snapshotRecords().size` 判断最后会话保护。

### [P1] clean-fallback 重附成功后旧 session 的 onClosed 把记录打回 EXITED_CLEAN
- 位置：`app/src/main/java/com/marks/terminal/state/SessionLifecycleManager.kt:148-155`；`state/TerminalAppState.kt:184-192`、`:219`；`vt/GhosttySession.kt:287-303`；`cpp/vt/marks_vt_session.c:295-303`、`:219-220`
- 前置：`records[id]=ATTACHING`，走 `SNAPSHOT_PLUS_DELTA` 且 `historyTruncated=true`，`current` 已启动 reader
- 操作序列：`resetForCleanFallback` → `current.close()` → reader join 触发 `onSessionClosed` → `markExited(id,0,0)` → 新 session `attachClean` → `markAttached(id)`
- 实际表现：`markExited` 置 EXITED_CLEAN，`markAttached`（`:142`）因 `!rec.isAlive` 返回 null；最终 `sessionMap[id]` 有活跃 PTY、rootd alive=true，但 `records[id].isAlive=false`，UI 显示非存活、通知计数为 0、快照保存跳过。
- 证据点：`markExited` 无来源状态检查（`:149-153`）；C `nativeDestroy` 在 join reader 后才 `DeleteGlobalRef`（`:302` vs `:303`），reader 无条件回调（`:219-220`）。
- 自证伪结论：`markAttached` 守卫无法纠正，`close()` 不跳过回调，运行时无 reconcile，两序最终态均为 EXITED_CLEAN，故非设计如此。
- 修复方向：close 旧 session 前先把状态置为 CLOSING/DETACHING，使 onClosed 回调对非存活来源不写 EXITED。

### [P1] reconcile 把已退出会话"复活"为 DETACHED
- 位置：`app/src/main/java/com/marks/terminal/state/SessionLifecycleManager.kt:182`、`:188-194`、`:217-223`
- 前置：`records[id]=EXITED_CLEAN`，同 id 的 `RootdSessionInfo.alive=true`（上条竞态态），reconnect 以 `resetKind=null` 不清空 records
- 操作序列：`startOrReconnect(null)` → `ensureInitialSession` → `reconcile(existing, fgMap)`
- 实际表现：`targetState` 的 when 无 EXITED 分支，落入 `:193` `else->DETACHED`；记录被重建为 `isAlive=true`，`:218-223` 可能把 `activeSessionId` 重新选中已退出会话。
- 证据点：`:188-193` 分支全集无 EXITED；`:182` `retainAll` 因 daemon 仍列出该 id 而保留；`:189` `!info.alive` 只对 daemon 判死生效。
- 自证伪结论：核对 `!info.alive` 仅对 daemon 死亡生效，EXITED 与 daemon alive 共存由上一条提供路径，reconnect 四调用点均不清空，故非设计如此。
- 修复方向：`targetState` 的 when 显式保留 EXITED_CLEAN/EXITED_ABNORMAL，不落入 else→DETACHED。

### [P1] 快照 CRC32 只覆盖 payload，byteSeq 头字段篡改不被判废
- 位置：`app/src/main/java/com/marks/terminal/state/TerminalScrollbackManager.kt:125`、`:202`、`:211-212`、`:256-267`；`cpp/rootd/rootd_pty_worker.c:329-342`
- 前置：v2 快照 header 44 字节，byteSeq 偏移 16-23（big-endian q），CRC32 仅算 payload，`daemonByteSeq` 与快照接近
- 操作序列：翻转快照第 23 字节（byteSeq LSB）→ `loadSnapshot` → `decideRestoreStrategy` → `attachFromSeq`
- 实际表现：`:263-264` 仅比 payload CRC 成立，返回被改 byteSeq 的快照；delta 在 ring 内选 `SNAPSHOT_PLUS_DELTA`，按错误位点补发，滚动区出现重复行/ANSI 二次执行。
- 证据点：`:202` `CRC32().apply { update(payload) }`；`:263-264` 仅比 payload；`:125` byteSeq 仅 `<0L` 判断；`rootd_pty_worker.c:332` `truncated=0` 不进入重建。
- 自证伪结论：grep `CRC32/expectedCrc/byteSeq` 仅命中本类与测试 `TerminalScrollbackManagerTest.kt:103-116,183-198`，测试只翻 payload 末字节，无 header 交叉校验，故非设计如此。
- 修复方向：把 byteSeq/cols/rows 等 header 字段纳入 CRC 计算，或对整个快照文件做完整性校验。

### [P1] 快照替换先删目标后 rename 且未同步目录，掉电丢失最后恢复点
- 位置：`app/src/main/java/com/marks/terminal/state/TerminalScrollbackManager.kt:217-231`；`MainActivity.kt:119-122`
- 前置：`u.snap` 是唯一恢复点，daemon ring 已截断，App 前台
- 操作序列：`onStop()` → `saveAllSnapshotsAsync()` → 在 `:220` sync 完成、`:222` delete 后、`:223` rename 前 SIGKILL/掉电 → 重启 `loadSnapshot`
- 实际表现：目录项已删、`.snap.tmp` 含新数据但未 rename；`:237` `!file.isFile` 返回 null，恢复退化 `CLEAN_RING_REPLAY`，历史不可恢复；即使 rename 完成也无目录 fsync。
- 证据点：`:222` `targetFile.delete()`；`:223` rename；`:218-221` 仅 `fd.sync()`；全文件无目录 sync。
- 自证伪结论：grep `sync()|fsync|tmp` 于本类与 `cpp/vt/` 仅文件级 sync 与 tmp 命名，无双缓冲/覆盖式 rename/目录 fsync/启动 tmp 回收，故非设计如此。
- 修复方向：tmp 与目标同目录并直接 rename 覆盖 target，写入后对 snapshotDir 做 fsync。

### [P1] 同一 UUID 并发快照共用固定 `.snap.tmp`，交错后目标快照被删
- 位置：`app/src/main/java/com/marks/terminal/state/TerminalScrollbackManager.kt:200`、`:217-231`、`:288-295`；`state/TerminalAppState.kt:391-404`；`service/DebugSelfTestRunner.kt:117`
- 前置：同一实例、同一 UUID alive，`saveAllSnapshotsNow` 无协程互斥
- 操作序列：协程 A（onStop）与 B（DebugSelfTestRunner）遍历到同一 UUID → A 写 tmp 并 sync，B 截断重写 → A `:222/:223` 删目标并 rename 成功，B `:222` 删掉刚改名目标、`:223` 因 tmp 不存在返回 false → `:291` 无差别删 `.snap.tmp`
- 实际表现：`<uuid>.snap` 最终不存在，`saveSnapshot` 返回 false，`loadSnapshot` 返回 null，恢复退化。
- 证据点：`:200` 固定名 `"$safeName.snap.tmp"`；`:222-223` delete+rename 非原子；`:291` 删除全部 `.snap.tmp`；`TerminalAppState.kt:391` 每次独立 launch。
- 自证伪结论：grep `synchronized|Mutex|withLock` 于 `TerminalAppState.kt:391-405` 与 `TerminalScrollbackManager.kt:187-295` 零命中，故非设计如此。
- 修复方向：tmp 文件名带唯一后缀并为快照保存加互斥锁。

### [P1] 双份元数据均损坏后进入只读降级，此后写入被静默丢弃
- 位置：`app/src/main/java/com/marks/terminal/state/SessionMetaStore.kt:108-148`（`:109`/`:128-130`/`:139-141`/`:115`/`:84`）
- 前置：`session_meta_snapshot_v1` 与 `_v1_backup` 同时不可解析，实例已创建
- 操作序列：`put` → `get`/`setLastActiveUuid`/`pruneExcept` → 杀进程 → 新实例 `get`
- 实际表现：`:128-130` 置 `degradedReadOnly=true`；`writeSnapshot`（`:139-141`）只改内存不落盘，所有变更只存内存，重启后丢失，改名/最后活动/工作目录永久丢失。
- 证据点：`:128-130` `degradedReadOnly=true`；`:139-141` 只写内存；`:115` 的 `KEY_META_CORRUPT_RAW` 无消费方。
- 自证伪结论：grep `degradedReadOnly|CORRUPT_RAW` 全仓仅本类，无重置/重试/消费该 key 代码，故非设计如此。
- 修复方向：降级时清除损坏 key 并重建空快照或提供恢复路径，避免永久静默丢弃写入。

### [P1] persist 播种失败仍写 `.marks-seeded`，半截 persist 被永久绑定
- 位置：`app/src/main/java/com/marks/terminal/service/RootfsInstaller.kt:272-296`（`:277`/`:279`/`:281`）；`cpp/rootd/rootd_mount.c:70-118`、`:110-114`
- 前置：全新安装或 marker 缺失，`persist/root` 空或部分，磁盘空间不足或 cp 失败
- 操作序列：`ensurePersistSeeded` → `:279` `cp ... || true` 因 ENOSPC 失败 → `:281` marker 仍创建 → 守护 `setup_container_mounts` 见 marker 跳过补种并 bind 半截 persist
- 实际表现：`/root` 缺失的 dotfile 永久缺失，`copy_dir_tree`（`:70-100`）对失败静默 continue、深度>16 静默截断也写 marker。
- 证据点：`:279` `|| true`；`:281` marker 无条件创建；`:277` marker 存在即跳过；`rootd_mount.c:110-114`。
- 自证伪结论：grep `.marks-seeded` 仅命中上述两文件，无失败删 marker 或校验播种结果分支，故非设计如此。
- 修复方向：cp 失败时删除 marker 并返回错误，禁止用 `|| true` 吞掉播种失败。

### [P1] `dd of=` 只识别 `/dev` 目标，写受保护非设备路径不受拦截
- 位置：`app/src/main/cpp/rootd/rootd_hostexec.c:326-336`、`:443-447`；Kotlin `service/RootSecurityManager.kt:172-180`、`:286-289`
- 前置：host-exec.sock 可达，存在 root 可写的受保护路径
- 操作序列：`asu dd if=/dev/zero of=/data/data/com.victim/files/secret bs=4096 count=1`
- 实际表现：`of=/data/data/...` 不匹配 `/dev`，`saw_of_dev` 不置位，`dd` 不在破坏动词表，`has_destructive_verb=false`；虽 `:344-351` 记为 `has_protected_ref`，但 `:446` 合取不成立，以 root 覆写目标。
- 证据点：`:331-333` `of=` 仅匹配 `/dev`；`:444` `saw_dd && saw_of_dev`；`:446` 合取；动词表 `:40-48` 无 dd/cp/tee。
- 自证伪结论：另一实现 `RootSecurityManager.kt:172-180` 逻辑同，`RootSecurityManagerTest.kt:36` 仅测 `of=/dev/block/by-name/boot` 命中分支，故非设计如此。
- 修复方向：dd 目标识别扩展到所有受保护路径前缀，而不只 `/dev`。

### [P1] 中文 composing 状态下退格删除已提交的 shell 字符
- 位置：`app/src/main/java/com/marks/terminal/ui/terminal/TerminalImeBridge.kt:506-538`（`:513-517`、`:535`），守卫 `:37-38`
- 前置：普通 shell 提示符、已提交 `echo `、光标末尾；中文 IME composing `ni`，无活动选择
- 操作序列：输入 `echo ` → 切中文 IME 拼音 `ni`（composing）→ 按退格触发 `deleteSurroundingText(1,0)` → 候选"你"上屏
- 实际表现：composing 串整段清空，同时一个 `KEY_BACKSPACE` 写入 PTY 删除已提交空格，命令行变成 `echo你` 而非 `echo 你`；删 N 个 composing 字符误删 N 个已提交字符。
- 证据点：`:514-517` 清空 composingText；`:535` 硬编码 `composingEmpty = true`；`:38` `if (beforeLength<=0 || !composingEmpty) return false` 的守卫被绕过；`TerminalViewInputTest.kt:43` 断言 `composingEmpty=false` 不发退格证明设计意图。
- 自证伪结论：composing 串只在 canvas 绘制不入 PTY，bridge 从不传 `false`，`deleteSurroundingTextInCodePoints`（`:556-558`）也转发同逻辑，无上游区分，故非设计如此。
- 修复方向：composing 非空时退格只清 composingText，不向 translator 传 `composingEmpty=true` 发退格。

### [P1] 单行超大文本（>2MiB）提交时主线程阻塞约 2 秒且尾部字节静默丢失
- 位置：`app/src/main/java/com/marks/terminal/ui/terminal/TerminalImeBridge.kt:209-218`；`vt/GhosttySession.kt:163-164`；`cpp/vt/marks_vt_session.c:20-43`、`:365-379`
- 前置：primary screen、无 bracketed paste、socket 已连、PTY ring 2MiB，IME `commitText` 提交约 3MiB 单行文本
- 操作序列：`commitText` → `handleCommitText` → `commitPlainText` → `sendKey` 编码失败 → 回退 `writeBytes` → `nativeWriteBytes`
- 实际表现：`vt_write_all_fd` 固定 2000ms 截止（`:22`/`:29`），ring 来不及消费时返回 -1，`nativeWriteBytes` 返回 JNI_FALSE（`:378`），但 `TerminalImeBridge.kt:214/:217` 忽略返回值；UI 线程卡死最长 2 秒、尾部未进 PTY、无错误提示。
- 证据点：`marks_vt_session.c:22` deadline 2000ms、`:29` return -1、`:375` 同步写；`TerminalImeBridge.kt:213-214` 丢弃布尔返回值。
- 自证伪结论：`pasteClipboard` 走 IO 但 IME commit 路径不走，`commitPlainText` 直接同步写、无协程/分片/重试，故非设计如此。
- 修复方向：commitPlainText 走 IO 协程分片写入，并按 writeBytes 返回值重试或提示用户。

### [P2] Bridge 关闭竞态：pool shutdown 后 `execute` 抛异常泄漏 socket/许可并杀死 accept 线程
- 位置：`app/src/main/java/com/marks/terminal/service/AndroidBridgeServer.kt:68`、`:75`、`:82`、`:94`、`:99-106`
- 前置：bridge 运行中、线程池满或在途，`stop()` 即将执行
- 操作序列：并发 ≥8 请求使 acceptLoop 处 `tryAcquire` 与 `pool.execute` 之间 → `am startservice ... ACTION_REBIND_BRIDGE` → `stop()` 执行 `shutdownNow()` → `:99` `pool.execute` 抛 `RejectedExecutionException`
- 实际表现：已 accept 的 client 未关闭（关闭在 lambda 的 `finally :104`，lambda 未运行），FD 占至进程结束；`:103` 许可未 release，并发从 8 递减；异常从 acceptThread 逃逸，bridge 停止接受连接。
- 证据点：`:94` tryAcquire；`:99-106` release/close 都在 lambda 内；`:75` shutdownNow；`:82` 检查与 `:99` 间窗口。
- 自证伪结论：`client.close()` 仅 `:91/:96/:104` 三处，前两处不覆盖 execute 异常分支，`stop()` 不登记未入池 client，故非设计如此。
- 修复方向：catch `RejectedExecutionException` 时 close(client) 并 release 许可，由 stop() 统一关闭已 accept 未入池的 client。

### [P2] host-exec v2 构造端允许 argc>256，解析端静默 `_exit(1)`
- 位置：`app/src/main/cpp/asu_client.c:70`；`cpp/rootd/rootd_hostexec.c:706`
- 前置：host-exec.sock 发 `MARKS_FRAME_EXEC_PIPE_V2`，payload argc=258
- 操作序列：`asu /bin/echo $(seq 1 257)` → `exec_argc=258` → `send_exec_v2`
- 实际表现：asu 退出码保持 127、stdout/stderr 空；rootd worker 解析 `argc=258` 后 `_exit(1)`，未发 EXIT 帧也未写 STDERR；asu poll 收对端关闭后 break。
- 证据点：`asu_client.c:70` argc 无上界，仅 `:71-74` 检查总长；`rootd_hostexec.c:706` `if (argc==0||argc>256) _exit(1)`。
- 自证伪结论：检索构造端与协议常量无 `argc<=256` 约定，`rootd_is_destructive_command` 调用点在拒绝分支之后，故非设计如此。
- 修复方向：构造端 `send_exec_v2` 增加 `argc<=256` 校验并返回明确错误。

### [P2] payload_type 大小写敏感，4MiB 文本负载上限可绕过
- 位置：`app/src/main/java/com/marks/terminal/service/AndroidBridgeProtocol.kt:89-91`、`:60-62`、`:80-82`
- 前置：app-bridge.sock 监听，调用方在 UID 白名单
- 操作序列：构造 MKB2 帧，`payload_type="TEXT/plain"`、`binLen=4*1024*1024+1`；对照改小写
- 实际表现：大写时 `startsWith("text/")` 为 false 跳过 4MiB 检查，仅用 16MiB 上限校验并读入 4MiB+1；小写时同帧在 `:90` 抛 `ERR_PAYLOAD_TOO_LARGE`。
- 证据点：`:89` `if (req.payload_type.startsWith("text/") && binLen > MAX_TEXT_BYTES)`；`:61` 上限常量。
- 自证伪结论：grep 两 handler 无 payload_type 大小写归一，`:84` 解码后直接判断，官方 CLI 虽只发小写但 UID 白名单允许容器内 root 构造，故非设计如此。
- 修复方向：对 payload_type 做 lowercase 归一化后再判断 text/ 前缀。

### [P2] nativeCreate/nativeResize 的 uint16 截断：cols/rows ≥65536 回绕
- 位置：`app/src/main/cpp/vt/marks_vt_session.c:241-242`、`:266`、`:386`；`vt/GhosttySession.kt:86-87`
- 前置：可调 JNI `nativeCreate(65536,24,...)` 或构造 `GhosttySession(initialCols=65536)`
- 操作序列：`nativeCreate(65536,24,...)` → `(uint16_t)65536=0` → `ghostty_terminal_new(...,0,24)` 失败 → 返回 0 → Kotlin `check(handle!=0L)` 抛 `IllegalStateException`；`nativeResize(...,65537,...)` → 1 列
- 实际表现：65536 触发会话创建异常，65537 静默变 1 列终端，守卫只挡 0/负数未挡回绕。
- 证据点：`:241` `s->cols=(uint16_t)(cols>0?cols:80)`；`terminal.h:3108-3109` "must be greater than zero"；`:386` `uint16_t want_cols=(uint16_t)cols`。
- 自证伪结论：grep 调用链无 `coerceAtMost(65535)`，`createSessionV2` 同样不钳制，故非显式设计。
- 修复方向：JNI 层对 cols/rows 做 `coerceIn(1,65535)` 校验后再 cast。

### [P2] 删除会话后 legacy rename 键残留，apply 落盘前被杀可复活旧名称
- 位置：`app/src/main/java/com/marks/terminal/state/SessionMetaStore.kt:67-68`、`:78-87`、`:100-106`；`state/SessionLifecycleManager.kt:276`
- 前置：旧版本 `rename_<uuid>` 键仍存在，snapshot 该 entry 已删，非 degraded
- 操作序列：`metaStore.remove(uuid)` → `:75` commit 删 entry、`:85` `.apply()` 异步落盘 → 落盘前 SIGKILL → 重启 `get(uuid)`
- 实际表现：snapshot 无 entry 但 `rename_<uuid>` 非空白，`:67-68` 返回 `customName=legacyRename`，旧名称被读回。`pruneExcept` 只过滤 snapshot entries，全仓无调用方。
- 证据点：`:67-68`、`:85`（`.apply()`）、`:101-105`。
- 自证伪结论：grep `rename_` 仅 `:67/:85` 两处，无迁移清理或启动删除逻辑，故非设计如此。
- 修复方向：remove 时用 `commit()` 替代 `.apply()` 并同步清理 `rename_` 键。

### [P2] attach 失败后状态永久停留 ATTACHING
- 位置：`app/src/main/java/com/marks/terminal/state/TerminalAppState.kt:173-197`（`:190-196`）；`state/SessionLifecycleManager.kt:135-137`、`:191`
- 前置：`records[id]=DETACHED` 经 `markAttaching` 置 ATTACHING，`attachWithRecovery` 返回 `attached=false`
- 操作序列：`attachSessionWithRecovery(id)` → `attached=false` → 仅 `current.close()` 返回 null；调用点均忽略 null
- 实际表现：`records[id].state` 保持 ATTACHING、isAlive=true、UI 显示存活，但 `sessionMap[id]` 无条目，focus 转 `pendingFocusSessionId`；无超时或回退。
- 证据点：`:195-196` 失败分支只有 close；`reconcile:191` 明确保留 ATTACHING。
- 自证伪结论：调用点均忽略 null，ATTACHING 退出边只有需 attached=true 的 markAttached 与 daemon 死亡 reconcile，无定时重置，故非设计如此。
- 修复方向：attach 失败时把记录状态回退为 DETACHED 或 EXITED_ABNORMAL。

### [P2] 自然退出的退出分类硬编码 NORMAL，异常退出码与信号被丢弃
- 位置：`app/src/main/java/com/marks/terminal/state/TerminalAppState.kt:219`；`state/SessionLifecycleManager.kt:107-111`、`:148-153`；`cpp/rootd/rootd_pty_worker.c:408-409`
- 前置：shell 被信号杀死或非零退出，rootd 已算出真实 exit_code/exit_sig，reader EOF 触发 onClosed
- 操作序列：shell 退出 → `onClosed` → `markExited(id,0,0)`
- 实际表现：`classifyExit(0,0)` 返回 NORMAL，记录置 EXITED_CLEAN/exitCode=0/exitSig=0，UI 将退出分类显示为 NORMAL，与 daemon 的 SIGKILL/非零码不一致，持续到下次对账。
- 证据点：`:219` 传入字面量 `0,0`；`GhosttySession.kt:36/78` onClosed 不携带退出参数。
- 自证伪结论：唯一写回真实退出码的 `reconcile`（`:206-207`）只在 `ensureInitialSession` 调用，onClosed 链路无参数可传，故非设计如此。
- 修复方向：onClosed 携带真实 exit_code/exit_sig，或 attach 后立即用 LIST 结果校正记录。

### [P2] `is_safe_shared_cwd` 只做词法前缀检查，cwd 可借符号链接落到容器外
- 位置：`app/src/main/cpp/rootd/rootd_hostexec.c:450-455`、`:465-472`、`:690-701`；`cpp/rootd/rootd_mount.c:246`
- 前置：容器内 root 可在 rw bind 的 host `/storage` 下建符号链接，需自定义客户端直发帧
- 操作序列：容器内 `ln -s /data/data /storage/x` → 发帧类型 8，cwd=`.../storage/x`，argv=[`ls`,`-la`]
- 实际表现：`is_safe_shared_cwd("/storage/x")` 因前缀 `/storage` 且无 `..` 返回 true；`chdir` 跟随符号链接使 cwd 变为 `/data/data`，host-root 命令在另一 App 私有目录上下文执行；`rootd_is_destructive_command` 入参只有 argv，cwd 不参与校验。
- 证据点：`:451-454` 纯 `strstr("..")`+`strncmp` 前缀；`:470` `(void)chdir(cwd)`；`:155-198` realpath 只用于命令 token。
- 自证伪结论：全仓 cwd 处理无 realpath/normalize，三个前缀长度复核无 off-by-one，`..` 检查挡字面穿越，符号链接情形无反证，故非设计如此。
- 修复方向：is_safe_shared_cwd 用 realpath 解析后按解析结果校验，不只做词法前缀比较。

### [P2] 拖动选择手柄时多指抬起把选区端点跳到第二根手指位置
- 位置：`app/src/main/java/com/marks/terminal/ui/terminal/TerminalGestureController.kt:248-266`（`:234-238`、`:259-262`）
- 前置：长按启动 END 手柄拖动，`activeHandle=END`，手指 0 按住手柄
- 操作序列：手指 0 长按拖选 → 手指 1 触屏（POINTER_DOWN）→ 先抬手指 0（POINTER_UP）→ 再抬手指 1（ACTION_UP）
- 实际表现：`POINTER_DOWN` 只清标志继续，`POINTER_UP` 在 `:249-264` 无匹配分支，两者都在 `:265` 直接 return true；手指 0 抬起后 Android 重索引，ACTION_UP 携手指 1 坐标，`:259-261` 把选区终点提交到手指 1 触点，端点跳变。
- 证据点：`:249-264` 缺 `ACTION_POINTER_UP` 分支；`:265` 无条件 return true；`:259-261` 终态取 `event.x`。
- 自证伪结论：通读全文并搜 POINTER_UP/DOWN，前者无处理，后者仅处理抽屉/长按标志，测试只直接调 begin/update/endDrag 不覆盖多点仲裁，故非设计如此。
- 修复方向：activeHandle != NONE 分支显式处理 POINTER_UP/DOWN，忽略非主指针事件。

---

## 真机验证脚本

以下命令供有设备方执行；本清单未填报任何执行结果，相关条目状态固定 PENDING。

V1（host-exec 扫描器绕过，`rmdir` 作用于只读 `/system` 下不存在目录，无破坏性）：
```
adb shell 'echo "EXEC asu -- rmdir /system/marks_v1_probe_dir" | toybox nc -U /data/data/com.marks.terminal/files/run/rootd.sock'
adb shell 'echo "EXEC asu -c '\''P=/system; rmdir $P/marks_v1_probe_dir'\''" | toybox nc -U /data/data/com.marks.terminal/files/run/rootd.sock'
adb shell 'tail -n 20 /data/data/com.marks.terminal/files/run/audit.log'
```
期望行正则：`HOSTEXEC_BLOCKED.*cmd=rmdir`（基线direct）、`HOSTEXEC_ALLOW.*cmd=/system/bin/sh`（绕过组）。状态：PENDING。

V2（persist.prev 无启动回收）：
```
adb shell 'su -c "mv /data/data/com.marks.terminal/files/persist /data/data/com.marks.terminal/files/persist.prev"'
adb shell 'am force-stop com.marks.terminal'
adb shell 'am start -n com.marks.terminal/.MainActivity'
adb shell 'sleep 15; ls -ld /data/data/com.marks.terminal/files/persist /data/data/com.marks.terminal/files/persist.prev'
```
期望行正则：`persist: No such file or directory` 且 `persist.prev: .*home`。状态：PENDING。

V3（快照 header 篡改）：
```
adb shell 'su -c "dd if=/dev/zero of=/data/data/com.marks.terminal/files/vt_snapshots/<uuid>.snap bs=1 seek=23 count=1 conv=notrunc"'
adb shell 'am force-stop com.marks.terminal'
adb shell 'am start -n com.marks.terminal/.MainActivity'
adb shell 'sleep 12; ls -l /data/data/com.marks.terminal/files/vt_snapshots/<uuid>.snap'
```
期望行正则：快照文件仍存在（未被 `discardSnapshotFile` 删除）、`byteSeq` 字段位翻转后重新落盘。状态：PENDING。

EVIDENCE_BUNDLE_END

---

## COVERAGE DEBT

1. **`libghostty-vt.so` 预编译二进制内部**：本轮仅审计 App/C 胶水层与 `include/ghostty/vt/*.h` 契约，未反汇编或动态测试 UTF-8 解码器、OSC/CSI 分派等内部逻辑。该 `.so` 风险最集中，但无源码与符号级逆向工具链，静态审计难以触达。
2. **SCM_RIGHTS FD 传递的内核/SELinux 行为**：静态确认了发送/接收与失败关闭路径，但 Android SELinux enforcing 下 socketpair 的 actual delivery、跨进程 FD 所有权无法从代码推断；资源维度子代理声明该面无有效 bug 属静态盲区而非结论。
3. **Compose 重组在高频 `onFrameDirty` 下的状态撕裂**：IME 维度只覆盖输入映射，未对 60fps 脏帧下 Compose snapshot 与 VT 双缓冲的可见性边界做逐帧推理；Compose 内部调度复杂，静态难以判定可见性时序。