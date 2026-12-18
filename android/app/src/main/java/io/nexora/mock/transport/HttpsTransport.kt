package io.nexora.mock.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/** One immutable profile. Replace the transport when rotating the approved CA. */
internal class HttpsTransport(
    origin: String,
    private val ca: X509Certificate? = null,
    fingerprint: String? = null,
    private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) : Wire {
    val origin = canonicalOrigin(origin)
    private val sockets = profileSockets(ca, fingerprint)

    override suspend fun send(request: Request): Reply = withContext(Dispatchers.IO) {
        val route = URI(request.path)
        require(request.path.startsWith("/api/") && route.rawFragment == null)
        require(route.normalize() == route && '%' !in route.rawPath)
        require(request.method in setOf("GET", "POST", "DELETE"))
        require(request.body == null || request.method == "POST")
        require(request.token?.all { it.code in 33..126 } != false)
        val connection = open(URL(origin + request.path))
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { connection.disconnect() }
            if (!continuation.isActive) return@suspendCancellableCoroutine
            val result = runCatching {
                try {
                    connection.exchange(request)
                } finally {
                    connection.disconnect()
                }
            }
            continuation.resumeWith(result)
        }
    }

    private fun HttpsURLConnection.exchange(request: Request): Reply {
        ca?.let { checkValidity(it) }
        sslSocketFactory = sockets
        instanceFollowRedirects = false
        useCaches = false
        connectTimeout = 10_000
        readTimeout = 15_000
        requestMethod = request.method
        setRequestProperty("Accept", "application/json")
        request.token?.let { setRequestProperty("Authorization", "Bearer " + it) }
        request.body?.let {
            val bytes = it.toByteArray()
            doOutput = true
            setFixedLengthStreamingMode(bytes.size)
            setRequestProperty("Content-Type", "application/json")
            outputStream.use { stream -> stream.write(bytes) }
        }
        val status = responseCode
        if (status in 300..399 || status !in 200..599) throw ProtocolException("Unexpected HTTP status")
        val body = when {
            status == 204 -> ""
            status >= 400 -> errorStream?.use { it.readBounded() }.orEmpty()
            else -> inputStream.use { it.readBounded() }
        }
        val retry = getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        return Reply(status, body, retry)
    }

    private fun InputStream.readBounded(): String {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            if (bytes.size() + count > 2 * 1024 * 1024) throw ProtocolException("Response too large")
            bytes.write(buffer, 0, count)
        }
        return bytes.toString("UTF-8")
    }
}

private fun canonicalOrigin(input: String): String {
    val uri = URI.create(input)
    require(uri.scheme.equals("https", ignoreCase = true))
    require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
    require(uri.rawPath in setOf("", "/") && !uri.rawAuthority.orEmpty().endsWith(":"))
    val host = requireNotNull(uri.host).lowercase()
    require('%' !in host && (uri.port == -1 || uri.port in 1..65535))
    val authority = if (':' in host && !host.startsWith("[")) "[$host]" else host
    return "https://" + authority + if (uri.port == -1 || uri.port == 443) "" else ":" + uri.port
}

private fun checkValidity(ca: X509Certificate) {
    try {
        ca.checkValidity()
    } catch (e: java.security.cert.CertificateException) {
        throw SSLException("Invalid CA validity period", e)
    }
}

private fun profileSockets(ca: X509Certificate?, fingerprint: String?): SSLSocketFactory {
    val trust = if (ca == null) {
        require(fingerprint == null)
        null // Platform trust and normal HTTPS hostname verification.
    } else {
        checkValidity(ca)
        val digest = MessageDigest.getInstance("SHA-256").digest(ca.encoded)
            .joinToString("") { "%02x".format(it) }
        if (ca.basicConstraints < 0 || digest != fingerprint?.replace(":", "")?.lowercase()) {
            throw SSLException("Unverified profile CA")
        }
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("profile", ca)
        }
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(store)
        }.trustManagers
    }
    val context = SSLContext.getInstance("TLS").apply { init(null, trust, null) }
    return ModernTls(context.socketFactory)
}

// Android 8 can still offer legacy versions. Restrict the socket before any handshake.
private class ModernTls(private val base: SSLSocketFactory) : SSLSocketFactory() {
    private fun secure(socket: Socket): Socket = (socket as SSLSocket).apply {
        enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        if (enabledProtocols.isEmpty()) throw SSLException("TLS 1.2 or newer required")
    }
    override fun getDefaultCipherSuites() = base.defaultCipherSuites
    override fun getSupportedCipherSuites() = base.supportedCipherSuites
    override fun createSocket() = secure(base.createSocket())
    override fun createSocket(s: Socket, h: String, p: Int, close: Boolean) =
        secure(base.createSocket(s, h, p, close))
    override fun createSocket(h: String, p: Int) = secure(base.createSocket(h, p))
    override fun createSocket(h: InetAddress, p: Int) = secure(base.createSocket(h, p))
    override fun createSocket(h: String, p: Int, local: InetAddress, lp: Int) =
        secure(base.createSocket(h, p, local, lp))
    override fun createSocket(h: InetAddress, p: Int, local: InetAddress, lp: Int) =
        secure(base.createSocket(h, p, local, lp))
}
