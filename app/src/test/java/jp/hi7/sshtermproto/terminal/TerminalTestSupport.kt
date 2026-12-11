package jp.hi7.sshtermproto.terminal

/** Live-screen row [y] as text, wide-char tails skipped, trailing spaces trimmed. */
internal fun TerminalBuffer.rowText(y: Int): String {
    val row = getRow(y) ?: return ""
    val sb = StringBuilder()
    for (x in 0 until row.size) {
        if ((row.attrs[x] and TerminalAttr.WIDE_TAIL) != 0) continue
        sb.appendCodePoint(row.chars[x])
    }
    return sb.toString().trimEnd()
}

/** The whole live screen, one string per row. */
internal fun TerminalBuffer.screen(): List<String> = (0 until rows).map { rowText(it) }

internal const val ESC = "\u001b"
internal const val CSI = "\u001b["
