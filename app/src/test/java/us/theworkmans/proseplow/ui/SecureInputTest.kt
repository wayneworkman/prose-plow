package us.theworkmans.proseplow.ui

import android.view.KeyEvent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.TextFieldState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a passphrase field tells the accessibility framework in place of its content. That the
 * field really hands this out, and not what was typed, is checked on a phone
 * (PassphraseFieldAccessibilityTest) and guarded on the build machine by SourceRulesTest.
 */
class SecureInputTest {

    @Test
    fun accessibilityIsToldOneBulletForEachCharacterAndNothingElse() {
        assertEquals("", obscuredForAccessibility(0).text)
        assertEquals("\u2022\u2022\u2022", obscuredForAccessibility(3).text)
        val longest = obscuredForAccessibility(1024)
        assertEquals("the length is all it gives away", 1024, longest.text.length)
        assertTrue(longest.text.all { it == '\u2022' })
        assertTrue("plain text, nothing attached to it", longest.spanStyles.isEmpty() && longest.paragraphStyles.isEmpty())
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Test
    fun takeCharsClearsUndoHistoryAndUndoShortcutsAreRecognised() {
        val state = TextFieldState()
        state.edit { append("secret-passphrase") }
        assertTrue(state.undoState.canUndo)
        val taken = state.takeChars()
        assertArrayEquals("secret-passphrase".toCharArray(), taken)
        assertEquals("", state.text.toString())
        assertFalse("taking the passphrase wipes the undo history too", state.undoState.canUndo)

        assertTrue(isUndoOrRedoShortcut(KeyEvent.KEYCODE_Z, isCtrlPressed = true, isMetaPressed = false))
        assertTrue(isUndoOrRedoShortcut(KeyEvent.KEYCODE_Z, isCtrlPressed = false, isMetaPressed = true))
        assertTrue(isUndoOrRedoShortcut(KeyEvent.KEYCODE_Y, isCtrlPressed = true, isMetaPressed = false))
        assertFalse(isUndoOrRedoShortcut(KeyEvent.KEYCODE_Z, isCtrlPressed = false, isMetaPressed = false))
        assertFalse(isUndoOrRedoShortcut(KeyEvent.KEYCODE_A, isCtrlPressed = true, isMetaPressed = false))
    }
}
