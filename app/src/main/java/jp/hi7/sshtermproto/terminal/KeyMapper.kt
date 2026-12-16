package jp.hi7.sshtermproto.terminal

import android.view.KeyEvent

/**
 * Turns keys into the bytes a terminal sends (xterm conventions). Pure
 * functions, no Android state: [TerminalView][jp.hi7.sshtermproto.TerminalView]
 * reads the key event and calls these.
 */
object KeyMapper {

    /** xterm-style sequence for a non-printing key, or null if [keyCode] is not one of them. */
    fun keySequence(keyCode: Int, shift: Boolean, alt: Boolean, ctrl: Boolean, appCursorKeys: Boolean): String? {
        val mods = 1 + (if (shift) 1 else 0) + (if (alt) 2 else 0) + (if (ctrl) 4 else 0)
        val app = appCursorKeys
        return when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                if (alt) "\u001b\r" else "\r" // Alt+Enter = ESC CR (newline in many TUIs)
            KeyEvent.KEYCODE_DEL -> if (alt) "\u001b\u007f" else "\u007f"
            KeyEvent.KEYCODE_FORWARD_DEL -> tildeSeq(3, mods)
            KeyEvent.KEYCODE_TAB -> if (shift) "\u001b[Z" else "\t"
            KeyEvent.KEYCODE_ESCAPE -> "\u001b"
            KeyEvent.KEYCODE_DPAD_UP -> cursorSeq('A', mods, app)
            KeyEvent.KEYCODE_DPAD_DOWN -> cursorSeq('B', mods, app)
            KeyEvent.KEYCODE_DPAD_RIGHT -> cursorSeq('C', mods, app)
            KeyEvent.KEYCODE_DPAD_LEFT -> cursorSeq('D', mods, app)
            KeyEvent.KEYCODE_MOVE_HOME -> cursorSeq('H', mods, app)
            KeyEvent.KEYCODE_MOVE_END -> cursorSeq('F', mods, app)
            KeyEvent.KEYCODE_PAGE_UP -> tildeSeq(5, mods)
            KeyEvent.KEYCODE_PAGE_DOWN -> tildeSeq(6, mods)
            KeyEvent.KEYCODE_INSERT -> tildeSeq(2, mods)
            KeyEvent.KEYCODE_F1 -> ss3Seq('P', mods)
            KeyEvent.KEYCODE_F2 -> ss3Seq('Q', mods)
            KeyEvent.KEYCODE_F3 -> ss3Seq('R', mods)
            KeyEvent.KEYCODE_F4 -> ss3Seq('S', mods)
            KeyEvent.KEYCODE_F5 -> tildeSeq(15, mods)
            KeyEvent.KEYCODE_F6 -> tildeSeq(17, mods)
            KeyEvent.KEYCODE_F7 -> tildeSeq(18, mods)
            KeyEvent.KEYCODE_F8 -> tildeSeq(19, mods)
            KeyEvent.KEYCODE_F9 -> tildeSeq(20, mods)
            KeyEvent.KEYCODE_F10 -> tildeSeq(21, mods)
            KeyEvent.KEYCODE_F11 -> tildeSeq(23, mods)
            KeyEvent.KEYCODE_F12 -> tildeSeq(24, mods)
            else -> null
        }
    }

    /**
     * A printable key's character [codePoint] (as the key map gives it without
     * Ctrl/Alt) with Ctrl and Alt applied the way a terminal expects.
     */
    fun printable(codePoint: Int, ctrl: Boolean, alt: Boolean): String {
        var s = String(Character.toChars(codePoint))
        if (ctrl && codePoint < 0x10000) {
            val code = ctrlCode(codePoint.toChar())
            if (code >= 0) s = code.toChar().toString()
        }
        if (alt) s = "\u001b$s" // Alt = Meta = ESC prefix
        return s
    }

    /**
     * [text] with the one-shot Ctrl of the extra-key row applied: only its
     * first character is turned into a control code, and only if Ctrl means
     * something for it.
     */
    fun applyOneShotCtrl(text: String): String {
        if (text.isEmpty()) return text
        val code = ctrlCode(text[0])
        return if (code >= 0) code.toChar().toString() + text.substring(1) else text
    }

    /** Text the IME committed: a line break is the Enter key, i.e. CR. */
    fun imeCommit(text: String): String = text.replace('\n', '\r')

    /** Control-code for Ctrl+[c], or -1 when Ctrl has no meaning for it. */
    internal fun ctrlCode(c: Char): Int = when (c) {
        in 'a'..'z' -> c - 'a' + 1
        in 'A'..'Z' -> c - 'A' + 1
        '@', ' ' -> 0
        '[' -> 27
        '\\' -> 28
        ']' -> 29
        '^' -> 30
        '_', '/' -> 31
        '?' -> 127
        else -> -1
    }

    private fun cursorSeq(ch: Char, mods: Int, app: Boolean): String = when {
        mods > 1 -> "\u001b[1;$mods$ch"
        app -> "\u001bO$ch"
        else -> "\u001b[$ch"
    }

    private fun tildeSeq(n: Int, mods: Int): String =
        if (mods > 1) "\u001b[$n;$mods~" else "\u001b[$n~"

    private fun ss3Seq(ch: Char, mods: Int): String =
        if (mods > 1) "\u001b[1;$mods$ch" else "\u001bO$ch"
}
