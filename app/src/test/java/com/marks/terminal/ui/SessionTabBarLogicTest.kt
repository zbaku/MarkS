package com.marks.terminal.ui

import com.marks.terminal.vt.GhosttyNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTabBarLogicTest {
    @Test
    fun isForegroundTaskRunning_distinguishesIdleShellAndRunningTasks() {
        assertFalse(SessionUiItem(id = 1, fgProcess = "bash", alive = true).isForegroundTaskRunning())
        assertFalse(SessionUiItem(id = 1, fgProcess = "zsh", alive = true).isForegroundTaskRunning())
        assertFalse(SessionUiItem(id = 1, fgProcess = "", alive = true).isForegroundTaskRunning())
        assertFalse(SessionUiItem(id = 1, fgProcess = "sleep", alive = false).isForegroundTaskRunning())
        assertFalse(
            SessionUiItem(
                id = 1,
                fgProcess = "bash",
                alive = false,
                programState = GhosttyNative.PROGRAM_STATUS_WORKING,
            ).isForegroundTaskRunning(),
        )
        assertTrue(SessionUiItem(id = 1, fgProcess = "sleep", alive = true).isForegroundTaskRunning())
        assertTrue(SessionUiItem(id = 1, fgProcess = "python3", alive = true).isForegroundTaskRunning())
        assertTrue(
            SessionUiItem(
                id = 1,
                fgProcess = "bash",
                alive = true,
                programState = GhosttyNative.PROGRAM_STATUS_WORKING,
            ).isForegroundTaskRunning(),
        )
        assertFalse(
            SessionUiItem(
                id = 1,
                fgProcess = "node",
                alive = true,
                programState = GhosttyNative.PROGRAM_STATUS_DONE,
            ).isForegroundTaskRunning(),
        )
        assertFalse(
            SessionUiItem(
                id = 1,
                fgProcess = "node",
                alive = true,
                programState = GhosttyNative.PROGRAM_STATUS_BLOCKED,
            ).isForegroundTaskRunning(),
        )
        assertFalse(
            SessionUiItem(
                id = 1,
                fgProcess = "node",
                alive = true,
                programState = GhosttyNative.PROGRAM_STATUS_ERROR,
            ).isForegroundTaskRunning(),
        )
    }

    @Test
    fun computeChargingSweepState_followsFourSecondSoftSweepCycle() {
        val start = computeChargingSweepState(0f)
        assertEquals(-0.275f, start.centerFraction, 0.0001f)
        assertEquals(0.55f, start.bandWidthFraction, 0.0001f)
        assertEquals(0f, start.alphaMultiplier, 0.0001f)

        val q1 = computeChargingSweepState(0.1875f)
        val q1Progress = (q1.centerFraction + 0.275f) / 1.55f
        assertTrue(q1Progress < 0.25f)
        assertEquals(1f, q1.alphaMultiplier, 0.0001f)

        val mid = computeChargingSweepState(0.375f)
        assertEquals(0.5f, mid.centerFraction, 0.01f)
        assertEquals(0.55f, mid.bandWidthFraction, 0.0001f)
        assertEquals(1f, mid.alphaMultiplier, 0.0001f)

        val q3 = computeChargingSweepState(0.5625f)
        val q3Progress = (q3.centerFraction + 0.275f) / 1.55f
        assertTrue(q3Progress > 0.75f)
        assertEquals(1f, q3.alphaMultiplier, 0.0001f)

        val restStart = computeChargingSweepState(0.75f)
        val restMid = computeChargingSweepState(0.90f)
        val restEnd = computeChargingSweepState(1.0f)
        assertEquals(0f, restStart.alphaMultiplier, 0.0001f)
        assertEquals(0f, restMid.alphaMultiplier, 0.0001f)
        assertEquals(0f, restEnd.alphaMultiplier, 0.0001f)
    }

    @Test
    fun formatSessionDisplayTitle_defaultsToMarkSAndShowsRunningCommand() {
        val idle = SessionUiItem(id = 1, cwd = "/root", fgProcess = "bash", oscTitle = "root@localhost: ~", alive = true)
        assertEquals("MarkS", formatSessionDisplayTitle(idle))
        assertEquals("MarkS", formatSessionDisplayTitle(idle.copy(fgProcess = "")))
        assertEquals("MarkS", formatSessionDisplayTitle(idle.copy(fgProcess = "-bash")))

        assertEquals("sleep", formatSessionDisplayTitle(idle.copy(fgProcess = "sleep")))
        assertEquals("codebuddy", formatSessionDisplayTitle(idle.copy(fgProcess = "/usr/local/bin/codebuddy")))
        assertEquals("vim", formatSessionDisplayTitle(idle.copy(cwd = "/sdcard/Claude/MarkS", fgProcess = "vim")))

        val exited = idle.copy(fgProcess = "sleep", alive = false)
        assertEquals("MarkS · 已退出", formatSessionDisplayTitle(exited))

        assertEquals("编译会话", formatSessionDisplayTitle(exited.copy(customName = "编译会话")))
        assertEquals("编译会话", formatSessionDisplayTitle(idle.copy(customName = " 编译会话 ")))
    }
}
