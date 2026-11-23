package com.marks.terminal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Transient incremental search bar rendered ONLY while terminal search is active.
 */
@Composable
fun SearchOverlayBar(
    visible: Boolean,
    query: String,
    caseSensitive: Boolean,
    currentMatch: Int,
    totalMatches: Int,
    onQueryChange: (String) -> Unit,
    onToggleCaseSensitive: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return

    val barShape = RoundedCornerShape(10.dp)
    val btnShape = RoundedCornerShape(7.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .height(42.dp)
            .clip(barShape)
            .background(Color(0xF0181A22))
            .border(1.dp, Color(0x1AFFFFFF), barShape)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text("搜索终端内容…", fontSize = 13.sp, color = Color(0xFF6B7280))
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = TextStyle(
                    color = Color(0xFFE8ECF2),
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                ),
                cursorBrush = SolidColor(Color(0xFF5BA8FF)),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        val countText = if (query.isBlank()) "0/0" else if (totalMatches > 0) "${currentMatch + 1}/$totalMatches" else "0/0"
        Text(
            text = countText,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = Color(0xFF8B93A3),
        )

        SearchIconButton(
            label = "Aa",
            active = caseSensitive,
            shape = btnShape,
            onClick = onToggleCaseSensitive,
        )
        SearchIconButton(label = "↑", active = false, shape = btnShape, onClick = onPrev)
        SearchIconButton(label = "↓", active = false, shape = btnShape, onClick = onNext)
        SearchIconButton(label = "×", active = false, shape = btnShape, onClick = onClose)
    }
}

@Composable
private fun SearchIconButton(
    label: String,
    active: Boolean,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(28.dp)
            .clip(shape)
            .background(if (active) Color(0xFF2F6FEB) else Color(0xFF232630))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            color = if (active) Color.White else Color(0xFFD6DCE6),
        )
    }
}
