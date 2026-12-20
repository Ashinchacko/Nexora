package io.nexora.mock.backup

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer

/** Accept the challenge only at the start of a stderr line. Never retain stderr. */
internal class BackgroundSudoPrompt(challenge: String) {
    private val expected = challenge.encodeToByteArray()
    private var matched = 0

    fun feed(byte: Int): Boolean {
        if (byte == '\n'.code) {
            matched = 0
            return false
        }
        if (matched < 0) return false
        if (byte != expected[matched].toInt()) {
            matched = -1
            return false
        }
        if (++matched != expected.size) return false
        matched = -1
        return true
    }
}

internal fun OutputStream.sendBackupPassword(password: CharArray): Boolean {
    // The fixed buffer is also the encoder's output, so there is no intermediate
    // immutable String or encoder-owned array containing the password.
    val bytes = ByteArray(1025)
    try {
        if (password.size !in 1..1024 || password.any { it == '\u0000' || it == '\n' || it == '\r' }) return false
        val encoded = ByteBuffer.wrap(bytes, 0, bytes.lastIndex)
        val encoder = Charsets.UTF_8.newEncoder()
        if (!encoder.encode(CharBuffer.wrap(password), encoded, true).isUnderflow ||
            !encoder.flush(encoded).isUnderflow) return false
        bytes[encoded.position()] = '\n'.code.toByte()
        write(bytes, 0, encoded.position() + 1)
        flush()
        return true
    } finally {
        bytes.fill(0)
        password.fill('\u0000')
    }
}
