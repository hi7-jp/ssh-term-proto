package jp.hi7.sshtermproto.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class CharWidthTest {

    @Test
    fun asciiAndLatinAreNarrow() {
        assertEquals(1, CharWidth.of('a'.code))
        assertEquals(1, CharWidth.of(0xE9)) // é
        assertEquals(1, CharWidth.of(0x2FF))
    }

    @Test
    fun combiningAndZeroWidth() {
        assertEquals(0, CharWidth.of(0x0300))
        assertEquals(0, CharWidth.of(0x036F))
        assertEquals(0, CharWidth.of(0x200B)) // ZWSP
        assertEquals(0, CharWidth.of(0x200D)) // ZWJ
        assertEquals(0, CharWidth.of(0xFE0F)) // VS16
        assertEquals(0, CharWidth.of(0xFEFF))
        assertEquals(1, CharWidth.of(0x0370)) // just past combining block
    }

    @Test
    fun eastAsianWide() {
        assertEquals(2, CharWidth.of('あ'.code))
        assertEquals(2, CharWidth.of('ア'.code))
        assertEquals(2, CharWidth.of('漢'.code))
        assertEquals(2, CharWidth.of(0x3000)) // ideographic space
        assertEquals(2, CharWidth.of(0xFF21)) // fullwidth A
        assertEquals(2, CharWidth.of(0xAC00)) // Hangul
        assertEquals(2, CharWidth.of(0x20000)) // CJK Ext B
    }

    @Test
    fun halfwidthKatakanaIsNarrow() {
        assertEquals(1, CharWidth.of(0xFF71)) // ｱ
        assertEquals(1, CharWidth.of(0xFF61))
        assertEquals(2, CharWidth.of(0xFF60)) // last wide in that block
    }

    @Test
    fun emojiWideAmbiguousNarrow() {
        assertEquals(2, CharWidth.of(0x1F600))
        assertEquals(2, CharWidth.of(0x1F680))
        assertEquals(1, CharWidth.of(0x2500)) // box drawing ─
        assertEquals(1, CharWidth.of(0x25CF)) // ●
    }
}
