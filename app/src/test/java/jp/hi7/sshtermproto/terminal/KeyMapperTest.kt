package jp.hi7.sshtermproto.terminal

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the bytes each key sends (v2.1.0 behaviour) before the input rework.
 *
 * Plain JVM test: this works only because `KeyEvent.KEYCODE_*` are
 * compile-time constants inlined into [KeyMapper] and here. If KeyMapper ever
 * calls a real `KeyEvent` method, this test needs Robolectric.
 */
class KeyMapperTest {

    private fun seq(
        keyCode: Int,
        shift: Boolean = false,
        alt: Boolean = false,
        ctrl: Boolean = false,
        app: Boolean = false,
    ) = KeyMapper.keySequence(keyCode, shift, alt, ctrl, app)

    @Test fun enterAndBackspace() {
        assertEquals("\r", seq(KeyEvent.KEYCODE_ENTER))
        assertEquals("\r", seq(KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertEquals("$ESC\r", seq(KeyEvent.KEYCODE_ENTER, alt = true))
        assertEquals("\u007f", seq(KeyEvent.KEYCODE_DEL))
        assertEquals("$ESC\u007f", seq(KeyEvent.KEYCODE_DEL, alt = true))
    }

    @Test fun arrowsNormalApplicationAndModified() {
        assertEquals("${CSI}A", seq(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("${CSI}B", seq(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("${CSI}C", seq(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals("${CSI}D", seq(KeyEvent.KEYCODE_DPAD_LEFT))

        assertEquals("${ESC}OA", seq(KeyEvent.KEYCODE_DPAD_UP, app = true))
        assertEquals("${ESC}OD", seq(KeyEvent.KEYCODE_DPAD_LEFT, app = true))

        // Modifier code = 1 + shift(1) + alt(2) + ctrl(4); wins over app mode.
        assertEquals("${CSI}1;2A", seq(KeyEvent.KEYCODE_DPAD_UP, shift = true))
        assertEquals("${CSI}1;3B", seq(KeyEvent.KEYCODE_DPAD_DOWN, alt = true))
        assertEquals("${CSI}1;5C", seq(KeyEvent.KEYCODE_DPAD_RIGHT, ctrl = true, app = true))
        assertEquals("${CSI}1;8D", seq(KeyEvent.KEYCODE_DPAD_LEFT, shift = true, alt = true, ctrl = true))
    }

    @Test fun tabEscapeAndEditingKeys() {
        assertEquals("\t", seq(KeyEvent.KEYCODE_TAB))
        assertEquals("${CSI}Z", seq(KeyEvent.KEYCODE_TAB, shift = true))
        assertEquals(ESC, seq(KeyEvent.KEYCODE_ESCAPE))

        assertEquals("${CSI}H", seq(KeyEvent.KEYCODE_MOVE_HOME))
        assertEquals("${CSI}F", seq(KeyEvent.KEYCODE_MOVE_END))
        assertEquals("${ESC}OH", seq(KeyEvent.KEYCODE_MOVE_HOME, app = true))
        assertEquals("${CSI}1;5F", seq(KeyEvent.KEYCODE_MOVE_END, ctrl = true))

        assertEquals("${CSI}5~", seq(KeyEvent.KEYCODE_PAGE_UP))
        assertEquals("${CSI}6~", seq(KeyEvent.KEYCODE_PAGE_DOWN))
        assertEquals("${CSI}2~", seq(KeyEvent.KEYCODE_INSERT))
        assertEquals("${CSI}3~", seq(KeyEvent.KEYCODE_FORWARD_DEL))
        assertEquals("${CSI}5;5~", seq(KeyEvent.KEYCODE_PAGE_UP, ctrl = true))
        assertEquals("${CSI}3;2~", seq(KeyEvent.KEYCODE_FORWARD_DEL, shift = true))
    }

    @Test fun functionKeys() {
        val plain = listOf(
            KeyEvent.KEYCODE_F1 to "${ESC}OP",
            KeyEvent.KEYCODE_F2 to "${ESC}OQ",
            KeyEvent.KEYCODE_F3 to "${ESC}OR",
            KeyEvent.KEYCODE_F4 to "${ESC}OS",
            KeyEvent.KEYCODE_F5 to "${CSI}15~",
            KeyEvent.KEYCODE_F6 to "${CSI}17~",
            KeyEvent.KEYCODE_F7 to "${CSI}18~",
            KeyEvent.KEYCODE_F8 to "${CSI}19~",
            KeyEvent.KEYCODE_F9 to "${CSI}20~",
            KeyEvent.KEYCODE_F10 to "${CSI}21~",
            KeyEvent.KEYCODE_F11 to "${CSI}23~",
            KeyEvent.KEYCODE_F12 to "${CSI}24~",
        )
        for ((key, expected) in plain) assertEquals("key $key", expected, seq(key))

        assertEquals("${CSI}1;2P", seq(KeyEvent.KEYCODE_F1, shift = true))
        assertEquals("${CSI}1;5S", seq(KeyEvent.KEYCODE_F4, ctrl = true))
        assertEquals("${CSI}15;3~", seq(KeyEvent.KEYCODE_F5, alt = true))
        assertEquals("${CSI}24;6~", seq(KeyEvent.KEYCODE_F12, shift = true, ctrl = true))
        // F-keys ignore application cursor mode.
        assertEquals("${ESC}OP", seq(KeyEvent.KEYCODE_F1, app = true))
    }

    @Test fun printableKeysAreNotSpecial() {
        assertNull(seq(KeyEvent.KEYCODE_A))
        assertNull(seq(KeyEvent.KEYCODE_SPACE))
        assertNull(seq(KeyEvent.KEYCODE_SHIFT_LEFT))
    }

    @Test fun ctrlCodes() {
        assertEquals(1, KeyMapper.ctrlCode('a'))
        assertEquals(26, KeyMapper.ctrlCode('z'))
        assertEquals(1, KeyMapper.ctrlCode('A'))
        assertEquals(3, KeyMapper.ctrlCode('C'))
        assertEquals(0, KeyMapper.ctrlCode('@'))
        assertEquals(0, KeyMapper.ctrlCode(' '))
        assertEquals(27, KeyMapper.ctrlCode('['))
        assertEquals(28, KeyMapper.ctrlCode('\\'))
        assertEquals(29, KeyMapper.ctrlCode(']'))
        assertEquals(30, KeyMapper.ctrlCode('^'))
        assertEquals(31, KeyMapper.ctrlCode('_'))
        assertEquals(31, KeyMapper.ctrlCode('/'))
        assertEquals(127, KeyMapper.ctrlCode('?'))
        for (c in listOf('1', '~', '-', 'あ')) assertEquals("ctrl $c", -1, KeyMapper.ctrlCode(c))
    }

    @Test fun printableWithCtrlAndAlt() {
        assertEquals("a", KeyMapper.printable('a'.code, ctrl = false, alt = false))
        assertEquals("\u0003", KeyMapper.printable('c'.code, ctrl = true, alt = false))
        assertEquals("${ESC}a", KeyMapper.printable('a'.code, ctrl = false, alt = true))
        assertEquals("$ESC\u0018", KeyMapper.printable('x'.code, ctrl = true, alt = true))
        // Ctrl has no meaning for a digit: the character goes through as is.
        assertEquals("1", KeyMapper.printable('1'.code, ctrl = true, alt = false))
        // Outside the BMP Ctrl is ignored.
        assertEquals("😀", KeyMapper.printable(0x1F600, ctrl = true, alt = false))
    }

    @Test fun oneShotCtrlTouchesOnlyTheFirstCharacter() {
        assertEquals("\u0003", KeyMapper.applyOneShotCtrl("c"))
        assertEquals("\u0001bc", KeyMapper.applyOneShotCtrl("abc"))
        assertEquals("1a", KeyMapper.applyOneShotCtrl("1a"))
        assertEquals("", KeyMapper.applyOneShotCtrl(""))
    }

    @Test fun imeLineBreaksBecomeCarriageReturns() {
        assertEquals("ls\r", KeyMapper.imeCommit("ls\n"))
        assertEquals("a\rb\r", KeyMapper.imeCommit("a\nb\n"))
        assertEquals("日本語", KeyMapper.imeCommit("日本語"))
    }
}
