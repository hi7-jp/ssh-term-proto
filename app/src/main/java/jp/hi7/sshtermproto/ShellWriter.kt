package jp.hi7.sshtermproto

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext

/**
 * Everything that writes to one SSH channel (keystrokes, replies from the
 * terminal emulator, window-size changes) goes through this one bounded
 * queue and is executed by a single coroutine ([run]). Launching a coroutine
 * per keystroke could reorder bytes across threads (#12, #15).
 *
 * [applyResize] tells the server the new PTY size (sshj
 * `Session.Shell.changeWindowDimensions`).
 */
class ShellWriter(
    private val out: OutputStream,
    private val applyResize: (cols: Int, rows: Int, widthPx: Int, heightPx: Int) -> Unit,
    capacity: Int = DEFAULT_CAPACITY,
) {
    companion object {
        const val DEFAULT_CAPACITY = 1024
    }

    /** Something to do on the single writer. */
    private sealed class Op {
        class Write(val bytes: ByteArray) : Op()
        class Resize(val cols: Int, val rows: Int, val widthPx: Int, val heightPx: Int) : Op()
    }

    enum class SendResult {
        QUEUED,

        /** The queue is full (a stalled connection): the input was dropped. */
        DROPPED,

        /** The writer was closed: the input was ignored. */
        CLOSED,
    }

    private val ops = Channel<Op>(capacity)

    /** Queues a write; never blocks. Ordering is preserved. */
    fun send(bytes: ByteArray): SendResult {
        val result = ops.trySend(Op.Write(bytes))
        return when {
            result.isSuccess -> SendResult.QUEUED
            result.isClosed -> SendResult.CLOSED
            else -> SendResult.DROPPED
        }
    }

    /** Queues a PTY size change; sent after any keystrokes queued before it. */
    fun resize(cols: Int, rows: Int, widthPx: Int, heightPx: Int) {
        ops.trySend(Op.Resize(cols, rows, widthPx, heightPx))
    }

    /** No more input is accepted; [run] finishes once the queue is drained. */
    fun close() {
        ops.close()
    }

    /**
     * The single writer. Writes queued back to back are merged into one
     * write + flush, and a size change first flushes what was typed before
     * it. A write error ends the loop and is reported through [onError] on
     * [ui], but only while [isCurrent] still says this is the live connection.
     */
    suspend fun run(ui: CoroutineContext, isCurrent: () -> Boolean, onError: (Exception) -> Unit) {
        val pending = ByteArrayOutputStream()
        fun flushPending() {
            if (pending.size() == 0) return
            out.write(pending.toByteArray())
            out.flush()
            pending.reset()
        }
        try {
            for (first in ops) {
                var op: Op? = first
                while (op != null) {
                    when (op) {
                        is Op.Write -> pending.write(op.bytes, 0, op.bytes.size)
                        is Op.Resize -> {
                            flushPending()
                            applyResize(op.cols, op.rows, op.widthPx, op.heightPx)
                        }
                    }
                    op = ops.tryReceive().getOrNull()
                }
                flushPending()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            withContext(ui) {
                if (isCurrent()) onError(e)
            }
        }
    }
}
