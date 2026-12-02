# 多会话 / 多 agent 并发 + 前后台切换 真机压力验证报告

- 时间：2026-12-02 03:12–03:16 CST
- 设备：真机（Android 16 / arm64 / MIUI），宿主已 root
- 被测：MarkS v2.0.0（DEBUG），包名 `com.marks.terminal`
- 结论：**PASS**（多会话 + 多 agent 并发 + 高频渲染 + 前后台切换下，无卡顿/崩溃/卡死/ANR；掉帧指标健康）

> 全程只读：未修改 app 源码、未加任何功能；负载通过 `/sdcard` 上独立脚本注入，采集只用只读命令。

## 场景与方法

1. **多会话**：通过顶栏「+」按钮新建会话，最终同时存在 5 个 PTY 会话（日志确认 `pty-io-s1..s5.log`）。
2. **多 agent 并发**：会话 A 通过 `agent_stress.sh 90` 启动 3 个后台 agent：
   - CPU 抢占循环；文件读写轮询（40 文件轮转，每次 4KiB）；文本洪流（驱动 VT 解析）。
   - 日志确认 `AGENTS_STARTED pids=10559,10560,10562` → `AGENTS_DONE`（跑满 90s）。
3. **高频渲染**：另一会话前台运行 `raster_color.py`（2400 帧 / 61s / 39fps 满屏动态彩色 box-drawing）。
4. **并发读写**：上面 agent2 持续写/读 `/sdcard/agent-stress/f*`。
5. **前后台切换**：测试循环 6 轮，每轮 `KEYCODE_HOME` 切后台 2s → `am start` 切回前台 2s，共 12 次前后台转换。
6. **会话切换**：额外 8 次会话标签点击（A/B 标签交替），验证多会话切换稳定性。

采集：`dumpsys gfxinfo framestats`、crash/stall 文件计数、ANR 目录、20+ 张截图（前台帧/切回帧/切换帧）、`app.log`。

## 关键数据

| 项 | 结果 |
|---|---|
| 渲染帧数（并发+前后台期间） | 12582 帧 |
| Janky frames（deadline 口径） | **0（0.00%）** |
| Janky frames（legacy 口径） | 958（7.61%）* |
| 50th / 90th / 95th / 99th 帧时 | 5 / 7 / 9 / 16 ms |
| Missed Vsync | 0 |
| Slow UI thread / bitmap upload / draw command | 0 / 0 / 0 |
| crash 文件 | 0 |
| stall 文件（主线程卡死） | 0 |
| 本次测试窗口内新增 ANR | 0 |
| 前台截图哈希（6 张） | 两两不同，画面持续刷新 |
| 切回后截图哈希（6 张） | 两两不同，渲染均正常恢复 |
| 会话切换截图（8 张） | 呈现不同会话画面，切换正常 |

\* legacy 口径按固定 16.7ms 阈值统计，高刷屏 + 并发压力下偏高；以 deadline 口径（0）与 p99=16ms、0 missed vsync 为准。

## 稳定性判定

- **无卡顿**：deadline Janky 0%、p99 16ms、0 slow UI/draw command。
- **无崩溃**：crash=0；`app.log` 无新异常。
- **无卡死**：stall=0；主线程 watchdog 未触发。
- **无 ANR**：ANR 目录唯一的 `temp_anr_...02:42...` 属于 `com.phoenix.read:push`（另一 App），早于本次测试窗口（03:13+），与 MarkS 无关。
- **前后台切换正常**：每次切回前台后彩色渲染都恢复（截图哈希两两不同，见 `conc-bg-*.png`），无黑屏/残影/错位。
- **多会话切换正常**：标签切换后画面随会话变化，无错乱。

## 附件

- `gfxinfo.txt`：帧统计
- `conc-fg-1..6.png`：前台帧
- `conc-bg-1..6.png`：切回前台后帧（含 `conc-bg-4.png` 显示 `raster_color.py` 标签 + 完整彩色渲染，证明切换后恢复）
- `conc-tabA-1..4.png` / `conc-tabB-1..4.png`：会话标签切换帧
- `agent_stress.sh`：并发 agent 负载脚本
