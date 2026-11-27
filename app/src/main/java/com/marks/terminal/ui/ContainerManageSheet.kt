package com.marks.terminal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class ContainerBackupItemUi(
    val id: String,
    val label: String,
    val scopeLabel: String,
    val sizeLabel: String,
)

private enum class ResetConfirmKind {
    REBUILD_BASE,
    RESTORE_DEFAULT,
    CLEAR_ALL,
}

/**
 * Secondary sheet opened from Settings -> 重置 Ubuntu 容器.
 * Separates the 3 distinct container resets and provides visual backup/restore actions.
 */
@Composable
fun ContainerManageSheet(
    backups: List<ContainerBackupItemUi>,
    onRebuildBaseSystem: () -> Unit,
    onRestoreDefaultEnv: () -> Unit,
    onClearUserData: () -> Unit,
    onCreateBackup: (fullPersist: Boolean) -> Unit,
    onVerifyBackup: (String) -> Unit,
    onRestoreBackup: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    isBusy: Boolean = false,
) {
    var pendingReset by remember { mutableStateOf<ResetConfirmKind?>(null) }
    var pendingRestoreId by remember { mutableStateOf<String?>(null) }
    val cardShape = RoundedCornerShape(16.dp)
    val rowShape = RoundedCornerShape(11.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(10.dp)
            .clip(cardShape)
            .background(Color(0xFF181A22))
            .border(1.dp, Color(0x1AFFFFFF), cardShape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("容器管理与备份", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFF3F5F8))
            Text(
                text = "关闭",
                fontSize = 12.5.sp,
                color = Color(0xFF8B93A3),
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }

        if (isBusy) {
            Text(
                text = "正在执行容器或备份操作，请稍候…",
                fontSize = 11.5.sp,
                color = Color(0xFF93C5FD),
            )
        }

        ActionRow(
            title = "重建基础系统（保留用户数据）",
            subtitle = "重解 Ubuntu 根文件，保留 /root /home /usr/local",
            titleColor = Color(0xFFE2E8F0),
            shape = rowShape,
            enabled = !isBusy,
            onClick = { pendingReset = ResetConfirmKind.REBUILD_BASE },
        )
        ActionRow(
            title = "恢复默认环境",
            subtitle = "重配 MarkS 包装命令与环境，不删项目数据",
            titleColor = Color(0xFFE2E8F0),
            shape = rowShape,
            enabled = !isBusy,
            onClick = { pendingReset = ResetConfirmKind.RESTORE_DEFAULT },
        )
        ActionRow(
            title = "清除全部用户数据",
            subtitle = "重建系统并清空持久化数据（永不动 /sdcard）",
            titleColor = Color(0xFFFCA5A5),
            shape = rowShape,
            enabled = !isBusy,
            onClick = { pendingReset = ResetConfirmKind.CLEAR_ALL },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MiniPillButton(
                label = "创建完整备份",
                bg = Color(0xFF203047),
                fg = Color(0xFFD9ECFF),
                enabled = !isBusy,
                onClick = { onCreateBackup(true) },
                modifier = Modifier.weight(1f),
            )
            MiniPillButton(
                label = "仅备份配置",
                bg = Color(0xFF21242E),
                fg = Color(0xFFD6DCE6),
                enabled = !isBusy,
                onClick = { onCreateBackup(false) },
                modifier = Modifier.weight(1f),
            )
        }

        if (backups.isNotEmpty()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 140.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(backups, key = { it.id }) { b ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(rowShape)
                            .background(Color(0xFF21242E))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = b.label,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFFE2E8F0),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${b.scopeLabel} · ${b.sizeLabel}",
                                fontSize = 10.5.sp,
                                color = Color(0xFF8B93A3),
                            )
                        }
                        Text(
                            text = "校验",
                            fontSize = 11.5.sp,
                            color = Color(0xFF93C5FD),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(enabled = !isBusy) { onVerifyBackup(b.id) }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                        Text(
                            text = "恢复",
                            fontSize = 11.5.sp,
                            color = Color(0xFF34D399),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(enabled = !isBusy) { pendingRestoreId = b.id }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }

    pendingReset?.let { kind ->
        val (title, body, confirmText) = when (kind) {
            ResetConfirmKind.REBUILD_BASE -> Triple(
                "确认重建基础系统？",
                "将停止会话并重解 Ubuntu 26.04 LTS 根文件系统，/root、/home、/usr/local 持久化数据与 /sdcard 均会保留。",
                "重建系统",
            )
            ResetConfirmKind.RESTORE_DEFAULT -> Triple(
                "确认恢复默认环境？",
                "将重新写入 MarkS 管理的兼容脚本与默认环境配置，不会删除您的个人项目与持久化数据。",
                "恢复默认",
            )
            ResetConfirmKind.CLEAR_ALL -> Triple(
                "危险操作：清除全部用户数据？",
                "此操作将彻底清空持久化目录（/root、/home、/usr/local 内的密钥与软件）并重新安装系统。建议先创建备份。/sdcard 不会被触碰。",
                "确认清除",
            )
        }
        val confirmColor = if (kind == ResetConfirmKind.CLEAR_ALL) Color(0xFFF87171) else Color(0xFF5BA8FF)
        AlertDialog(
            onDismissRequest = { pendingReset = null },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                TextButton(onClick = {
                    pendingReset = null
                    when (kind) {
                        ResetConfirmKind.REBUILD_BASE -> onRebuildBaseSystem()
                        ResetConfirmKind.RESTORE_DEFAULT -> onRestoreDefaultEnv()
                        ResetConfirmKind.CLEAR_ALL -> onClearUserData()
                    }
                }) { Text(confirmText, color = confirmColor) }
            },
            dismissButton = {
                TextButton(onClick = { pendingReset = null }) { Text("取消") }
            },
        )
    }

    pendingRestoreId?.let { id ->
        AlertDialog(
            onDismissRequest = { pendingRestoreId = null },
            title = { Text("确认校验并恢复备份？") },
            text = { Text("恢复前会校验 SHA-256 与磁盘空间，如失败将自动回滚保持原数据完好。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingRestoreId = null
                    onRestoreBackup(id)
                }) { Text("恢复", color = Color(0xFF34D399)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestoreId = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun ActionRow(
    title: String,
    subtitle: String,
    titleColor: Color,
    shape: RoundedCornerShape,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0xFF21242E))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = if (enabled) titleColor else titleColor.copy(alpha = 0.45f))
        Text(subtitle, fontSize = 11.sp, color = Color(0xFF8B93A3))
    }
}

@Composable
private fun MiniPillButton(
    label: String,
    bg: Color,
    fg: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(9.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, Color(0x14FFFFFF), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 10.dp),
    ) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (enabled) fg else fg.copy(alpha = 0.45f))
    }
}
