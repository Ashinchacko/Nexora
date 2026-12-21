package io.nexora.mock.certificates

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.AppsCatalog
import io.nexora.mock.apps.store.ApplicationIcon
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.SectionTitle
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.monitoring.stampLabel
import java.time.Instant
import java.net.URI
import java.time.Duration

internal fun CertificateApp.iconKey(): String? {
    fun normalize(value: String) = value.lowercase().filter(Char::isLetterOrDigit)
    val byName = normalize(name.removePrefix("nexora-"))
    return AppsCatalog.entries.firstOrNull {
        byName == normalize(it.name) || byName == normalize(it.id)
    }?.iconKey
}

internal fun certificateValidity(expires: Instant?, now: Instant = Instant.now()): String? {
    expires ?: return null
    if (!expires.isAfter(now)) return "Expired"
    val days = Duration.between(now, expires).toDays()
    return when (days) {
        0L -> "Less than 1 day left"
        1L -> "1 day left"
        else -> "$days days left"
    }
}

internal fun CertificateEndpoint.httpsPort(): Int? = url?.let {
    runCatching { URI(it).port }.getOrNull()?.let { port -> if (port == -1) 443 else port.takeIf { it in 1..65535 } }
}

internal fun certificateResultMessage(job: CertificateJob): String {
    if (job.state !in setOf("completed", "succeeded")) return when (job.action) {
        "enable" -> "Could not enable HTTPS."
        "renew" -> "Certificate renewal could not be verified."
        "remove" -> "Certificate deletion could not be verified."
        "rotate" -> "Could not rotate the certificate authority."
        else -> "Certificate operation could not be verified."
    }
    return when (job.action) {
        "enable" -> "HTTPS enabled."
        "renew" -> "Certificate renewed."
        "remove" -> "Certificate deleted."
        "rotate" -> "Certificate authority rotated."
        else -> "Certificate operation completed."
    }
}

@Composable
internal fun ApplicationCertificateCard(
    app: CertificateApp, enabled: Boolean, onOpen: () -> Unit,
    onAction: (String, CertificateEndpoint) -> Unit,
) {
    ShadedCard(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ApplicationIcon(app.iconKey(), app.name, 38.dp)
                Column(Modifier.weight(1f)) {
                    Text(app.name, style = MaterialTheme.typography.titleMedium)
                    if (app.endpoints.isEmpty()) MetricLabel("No web endpoints detected")
                }
            }
            app.endpoints.forEachIndexed { index, endpoint ->
                if (index > 0) HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Port ${endpoint.hostPort} · ${endpoint.label}", style = MaterialTheme.typography.bodyMedium)
                    certificateValidity(endpoint.certificate?.notAfter)?.let { MetricLabel(it) }
                }
                if (endpoint.managed || endpoint.canEnable) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (endpoint.managed) {
                            MotionOutlinedButton(onClick = { onAction("renew", endpoint) }, enabled = enabled,
                                modifier = Modifier.weight(1f)) { Text("Renew") }
                            MotionTextButton(onClick = { onAction("remove", endpoint) }, enabled = enabled,
                                modifier = Modifier.weight(1f)) { Text("Delete") }
                        } else {
                            MotionOutlinedButton(onClick = { onAction("enable", endpoint) }, enabled = enabled) { Text("Enable HTTPS") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun EndpointDetails(
    app: CertificateApp, endpoint: CertificateEndpoint, demo: Boolean,
    open: (String) -> Unit, copy: (String) -> Unit,
) {
    CertificatePanel {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ApplicationIcon(app.iconKey(), app.name, 38.dp)
            Text(endpoint.label, style = MaterialTheme.typography.titleMedium)
        }
        val expiration = endpoint.certificate?.notAfter
        expiration?.let { CertificateField("Expires", stampLabel.format(it)) }
        certificateValidity(expiration)?.let { CertificateField("Remaining validity", it) }
        CertificateField("Application port", endpoint.hostPort.toString())
        endpoint.httpsPort()?.let { CertificateField("HTTPS port", it.toString()) }
        if (endpoint.managed) CertificateField("Automatic renewal", if (endpoint.autoRenew) "On" else "Off")
        endpoint.url?.let { url ->
            CertificateField("Application URL", url)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MotionOutlinedButton(onClick = { open(url) }, enabled = !demo && endpoint.secured,
                    modifier = Modifier.weight(1f)) { Text("Open") }
                MotionTextButton(onClick = { copy(url) }, modifier = Modifier.weight(1f)) { Text("Copy URL") }
            }
        }
        CertificateAdvanced(endpoint.id) {
            endpoint.binding.takeIf(String::isNotBlank)?.let { CertificateField("Host binding", it) }
            endpoint.containerPort.takeIf { it > 0 }?.let { CertificateField("Container port", it.toString()) }
            if (endpoint.exposed) MetricLabel("The application also accepts direct connections.")
            endpoint.certificate?.let { TechnicalCertificate(it) }
        }
    }
}

@Composable
internal fun AuthorityCard(
    ca: PublicCertificate, managed: Int, demo: Boolean, canRotate: Boolean,
    trust: () -> Unit, rotate: () -> Unit,
) {
    CertificatePanel {
        SectionTitle("Nexora Local CA")
        val now = Instant.now()
        val validity = certificateValidity(ca.notAfter, now)
        CertificateField("Status", when {
            validity == "Expired" -> "Expired"
            validity != null && ca.notBefore?.isAfter(now) != true -> "Active"
            else -> "Unverified"
        })
        CertificateField("Managed certificates", managed.toString())
        validity?.takeUnless { it == "Expired" }?.let { CertificateField("Remaining validity", it) }
        MotionOutlinedButton(onClick = trust, enabled = demo || ca.pem != null) { Text("Trust this server") }
        CertificateAdvanced("ca") {
            TechnicalCertificate(ca, dates = true)
            MotionTextButton(onClick = rotate, enabled = canRotate && managed == 0) { Text("Rotate CA") }
            if (managed != 0) MetricLabel("Delete managed HTTPS certificates before rotating the CA.")
        }
    }
}

@Composable
private fun CertificatePanel(content: @Composable () -> Unit) {
    ShadedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            content()
        }
    }
}

@Composable
private fun CertificateAdvanced(id: String, content: @Composable () -> Unit) {
    var expanded by rememberSaveable(id) { mutableStateOf(false) }
    MotionTextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "Hide advanced details" else "Advanced details")
    }
    if (expanded) content()
}

@Composable
private fun TechnicalCertificate(certificate: PublicCertificate, dates: Boolean = false) {
    certificate.subject.takeIf(String::isNotBlank)?.let { CertificateField("Subject", it) }
    certificate.issuer.takeIf(String::isNotBlank)?.let { CertificateField("Issuer", it) }
    certificate.names.takeIf(List<String>::isNotEmpty)?.let { CertificateField("Alternative names", it.joinToString()) }
    certificate.notBefore?.let { CertificateField("Valid from", stampLabel.format(it)) }
    if (dates) certificate.notAfter?.let { CertificateField("Valid until", stampLabel.format(it)) }
    certificate.fingerprint.takeIf(String::isNotBlank)?.let { CertificateField("SHA-256", it) }
}

@Composable
private fun CertificateField(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1.45f), style = MaterialTheme.typography.bodySmall)
    }
}
