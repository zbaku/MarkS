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
    fun settingsHome_hasStrictlyThreeItems() {
        assertEquals(
            listOf("终端字号", "切换系统键盘", "重置 Ubuntu 容器"),
            SettingsSpec.homeItemTitles,
        )
    }

    @Test
    fun sessionTitleFormatter_followsPriorityWithoutNumericPrefix() {
        val dynamicItem = SessionUiItem(
            id = 3,
            cwd = "/root/MarkS",
            fgProcess = "vim",
            oscTitle = "root@ubuntu: ~/MarkS",
        )
        val dynamicTitle = formatSessionDisplayTitle(dynamicItem)
        assertEquals("~/MarkS — vim", dynamicTitle)
        assertFalse(dynamicTitle.startsWith("#"))
        assertFalse(dynamicTitle.startsWith("3"))

        val oscItem = dynamicItem.copy(oscTitle = "htop")
        assertEquals("htop", formatSessionDisplayTitle(oscItem))

        val renamedItem = oscItem.copy(customName = "构建窗口")
        assertEquals("构建窗口", formatSessionDisplayTitle(renamedItem))

        val hostPersistItem = SessionUiItem(
            id = 4,
            cwd = "/data/data/com.marks.terminal/files/persist/root/MarkS",
            fgProcess = "bash",
        )
        assertEquals("~/MarkS — bash", formatSessionDisplayTitle(hostPersistItem))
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
