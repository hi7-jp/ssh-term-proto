package jp.hi7.sshtermproto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.EmptyCoroutineContext

/** Pins the send queue's ordering, merging, size-change and overflow behaviour (v2.1.0). */
class ShellWriterTest {

    /** Records what reached the channel, in order. */
    private class Recorder : OutputStream() {
        val events = mutableListOf<String>()
        val bytes = ByteArrayOutputStream()
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) {
            events += "write:" + String(b, off, len, Charsets.UTF_8)
            bytes.write(b, off, len)
        }
        override fun flush() { events += "flush" }
        fun resize(cols: Int, rows: Int, w: Int, h: Int) { events += "resize:${cols}x$rows/${w}x$h" }
    }

    private fun writer(rec: Recorder, capacity: Int = ShellWriter.DEFAULT_CAPACITY) =
        ShellWriter(rec, rec::resize, capacity)

    private suspend fun ShellWriter.runToEnd(
        isCurrent: () -> Boolean = { true },
        onError: (Exception) -> Unit = { throw AssertionError("unexpected error", it) },
    ) = run(EmptyCoroutineContext, isCurrent, onError)

    @Test fun writesQueuedBackToBackAreMergedIntoOneWriteAndFlush() = runTest {
        val rec = Recorder()
        val w = writer(rec)
        w.send("l".toByteArray())
        w.send("s".toByteArray())
        w.send("\r".toByteArray())
        w.close()
        w.runToEnd()
        assertEquals(listOf("write:ls\r", "flush"), rec.events)
    }

    @Test fun sizeChangeFlushesWhatWasTypedBeforeIt() = runTest {
        val rec = Recorder()
        val w = writer(rec)
        w.send("ab".toByteArray())
        w.resize(100, 30, 800, 600)
        w.send("c".toByteArray())
        w.close()
        w.runToEnd()
        assertEquals(listOf("write:ab", "flush", "resize:100x30/800x600", "write:c", "flush"), rec.events)
    }

    @Test fun sizeChangeWithNothingPendingDoesNotWrite() = runTest {
        val rec = Recorder()
        val w = writer(rec)
        w.resize(80, 24, 0, 0)
        w.close()
        w.runToEnd()
        assertEquals(listOf("resize:80x24/0x0"), rec.events)
    }

    @Test(timeout = 60_000)
    fun manyWritesArriveInOrderWhileTheWriterRunsConcurrently() = runBlocking {
        val rec = Recorder()
        val w = writer(rec)
        val job = launch(Dispatchers.IO) { w.runToEnd() }
        val expected = StringBuilder()
        for (i in 0 until 20_000) {
            val s = "$i,"
            expected.append(s)
            // A full queue drops input; keep retrying so every piece is sent
            // (but give up if the writer has died, instead of spinning forever).
            while (w.send(s.toByteArray()) == ShellWriter.SendResult.DROPPED) {
                if (job.isCompleted) throw AssertionError("writer stopped early")
                Thread.yield()
            }
        }
        w.close()
        job.join()
        assertEquals(expected.toString(), String(rec.bytes.toByteArray(), Charsets.UTF_8))
    }

    @Test fun fullQueueDropsInputAndSaysSo() {
        val w = writer(Recorder())
        repeat(ShellWriter.DEFAULT_CAPACITY) {
            assertEquals(ShellWriter.SendResult.QUEUED, w.send(byteArrayOf(1)))
        }
        assertEquals(ShellWriter.SendResult.DROPPED, w.send(byteArrayOf(2)))
    }

    @Test fun defaultCapacityIs1024() {
        assertEquals(1024, ShellWriter.DEFAULT_CAPACITY)
    }

    @Test fun closedQueueIgnoresInputQuietly() {
        val w = writer(Recorder())
        w.close()
        assertEquals(ShellWriter.SendResult.CLOSED, w.send(byteArrayOf(1)))
        w.resize(80, 24, 0, 0) // must not throw either
    }

    @Test fun writeErrorIsReportedOnceAndEndsTheWriter() = runTest {
        val failing = object : OutputStream() {
            override fun write(b: Int) = throw IOException("broken pipe")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("broken pipe")
        }
        val w = ShellWriter(failing, { _, _, _, _ -> })
        w.send("x".toByteArray())
        w.send("y".toByteArray())
        val errors = mutableListOf<Exception>()
        w.run(EmptyCoroutineContext, isCurrent = { true }) { errors += it }
        assertEquals(1, errors.size)
        assertTrue(errors[0] is IOException)
    }

    @Test fun writeErrorOfAnOldConnectionIsNotReported() = runTest {
        val failing = object : OutputStream() {
            override fun write(b: Int) = throw IOException("broken pipe")
        }
        val w = ShellWriter(failing, { _, _, _, _ -> })
        w.send("x".toByteArray())
        var reported = false
        w.run(EmptyCoroutineContext, isCurrent = { false }) { reported = true }
        assertEquals(false, reported)
    }

    @Test fun resizeErrorEndsTheWriterToo() = runTest {
        val w = ShellWriter(Recorder(), { _, _, _, _ -> throw IOException("transport") })
        w.resize(80, 24, 0, 0)
        val errors = mutableListOf<Exception>()
        w.run(EmptyCoroutineContext, isCurrent = { true }) { errors += it }
        assertEquals(1, errors.size)
    }
}
