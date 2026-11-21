# MarkS v3.0 阶段 0：基线与技术可行性审查报告

> 日期：2026-11-21
> 状态：只读审查完成（尚未清理工作区、尚未改动任何业务代码）
> 核验对象：`/sdcard/Claude/03-代码项目/MarkS`（基线 `d57bef8`）与当前目标真机（ARM64 Android 15，Kernel `6.6.118`）

---

## 1. 基线与工作区核对（实测证据）

- **Git HEAD**：`d57bef8`（`fix(ui): guard inline IME composing overlay by cursorVisible and match cell bg`）。
- **未提交改动（7 个文件，待批准后归档为补丁存入 `99-备份/`）**：
  - `app/build.gradle.kts`
  - `app/src/main/assets/bootstrap-marks.sh`
  - `app/src/main/cpp/marks_rootd.c`
  - `app/src/main/cpp/marks_vt_jni.c`
  - `app/src/main/java/com/marks/terminal/MainActivity.kt`
  - `app/src/main/java/com/marks/terminal/ui/ExtraKeysBar.kt`
  - `app/src/main/java/com/marks/terminal/ui/GhosttyTerminalView.kt`
- **当前代码行数审计（共 15 个业务源码文件，总计 7,757 行）**：
  - 严重超标 4 个巨文件：`GhosttyTerminalView.kt`（1,567 行）、`marks_rootd.c`（1,524 行）、`marks_vt_jni.c`（1,189 行）、`MainActivity.kt`（1,036 行），占全量代码 **68.5%**；
  - 轻微超标 1 个：`GhosttySession.kt`（383 行）；
  - 死代码 1 个：`binderfix.c`（147 行，已编译但零引用）。
- **依赖与工具链核对（核实自 `app/build.gradle.kts` 与 `docs/已核实事实.md`）**：
  - AGP `9.5.0`、Kotlin `2.2.10`、Compose BOM `2026.09.00`、`compileSdk = 37`（`minor = 2`）、`targetSdk = 36`、`minSdk = 31`、`buildToolsVersion = "37.0.0"`、NDK `30.0.16248370`、CMake `4.1.2`。
- **真机实测环境**：
  - 内核：`Linux 6.6.118-android15-8-...-4k aarch64`；
  - SELinux：`Disabled`（安全设计仍按严格权限边界与 `SO_PEERCRED` 实施，不依赖 SELinux 关闭）；
  - cgroup：已启用 `cpuset`、`cpu`、`cpuacct`、`blkio`、`memory`、`freezer`、`net_prio`；
  - 当前设备未安装旧版 `com.marks.terminal`，无残留 `marks_rootd` 进程。

---

## 2. 四项重点专项技术核验结论

### 2.1 滚屏与 VT 历史（实测 `libghostty-vt.so` 二进制符号与头文件）
通过 `nm -D app/src/main/jniLibs/arm64-v8a/libghostty-vt.so` 与 `include/ghostty/vt/{terminal,search,snapshot,formatter}.h` 实测确认：
1. **已原生编译导出的核心能力**：
   - 滚屏控制：`ghostty_terminal_scroll_viewport`（支持 `TOP`/`BOTTOM`/`DELTA`/`ROW`/`DELTA_PROMPT`）、`GHOSTTY_TERMINAL_DATA_SCROLLBAR`（`total`/`offset`/`len`）；
   - 有界内存与原生压缩：`GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES`（默认仅 10,000 字节！现 `marks_vt_jni.c:541-544` 已设为 `16 MiB / 10,000 行`）、`GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_LINES`、`ghostty_terminal_compress`（支持增量压缩 `INCREMENTAL`）、`GHOSTTY_TERMINAL_DATA_MEMORY_USAGE`（实时返回 `primary_resident_bytes` / `primary_compressed_bytes`）；
   - 原生增量搜索：`ghostty_search_new/set/get/feed/tick/run/select_next/select_prev`（含 `GHOSTTY_SEARCH_DATA_VIEWPORT_MATCHES` 视口高亮列表）；
   - **完整二进制终端快照**：`ghostty_snapshot_encode*` 与 `ghostty_snapshot_decoder_*`（支持 `GHOSTTY_SNAPSHOT_DECODER_OPT_COMPRESS_HISTORY`，可在解码恢复历史时直接按页压缩避免内存峰值）。
2. **发现的关键缺口与限制**：
   - 现有架构在 App 被系统回收后丢失 `GhosttyTerminal` 内存状态，仅靠 `marks_rootd` 的 `256 KB` 原始字节环形缓冲回放，无法保留 AI 工具的数千行历史；
   - 现有 `GhosttyTerminalView.kt` 缺少 `onGenericMotionEvent` 鼠标滚轮支持、缺少物理键盘全键位映射（`F1~F12`/功能键/组合键）、缺少「滚离底部暂停跟随 + 快捷键回底」状态机；
   - **`search.h:187` 实测限制**：`ghostty_search` 原生仅做 ASCII 大小写不敏感匹配，不含 `case_sensitive` 选项。实现 v3.0「大小写敏感开关」需用 `ghostty_search` 做高速候选检索，开启敏感模式时结合 `ghostty_formatter` 精确比对匹配片段字节。
3. **可行架构定论（VT 历史与 PTY 重连缓冲彻底分离）**：
   - **VT 历史层**：由 `libghostty-vt` 维护有界滚屏（上限如 `32 MiB` / `20,000 行` + 空闲增量压缩），负责用户浏览、搜索与 TUI 区分；
   - **PTY 重连 + 二进制快照层**：服务端每会话保留有界 **2 MiB** 原始字节重连缓冲（带单调 `byte_seq`）；App 退后台或切会话时调用 `ghostty_snapshot_encode` 异步落盘压缩快照及 `snap_byte_seq`。App 被回收重连时，若 `current_seq - snap_byte_seq <= 2 MiB`，先用 `ghostty_snapshot_decoder_decode` 完整恢复数千行历史再补播差量字节（零丢历史、零重播）；超出 2 MiB 则明确回退并标注保留范围。

### 2.2 Socket 挂载方案（实测 Android SDK API 与内核行为）
通过 `javap -cp /root/android/sdk/platforms/android-36/android.jar` 与本机内核 Python 实测确认：
1. **Android SDK 关键陷阱（已规避）**：
   - `android.net.LocalServerSocket(String)` 只监听 **Abstract 命名空间**（无法挂载进 chroot，且全机可见）；
   - 正确做法：通过轻量 JNI 创建文件系统 `AF_UNIX` 服务端套接字（`unlink` + `socket` + `bind` + `chmod 0660` + `listen`），将 `FileDescriptor` 交给 `LocalServerSocket(FileDescriptor)`，accept 得到的 `LocalSocket` 原生具备 **`getPeerCredentials()`（`SO_PEERCRED` 拿 `pid/uid/gid`）** 与 **`getAncillaryFileDescriptors()`（`SCM_RIGHTS`）**。
2. **目录挂载 vs 单文件挂载陷阱（已规避）**：
   - 若直接 `MS_BIND` 单个 `app-bridge.sock` 文件，一旦 App 重启重建新套接字 inode，容器内挂载点会永久悬空报 `ECONNREFUSED`；
   - 正确做法：建立独立目录 `<filesDir>/run/bridge/`（与 `<filesDir>/run/rootd.sock`、`<filesDir>/run/host/` 完全分离），将 **目录** `MS_BIND` 到容器 `/run/marks/bridge/`。App 重启重建 `app-bridge.sock` 容器立即无感重连，且容器零权限接触 `rootd.sock`。
3. **内核实测结果**：本机 `AF_UNIX` 文件系统套接字 + `SO_PEERCRED` 实测通过（返回真实 `pid/uid/gid`）。

### 2.3 Root 安全边界审查（`asu` 与 `app-bridge.sock`）
1. **诚实边界判定**：Ubuntu 容器内用户本身以 `uid 0` 运行，且用于 Android 开发调试，`asu` 必然是高权限通道，不能误当成普通无害命令。
2. **四道强制安全防线**：
   - **连接源身份核验**：`host-exec.sock` 校验 `SO_PEERCRED` 必须 `uid == 0` 且 `/proc/<pid>/ns/mnt` 与 MarkS 容器挂载命名空间一致，拒绝宿主机外部进程连接；`app-bridge.sock` 校验 `uid == 0 || uid == app_uid`，拒绝其他 Android App；
   - **零 shell 拼接与高危禁区拦截**：`asu -- <bin> <args...>` 与 17 个安卓包装命令直传 `execvp`；`rootd_hostexec.c` 强制拦截直接操作 `/dev/block/*`、`mkfs`、`dd of=/dev/...`、改写 `/system|/vendor|/product|/odm|/apex` 挂载或删除底层分区的破坏性调用；
   - **路径穿越与符号链接逃逸防护**：`AndroidBridgeServer` 与 `marks-bridge` 全部采用 `realpath()` + `O_NOFOLLOW` 校验，严禁越权读取其他 App `/data/data/*` 目录，文件导出/导入坚持临时文件 + 原子 `rename()`；
   - **限流、超时、去重与脱敏审计**：`app-bridge.sock` 带 `protocol_version`、`request_id`（防重复执行非幂等操作）、单载荷上限、并发上限与超时；高危 `asu` 调用写入独立轮转审计日志（严禁记录 SSH 私钥/Token/代理密码等敏感内容）。

### 2.4 容器数据持久化布局与命名空间回收（实测 Ubuntu 镜像包结构）
通过 `tar -tzf app/src/main/assets/ubuntu-base-26.04.1-base-arm64.tar.gz` 实测确认：
- 镜像内 `/root` 仅含 `.bashrc`、`.profile`，`/home` 为空，`/usr/local` 仅含标准空目录骨架，`/etc/resolv.conf` 为普通文件。
- **推荐分层挂载布局（不破坏 Ubuntu 原始包结构）**：
  - `A. 基础根文件系统`：`<filesDir>/rootfs/`；
  - `B. 用户持久化目录`：`<filesDir>/persist/{root,home,usr_local}`（首次为空时从刚解压的 `rootfs` 复制种子文件，之后由 `rootd_mount.c` `MS_BIND` 覆盖挂载至容器 `/root`、`/home`、`/usr/local`）；
  - `C. 临时运行目录`：容器 `/run`（`tmpfs`）、`/tmp`、`<filesDir>/run/`；
  - `D. Android 共享目录`：`/sdcard`、`<filesDir>/shared` → `/tmp/marks-shared`、`<filesDir>/run/net` → `/run/marks/net`（`/etc/resolv.conf` 软链指向此处，实现零 `su` 原子更新 DNS）。
- **命名空间与进程树回收机制**：
  - 现 `marks_rootd.c:402-443` 的 `start_namespace_holder` 缺 `PR_SET_PDEATHSIG(SIGKILL)` 且 `RootfsInstaller.kt:67,130` 用 `kill -9` 杀守护，会遗留孤儿命名空间进程；
  - 重构后采用 **可恢复双层会话模型（待用户拍板）**：若需支持「`marks-rootd` 守护重启后仍恢复存活会话」，每个会话由极简独立子进程（`marks-pty`，`setsid()` 脱离守护进程组，持有 PTY master FD + 2 MiB 环形缓冲 + 独立控制套接字 `<filesDir>/run/sessions/sess-<uuid>.sock`）托管；`marks-rootd` 重启后扫描并重新纳管存活会话。关闭会话时递归遍历宿主机 `/proc` 子树彻底清理整个进程树；重置容器时先发 `SIGTERM` 清理全部 `marks-pty`、命名空间持有进程与 `marks-rootd` 再兜底确认零残留。

---

## 3. 新增功能对原架构与锁定 UI 的冲突检查（需用户拍板）

1. **锁定极简 UI（§2.2）vs 新增功能入口**：
   - `13-marks-locked-spec.html` 锁定主屏零顶栏零附加按钮、设置仅 3 项；
   - 新增「终端搜索」「快速回底」「三类重置/备份恢复」「震动开关」「代理配置」「诊断导出」必须约定入口位置，防止违反 §2.2。
2. **「守护进程重启后恢复存活会话」（§3.2 #5）**：
   - Linux 下 PTY master FD 随持有进程消亡，单进程 `marks-rootd` 重启必然导致 `SIGHUP` 杀会话；必须确认是否采用「控制面 `marks-rootd` + 极简独立每会话 `marks-pty` 托管进程」双层架构。
3. **工作区 7 个未提交补丁归档许可**：
   - 按阶段 0 硬约束「未经用户批准不得清理或覆盖原有工作区」，需你明确批准将其导出补丁归档到 `99-备份/` 并重置源码至干净基线 `d57bef8`。
