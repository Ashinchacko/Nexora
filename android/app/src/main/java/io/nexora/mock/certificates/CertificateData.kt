package io.nexora.mock.certificates

import java.net.URI
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

internal data class CertificateTarget(
    val identity: String,
    val account: String?,
    val read: suspend (String?) -> JSONObject,
    val submit: suspend (CertificateRequest, suspend () -> CharArray?) -> JSONObject,
)

internal data class CertificateRequest(val id: String, val action: String, val endpointId: String?)

internal data class PublicCertificate(
    val subject: String,
    val issuer: String,
    val names: List<String>,
    val notBefore: Instant?,
    val notAfter: Instant?,
    val fingerprint: String,
    val pem: String?,
) {
    companion object {
        fun decode(value: JSONObject) = PublicCertificate(
            value.text("subject"), value.text("issuer"),
            value.optJSONArray("sans").strings(30), value.instant("not_before"), value.instant("not_after"),
            value.text("fingerprint"), value.optString("pem").takeIf(::publicPem),
        )
    }
}

internal data class CertificateEndpoint(
    val id: String,
    val hostPort: Int,
    val containerPort: Int,
    val binding: String,
    val scheme: String,
    val status: String,
    val managed: Boolean,
    val url: String?,
    val certificate: PublicCertificate?,
    val autoRenew: Boolean,
    val exposed: Boolean = false,
    val verifiedUpstream: Boolean = false,
) {
    val secured get() = status in setOf("valid", "managed", "external", "external_valid", "expiring")
    val canEnable get() = !managed && (scheme == "http" && status in setOf("unsecured", "http", "no_https", "none") ||
        scheme == "https" && verifiedUpstream && status in setOf("external", "external_valid", "expiring"))
    val label get() = when (status) {
        "valid", "managed" -> if (managed) "Nexora HTTPS active" else "External HTTPS"
        "external", "external_valid" -> "External HTTPS"
        "expiring" -> "Certificate expiring"
        "expired" -> "Certificate expired"
        "invalid" -> "Invalid certificate"
        "hostname_mismatch" -> "Hostname mismatch"
        "untrusted" -> "Untrusted certificate"
        "unsecured", "http", "no_https", "none" -> "HTTPS disabled"
        "offline" -> "Endpoint unavailable"
        else -> "HTTPS unverified"
    }
}

internal data class CertificateApp(val id: String, val name: String, val endpoints: List<CertificateEndpoint>)

internal data class CertificateJob(
    val id: String, val action: String, val state: String, val endpointId: String?,
    val error: String, val updatedAt: Long, val stage: String = "",
) {
    val active get() = state in setOf("queued", "running", "pending", "configuring", "verifying")
}

internal data class CertificateSnapshot(
    val apps: List<CertificateApp>, val ca: PublicCertificate?, val jobs: List<CertificateJob>, val error: String?,
) {
    companion object {
        fun decode(value: JSONObject): CertificateSnapshot {
            val apps = value.optJSONArray("applications").objects(128).mapNotNull { app ->
                val id = app.text("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
                val endpoints = app.optJSONArray("endpoints").objects(32).mapNotNull endpointRow@ { endpoint ->
                    val key = endpoint.optString("id").takeIf(receiptId::matches) ?: return@endpointRow null
                    val hostPort = endpoint.optInt("host_port")
                    val scheme = endpoint.optString("scheme")
                    if (hostPort !in 1..65535 || scheme !in setOf("http", "https")) return@endpointRow null
                    CertificateEndpoint(key, hostPort, endpoint.optInt("container_port"), endpoint.text("binding"),
                        scheme, endpoint.text("status"), endpoint.optBoolean("managed"),
                        endpoint.optString("url").takeIf(::verifiedUrl),
                        endpoint.optJSONObject("certificate")?.let(PublicCertificate::decode),
                        endpoint.optBoolean("auto_renew", endpoint.optBoolean("managed")), endpoint.optBoolean("exposed"),
                        endpoint.optBoolean("http_verified"))
                }.distinctBy(CertificateEndpoint::id)
                CertificateApp(id, app.text("name").ifBlank { id }, endpoints)
            }.distinctBy(CertificateApp::id)
            val jobs = value.optJSONArray("jobs").objects(64).mapNotNull { job ->
                val key = job.optString("id").takeIf(receiptId::matches) ?: return@mapNotNull null
                CertificateJob(key, job.text("action"), job.text("state"),
                    job.optString("endpoint_id").takeIf(receiptId::matches), job.text("error"),
                    job.optLong("updated_at_ms"), job.text("stage"))
            }.distinctBy(CertificateJob::id)
            return CertificateSnapshot(apps, value.optJSONObject("ca")?.let(PublicCertificate::decode),
                jobs, value.text("error").ifBlank { null })
        }
    }
}

internal val receiptId = Regex("[a-f0-9]{32}")

internal data class CertificateNotice(
    val id: String, val kind: String, val title: String, val detail: String, val observedAtMs: Long,
)

internal fun certificateNotices(snapshot: CertificateSnapshot, now: Instant = Instant.now()): List<CertificateNotice> = buildList {
    if (snapshot.error != null) return@buildList
    val names = mutableMapOf<String, String>()
    for (app in snapshot.apps) for (endpoint in app.endpoints) {
        names[endpoint.id] = app.name
        val certificate = endpoint.certificate ?: continue
        val expires = certificate.notAfter ?: continue
        if (!endpoint.managed || certificate.fingerprint.isBlank()) continue
        val kind = when {
            !expires.isAfter(now) -> "expired"
            !expires.isAfter(now.plusSeconds(14 * 24 * 60 * 60)) -> "expiring"
            else -> continue
        }
        val detail = if (kind == "expired") "The certificate has expired." else "The certificate is approaching expiration."
        add(CertificateNotice(endpoint.id + ":" + kind + ":" + certificate.fingerprint, kind, app.name, detail, now.toEpochMilli()))
    }
    for (job in snapshot.jobs) {
        val kind = when {
            job.action == "renew" && job.state in setOf("completed", "succeeded") -> "renewed"
            job.action == "renew" && job.state == "failed" -> "renewal_failed"
            job.action == "enable" && job.state == "failed" -> "configuration_failed"
            else -> continue
        }
        if (job.updatedAt <= 0) continue
        val detail = when (kind) {
            "renewed" -> "The certificate was renewed."
            "renewal_failed" -> "Certificate renewal failed."
            else -> "Private HTTPS configuration failed."
        }
        add(CertificateNotice(job.id + ":" + kind, kind, job.endpointId?.let(names::get) ?: "Certificates",
            job.error.ifBlank { detail }, job.updatedAt))
    }
}
private val publicCertificateEnvelope = Regex(
    """\A-----BEGIN CERTIFICATE-----\r?\n[A-Za-z0-9+/=\r\n]+-----END CERTIFICATE-----(?:\r?\n)?\z""",
)

private fun publicPem(value: String): Boolean = value.length in 1..16_384 && publicCertificateEnvelope.matches(value)

private fun verifiedUrl(value: String): Boolean = runCatching {
    val url = URI(value)
    url.scheme == "https" && url.host != null && url.userInfo == null && url.port in -1..65535 &&
        url.fragment == null && value.length <= 1024
}.getOrDefault(false)

private fun JSONArray?.objects(limit: Int) =
    (0 until (this?.length() ?: 0).coerceAtMost(limit)).mapNotNull { this?.optJSONObject(it) }

private fun JSONArray?.strings(limit: Int) =
    (0 until (this?.length() ?: 0).coerceAtMost(limit)).mapNotNull { (this?.opt(it) as? String)?.take(256) }

private fun JSONObject.text(key: String): String = (opt(key) as? String).orEmpty()
    .take(512).filter { !it.isISOControl() && it !in '\u202A'..'\u202E' && it !in '\u2066'..'\u2069' }

private fun JSONObject.instant(key: String): Instant? = runCatching {
    val value = opt(key)
    if (value is Number) Instant.ofEpochSecond(value.toLong()) else Instant.parse(value as String)
}.getOrNull()
