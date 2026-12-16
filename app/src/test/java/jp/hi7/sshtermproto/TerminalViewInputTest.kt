package jp.hi7.sshtermproto

import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Pins how [TerminalView] turns key events, IME commits and the extra-key
 * row into bytes (v2.1.0 behaviour), end to end through the real view.
 */
@RunWith(RobolectricTestRunner::class)
class TerminalViewInputTest {

    private lateinit var view: TerminalView
    private val sent = mutableListOf<String>()

    @Before fun setUp() {
        view = TerminalView(RuntimeEnvironment.getApplication())
        view.onInput = { sent += String(it, Charsets.UTF_8) }
    }

    private fun key(keyCode: Int, meta: Int = 0): Boolean =
        view.onKeyDown(keyCode, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, keyCode, 0, meta))

    @Test fun hardwareKeys() {
        assertTrue(key(KeyEvent.KEYCODE_A))
        assertTrue(key(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON))
        assertTrue(key(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON))
        assertTrue(key(KeyEvent.KEYCODE_X, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON))
        assertTrue(key(KeyEvent.KEYCODE_ENTER))
        assertTrue(key(KeyEvent.KEYCODE_DEL))
        assertEquals(listOf("a", "A", "\u0003", "\u001bx", "\r", "\u007f"), sent)
    }

    @Test fun modifierKeyAloneSendsNothing() {
        assertFalse(key(KeyEvent.KEYCODE_SHIFT_LEFT))
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun arrowsFollowApplicationCursorMode() {
        key(KeyEvent.KEYCODE_DPAD_UP)
        view.feed("\u001b[?1h") // DECCKM on, as vim / less do
        key(KeyEvent.KEYCODE_DPAD_UP)
        view.sendKey(KeyEvent.KEYCODE_DPAD_LEFT) // extra-key row
        view.feed("\u001b[?1l")
        view.sendKey(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(listOf("\u001b[A", "\u001bOA", "\u001bOD", "\u001b[D"), sent)
    }

    @Test fun extraRowCtrlAppliesToTheNextCharacterOnly() {
        val states = mutableListOf<Boolean>()
        view.onCtrlStateChanged = { states += it }

        view.ctrlArmed = true
        view.sendText("c")
        view.sendText("c")
        assertEquals(listOf("\u0003", "c"), sent)
        assertFalse(view.ctrlArmed)
        assertEquals(listOf(true, false), states)
    }

    @Test fun extraRowCtrlIsUsedUpEvenWhenItMeansNothing() {
        view.ctrlArmed = true
        view.sendText("1")
        view.sendText("a")
        assertEquals(listOf("1", "a"), sent)
    }

    @Test fun extraRowCtrlAlsoAppliesToTheSoftKeyboard() {
        val ic = view.onCreateInputConnection(EditorInfo())
        view.ctrlArmed = true
        ic.commitText("d", 1)
        assertEquals(listOf("\u0004"), sent)
    }

    @Test fun imeCommitsAreSentWithCarriageReturns() {
        val ic = view.onCreateInputConnection(EditorInfo())
        ic.commitText("ls -l\n", 1)
        ic.commitText("日本語", 1)
        assertEquals(listOf("ls -l\r", "日本語"), sent)
    }

    @Test fun imeComposingTextIsSentOnlyWhenFinished() {
        val ic = view.onCreateInputConnection(EditorInfo())
        ic.setComposingText("にほん", 1)
        assertEquals(emptyList<String>(), sent)
        ic.finishComposingText()
        assertEquals(listOf("にほん"), sent)
    }

    @Test fun imeDeleteWithoutComposingSendsBackspaces() {
        val ic = view.onCreateInputConnection(EditorInfo())
        ic.deleteSurroundingText(2, 0)
        assertEquals(listOf("\u007f", "\u007f"), sent)
    }

    @Test fun imeEditorActionIsEnter() {
        val ic = view.onCreateInputConnection(EditorInfo())
        ic.performEditorAction(EditorInfo.IME_ACTION_DONE)
        assertEquals(listOf("\r"), sent)
    }
}
