package com.marks.terminal.ui

import com.marks.terminal.ui.terminal.ImeInputTranslator
import com.marks.terminal.ui.terminal.TerminalUrlDetector
import com.marks.terminal.vt.GhosttyNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalViewInputTest {
    @Test
    fun imeInputTranslator_emitsBackspaceOnDeleteSurroundingTextWhenNotComposing() {
        val backspaces = mutableListOf<Int>()
        val committed = mutableListOf<String>()
        val keyPoints = mutableListOf<Triple<Int, Int, String>>()

        val translator = ImeInputTranslator(
            sendBackspace = { mods -> backspaces.add(mods) },
            sendKeyCodePoint = { cp, mods, txt -> keyPoints.add(Triple(cp, mods, txt)) },
            commitPlainText = { txt -> committed.add(txt) },
        )

        // When composing is empty (Sogou/Gboard press Backspace on empty buffer), emit Backspace
        assertTrue(translator.handleDeleteSurroundingText(beforeLength = 1, composingEmpty = true))
        assertEquals(listOf(0), backspaces)

        // When composing text is active, let BaseInputConnection delete composing chars instead
        assertFalse(translator.handleDeleteSurroundingText(beforeLength = 1, composingEmpty = false))
        assertEquals(1, backspaces.size)

        // Multi-character Chinese IME commit goes through commitPlainText (GHOSTTY_PASTE_SOURCE_TEXT)
        translator.handleCommitText("你好世界")
        assertEquals(listOf("你好世界"), committed)

        // Sticky Ctrl + 'c' maps to key event with MOD_CTRL and clears sticky state
        var consumedCalled = false
        translator.onModifiersConsumed = { consumedCalled = true }
        translator.stickyCtrl = true
        translator.handleCommitText("c")
        assertEquals(listOf(Triple('c'.code, GhosttyNative.MOD_CTRL, "c")), keyPoints)
        assertTrue(consumedCalled)
        assertFalse(translator.stickyCtrl)
    }

    @Test
    fun urlDetector_extractsCleanHttpAndHttpsUrls() {
        assertEquals(
            "http://127.0.0.1:8080/callback?code=abc",
            TerminalUrlDetector.findFirstUrl("Open http://127.0.0.1:8080/callback?code=abc)."),
        )
        assertEquals(
            "https://claude.ai/oauth/authorize",
            TerminalUrlDetector.findFirstUrl("Visit https://claude.ai/oauth/authorize,"),
        )
        assertEquals(null, TerminalUrlDetector.findFirstUrl("no links here"))
    }
}
