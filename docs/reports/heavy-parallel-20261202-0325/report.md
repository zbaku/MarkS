# 重型并发压力测试：5 会话同时读写/渲染/构建 —— 前台轮 + 后台轮

- 时间：2026-12-02 03:18–03:26 CST
- 设备：真机（Android 16 / 8 核 arm64 / MIUI），宿主已 root
- 被测：MarkS v2.0.0（DEBUG）
- 约束：全程只读——未改 app 源码、未加任何功能；负载脚本只在 /sdcard，采集只用只读命令
- 结论：**PASS**。这次是重型真压力（loadavg 峰值 63.5、20+ 并发进程、125 万行输出、真实 Gradle 全量重编译），app 无崩溃/卡死/ANR；前台轮出现可控的渲染压力（Janky 1.41%、p99 32ms），但未失控。

> 针对"前面压力太小"的反馈，本轮用真正的 CPU 打满(8 进程) + 大文件读写压缩 + hash 加密(4 进程) + 文本洪流 + 持续彩色渲染 + 宿主真实 Gradle 重编译，5 会话**同时**运行。

## 负载设计（5 会话同时）

| 会话 | 负载 | 脚本 | 结果 |
|---|---|---|---|
| 1 | CPU 8 核打满 110/115s | `heavy_cpu.py`（每核 1 忙进程） | HEAVY_CPU_DONE cores=8 |
| 2 | 大文件读写压缩 110/115s | `heavy_io.sh`（dd 64MB urandom + gzip + tar 循环） | HEAVY_IO_DONE rounds=13 / 10 |
| 3 | hash 加密 4 进程 115s | `heavy_hash.py`（sha256 多进程） | HEAVY_HASH_DONE procs=4 |
| 4 | 文本洪流 115s | `heavy_flood.sh`（ANSI 彩色行全速输出，驱动 VT 解析） | HEAVY_FLOOD_DONE lines=1252500 |
| 5 | 前台持续彩色渲染 | `loop_render.sh`→`raster_color.py` | 持续渲染 |
| 宿主 | 真实构建 | `/opt/gradle-9.6.0/bin/gradle clean assembleDebug --no-daemon` | **BUILD SUCCESSFUL in 1m53s, 44 tasks executed** |

注入方式：点顶栏「+」新建会话并激活 → `nohup <负载> &` → 切下一个会话，5 个负载在数秒内全部并发运行；前台轮与后台轮各注入一批。

## 前台轮（app 全程前台）

采集约 48s（8 张截图 + gfxinfo）：

| 指标 | 结果 |
|---|---|
| loadavg | 23.86 → **41.67**（1 分钟均值 27.72） |
| 渲染帧数 | 284 帧 |
| Janky frames（deadline 口径） | **4（1.41%）** |
| Janky frames（legacy 口径） | 104（36.62%） |
| p50 / p90 / p95 / p99 帧时 | 6 / 11 / 14 / **32 ms** |
| Missed Vsync | 0 |
| Slow UI thread | 4 |
| Slow bitmap upload / draw command | 0 / 0 |
| crash / stall / 新增 ANR | 0 / 0 / 0 |
| 8 张截图哈希 | 两两不同，画面持续刷新 |

前台轮**确实出现了可测的渲染压力**：在 CPU 被 8+4 个进程打满、同时 125 万行 VT 文本洪流、且宿主在真实全量编译的情况下，渲染帧出现 1.41% janky、p99 升到 32ms、主线程 slow 4 次——但无 missed vsync、无崩溃、无卡死、无 ANR，仍属可控范围。

## 后台轮（app 全程后台）

app 切到 Launcher 后台，9 次采样 × 8s ≈ 72s：

| 指标 | 结果 |
|---|---|
| loadavg 峰值 | 23 → **63.52**（1 分钟均值 37.67） |
| python3 并发进程 | 20（负载全程在跑） |
| app 进程存活 | 24503（PID 全程不变，无重启） |
| crash / stall | 全程 0 / 0 |
| 新增 ANR | 0 |
| 5 种负载 | 全部 DONE |

后台轮压力更大（loadavg 63.5），app 在后台全程存活，无崩溃、无卡死、无 ANR。

## 四类问题结论

- **崩溃（crash）**：无。两轮 crash=0，app.log 无异常。
- **卡死（stall/ANR）**：无。stall=0；ANR 目录唯一文件为 02:42 的 `com.phoenix.read:push`（另一 App），早于本次测试，与 MarkS 无关。
- **掉帧**：前台轮有轻度可控掉帧（deadline Janky 1.41%、p99 32ms、slow UI 4 次），发生在 CPU 满载 + 文本洪流 + 宿主全量编译叠加的极端压力点；0 missed vsync，未失控。后台轮无法测 UI 帧，但 app 存活稳定。
- **卡顿**：后台 72 秒持续高压下 app 无重启、无 stall。

## 附件

- `gfxinfo.txt`：前台轮帧统计
- `hv-fg-1..8.png`：前台轮截图（哈希两两不同）
- `hv-final.png`：切回前台后截图（app 正常回到提示符，无黑屏/崩溃）
- `host-build.log`：宿主真实 Gradle 全量重编译日志（BUILD SUCCESSFUL）
- `heavy_cpu.py` / `heavy_io.sh` / `heavy_hash.py` / `heavy_flood.sh` / `loop_render.sh`：负载脚本（可复现）
