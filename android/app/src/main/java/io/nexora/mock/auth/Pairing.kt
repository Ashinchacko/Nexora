package io.nexora.mock.auth

import org.json.JSONObject
import java.net.URI
import java.util.Locale

@ConsistentCopyVisibility
internal data class Pairing private constructor(val address: String, val fingerprint: String) {
    val ip: String get() = URI(address).host
    val port: Int get() = URI(address).port

    fun json(): JSONObject = JSONObject()
        .put("version", 1)
        .put("address", address)
        .put("ca_fingerprint", fingerprint)

    companion object {
        private val addressPattern = Regex("""https://(100\.(?:0|[1-9][0-9]{0,2})\.(?:0|[1-9][0-9]{0,2})\.(?:0|[1-9][0-9]{0,2})):8443/?""")
        private val fingerprints = Regex("SHA256:[0-9A-F]{64}")
        private val separatedHex = Regex("""(?:[0-9A-F]{2}:){31}[0-9A-F]{2}""")
        private val qrField = """(?:"version"[ \t\r\n]*:[ \t\r\n]*1|"address"[ \t\r\n]*:[ \t\r\n]*"[^"\\\x00-\x1F]+"|"ca_fingerprint"[ \t\r\n]*:[ \t\r\n]*"[Ss][Hh][Aa]256:[0-9a-fA-F]{64}")"""
        private val qrShape = Regex("""[ \t\r\n]*\{[ \t\r\n]*$qrField(?:[ \t\r\n]*,[ \t\r\n]*$qrField){2}[ \t\r\n]*\}[ \t\r\n]*""")

        fun manual(address: String, fingerprint: String): Pairing {
            val ip = addressPattern.matchEntire(address.trim())?.groupValues?.get(1)
            require(ip != null && ip.split('.').map(String::toInt).let {
                it[1] in 64..127 && it[2] <= 255 && it[3] <= 255
            }) { "Enter the installer's NetBird HTTPS address on port 8443." }
            val hex = fingerprint.trim().uppercase(Locale.ROOT).removePrefix("SHA256:")
            val pin = "SHA256:" + if (separatedHex.matches(hex)) hex.replace(":", "") else hex
            require(fingerprints.matches(pin)) { "Enter the installer's 64-digit SHA-256 CA fingerprint." }
            return Pairing("https://$ip:8443", pin)
        }

        fun qr(value: String): Pairing {
            require(value.length <= 1024 && qrShape.matches(value)) { "This is not a version 1 Nexora pairing QR code." }
            val fields = runCatching { JSONObject(value) }.getOrNull()
            require(fields != null && fields.length() == 3 && fields.opt("version") == 1 &&
                fields.opt("address") is String && fields.opt("ca_fingerprint") is String
            ) { "This is not a version 1 Nexora pairing QR code." }
            return manual(fields.getString("address"), fields.getString("ca_fingerprint"))
        }
    }
}
