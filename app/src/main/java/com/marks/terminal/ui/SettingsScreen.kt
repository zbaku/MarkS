package com.marks.terminal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marks.terminal.BuildConfig
import com.marks.terminal.service.LogsSummary
import com.marks.terminal.vt.CursorEffect
import com.marks.terminal.vt.CursorShape
import com.marks.terminal.vt.TerminalTheme
import com.marks.terminal.vt.ThemeAppearance
import java.util.Locale

object SettingsSpec {
    val sectionTitles: List<String> = listOf(
        "终端显示",
        "输入与交互",
        "容器与诊断",
    )

    val quickToolbarLabels: List<String> = listOf(
        "切换系统键盘",
        "设置",
    )

    fun formatBytesCompact(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
        }
    }
}

private enum class SettingsConfirmDialog {
    RESET_UBUNTU,
    CLEAR_LOGS,
}

/**
 * Full-screen SettingsScreen styled cleanly with MarksTheme dynamic palette (3 clean grouped sections).
 * Overlays above GhosttyTerminalView without detaching or restarting PTY sessions.
 */
@Composable
fun SettingsScreen(
    vibrationEnabled: Boolean,
    rawPtyRecording: Boolean,
    appearance: ThemeAppearance,
    initialOpenThemeSettings: Boolean = false,
    isRootdHealthy: Boolean,
    isBridgeListening: Boolean,
    activeSessionCount: Int,
    logsSummary: LogsSummary?,
    isBusy: Boolean,
    onBack: () -> Unit,
    onSelectTheme: (TerminalTheme) -> Unit,
    onSelectCursorShape: (CursorShape) -> Unit,
    onSelectCursorEffect: (CursorEffect) -> Unit,
    onTogglePureBlackOled: (Boolean) -> Unit,
    onToggleVibration: (Boolean) -> Unit,
    onToggleKeyboard: () -> Unit,
    onToggleRawPtyRecording: (Boolean) -> Unit,
    onClearLogs: () -> Unit,
    onResetUbuntu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MarksTheme.colors
    var pendingDialog by remember { mutableStateOf<SettingsConfirmDialog?>(null) }
    var showThemeSettings by remember(initialOpenThemeSettings) { mutableStateOf(initialOpenThemeSettings) }

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.terminal)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {}
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // 44dp Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(MarksTheme.settingsHeaderHeight)
                    .padding(start = 6.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    MarksIconButton(
                        icon = MarksIconKind.Back,
                        contentDescription = "返回终端",
                        onClick = onBack,
                    )
                    Text(
                        text = "设置",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.text,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(colors.shape)
                        .background(colors.surfaceElevated)
                        .border(0.5.dp, colors.borderSubtle, colors.shape)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "v${BuildConfig.VERSION_NAME} · Ubuntu 26.04",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colors.textDim,
                    )
                }
            }

            MarksDivider()

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Group 1: 终端显示
                item(key = "display") {
                    MarksSectionCard(title = SettingsSpec.sectionTitles[0]) {
                        MarksSettingRow(
                            icon = MarksIconKind.Palette,
                            title = "终端主题",
                            subtitle = "${appearance.theme.name} · ${appearance.cursorShape.label} · ${appearance.cursorEffect.label}",
                            onClick = { showThemeSettings = true },
                            trailing = {
                                MarksVectorIcon(
                                    kind = MarksIconKind.ChevronRight,
                                    tint = colors.icon,
                                    size = 15.dp,
                                )
                            },
                        )
                    }
                }

                // Group 2: 输入与交互
                item(key = "input") {
                    MarksSectionCard(title = SettingsSpec.sectionTitles[1]) {
                        MarksSettingRow(
                            icon = MarksIconKind.Vibrate,
                            title = "扩展键触感震动",
                            subtitle = "按下底部 14 键时触发轻量震动",
                            onClick = { onToggleVibration(!vibrationEnabled) },
                            trailing = {
                                MarksSwitch(
                                    checked = vibrationEnabled,
                                    onCheckedChange = onToggleVibration,
                                )
                            },
                        )
                        MarksDivider(modifier = Modifier.padding(horizontal = 12.dp))
                        MarksSettingRow(
                            icon = MarksIconKind.Keyboard,
                            title = "切换系统软键盘",
                            subtitle = "返回终端并强制呼出 / 收起输入法",
                            onClick = onToggleKeyboard,
                            trailing = {
                                MarksButton(
                                    label = "切换",
                                    compact = true,
                                    onClick = onToggleKeyboard,
                                )
                            },
                        )
                    }
                }

                // Group 3: 容器与诊断
                item(key = "container") {
                    val totalLogBytes = logsSummary?.let {
                        it.appLogBytes + it.ioLogBytes + it.auditLogBytes + it.ptyLogBytes
                    } ?: 0L
                    val crashCount = logsSummary?.crashCount ?: 0
                    val stallCount = logsSummary?.stallCount ?: 0

                    MarksSectionCard(title = SettingsSpec.sectionTitles[2]) {
                        if (isBusy) {
                            Text(
                                text = "正在执行容器重置操作，请稍候…",
                                fontSize = 11.5.sp,
                                color = colors.accent,
                                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp),
                            )
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 4.dp)
                                .clip(colors.shape)
                                .background(colors.surfaceElevated)
                                .border(0.5.dp, colors.borderSubtle, colors.shape)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(if (isRootdHealthy) colors.success else colors.danger),
                                )
                                Text(
                                    text = "marks-rootd ${if (isRootdHealthy) "运行中" else "未响应"}  ·  Bridge ${if (isBridgeListening) "已监听" else "未监听"}",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.keyLabel,
                                )
                            }
                            Text(
                                text = "活跃会话 $activeSessionCount  ·  日志 ${SettingsSpec.formatBytesCompact(totalLogBytes)}  ·  崩溃 $crashCount  ·  卡顿 $stallCount",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = colors.textDim,
                            )
                        }

                        MarksSettingRow(
                            icon = MarksIconKind.Record,
                            title = "PTY 原始 I/O 录屏",
                            subtitle = "默认关闭，开启后实时写入 pty-io-s*.log",
                            onClick = { onToggleRawPtyRecording(!rawPtyRecording) },
                            trailing = {
                                MarksSwitch(
                                    checked = rawPtyRecording,
                                    onCheckedChange = onToggleRawPtyRecording,
                                )
                            },
                        )
                        MarksDivider(modifier = Modifier.padding(horizontal = 12.dp))
                        MarksSettingRow(
                            icon = MarksIconKind.Trash,
                            title = "诊断日志",
                            subtitle = "清理崩溃、卡顿、I/O 与原始录屏日志",
                            trailing = {
                                MarksButton(
                                    label = "清理",
                                    compact = true,
                                    onClick = { pendingDialog = SettingsConfirmDialog.CLEAR_LOGS },
                                )
                            },
                        )
                        MarksDivider(modifier = Modifier.padding(horizontal = 12.dp))
                        MarksSettingRow(
                            icon = MarksIconKind.Warning,
                            title = "重置 Ubuntu 容器",
                            subtitle = "重装 Ubuntu 26.04 LTS 并清空容器数据（保留 /sdcard）",
                            danger = true,
                            enabled = !isBusy,
                            onClick = { pendingDialog = SettingsConfirmDialog.RESET_UBUNTU },
                            trailing = {
                                MarksVectorIcon(kind = MarksIconKind.ChevronRight, tint = colors.danger, size = 15.dp)
                            },
                        )
                    }
                }
            }
        }

        if (showThemeSettings) {
            ThemeSettingsScreen(
                appearance = appearance,
                onSelectTheme = onSelectTheme,
                onSelectCursorShape = onSelectCursorShape,
                onSelectCursorEffect = onSelectCursorEffect,
                onTogglePureBlackOled = onTogglePureBlackOled,
                onBack = { showThemeSettings = false },
            )
        }
    }

    pendingDialog?.let { dlg ->
        when (dlg) {
            SettingsConfirmDialog.RESET_UBUNTU -> MarksDialog(
                icon = MarksIconKind.Warning,
                title = "确认重置 Ubuntu 容器？",
                body = "此操作将停止所有终端会话、清空容器持久化数据（/root、/home、/usr/local）并重新解压安装 Ubuntu 26.04 LTS。/sdcard 不会被触碰。",
                confirmLabel = "确认重置",
                confirmTone = MarksButtonTone.DANGER,
                onDismiss = { pendingDialog = null },
                onConfirm = {
                    pendingDialog = null
                    onResetUbuntu()
                },
            )
            SettingsConfirmDialog.CLEAR_LOGS -> MarksDialog(
                icon = MarksIconKind.Trash,
                title = "清理诊断日志？",
                body = "将清理 crash / stall / app / io / pty-io 日志文件（保留安全审计记录）。",
                confirmLabel = "确认清理",
                confirmTone = MarksButtonTone.PRIMARY,
                onDismiss = { pendingDialog = null },
                onConfirm = {
                    pendingDialog = null
                    onClearLogs()
                },
            )
        }
    }
}
