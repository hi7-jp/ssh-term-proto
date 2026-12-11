package jp.hi7.sshtermproto.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden tests for the VT parser: feed a sequence, compare the resulting
 * screen / cursor / attributes with what xterm would show.
 */
class TerminalEmulatorTest {

    private fun emu(cols: Int = 10, rows: Int = 4) = TerminalEmulator(cols, rows)

    private fun TerminalEmulator.cursor() = buffer.cursorX to buffer.cursorY

    // ---------------- plain text, CR/LF, wrap ----------------

    @Test
    fun plainTextAndNewlines() {
        val e = emu()
        e.feed("ab\r\ncd")
        assertEquals(listOf("ab", "cd", "", ""), e.buffer.screen())
        assertEquals(2 to 1, e.cursor())
    }

    @Test
    fun lineFeedWithoutCarriageReturnKeepsColumn() {
        val e = emu()
        e.feed("ab\ncd")
        assertEquals(listOf("ab", "  cd", "", ""), e.buffer.screen())
    }

    @Test
    fun deferredWrapAtLastColumn() {
        val e = emu(cols = 5)
        e.feed("abcde")
        // Cursor stays on the last column until the next printable char.
        assertEquals(4 to 0, e.cursor())
        assertTrue(e.buffer.wrapPending)
        e.feed("f")
        assertEquals(listOf("abcde", "f", "", ""), e.buffer.screen())
        assertEquals(1 to 1, e.cursor())
    }

    @Test
    fun crCancelsPendingWrap() {
        val e = emu(cols = 5)
        e.feed("abcde\rX")
        assertEquals(listOf("Xbcde", "", "", ""), e.buffer.screen())
    }

    @Test
    fun autoWrapOffOverwritesLastColumn() {
        val e = emu(cols = 5)
        e.feed("$CSI?7labcdefg")
        assertEquals(listOf("abcdg", "", "", ""), e.buffer.screen())
    }

    @Test
    fun scrollingPushesIntoScrollback() {
        val e = emu(rows = 3)
        e.feed("1\r\n2\r\n3\r\n4")
        assertEquals(listOf("2", "3", "4"), e.buffer.screen())
        assertEquals(1, e.buffer.scrollbackSize)
        assertEquals("1", e.buffer.getRow(-1)!!.let { r -> String(r.chars, 0, 1) })
    }

    @Test
    fun backspaceAndTab() {
        val e = emu(cols = 20)
        e.feed("abc\bX")
        assertEquals("abX", e.buffer.rowText(0))
        e.feed("\r\tY")
        assertEquals(9 to 0, e.cursor())
        e.feed("\t\t\t")
        assertEquals(19 to 0, e.cursor()) // HT stops at the last column
    }

    // ---------------- cursor movement ----------------

    @Test
    fun cupIsOneBasedAndClamped() {
        val e = emu()
        e.feed("${CSI}2;3H")
        assertEquals(2 to 1, e.cursor())
        e.feed("${CSI}H")
        assertEquals(0 to 0, e.cursor())
        e.feed("${CSI}99;99H")
        assertEquals(9 to 3, e.cursor())
    }

    @Test
    fun relativeMovesDefaultToOne() {
        val e = emu()
        e.feed("${CSI}3;5H")
        e.feed("${CSI}A")
        assertEquals(4 to 1, e.cursor())
        e.feed("${CSI}2B")
        assertEquals(4 to 3, e.cursor())
        e.feed("${CSI}3C")
        assertEquals(7 to 3, e.cursor())
        e.feed("${CSI}0D") // 0 means 1
        assertEquals(6 to 3, e.cursor())
        e.feed("${CSI}G")
        assertEquals(0 to 3, e.cursor())
        e.feed("${CSI}2d")
        assertEquals(0 to 1, e.cursor())
    }

    @Test
    fun saveAndRestoreCursorWithEsc78() {
        val e = emu()
        e.feed("${CSI}2;4H${ESC}7${CSI}H${ESC}8")
        assertEquals(3 to 1, e.cursor())
    }

    // ---------------- erase / insert / delete ----------------

    @Test
    fun eraseInLineModes() {
        val e = emu()
        e.feed("abcdefghij${CSI}1;5H${CSI}K")
        assertEquals("abcd", e.buffer.rowText(0))
        e.feed("\rabcdefghij${CSI}1;5H${CSI}1K")
        assertEquals("     fghij", e.buffer.rowText(0))
        e.feed("${CSI}2K")
        assertEquals("", e.buffer.rowText(0))
    }

    @Test
    fun eraseInDisplayBelowAndAll() {
        val e = emu()
        e.feed("aaaa\r\nbbbb\r\ncccc${CSI}2;3H${CSI}J")
        assertEquals(listOf("aaaa", "bb", "", ""), e.buffer.screen())
        e.feed("${CSI}2J")
        assertEquals(listOf("", "", "", ""), e.buffer.screen())
    }

    @Test
    fun insertDeleteAndEraseChars() {
        val e = emu()
        e.feed("abcdef${CSI}1;3H${CSI}2@")
        assertEquals("ab  cdef", e.buffer.rowText(0))
        e.feed("${CSI}2P")
        assertEquals("abcdef", e.buffer.rowText(0))
        e.feed("${CSI}3X")
        assertEquals("ab   f", e.buffer.rowText(0))
    }

    @Test
    fun insertModeShiftsText() {
        val e = emu()
        e.feed("abc${CSI}1;2H${CSI}4hX${CSI}4lY")
        assertEquals("aXYc", e.buffer.rowText(0))
    }

    @Test
    fun insertAndDeleteLines() {
        val e = emu()
        e.feed("1\r\n2\r\n3\r\n4${CSI}2;1H${CSI}L")
        assertEquals(listOf("1", "", "2", "3"), e.buffer.screen())
        e.feed("${CSI}2M")
        assertEquals(listOf("1", "3", "", ""), e.buffer.screen())
    }

    // ---------------- scroll region ----------------

    @Test
    fun scrollRegionConfinesScrolling() {
        val e = emu(rows = 5)
        e.feed("H\r\n1\r\n2\r\n3\r\nF")
        e.feed("${CSI}2;4r") // rows 2..4 (1-based); also homes the cursor
        assertEquals(0 to 0, e.cursor())
        e.feed("${CSI}4;1H\nX")
        assertEquals(listOf("H", "2", "3", "X", "F"), e.buffer.screen())
        // Scrolling inside a region must not feed the scrollback.
        assertEquals(0, e.buffer.scrollbackSize)
    }

    @Test
    fun reverseIndexAtTopScrollsDown() {
        val e = emu()
        e.feed("a\r\nb${CSI}H${ESC}M")
        assertEquals(listOf("", "a", "b", ""), e.buffer.screen())
    }

    @Test
    fun invalidScrollRegionIsIgnored() {
        val e = emu(rows = 5)
        e.feed("${CSI}3;2r")
        assertEquals(0, e.buffer.scrollTop)
        assertEquals(4, e.buffer.scrollBottom)
    }

    // ---------------- SGR ----------------

    private fun cell(e: TerminalEmulator, x: Int, y: Int = 0) = e.buffer.getRow(y)!!.let {
        Triple(it.fg[x], it.bg[x], it.attrs[x])
    }

    @Test
    fun sgrBasicColorsAndAttrs() {
        val e = emu()
        e.feed("${CSI}1;31;42mA${CSI}0mB")
        val (fg, bg, attrs) = cell(e, 0)
        assertEquals(TerminalColors.palette(1), fg)
        assertEquals(TerminalColors.palette(2), bg)
        assertEquals(TerminalAttr.BOLD, attrs)
        assertEquals(Triple(TerminalColors.DEFAULT, TerminalColors.DEFAULT, 0), cell(e, 1))
    }

    @Test
    fun sgrBrightAndResetIndividually() {
        val e = emu()
        e.feed("${CSI}91;104;4;7mA${CSI}24;27;39mB")
        assertEquals(TerminalColors.palette(9), cell(e, 0).first)
        assertEquals(TerminalColors.palette(12), cell(e, 0).second)
        assertEquals(TerminalAttr.UNDERLINE or TerminalAttr.INVERSE, cell(e, 0).third)
        assertEquals(Triple(TerminalColors.DEFAULT, TerminalColors.palette(12), 0), cell(e, 1))
    }

    @Test
    fun sgr256AndTrueColorSemicolonForm() {
        val e = emu()
        e.feed("${CSI}38;5;200;48;2;1;2;3mA")
        assertEquals(TerminalColors.palette(200), cell(e, 0).first)
        assertEquals(TerminalColors.rgb(1, 2, 3), cell(e, 0).second)
    }

    @Test
    fun sgrColonForms() {
        val e = emu()
        e.feed("${CSI}38:5:100mA${CSI}38:2:10:20:30mB${CSI}48:2::40:50:60mC${CSI}4:0mD")
        assertEquals(TerminalColors.palette(100), cell(e, 0).first)
        assertEquals(TerminalColors.rgb(10, 20, 30), cell(e, 1).first)
        assertEquals(TerminalColors.rgb(40, 50, 60), cell(e, 2).second)
        assertEquals(0, cell(e, 3).third and TerminalAttr.UNDERLINE)
    }

    @Test
    fun modifyOtherKeysIsNotMistakenForSgr() {
        val e = emu()
        e.feed("${CSI}>4;2mA")
        assertEquals(Triple(TerminalColors.DEFAULT, TerminalColors.DEFAULT, 0), cell(e, 0))
    }

    @Test
    fun malformedExtendedColorDoesNotWedge() {
        val e = emu()
        e.feed("${CSI}38;9mA${CSI}38mB")
        assertEquals("AB", e.buffer.rowText(0))
    }

    // ---------------- private modes ----------------

    @Test
    fun privateModesToggleFlags() {
        val e = emu()
        e.feed("$CSI?1;2004h$CSI?25l")
        assertTrue(e.appCursorKeys)
        assertTrue(e.bracketedPaste)
        assertFalse(e.cursorVisible)
        e.feed("$CSI?1;2004l$CSI?25h")
        assertFalse(e.appCursorKeys)
        assertFalse(e.bracketedPaste)
        assertTrue(e.cursorVisible)
    }

    @Test
    fun altScreen1049SavesAndRestores() {
        val e = emu()
        e.feed("main${CSI}2;3H")
        e.feed("$CSI?1049h")
        assertTrue(e.isAltScreen)
        assertEquals(listOf("", "", "", ""), e.buffer.screen())
        e.feed("${CSI}Halt")
        e.feed("$CSI?1049l")
        assertFalse(e.isAltScreen)
        assertEquals("main", e.buffer.rowText(0))
        assertEquals(2 to 1, e.cursor())
    }

    @Test
    fun altScreenHasNoScrollback() {
        val e = emu(rows = 2)
        e.feed("$CSI?1049h1\r\n2\r\n3")
        assertEquals(0, e.buffer.scrollbackSize)
    }

    // ---------------- replies ----------------

    @Test
    fun deviceStatusAndAttributeReplies() {
        val e = emu()
        val out = StringBuilder()
        e.responder = { out.append(it) }
        e.feed("${CSI}3;7H${CSI}6n")
        assertEquals("${CSI}3;7R", out.toString())
        out.clear()
        e.feed("${CSI}5n${CSI}c$CSI>c")
        assertEquals("${CSI}0n$CSI?1;2c$CSI>0;0;0c", out.toString())
    }

    // ---------------- robustness ----------------

    @Test
    fun oscTitleIsSwallowed() {
        val e = emu()
        e.feed("$ESC]0;title\u0007A$ESC]2;t2$ESC\\B")
        assertEquals("AB", e.buffer.rowText(0))
    }

    @Test
    fun dcsPayloadIsSwallowed() {
        val e = emu()
        e.feed("${ESC}Pq#0;2;0;0;0$ESC\\A")
        assertEquals("A", e.buffer.rowText(0))
    }

    @Test
    fun canAbortsSequence() {
        val e = emu()
        e.feed("${CSI}31\u0018A")
        assertEquals("A", e.buffer.rowText(0))
        assertEquals(TerminalColors.DEFAULT, cell(e, 0).first)
    }

    @Test
    fun c0ControlExecutesInsideCsi() {
        val e = emu()
        e.feed("ab${CSI}\r1CX")
        // CR runs mid-sequence, then CSI 1 C moves right by one.
        assertEquals("aX", e.buffer.rowText(0))
    }

    @Test
    fun hugeParametersAreClamped() {
        val e = emu()
        e.feed("${CSI}99999999999999;99999999999999H")
        assertEquals(9 to 3, e.cursor())
        e.feed("$CSI" + "1;".repeat(100) + "mA")
        assertEquals("A", e.buffer.rowText(3).trim())
    }

    @Test
    fun splitSequencesAcrossFeeds() {
        val e = emu()
        e.feed("$ESC")
        e.feed("[2")
        e.feed(";3")
        e.feed("H")
        assertEquals(2 to 1, e.cursor())
    }

    @Test
    fun surrogatePairSplitAcrossFeeds() {
        val e = emu()
        val smile = "😀" // U+1F600, wide
        e.feed(smile.substring(0, 1))
        e.feed(smile.substring(1))
        assertEquals(0x1F600, e.buffer.getRow(0)!!.chars[0])
        assertEquals(2 to 0, e.cursor())
    }

    @Test
    fun decSpecialGraphics() {
        val e = emu()
        e.feed("$ESC(0qx$ESC(Bq")
        assertEquals("─│q", e.buffer.rowText(0))
    }

    @Test
    fun risResetsModesButKeepsScrollback() {
        val e = emu(rows = 2)
        e.feed("1\r\n2\r\n3$CSI?2004h${CSI}31m")
        assertEquals(1, e.buffer.scrollbackSize)
        e.feed("${ESC}c")
        assertFalse(e.bracketedPaste)
        assertEquals(listOf("", ""), e.buffer.screen())
        assertEquals(1, e.buffer.scrollbackSize)
        e.feed("A")
        assertEquals(TerminalColors.DEFAULT, cell(e, 0).first)
    }

    // ---------------- wide characters ----------------

    @Test
    fun wideCharsTakeTwoCells() {
        val e = emu()
        e.feed("あいa")
        assertEquals("あいa", e.buffer.rowText(0))
        assertEquals(5 to 0, e.cursor())
        val row = e.buffer.getRow(0)!!
        assertTrue((row.attrs[1] and TerminalAttr.WIDE_TAIL) != 0)
    }

    @Test
    fun wideCharAtLastColumnWraps() {
        val e = emu(cols = 5)
        e.feed("abcdあ")
        assertEquals(listOf("abcd", "あ", "", ""), e.buffer.screen())
    }

    @Test
    fun overwritingWideTailBlanksHead() {
        val e = emu()
        e.feed("あ${CSI}1;2HX")
        assertEquals(" X", e.buffer.rowText(0))
    }

    @Test
    fun overwritingWideHeadBlanksTail() {
        val e = emu()
        e.feed("あい${CSI}1;1HX")
        assertEquals("X い", e.buffer.rowText(0))
    }

    @Test
    fun combiningMarksAreDropped() {
        val e = emu()
        e.feed("éx")
        assertEquals("ex", e.buffer.rowText(0))
    }

    // ---------------- resize ----------------

    @Test
    fun resizeKeepsCursorLineVisible() {
        val e = emu(rows = 4)
        e.feed("1\r\n2\r\n3\r\n4")
        e.resize(10, 2)
        assertEquals(listOf("3", "4"), e.buffer.screen())
        assertEquals(1, e.buffer.cursorY)
        e.resize(10, 4)
        assertEquals(listOf("1", "2", "3", "4"), e.buffer.screen())
    }
}
