package io.nexora.mock.auth

import org.json.JSONObject
import java.net.URI
import java.util.Base64
import java.util.Locale

internal data class SshTarget(
    val port: Int,
    val username: String,
    val hostKeyAlgorithm: String,
    val hostKeyFingerprint: String,
) {
    init {
        require(port in 1..65535)
        require(username != "root" && username.matches(Regex("[A-Za-z_][A-Za-z0-9_-]{0,31}")))
        require(hostKeyAlgorithm == "ssh-ed25519")
        val hash = hostKeyFingerprint.removePrefix("SHA256:")
        require(hostKeyFingerprint.startsWith("SHA256:") && hash.matches(Regex("[A-Za-z0-9+/]{43}")) &&
            Base64.getEncoder().withoutPadding().encodeToString(Base64.getDecoder().decode(hash)) == hash)
    }

    fun json(): JSONObject = JSONObject().put("port", port).put("username", username)
        .put("host_key_algorithm", hostKeyAlgorithm).put("host_key_fingerprint", hostKeyFingerprint)
}

internal class ScannedPairing(val pairing: Pairing, val enrollmentToken: String? = null)

@ConsistentCopyVisibility
internal data class Pairing private constructor(val address: String, val fingerprint: String, val ssh: SshTarget? = null) {
    val ip: String get() = URI(address).host
    val port: Int get() = URI(address).port
    fun withSsh(target: SshTarget): Pairing = copy(ssh = target)

    fun json(): JSONObject = JSONObject()
        .put("version", 1)
        .put("address", address)
        .put("ca_fingerprint", fingerprint)
        .apply { ssh?.let { put("ssh", it.json()) } }

    companion object {
        private val addressPattern = Regex("""https://(100\.(?:0|[1-9][0-9]{0,2})\.(?:0|[1-9][0-9]{0,2})\.(?:0|[1-9][0-9]{0,2})):8443/?""")
        private val fingerprints = Regex("SHA256:[0-9A-F]{64}")
        private val separatedHex = Regex("""(?:[0-9A-F]{2}:){31}[0-9A-F]{2}""")
        private const val ws = "[ \\t\\r\\n]*"
        private val sshField = """(?:"port"$ws:$ws[1-9][0-9]{0,4}|"username"$ws:$ws"[A-Za-z_][A-Za-z0-9_-]{0,31}"|"host_key_algorithm"$ws:$ws"ssh-ed25519"|"host_key_fingerprint"$ws:$ws"SHA256:[A-Za-z0-9+/]{43}")"""
        private val qrField = """(?:"version"$ws:$ws(?:1)|"address"$ws:$ws"[^"\\\x00-\x1F]+"|"ca_fingerprint"$ws:$ws"[Ss][Hh][Aa]256:[0-9a-fA-F]{64}"|"enrollment_token"$ws:$ws"[A-Za-z0-9_-]{43}"|"ssh"$ws:$ws\{$ws$sshField(?:$ws,$ws$sshField){3}$ws\})"""
        private val qrFields = Regex(qrField)
        private val qrShape = Regex("""$ws\{$ws$qrField(?:$ws,$ws$qrField){2,4}$ws\}$ws""")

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
            val scanned = scan(value)
            require(scanned.enrollmentToken == null) { "This is an administrator invitation." }
            return scanned.pairing
        }

        fun scan(value: String): ScannedPairing {
            require(value.length <= 1024 && qrShape.matches(value)) { "This is not a version 1 Nexora pairing QR code." }
            val fields = runCatching { JSONObject(value) }.getOrNull()
            require(fields != null && fields.opt("version") == 1 &&
                fields.opt("address") is String && fields.opt("ca_fingerprint") is String
            ) { "This is not a version 1 Nexora pairing QR code." }
            val token = fields.opt("enrollment_token") as? String
            val expectedSize = 3 + (if (fields.has("ssh")) 1 else 0) + (if (token == null) 0 else 1)
            require(fields.length() == expectedSize && qrFields.findAll(value).count() == expectedSize &&
                (token == null || isEnrollmentToken(token))) {
                "Invalid administrator invitation."
            }
            return ScannedPairing(stored(fields), token)
        }

        fun isEnrollmentToken(token: String): Boolean = token.matches(Regex("[A-Za-z0-9_-]{43}")) &&
            runCatching {
                Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(token)) == token
            }.getOrDefault(false)

        fun stored(fields: JSONObject): Pairing {
            require(fields.opt("version") == 1)
            val base = manual(fields.getString("address"), fields.getString("ca_fingerprint"))
            if (!fields.has("ssh")) return base
            val ssh = fields.getJSONObject("ssh")
            require(ssh.length() == 4)
            val port = ssh.opt("port") as? Int
            val username = ssh.opt("username") as? String
            val algorithm = ssh.opt("host_key_algorithm") as? String
            val pin = ssh.opt("host_key_fingerprint") as? String
            require(port != null && username != null && algorithm != null && pin != null) { "Invalid SSH pairing details." }
            return base.copy(ssh = SshTarget(port, username, algorithm, pin))
        }
    }
}
