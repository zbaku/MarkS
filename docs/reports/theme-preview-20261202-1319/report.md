# 主题设置 ANSI 预览去网格与收尾验证

- 日期：2026-12-02 13:19
- 包名：com.marks.terminal
- APK：`/dev/marks-build/app/build/outputs/apk/debug/app-debug.apk`（`testDebugUnitTest` + `assembleDebug` BUILD SUCCESSFUL）
- 源码一致性：宿主 `app/src/.../ThemeSettingsScreen.kt` 与构建树 `/dev/marks-build` 的 SHA-256 一致
  - `f197d2c49b44a4ff4c08a6695f3a1c0c6851c75f8a639978951e82d69897806a`

## 本次接手的剩余项

1. 安装最新 Debug APK（含 Canvas 无缝 ANSI 色条修复）
2. 真机验证设置页预览色条无网格、三套主题联动正常
3. 清理测试临时文件与会话，恢复 Midnight 主题

## 真机验证结果

- Settings 页已无“终端字体”“重置终端”（仅保留“重置 Ubuntu 容器”），见 `settings-no-font-no-reset-terminal.png`
- Theme 设置页的“标准 / 高亮”ANSI 色条及 71% 进度条均为连续实色，无字符间隙网格：
  - `theme-midnight-seamless-bars.png`
  - `theme-tokyo-night-seamless-bars.png`
  - `theme-paper-seamless-bars.png`
- 切换三套主题时，界面、终端配色、ANSI 色条、光标样式同步变化
- 256 色 / 真彩色：沿用本轮改造后的 93/93 Display-P3 像素断言通过结果（MAX_DIFF=1）
- 收尾状态：Midnight 主题、单一干净会话、0 crash / 0 stall，见 `terminal-final-clean.png`
- 设备临时文件 `/data/local/tmp/v*.png`、`marks-debug.apk` 已清理

## 截图

| 文件 | 说明 |
| --- | --- |
| settings-no-font-no-reset-terminal.png | 设置页（无终端字体、无重置终端） |
| theme-midnight-seamless-bars.png | Midnight 主题预览无缝色条 |
| theme-tokyo-night-seamless-bars.png | Tokyo Night 主题预览无缝色条 |
| theme-paper-seamless-bars.png | Paper 主题预览无缝色条 |
| terminal-final-clean.png | 最终干净终端状态 |
