package jp.hi7.sshtermproto.terminal

/** Turns clipboard text into what is safe to send to the remote as a paste. */
object PasteText {

    // C0 controls except TAB and CR, DEL, and C1 controls (0x9b is a one-byte CSI).
    private val CONTROL_CHARS = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F\\x80-\\x9F]")

    /**
     * Newlines become CR (what the Enter key sends). Other control
     * characters are dropped (#14): ESC in particular would let pasted
     * text inject key sequences, or its own end-of-paste marker.
     */
    fun sanitize(text: String): String =
        text.replace("\r\n", "\n").replace('\n', '\r').replace(CONTROL_CHARS, "")

    /** Bracketed-paste wrapping (`?2004`), for an already sanitized body. */
    fun bracketed(body: String): String = "\u001b[200~$body\u001b[201~"
}
