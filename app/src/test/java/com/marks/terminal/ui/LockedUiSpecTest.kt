package com.marks.terminal.ui

import com.marks.terminal.ui.terminal.SelectionAnchorRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockedUiSpecTest {
    @Test
    fun extraKeysBar_hasExactly14KeysInTwoRows() {
        assertEquals(14, LockedExtraKeysSpec.allKeys.size)
        assertEquals(listOf("ESC", "/", "-", "HOME", "↑", "END", "PGUP"), LockedExtraKeysSpec.row1.map { it.label })
        assertEquals(listOf("⇆", "CTRL", "ALT", "←", "↓", "→", "PGDN"), LockedExtraKeysSpec.row2.map { it.label })
    }

    @Test
    fun settingsScreen_hasUnifiedSectionsQuickToolbarAndIconSet() {
        assertEquals(
            listOf("终端显示", "输入与交互", "容器与诊断"),
            SettingsSpec.sectionTitles,
        )
        assertEquals(
            listOf("切换系统键盘", "设置"),
            SettingsSpec.quickToolbarLabels,
        )
        assertEquals("0 B", SettingsSpec.formatBytesCompact(0L))
        assertEquals("1.8 KB", SettingsSpec.formatBytesCompact(1843L))
        assertEquals("142.0 MB", SettingsSpec.formatBytesCompact(148_897_792L))
        assertTrue(MarksIconKind.entries.size >= 27)
    }

    @Test
    fun sessionTitleFormatter_followsPriorityWithoutNumericPrefix() {
        val runningItem = SessionUiItem(
            id = 3,
            cwd = "/root/MarkS",
            fgProcess = "vim",
            oscTitle = "root@ubuntu: ~/MarkS",
        )
        val runningTitle = formatSessionDisplayTitle(runningItem)
        assertEquals("vim", runningTitle)
        assertFalse(runningTitle.startsWith("#"))
        assertFalse(runningTitle.startsWith("3"))

        val renamedItem = runningItem.copy(customName = "构建窗口")
        assertEquals("构建窗口", formatSessionDisplayTitle(renamedItem))

        val idleItem = SessionUiItem(
            id = 4,
            cwd = "/data/data/com.marks.terminal/files/persist/root/MarkS",
            fgProcess = "bash",
        )
        assertEquals("MarkS", formatSessionDisplayTitle(idleItem))
    }

    @Test
    fun selectionPopupLayout_clampsHorizontallyAndFlipsNearTop() {
        val normal = computeSelectionPopupLayout(
            anchor = SelectionAnchorRect(startX = 180f, startY = 300f, endX = 320f, endY = 300f, lineHeight = 24f, hasSelection = true),
            containerW = 800f,
            containerH = 1400f,
            popupW = 240f,
            popupH = 72f,
            marginPx = 16f,
            gapAbovePx = 20f,
            gapBelowPx = 40f,
        )
        assertFalse(normal.placeBelow)
        assertEquals(208f, normal.y, 0.01f)
        assertEquals(130f, normal.x, 0.01f)

        val nearTop = computeSelectionPopupLayout(
            anchor = SelectionAnchorRect(startX = 0f, startY = 10f, endX = 80f, endY = 10f, lineHeight = 24f, hasSelection = true),
            containerW = 800f,
            containerH = 1400f,
            popupW = 240f,
            popupH = 72f,
            marginPx = 16f,
            gapAbovePx = 20f,
            gapBelowPx = 40f,
        )
        assertTrue(nearTop.placeBelow)
        assertEquals(16f, nearTop.x, 0.01f)
        assertEquals(74f, nearTop.y, 0.01f)
    }
}
