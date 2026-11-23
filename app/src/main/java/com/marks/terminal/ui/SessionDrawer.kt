package com.marks.terminal.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marks.terminal.vt.GhosttyNative

data class SessionUiItem(
    val id: Int,
    val uuid: String = "",
    val pid: Int = 0,
    val customName: String = "",
    val oscTitle: String = "",
    val cwd: String = "/root",
    val fgProcess: String = "bash",
    val alive: Boolean = true,
    val exitCode: Int = 0,
    val exitSig: Int = 0,
    val programState: Int = -1,
    val programLabel: String = "",
)

fun shortenCwd(cwd: String): String {
    var clean = cwd.trim().trimEnd('/').ifEmpty { "/" }
    val persistRootMarker = "/files/persist/root"
    val persistHomeMarker = "/files/persist/home"
    val persistUsrLocalMarker = "/files/persist/usr_local"
    val rootfsMarker = "/files/rootfs"
    clean = when {
        clean.contains(persistRootMarker) -> "/root" + clean.substringAfter(persistRootMarker)
        clean.contains(persistHomeMarker) -> "/home" + clean.substringAfter(persistHomeMarker)
        clean.contains(persistUsrLocalMarker) -> "/usr/local" + clean.substringAfter(persistUsrLocalMarker)
        clean.contains(rootfsMarker) -> clean.substringAfter(rootfsMarker).ifEmpty { "/" }
        else -> clean
    }
    if (clean == "/root") return "~"
    if (clean.startsWith("/root/")) return "~/" + clean.removePrefix("/root/")
    if (clean == "/sdcard" || clean == "/storage/emulated/0") return "/sdcard"
    if (clean.startsWith("/storage/emulated/0/")) {
        return "/sdcard/" + clean.removePrefix("/storage/emulated/0/")
    }
    return clean
}

fun formatSessionDisplayTitle(item: SessionUiItem): String {
    val custom = item.customName.trim()
    if (custom.isNotEmpty()) return custom
    val osc = item.oscTitle.trim()
    if (osc.isNotEmpty() && !osc.startsWith("root@ubuntu:")) return osc
    val proc = item.fgProcess.trim().ifEmpty { "bash" }
    val shortDir = shortenCwd(item.cwd)
    return if (item.alive) "$shortDir — $proc" else "$shortDir — 已退出"
}

/**
 * Top-blank, numberless dynamic-title session drawer matching 13-marks-locked-spec.html:
 * 74% (max 284dp) width, 18dp right radius, #121318 surface, bottom docked 设置 + 新建.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SessionDrawerContent(
    sessions: List<SessionUiItem>,
    activeSessionId: Int?,
    onSelectSession: (Int) -> Unit,
    onNewSession: () -> Unit,
    onRenameSession: (Int, String) -> Unit,
    onKillSession: (Int) -> Unit,
    onOpenSettings: () -> Unit,
) {
    var renameTarget by remember { mutableStateOf<SessionUiItem?>(null) }
    var renameText by remember { mutableStateOf("") }

    ModalDrawerSheet(
        modifier = Modifier
            .fillMaxWidth(0.74f)
            .widthIn(max = 284.dp),
        drawerShape = RoundedCornerShape(topEnd = 18.dp, bottomEnd = 18.dp),
        drawerContainerColor = Color(0xFF121318),
        drawerContentColor = Color(0xFFE8ECF2),
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 18.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(sessions, key = { it.id }) { item ->
                    val selected = item.id == activeSessionId
                    val rowShape = RoundedCornerShape(10.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(rowShape)
                            .background(if (selected) Color(0xFF232630) else Color.Transparent)
                            .combinedClickable(
                                onClick = { onSelectSession(item.id) },
                                onLongClick = {
                                    renameTarget = item
                                    renameText = item.customName.ifBlank { formatSessionDisplayTitle(item) }
                                },
                            ),
                    ) {
                        if (selected) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterStart)
                                    .width(3.dp)
                                    .height(24.dp)
                                    .clip(RoundedCornerShape(topEnd = 3.dp, bottomEnd = 3.dp))
                                    .background(Color(0xFF5BA8FF)),
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .fillMaxHeight()
                                .padding(start = 12.dp, end = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(dotColor(item, selected)),
                            )
                            Spacer(Modifier.width(9.dp))
                            Text(
                                text = formatSessionDisplayTitle(item),
                                modifier = Modifier.weight(1f),
                                fontSize = 13.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) Color.White else Color(0xFFA6AEBD),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .clickable { onKillSession(item.id) },
                            ) {
                                Text("×", fontSize = 15.sp, color = Color(0xFF687080))
                            }
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 1.dp, color = Color(0x0FFFFFFF))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DrawerFooterButton(
                    label = "设置",
                    bg = Color(0xFF1C1F27),
                    border = Color(0x12FFFFFF),
                    fg = Color(0xFFD6DCE6),
                    isNew = false,
                    onClick = onOpenSettings,
                    modifier = Modifier.weight(1f),
                )
                DrawerFooterButton(
                    label = "新建",
                    bg = Color(0xFF203047),
                    border = Color(0x475BA8FF),
                    fg = Color(0xFFD9ECFF),
                    isNew = true,
                    onClick = onNewSession,
                    modifier = Modifier.weight(1.2f),
                )
            }
        }
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名会话") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("会话名称（留空恢复动态标题）") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRenameSession(target.id, renameText.trim())
                    renameTarget = null
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun DrawerFooterButton(
    label: String,
    bg: Color,
    border: Color,
    fg: Color,
    isNew: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = modifier
            .height(42.dp)
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(modifier = Modifier.size(15.dp)) {
            val u = size.width / 24f
            val v = size.height / 24f
            if (isNew) {
                drawLine(fg, Offset(12f * u, 5f * v), Offset(12f * u, 19f * v), 2.2f * u, StrokeCap.Round)
                drawLine(fg, Offset(5f * u, 12f * v), Offset(19f * u, 12f * v), 2.2f * u, StrokeCap.Round)
            } else {
                val stroke = Stroke(width = 1.9f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
                drawCircle(fg, radius = 3.2f * u, center = Offset(12f * u, 12f * v), style = stroke)
                val ring = Path()
                for (i in 0 until 8) {
                    val a = i * Math.PI / 4.0
                    val x0 = (12.0 + 6.4 * kotlin.math.cos(a)).toFloat() * u
                    val y0 = (12.0 + 6.4 * kotlin.math.sin(a)).toFloat() * v
                    val x1 = (12.0 + 9.0 * kotlin.math.cos(a)).toFloat() * u
                    val y1 = (12.0 + 9.0 * kotlin.math.sin(a)).toFloat() * v
                    ring.moveTo(x0, y0); ring.lineTo(x1, y1)
                }
                drawPath(ring, color = fg, style = stroke)
            }
        }
        Spacer(Modifier.width(6.dp))
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = fg)
    }
}

private fun dotColor(item: SessionUiItem, selected: Boolean): Color = when {
    !item.alive -> Color(0xFFF87171)
    item.programState == GhosttyNative.PROGRAM_STATUS_WORKING ||
        item.programState == GhosttyNative.PROGRAM_STATUS_BLOCKED -> Color(0xFFFBBF24)
    item.programState == GhosttyNative.PROGRAM_STATUS_ERROR -> Color(0xFFF87171)
    selected -> Color(0xFF34D399)
    else -> Color(0xFF4B5563)
}
