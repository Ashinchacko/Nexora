package io.nexora.mock.auth

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal class ApiFailure(
    val status: Int, message: String, val connectivityFailure: Boolean = false,
    val code: String? = null,
) : IOException(message)

internal interface PairedTransport {
    fun request(connection: PairedConnection, path: String, token: String? = null, payload: JSONObject? = null): JSONObject
    fun retrieveCa(connection: PairedConnection): String
}

internal fun ConnectivityManager.overlayNetwork(pairing: Pairing): Network? {
    val network = activeNetwork ?: return null
    if (getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return null
    val links = getLinkProperties(network) ?: return null
    val address = InetAddress.getByAddress(pairing.ip.split('.').map { it.toInt().toByte() }.toByteArray())
    val hasOverlayAddress = links.linkAddresses.any {
        val bytes = it.address.address
        bytes.size == 4 && bytes[0].toInt() == 100 && bytes[1].toInt() in 64..127
    }
    return network.takeIf { hasOverlayAddress && links.routes.any { it.matches(address) } }
}

internal class PairedApi(context: Context) : PairedTransport {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private data class TlsBinding(
        val network: Network, val pairing: Pairing, val ca: String?, val factory: SSLSocketFactory,
    )
    private var tlsBinding: TlsBinding? = null

    @Synchronized
    private fun socketFactory(network: Network, paired: PairedConnection): SSLSocketFactory {
        tlsBinding?.let {
            if (it.network == network && it.pairing == paired.pairing && it.ca == paired.ca) return it.factory
        }
        val tls = SSLContext.getInstance("TLS")
        tls.init(null, arrayOf(PinnedCaTrustManager(paired.pairing, paired.ca)), null)
        return tls.socketFactory.also { tlsBinding = TlsBinding(network, paired.pairing, paired.ca, it) }
    }

    override fun request(connection: PairedConnection, path: String, token: String?, payload: JSONObject?): JSONObject {
        check(connection.ca != null || (path == "health" && token == null && payload == null))
        val body = requestBody(connection, path, token, payload).toString(Charsets.UTF_8)
        return if (path.startsWith("podman/") && body.trimStart().startsWith("[")) {
            JSONObject().put("items", JSONArray(body))
        } else JSONObject(body)
    }

    override fun retrieveCa(connection: PairedConnection): String {
        val bytes = requestBody(connection, "tls/ca", null, null)
        val input = ByteArrayInputStream(bytes)
        val ca = CertificateFactory.getInstance("X.509").generateCertificate(input) as X509Certificate
        if (input.readBytes().any { it.toInt().toChar() !in " \t\n\r" }) {
            throw CertificateException("Unexpected content after the public CA")
        }
        checkCa(connection.pairing, ca)
        return Base64.getEncoder().encodeToString(ca.encoded)
    }

    private fun requestBody(paired: PairedConnection, path: String, token: String?, payload: JSONObject?): ByteArray {
        val network = manager.overlayNetwork(paired.pairing)
            ?: throw ApiFailure(0, "Connect to NetBird on this phone and try again.", connectivityFailure = true)
        val connection = try {
            network.openConnection(URL("${paired.pairing.address}/api/v1/$path"), Proxy.NO_PROXY) as HttpsURLConnection
        } catch (failure: IOException) {
            throw ApiFailure(0, "The server is unreachable over NetBird.", isConnectionFailure(failure))
        }
        var responseConsumed = false
        try {
            connection.sslSocketFactory = socketFactory(network, paired)
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 3_000
            val filesRequest = path.startsWith("files/")
            val powerRequest = path.startsWith("power/")
            val updatesRequest = path == "updates" || path == "updates/check"
            val podmanRequest = path.startsWith("podman/")
            val administrationRequest = path.startsWith("admin/") || path == "auth/enroll"
            val notificationRequest = path == "notifications" || path.startsWith("notifications/") ||
                path.startsWith("notifications?")
            connection.readTimeout = when {
                podmanRequest -> 36_000
                administrationRequest || path.startsWith("services/") -> 8_000
                powerRequest || filesRequest || path == "services" -> 5_000
                else -> 3_000
            }
            connection.setRequestProperty("Accept", if (path == "tls/ca") "application/x-pem-file" else "application/json")
            if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
            if (payload != null || path == "auth/logout") connection.requestMethod = "POST"
            if (payload != null) {
                val bytes = payload.toString().toByteArray(Charsets.UTF_8)
                try {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.setFixedLengthStreamingMode(bytes.size)
                    connection.connect()
                    connection.outputStream.use { it.write(bytes) }
                } finally {
                    bytes.fill(0)
                }
            }
            val status = connection.responseCode
            if (status != 200 && !(status == 202 && (podmanRequest || path == "power/reboot" || path == "power/shutdown"))) {
                val code = if (powerRequest || filesRequest || podmanRequest || administrationRequest ||
                    notificationRequest || path == "auth/login") runCatching {
                    connection.errorStream?.use { input ->
                        val buffer = ByteArray(1025)
                        var bytes = 0
                        while (bytes < buffer.size) {
                            val count = input.read(buffer, bytes, buffer.size - bytes)
                            if (count < 0) break
                            bytes += count
                        }
                        if (bytes < buffer.size) JSONObject(String(buffer, 0, bytes, Charsets.UTF_8)).optString("error")
                        else null
                    }
                }.getOrNull() else null
                val message = when {
                    code == "invitation_invalid" || path == "auth/enroll" && status == 401 ->
                        "This invitation has expired, was revoked, or was already used. Ask the server administrator for a new QR code."
                    code == "last_administrator" -> "Keep at least one active administrator."
                    code == "account_not_found" -> "This administrator or invitation is no longer available."
                    code == "device_not_found" -> "This device is no longer registered."
                    code == "device_revoked" -> "This device's Nexora access has been revoked."
                    code == "invalid_credentials" && path.startsWith("admin/") -> "Your administrator password is incorrect."
                    code == "invalid_request" && path == "auth/enroll" ->
                        "Check the account details. Use a password with at least 15 characters and no control characters."
                    else -> when (status) {
                        401 -> if (path == "auth/login") "The administrator username or password is incorrect."
                            else "Your session has expired. Sign in again."
                        429 -> if (podmanRequest) "The server is busy. Try again in a moment."
                            else "Too many sign-in attempts. Wait a minute and try again."
                        else -> "The Nexora server returned an error (HTTP $status)."
                    }
                }
                throw ApiFailure(status, message, code = code)
            }
            val body = connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(1024)
                val maxBytes = when {
                    podmanRequest -> 4 * 1024 * 1024
                    updatesRequest -> 2 * 1024 * 1024
                    administrationRequest || notificationRequest || path == "backup" ||
                        path == "drive-protection" -> 512 * 1024
                    path.startsWith("metrics/") || path.startsWith("storage/") || filesRequest || path == "services" -> 512 * 1024
                    else -> 8192
                }
                val started = System.nanoTime()
                while (true) {
                    val length = input.read(buffer)
                    if (length < 0) break
                    if (output.size() + length > maxBytes || System.nanoTime() - started > 3_000_000_000L) {
                        throw ApiFailure(0, "The server response exceeded the connection limits.")
                    }
                    output.write(buffer, 0, length)
                }
                output.toByteArray()
            }
            responseConsumed = true
            return body
        } catch (failure: ApiFailure) {
            throw failure
        } catch (_: SSLException) {
            throw ApiFailure(0, "The server certificate could not be verified. Check its address and CA fingerprint.")
        } catch (failure: IOException) {
            if (failure.message?.contains("Hostname", ignoreCase = true) == true) {
                throw ApiFailure(0, "The server certificate does not match the paired address.")
            }
            throw ApiFailure(0, "The server is unreachable over NetBird. Check the connection and try again.",
                isConnectionFailure(failure))
        } finally {
            // A fully consumed and closed response stream can return the connection to Android's pool.
            if (!responseConsumed) connection.disconnect()
        }
    }
}

private fun isConnectionFailure(failure: IOException): Boolean =
    failure is ConnectException || failure is SocketTimeoutException || failure is SocketException

private fun checkCa(pairing: Pairing, ca: X509Certificate) {
    val expected = pairing.fingerprint.removePrefix("SHA256:").chunked(2)
        .map { it.toInt(16).toByte() }.toByteArray()
    val fingerprint = MessageDigest.getInstance("SHA-256").digest(ca.encoded)
    if (!MessageDigest.isEqual(expected, fingerprint) || ca.basicConstraints < 0 ||
        ca.subjectX500Principal != ca.issuerX500Principal
    ) {
        throw CertificateException("Pairing CA mismatch")
    }
    ca.checkValidity()
    ca.verify(ca.publicKey)
}

internal class PinnedCaTrustManager(private val pairing: Pairing, savedCa: String? = null) : X509TrustManager {
    private val saved = savedCa?.let { Base64.getDecoder().decode(it) }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
        throw CertificateException("Client certificates are unsupported")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        try {
            if (chain.size != 2 || chain.first().basicConstraints >= 0) {
                throw CertificateException("Expected the HTTPS leaf and its pairing CA")
            }
            val ca = chain.last()
            checkCa(pairing, ca)
            if (saved != null && !MessageDigest.isEqual(saved, ca.encoded)) {
                throw CertificateException("The server CA changed")
            }
            if (chain.first().subjectAlternativeNames?.any { it[0] == 7 && it[1] == pairing.ip } != true) {
                throw CertificateException("The certificate lacks the paired IPv4 address")
            }
            val anchors = KeyStore.getInstance(KeyStore.getDefaultType())
            anchors.load(null)
            anchors.setCertificateEntry("nexora", ca)
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(anchors)
            factory.trustManagers.filterIsInstance<X509TrustManager>().single().checkServerTrusted(chain, authType)
            // HttpsURLConnection also verifies the hostname from the HTTPS URL.
        } catch (failure: Exception) {
            throw CertificateException("Nexora pairing verification failed", failure)
        }
    }
}
