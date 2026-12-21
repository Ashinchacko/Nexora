package io.nexora.mock.certificates

import java.time.Instant
import java.time.temporal.ChronoUnit

internal fun demoCertificates(): CertificateSnapshot {
    val apps = listOf(
        CertificateApp("immich", "Immich", listOf(demoEndpoint("1", 2283))),
        CertificateApp("jellyfin", "Jellyfin", listOf(demoEndpoint("2", 8096))),
        CertificateApp("nextcloud", "Nextcloud", listOf(demoEndpoint("3", 8080), demoEndpoint("4", 8081))),
    )
    val initial = CertificateSnapshot(apps, demoCa(), emptyList(), null)
    return simulateCertificate(initial, "enable", apps[1].endpoints.single().id).copy(jobs = emptyList())
}

private fun demoEndpoint(key: String, port: Int) = CertificateEndpoint(
    key.repeat(32), port, port, "127.0.0.1", "http", "unsecured", false, null, null, false,
)

private fun demoCa() = PublicCertificate(
    "Nexora application CA (demo)", "Nexora application CA (demo)", emptyList(),
    Instant.now(), Instant.now().plus(365, ChronoUnit.DAYS), "", null,
)

internal fun simulateCertificate(state: CertificateSnapshot, action: String, id: String?): CertificateSnapshot {
    if (action == "rotate") return state.copy(ca = demoCa())
    val now = Instant.now()
    return state.copy(apps = state.apps.map { app ->
        app.copy(endpoints = app.endpoints.map { endpoint ->
            if (endpoint.id != id) endpoint else if (action == "remove") {
                endpoint.copy(status = "unsecured", managed = false, url = null, certificate = null, autoRenew = false)
            } else {
                val name = app.id + ".example.test"
                endpoint.copy(status = "valid", managed = true, url = "https://" + name,
                    certificate = PublicCertificate(name, "Nexora application CA (demo)", listOf(name), now,
                        now.plus(90, ChronoUnit.DAYS), "", null), autoRenew = true)
            }
        })
    }, ca = state.ca ?: demoCa())
}
