# 高频光栅渲染真机模拟验证报告

- 时间：2026-12-02 02:46–02:51 CST
- 设备：真机（Android 16 / arm64 / MIUI），宿主已 root
- 被测：MarkS v2.0.0（versionCode=3，DEBUG 构建），包名 `com.marks.terminal`
- 被测模块：`ui/terminal/BoxDrawingRenderer.kt` —— 程序化像素渲染 Box Drawing (U+2500..257F)、Block Elements (U+2580..259F)、Braille (U+2800..28FF)
- 结论：**PASS**（高频刷新下渲染正确、稳定，无崩溃/卡顿）

## 方法

通过 `hostsh` 向 MarkS 真机终端会话注入脚本 `raster_drill.py`，生成 360 帧高频 TUI 刷新流，
每帧混合输出三类程序化光栅字符（box 框线 ┌─┐│└┘├┼、块元素进度条 █░、盲文Spinner ⠿⣿⠧），
输出压力约 119 fps（360 帧 / 3.02s）。渲染期间采集：

- 6 张连续 `screencap` 截图（哈希两两不同，证明画面持续刷新）
- `dumpsys gfxinfo com.marks.terminal framestats` 帧统计
- `app.log` / crash 文件 / stall 文件计数

## 证据

| 项 | 结果 |
|---|---|
| 输出帧率 | 360 帧 / 3.020s = **119.2 fps** |
| 实际渲染帧数（`gfxinfo`） | 1214 帧 |
| Janky frames | **1 (0.08%)**（legacy 10 / 0.82%） |
| p50 / p90 / p95 / p99 帧时 | 6 / 8 / 9 / 15 ms |
| Missed Vsync | 0 |
| Slow UI thread | 1 |
| Slow issue draw commands | 1 |
| Slow bitmap uploads | 0 |
| crash 文件数 | 0 |
| stall 文件数 | 0 |
| 截图哈希 | 6 张两两不同，画面随帧号连续变化 |

### 渲染正确性（截图人工核对）

- `raster-run1.png`（f=0003）：框线完整，块元素进度条为灰底 ░，盲文 Spinner 点阵清晰。
- `raster-run3.png`（f=0169）：进度条推进到中途，█/░ 边界连续；`├┼──┤` 交叉点对齐；盲文 ⠿⣿ 点阵无缺失；**未见 1px 接缝、双宽偏移或重叠**。
- `raster-run6.png`：末段帧，渲染保持一致。

> 注：截图中个别字符行（如 `│ ┬┴├┤┼│─…`）超出框宽并自动换行，是测试脚本单行 46 字符超过终端 40 列所致，
> 属测试脚本排版问题，不是渲染缺陷；框体本身（40 列）全程对齐。

## 判定

高频光栅渲染在真机上**正确且稳定**：

1. 三类程序化字符（box / block / braille）在 ~119 fps 输出压力下均正确绘制，无接缝、错位、乱码。
2. 渲染管线健康：Janky 0.08%、0 missed vsync、p99 15ms。
3. 无 crash、无主线程 stall，连续 6 帧画面持续更新，无卡死。

## 附件

- `raster_drill.py`：高频渲染注入脚本
- `raster-run1.png` ~ `raster-run6.png`：连续 6 帧真机截图
- `gfxinfo.txt`：完整帧统计
