# 增强版：动态彩色高频光栅渲染真机压力验证报告

- 时间：2026-12-02 02:58–03:02 CST
- 设备：真机（Android 16 / arm64 / MIUI），宿主已 root
- 被测：MarkS v2.0.0（versionCode=3，DEBUG），包名 `com.marks.terminal`
- 被测模块：`ui/terminal/BoxDrawingRenderer.kt`
- 结论：**PASS**（61 秒 / 2400 帧 / 满屏动态彩色压力下渲染正确、稳定、无崩溃卡顿）

> 本次是针对上一轮（`raster-20261202-0250`，3 秒 / 360 帧 / 单色）反馈"时间太短、渲染太少、不是动态彩色"的增强复测。

## 方法

通过 `hostsh` 向 MarkS 终端会话注入 `raster_color_drill.py`，生成 **2400 帧 / 61.4 秒**
高频 TUI 刷新流（39.1 fps），每帧重绘满屏内容：

- **动态彩色**：标题与框线用 ANSI 真彩色 RGB（逐帧流动），网格用 ANSI-256 色（按行+帧流动），块进度条用逐段 RGB 渐变
- **渲染量**：满屏 26 行 × 36 列 box-drawing 网格（┬┴├┤┼│─ 密铺），每 6 行一条 `├┼──┤` 分隔；彩色块元素进度条 █░；盲文 Spinner ⠿⣿⠧
- **Paint 状态压力**：每帧切换前景/背景色并 `\033[0m` 重置，检验 `BoxDrawingRenderer.draw()` 对 `paint.color/style/strokeWidth/strokeCap/alpha` 的保存-恢复

采集：13 张连续 `screencap`（首帧验证 + 每 5 秒一张 ×12）、`dumpsys gfxinfo framestats`、crash/stall 文件计数。

## 关键数据

| 项 | 结果 |
|---|---|
| 脚本输出 | 2400 帧 / 61.4s / 39.1 fps（`COLOR_DRILL_DONE`） |
| 实际渲染帧数（`gfxinfo`） | 17166 帧 |
| Janky frames（deadline 口径） | **0（0.00%）** |
| Janky frames（legacy 口径） | 8320（48.47%）* |
| 50th / 90th / 95th / 99th 帧时 | 8 / 12 / 13 / 14 ms |
| Missed Vsync | 0 |
| Slow UI thread | 0 |
| Slow bitmap uploads | 0 |
| Slow issue draw commands | 0 |
| crash / stall 文件 | 0 / 0 |
| 13 张截图哈希 | 两两不同，画面随帧号连续变化 |

\* legacy 口径按固定 16.7ms 阈值统计，在 120Hz 屏 + 39fps 输出压力下会偏高；以 deadline 口径（0）和 p99=14ms、0 missed vsync 为准，实际无掉帧。

## 渲染正确性（截图人工核对）

- `real-verify.png`（f=0117）：蓝色彩虹初始帧，满屏网格、进度条、盲文点阵齐全。
- `real-6.png`（f=1311）：31 秒中间帧，标题粉、网格多色流动、进度条粉、盲文紫；框线对齐，无 1px 接缝、无双宽偏移、无串色/乱码。
- `real-12.png`（f=2399→DONE）：末帧，紫色标题、彩虹网格、淡紫进度条，渲染保持稳定；显示 `COLOR_DRILL_DONE frames=2400 elapsed=61.4 fps=39.1`。
- 13 张截图颜色逐帧变化，动态彩色生效。

## 判定

高频动态彩色光栅渲染在真机上**正确且稳定**：

1. 2400 帧 × 满屏 26 行彩色字符 ≈ 6 万+ 字形绘制，全程颜色正确流动，无渲染错误。
2. 渲染管线健康：deadline Janky 0%、0 missed vsync、0 slow UI/draw、p99 14ms。
3. 61 秒持续压力无 crash、无主线程 stall，画面连续刷新无卡死。

## 附件

- `raster_color_drill.py`：动态彩色高频渲染注入脚本
- `real-verify.png` + `real-1.png`~`real-12.png`：13 张连续真机截图
- `gfxinfo.txt`：完整帧统计
