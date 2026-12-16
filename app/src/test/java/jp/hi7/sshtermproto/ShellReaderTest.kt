package jp.hi7.sshtermproto

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.EmptyCoroutineContext

/** Pins how shell output is read and decoded (v2.1.0 behaviour). */
class ShellReaderTest {

    /**
     * Returns the given pieces one per read() call, then end of stream (or
     * [failAtEnd]), so a multi-byte character can be split across reads.
     */
    private class PiecewiseStream(
        pieces: List<ByteArray>,
        private val failAtEnd: IOException? = null,
    ) : InputStream() {
        private val queue = ArrayDeque(pieces)
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val piece = queue.removeFirstOrNull() ?: run {
                failAtEnd?.let { throw it }
                return -1
            }
            require(piece.size <= len)
            piece.copyInto(b, off)
            return piece.size
        }
    }

    private class Result {
        val text = StringBuilder()
        var closed = false
        var error: Exception? = null
    }

    private suspend fun read(input: InputStream, isCurrent: () -> Boolean = { true }): Result {
        val r = Result()
        ShellReader.run(
            input, EmptyCoroutineContext, isCurrent,
            onText = { r.text.append(it) },
            onClosed = { r.closed = true; r.error = it },
        )
        return r
    }

    /** Splits [bytes] into single bytes: every multi-byte character is cut. */
    private fun byteByByte(bytes: ByteArray) = bytes.map { byteArrayOf(it) }

    @Test fun multiByteCharactersSplitAcrossReadsAreNotGarbled() = runTest {
        val text = "日本語のテスト é 😀 end\r\n"
        val r = read(PiecewiseStream(byteByByte(text.toByteArray(Charsets.UTF_8))))
        assertEquals(text, r.text.toString())
        assertFalse(r.text.contains('�'))
    }

    @Test fun splitInTheMiddleOfAFourByteCharacter() = runTest {
        val emoji = "😀".toByteArray(Charsets.UTF_8) // F0 9F 98 80
        val pieces = listOf(
            "a".toByteArray() + emoji.copyOfRange(0, 2),
            emoji.copyOfRange(2, 4) + "b".toByteArray(),
        )
        assertEquals("a😀b", read(PiecewiseStream(pieces)).text.toString())
    }

    @Test fun endOfStreamReportsClosedWithoutError() = runTest {
        val r = read(PiecewiseStream(listOf("bye\r\n".toByteArray())))
        assertEquals("bye\r\n", r.text.toString())
        assertTrue(r.closed)
        assertNull(r.error)
    }

    @Test fun readErrorReportsClosedWithTheError() = runTest {
        val r = read(PiecewiseStream(listOf("x".toByteArray()), failAtEnd = IOException("reset")))
        assertEquals("x", r.text.toString())
        assertTrue(r.closed)
        assertTrue(r.error is IOException)
    }

    @Test fun anOldConnectionFinishingLateTouchesNothing() = runTest {
        val r = read(PiecewiseStream(listOf("late output".toByteArray())), isCurrent = { false })
        assertEquals("", r.text.toString())
        assertFalse(r.closed)
    }

    @Test fun connectionReplacedWhileReadingStopsFurtherUpdates() = runTest {
        var current = true
        val r = Result()
        ShellReader.run(
            PiecewiseStream(listOf("one".toByteArray(), "two".toByteArray())),
            EmptyCoroutineContext,
            isCurrent = { current },
            onText = { r.text.append(it); current = false }, // reconnected after the first chunk
            onClosed = { r.closed = true },
        )
        assertEquals("one", r.text.toString())
        assertFalse(r.closed)
    }
}
