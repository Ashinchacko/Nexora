package io.nexora.mock.terminal

internal sealed interface TerminalPaste {
    data object Empty : TerminalPaste
    data object TooLong : TerminalPaste
    data object Unsafe : TerminalPaste
    data class Ready(val text: String) : TerminalPaste
    data class Review(val text: String) : TerminalPaste
}

internal fun prepareTerminalPaste(value: String?): TerminalPaste {
    if (value.isNullOrEmpty()) return TerminalPaste.Empty
    if (value.length > 16_384) return TerminalPaste.TooLong
    if (value.any { it.isISOControl() && it !in "\r\n\t" }) return TerminalPaste.Unsafe
    if (value.any { it in "\r\n\t" }) {
        val safe = value.trimEnd('\r', '\n').replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
        return if (safe.isBlank()) TerminalPaste.Empty else TerminalPaste.Review(safe)
    }
    return TerminalPaste.Ready(value)
}
