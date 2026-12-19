package io.nexora.mock.auth

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal class ApiFailure(val status: Int, message: String) : IOException(message)

internal class PairedApi(
    private val openConnection: (Pairing, URL) -> HttpsURLConnection,
) {
    constructor(context: Context) : this({ pairing, url ->
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork
        val capabilities = network?.let(manager::getNetworkCapabilities)
        val links = network?.let(manager::getLinkProperties)
        val address = InetAddress.getByAddress(pairing.ip.split('.').map { it.toInt().toByte() }.toByteArray())
        val hasOverlayAddress = links?.linkAddresses?.any {
            val bytes = it.address.address
            bytes.size == 4 && bytes[0].toInt() == 100 && bytes[1].toInt() in 64..127
        } == true
        if (network == null || capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true ||
            !hasOverlayAddress || links.routes.none { it.matches(address) }
        ) {
            throw ApiFailure(0, "Connect to NetBird on this phone and try again.")
        }
        network.openConnection(url, Proxy.NO_PROXY) as HttpsURLConnection
    })

    fun request(pairing: Pairing, path: String, token: String? = null, payload: JSONObject? = null): JSONObject {
        val connection = try {
            openConnection(pairing, URL(pairing.address + "/api/v1/" + path))
        } catch (failure: ApiFailure) {
            throw failure
        } catch (_: IOException) {
            throw ApiFailure(0, "The server is unreachable over NetBird. Check the connection and try again.")
        }
        val tls = SSLContext.getInstance("TLS")
        tls.init(null, arrayOf(PinnedCaTrustManager(pairing)), null)
        connection.sslSocketFactory = tls.socketFactory
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("Connection", "close")
        if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
        if (payload != null || path == "auth/logout") connection.requestMethod = "POST"
        try {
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
            if (status != 200) throw ApiFailure(status, when (status) {
                401 -> if (path == "auth/login") "The administrator username or password is incorrect."
                    else "Your session has expired. Sign in again."
                429 -> "Too many sign-in attempts. Wait a minute and try again."
                else -> "The Nexora server returned an error (HTTP $status)."
            })
            return connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(1024)
                while (true) {
                    val length = input.read(buffer)
                    if (length < 0) break
                    if (output.size() + length > 8192) throw ApiFailure(0, "The server response is too large.")
                    output.write(buffer, 0, length)
                }
                JSONObject(output.toString("UTF-8"))
            }
        } catch (failure: ApiFailure) {
            throw failure
        } catch (_: SSLException) {
            throw ApiFailure(0, "The server certificate could not be verified. Check its address and CA fingerprint.")
        } catch (failure: IOException) {
            // Android's HTTPS implementation may report IP SAN rejection as a plain IOException.
            if (failure.message?.contains("Hostname", ignoreCase = true) == true) {
                throw ApiFailure(0, "The server certificate does not match the paired address.")
            }
            throw ApiFailure(0, "The server is unreachable over NetBird. Check the connection and try again.")
        } finally {
            connection.disconnect()
        }
    }
}

internal class PinnedCaTrustManager(private val pairing: Pairing) : X509TrustManager {
    private val expected = pairing.fingerprint.removePrefix("SHA256:").chunked(2)
        .map { it.toInt(16).toByte() }.toByteArray()

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
        throw CertificateException("Client certificates are unsupported")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        try {
            if (chain.size != 2) throw CertificateException("Expected the server and its pairing CA")
            val ca = chain.last()
            val fingerprint = MessageDigest.getInstance("SHA-256").digest(ca.encoded)
            if (!MessageDigest.isEqual(expected, fingerprint) || ca.basicConstraints < 0 ||
                ca.subjectX500Principal != ca.issuerX500Principal || chain.first().basicConstraints >= 0
            ) {
                throw CertificateException("Pairing CA mismatch")
            }
            if (chain.first().subjectAlternativeNames?.any { it[0] == 7 && it[1] == pairing.ip } != true) {
                throw CertificateException("The certificate lacks the paired IPv4 address")
            }
            ca.checkValidity()
            ca.verify(ca.publicKey)
            val anchors = KeyStore.getInstance(KeyStore.getDefaultType())
            anchors.load(null)
            anchors.setCertificateEntry("nexora", ca)
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(anchors)
            val platform = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
            platform.checkServerTrusted(chain, authType)
            // HttpsURLConnection still performs standard IP SAN verification using the request URL.
        } catch (failure: Exception) {
            throw CertificateException("Nexora pairing verification failed", failure)
        }
    }
}
