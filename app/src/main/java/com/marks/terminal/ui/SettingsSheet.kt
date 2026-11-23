package com.marks.terminal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object SettingsSpec {
    val homeItemTitles: List<String> = listOf(
        "终端字号",
        "切换系统键盘",
        "重置 Ubuntu 容器",
    )
}

/**
 * Locked 3-item Settings bottom sheet matching 13-marks-locked-spec.html:
 * 1) 终端字号 stepper, 2) 切换系统键盘, 3) 重置 Ubuntu 容器 -> ContainerManageSheet.
 */
@Composable
fun SettingsSheet(
    fontSizeSp: Float,
    onAdjustFontSize: (Float) -> Unit,
    onToggleKeyboard: () -> Unit,
    onOpenContainerManage: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardShape = RoundedCornerShape(16.dp)
    val rowShape = RoundedCornerShape(11.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 10.dp)
            .clip(cardShape)
            .background(Color(0xFF181A22))
            .border(1.dp, Color(0x1AFFFFFF), cardShape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 2.dp, end = 2.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("设置", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFF3F5F8))
            Text(
                text = "完成",
                fontSize = 12.5.sp,
                color = Color(0xFF8B93A3),
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }

        // Item 1: 终端字号
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .clip(rowShape)
                .background(Color(0xFF21242E))
                .padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(SettingsSpec.homeItemTitles[0], fontSize = 13.sp, color = Color(0xFFE2E8F0))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepperButton("−") { onAdjustFontSize(-0.5f) }
                Text(
                    text = "%.1f".format(fontSizeSp),
                    fontSize = 12.sp,
                    color = Color(0xFF9BA4B5),
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(min = 34.dp),
                )
                StepperButton("+") { onAdjustFontSize(+0.5f) }
            }
        }

        // Item 2: 切换系统键盘
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .clip(rowShape)
                .background(Color(0xFF21242E))
                .clickable(onClick = onToggleKeyboard)
                .padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(SettingsSpec.homeItemTitles[1], fontSize = 13.sp, color = Color(0xFFE2E8F0))
            Text("强制呼起 / 收起", fontSize = 12.sp, color = Color(0xFF7B8394))
        }

        // Item 3: 重置 Ubuntu 容器 (opens ContainerManageSheet)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .clip(rowShape)
                .background(Color(0xFF21242E))
                .clickable(onClick = onOpenContainerManage)
                .padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(SettingsSpec.homeItemTitles[2], fontSize = 13.sp, color = Color(0xFFFCA5A5))
            Text("保留 /sdcard", fontSize = 12.sp, color = Color(0xBFFFFFFF).copy(alpha = 0.75f))
        }
    }
}

@Composable
private fun StepperButton(label: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(7.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(28.dp)
            .widthIn(min = 30.dp)
            .clip(shape)
            .background(Color(0xFF2D313E))
            .clickable(onClick = onClick),
    ) {
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
    }
}
