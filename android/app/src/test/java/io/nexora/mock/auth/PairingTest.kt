package io.nexora.mock.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.HexFormat

class PairingTest {
    private val address = "https://100.79.120.231:8443"
    private val hex = "AB01".repeat(16)
    private val fingerprint = "SHA256:$hex"
    @get:Rule val tmp = TemporaryFolder()

    @Test fun parsesInstallerPayloadAndManualFingerprint() {
        val scanned = Pairing.qr("""{"version":1,"address":"$address","ca_fingerprint":"$fingerprint"}""")
        assertEquals(address, scanned.address)
        assertEquals("100.79.120.231", scanned.ip)
        assertEquals(fingerprint, scanned.fingerprint)
        assertEquals(scanned, Pairing.manual(" $address/ ", hex.lowercase().chunked(2).joinToString(":")))
        assertEquals(scanned, Pairing.qr(scanned.json().toString()))
    }

    @Test fun invitationCodeKeepsTheTokenSeparateFromPersistablePairing() {
        val token = "A".repeat(43)
        val json = """{"version":1,"address":"$address","ca_fingerprint":"$fingerprint","enrollment_token":"$token"}"""
        val scanned = Pairing.scan(json)
        assertEquals(token, scanned.enrollmentToken)
        assertEquals(false, scanned.pairing.json().has("enrollment_token"))
        assertThrows(IllegalArgumentException::class.java) { Pairing.qr(json) }
        assertThrows(IllegalArgumentException::class.java) { Pairing.scan(json.replace(token, "B".repeat(43))) }
        assertThrows(IllegalArgumentException::class.java) {
            Pairing.scan(json.replace("\"version\":1", "\"version\":1,\"version\":1"))
        }
    }

    @Test fun refusesAlternateNetworkPaths() {
        listOf("http://100.79.120.231:8443", "https://192.168.0.1:8443", "https://100.128.0.1:8443",
            "https://100.63.0.1:8443", "https://100.79.120.256:8443", "https://100.79.120.231:443",
            "$address/path", "$address?token=x", "https://user@100.79.120.231:8443",
            "https://example.com:8443", "https://100.79.120.023:8443").forEach {
            assertThrows(IllegalArgumentException::class.java) { Pairing.manual(it, fingerprint) }
        }
    }

    @Test fun optionalSshTargetKeepsSshTrustIndependentAndRoundTrips() {
        val hostPin = "SHA256:" + "A".repeat(43)
        val fields = """"port":2222,"username":"operator","host_key_algorithm":"ssh-ed25519","host_key_fingerprint":"$hostPin""""
        val payload = """{"version":1,"ssh":{$fields},"address":"$address","ca_fingerprint":"$fingerprint"}"""
        val paired = Pairing.qr(payload)
        assertEquals(SshTarget(2222, "operator", "ssh-ed25519", hostPin), paired.ssh)
        assertEquals(fingerprint, paired.fingerprint)
        assertEquals(paired, Pairing.stored(paired.json()))
        assertEquals(null, Pairing.manual(address, fingerprint).ssh)
        listOf(
            payload.replace("operator", "root"),
            payload.replace("2222", "65536"),
            payload.replace("ssh-ed25519", "ssh-rsa"),
            payload.replace(hostPin, "SHA256:" + "B".repeat(43)),
            payload.replace("\"port\":2222", "\"username\":\"operator\""),
        ).forEach { invalid -> assertThrows(IllegalArgumentException::class.java) { Pairing.qr(invalid) } }
    }

    @Test fun refusesInvalidPinsAndPayloads() {
        assertThrows(IllegalArgumentException::class.java) { Pairing.manual(address, "SHA256:123") }
        listOf("2", "\"1\"", "null").forEach { version ->
            assertThrows(IllegalArgumentException::class.java) {
                Pairing.qr("""{"version":$version,"address":"$address","ca_fingerprint":"$fingerprint"}""")
            }
        }
        val valid = """{"version":1,"address":"$address","ca_fingerprint":"$fingerprint"}"""
        listOf(
            valid + " {}",
            valid.replace(fingerprint, hex),
            valid.replace("\"version\":1", "\"version\":1,\"version\":1"),
            valid.replace("\"version\":1", "'version':1"),
            valid.replace("\"version\":1", "\"version\":1,\"unexpected\":true"),
        ).forEach { payload -> assertThrows(IllegalArgumentException::class.java) { Pairing.qr(payload) } }
    }

    @Test fun pairingTrustRequiresBothThePinnedCaAndTheAddressSan() {
        val directory = tmp.newFolder()
        val fixturePassword = "nexora-test-fixture"
        fun keytool(store: String, vararg args: String) {
            val extension = if (System.getProperty("os.name", "").startsWith("Windows")) ".exe" else ""
            val executable = File(System.getProperty("java.home"), "bin/keytool$extension")
            val process = ProcessBuilder(listOf(executable.path, *args, "-keystore", store,
                "-storetype", "PKCS12", "-storepass", fixturePassword))
                .directory(directory).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(output, 0, process.waitFor())
        }
        keytool("root.p12", "-genkeypair", "-alias", "root", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=Nexora Test CA", "-ext", "BC=ca:true,pathlen:0", "-ext", "KU=keyCertSign")
        keytool("leaf.p12", "-genkeypair", "-alias", "leaf", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=Nexora Test Leaf")
        keytool("leaf.p12", "-certreq", "-alias", "leaf", "-file", "leaf.csr")
        keytool("root.p12", "-gencert", "-alias", "root", "-infile", "leaf.csr", "-outfile", "leaf.der",
            "-ext", "SAN=ip:100.79.120.231", "-ext", "EKU=serverAuth", "-ext", "KU=digitalSignature")
        val ca = KeyStore.getInstance("PKCS12").apply {
            File(directory, "root.p12").inputStream().use { load(it, fixturePassword.toCharArray()) }
        }.getCertificate("root") as X509Certificate
        val leaf = File(directory, "leaf.der").inputStream().use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
        val caHex = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ca.encoded))
        val chain = arrayOf(leaf, ca)
        val correct = PinnedCaTrustManager(Pairing.manual(address, caHex))
        correct.checkServerTrusted(chain, "ECDHE_ECDSA")
        assertThrows(CertificateException::class.java) {
            PinnedCaTrustManager(Pairing.manual(address, fingerprint)).checkServerTrusted(chain, "ECDHE_ECDSA")
        }
        assertThrows(CertificateException::class.java) {
            val wrongAddress = Pairing.manual("https://100.79.120.232:8443", caHex)
            PinnedCaTrustManager(wrongAddress).checkServerTrusted(chain, "ECDHE_ECDSA")
        }
        assertThrows(CertificateException::class.java) {
            correct.checkServerTrusted(arrayOf(leaf), "ECDHE_ECDSA")
        }
    }
}
