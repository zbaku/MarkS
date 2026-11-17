package com.marks.terminal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marks.terminal.vt.GhosttyNative

data class SessionUiItem(
    val id: Int,
    val pid: Int,
    val title: String,
    val cwd: String,
    val alive: Boolean,
    val programState: Int = -1,
    val programLabel: String = "",
)

@Composable
fun SessionDrawerContent(
    sessions: List<SessionUiItem>,
    activeSessionId: Int?,
    fontSizeSp: Float,
    onSelectSession: (Int) -> Unit,
    onNewSession: () -> Unit,
    onRenameSession: (Int, String) -> Unit,
    onKillSession: (Int) -> Unit,
    onAdjustFontSize: (Float) -> Unit,
    onResetContainer: () -> Unit,
) {
    var renameTarget by remember { mutableStateOf<SessionUiItem?>(null) }
    var renameText by remember { mutableStateOf("") }
    var showResetConfirm by remember { mutableStateOf(false) }

    ModalDrawerSheet(
        modifier = Modifier.width(296.dp),
        drawerContainerColor = Color(0xFF0D1117),
        drawerContentColor = Color(0xFFE6EDF3),
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = 14.dp, vertical = 16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "MarkS Terminal",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFE6EDF3),
                    )
                    Text(
                        text = "Ubuntu 26.04.1 LTS · ARM64",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF8B949E),
                    )
                }
                Button(
                    onClick = onNewSession,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF238636)),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("+ New", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                }
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = Color(0xFF21262D))
            Spacer(Modifier.height(10.dp))

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(sessions, key = { it.id }) { item ->
                    val selected = item.id == activeSessionId
                    val cardBg = if (selected) Color(0xFF161B22) else Color(0xFF0D1117)
                    val borderCol = if (selected) Color(0xFF58A6FF) else Color(0xFF21262D)
                    val shape = RoundedCornerShape(10.dp)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(cardBg)
                            .border(1.dp, borderCol, shape)
                            .clickable { onSelectSession(item.id) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatusDot(item.programState, item.alive)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "#${item.id} ${item.title}",
                                    fontSize = 14.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = Color(0xFFE6EDF3),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.height(3.dp))
                            Text(
                                text = item.cwd.ifBlank { "/root" },
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF8B949E),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.programLabel.isNotBlank()) {
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = item.programLabel,
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = statusColor(item.programState, item.alive),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        TextButton(
                            onClick = {
                                renameTarget = item
                                renameText = item.title
                            },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
                        ) {
                            Text("✎", fontSize = 13.sp, color = Color(0xFF8B949E))
                        }
                        TextButton(
                            onClick = { onKillSession(item.id) },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
                        ) {
                            Text("×", fontSize = 16.sp, color = Color(0xFFF85149))
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = Color(0xFF21262D))
            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Font ${"%.1f".format(fontSizeSp)}sp", fontSize = 12.sp, color = Color(0xFF8B949E))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { onAdjustFontSize(-1f) },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text("A-", fontSize = 12.sp, color = Color(0xFFE6EDF3)) }
                    OutlinedButton(
                        onClick = { onAdjustFontSize(+1f) },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text("A+", fontSize = 12.sp, color = Color(0xFFE6EDF3)) }
                }
            }

            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { showResetConfirm = true },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFF85149)),
            ) {
                Text("Reset Ubuntu Container", fontSize = 12.sp)
            }
        }
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename Session #${target.id}") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("Title") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRenameSession(target.id, renameText.ifBlank { target.title })
                    renameTarget = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Cancel") }
            },
        )
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text("Reset Ubuntu Container?") },
            text = {
                Text("This stops marks-rootd and reinstalls Ubuntu 26.04.1 LTS from the APK asset. Files in /sdcard are untouched.")
            },
            confirmButton = {
                TextButton(onClick = {
                    showResetConfirm = false
                    onResetContainer()
                }) { Text("Reset", color = Color(0xFFF85149)) }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun StatusDot(state: Int, alive: Boolean) {
    Box(
        modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(statusColor(state, alive)),
    )
}

private fun statusColor(state: Int, alive: Boolean): Color {
    if (!alive) return Color(0xFF484F58)
    return when (state) {
        GhosttyNative.PROGRAM_STATUS_WORKING -> Color(0xFF58A6FF)
        GhosttyNative.PROGRAM_STATUS_DONE -> Color(0xFF3FB950)
        GhosttyNative.PROGRAM_STATUS_BLOCKED -> Color(0xFFD29922)
        GhosttyNative.PROGRAM_STATUS_ERROR -> Color(0xFFF85149)
        else -> Color(0xFF3FB950)
    }
}
