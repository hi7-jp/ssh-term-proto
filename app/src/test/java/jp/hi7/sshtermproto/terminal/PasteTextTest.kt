package jp.hi7.sshtermproto.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class PasteTextTest {

    @Test
    fun newlinesBecomeCarriageReturns() {
        assertEquals("a\rb\rc\r", PasteText.sanitize("a\r\nb\nc\n"))
    }

    @Test
    fun tabAndPrintableTextAreKept() {
        assertEquals("ls\t-la あ😀", PasteText.sanitize("ls\t-la あ😀"))
    }

    @Test
    fun escapeAndOtherC0AreDropped() {
        // An embedded end-of-paste marker must not survive.
        assertEquals("a[201~b", PasteText.sanitize("a\u001b[201~b"))
        assertEquals("ab", PasteText.sanitize("a\u0000\u0003\u0007\u0008\u000b\u000c\u001fb"))
    }

    @Test
    fun delAndC1AreDropped() {
        assertEquals("ab", PasteText.sanitize("a\u007f\u0080\u009b\u009fb"))
        assertEquals(" ", PasteText.sanitize(" ")) // NBSP is just past C1
    }

    @Test
    fun onlyControlsGivesEmpty() {
        assertEquals("", PasteText.sanitize("\u001b\u0000"))
    }

    @Test
    fun bracketedWrapsBody() {
        assertEquals("\u001b[200~x\ry\u001b[201~", PasteText.bracketed("x\ry"))
    }
}
