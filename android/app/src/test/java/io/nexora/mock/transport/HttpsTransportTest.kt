package io.nexora.mock.transport

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.*

class HttpsTransportTest {
    private val origin = "https://server.example"

    @Test fun onlyCanonicalHttpsOrigins() {
        assertEquals(origin, HttpsTransport("HTTPS://Server.Example:443/").origin)
        assertEquals("https://[::1]:8443", HttpsTransport("https://[::1]:8443").origin)
        for (bad in listOf("http://host", "https://user@host", "$origin/a", "$origin?",
            "$origin#fragment", "$origin:0", "$origin:65536", "https://")) {
            assertThrows(IllegalArgumentException::class.java) { HttpsTransport(bad) }
        }
    }

    @Test fun rejectsRedirectAndUsesModernTls() {
        val connection = Stub { 302 }
        val transport = HttpsTransport(origin) { connection }
        assertThrows(ProtocolException::class.java) {
            runBlocking { transport.send(Request("GET", "/api/info")) }
        }
        assertFalse(connection.instanceFollowRedirects)
        assertSame(HttpsURLConnection.getDefaultHostnameVerifier(), connection.hostnameVerifier)
        (connection.sslSocketFactory.createSocket() as SSLSocket).use { socket ->
            assertTrue(socket.enabledProtocols.isNotEmpty())
            assertTrue(socket.enabledProtocols.all { it in listOf("TLSv1.2", "TLSv1.3") })
        }
        assertTrue(connection.closed)
    }

    @Test fun transportPreservesTlsAndTimeoutFailures() {
        for (cause in listOf(SSLHandshakeException("chain"), SSLPeerUnverifiedException("host"),
            SocketTimeoutException())) {
            val connection = Stub { throw cause }
            val transport = HttpsTransport(origin) { connection }
            assertThrows(cause.javaClass) { runBlocking { transport.send(Request("GET", "/api/info")) } }
            assertTrue(connection.connectTimeout > 0 && connection.readTimeout > 0)
            assertTrue(connection.closed)
        }
    }

    @Test fun privateCaRequiresMatchingFingerprint() {
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tm.init(null as java.security.KeyStore?)
        val ca = tm.trustManagers.filterIsInstance<X509TrustManager>().first().acceptedIssuers
            .first { it.basicConstraints >= 0 && runCatching { it.checkValidity() }.isSuccess }
        assertThrows(SSLException::class.java) { HttpsTransport(origin, ca, "00".repeat(32)) }
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(ca.encoded)
            .joinToString(":") { "%02X".format(it) }
        assertEquals(origin, HttpsTransport(origin, ca, fingerprint).origin)
    }

    @Test fun cancellationDisconnectsOutstandingRequest() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = java.util.concurrent.CountDownLatch(1)
        val connection = object : Stub({
            started.complete(Unit)
            stopped.await(5, java.util.concurrent.TimeUnit.SECONDS)
            204
        }) {
            override fun disconnect() {
                super.disconnect()
                stopped.countDown()
            }
        }
        val client = HttpsTransport(origin) { connection }
        withTimeout(3000) {
            val job = launch { client.send(Request("GET", "/api/info")) }
            started.await()
            job.cancelAndJoin()
            assertTrue(connection.closed)
        }
    }

    private open class Stub(val status: () -> Int) : HttpsURLConnection(URL("https://server.example/api/info")) {
        var closed = false
        override fun disconnect() { closed = true }
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = status()
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}
