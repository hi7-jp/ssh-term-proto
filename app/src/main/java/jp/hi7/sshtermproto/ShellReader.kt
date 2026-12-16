package jp.hi7.sshtermproto

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.coroutines.CoroutineContext

/**
 * Reads a shell's output until it ends. Run it on an IO dispatcher.
 *
 * Text is decoded as UTF-8 with [InputStreamReader], which keeps a multi-byte
 * character that is split across two reads together. Every chunk is handed
 * to [onText] on [ui], and the end (with the read error, if any) to
 * [onClosed] on [ui], but only while [isCurrent] still says this is the live
 * connection: after a reconnect, an old reader returning late must not touch
 * the new session (#12).
 */
object ShellReader {
    private const val BUFFER_CHARS = 4096

    suspend fun run(
        input: InputStream,
        ui: CoroutineContext,
        isCurrent: () -> Boolean,
        onText: (String) -> Unit,
        onClosed: (error: Exception?) -> Unit,
    ) {
        var error: Exception? = null
        try {
            val reader = InputStreamReader(input, Charsets.UTF_8)
            val buf = CharArray(BUFFER_CHARS)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                val chunk = String(buf, 0, n)
                withContext(ui) { if (isCurrent()) onText(chunk) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e
        }
        val err = error
        withContext(ui) {
            if (isCurrent()) onClosed(err)
        }
    }
}
