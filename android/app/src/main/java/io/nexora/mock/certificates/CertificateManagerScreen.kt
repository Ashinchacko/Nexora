package io.nexora.mock.certificates

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.R
import io.nexora.mock.backup.BackupAdministratorDialog
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.SectionTitle
import io.nexora.mock.monitoring.MonitorPanel
import io.nexora.mock.monitoring.stampLabel
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CertificateManagerScreen(
    modifier: Modifier = Modifier,
    target: CertificateTarget? = null,
    demo: Boolean = false,
    onNotice: (CertificateNotice) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val identity = target?.identity
    val receipts = remember(context) { context.getSharedPreferences("nexora-certificate-jobs", 0) }
    var snapshot by remember(identity, demo) { mutableStateOf(if (demo) demoCertificates() else null) }
    var pendingId by remember(identity) { mutableStateOf(identity?.let { receipts.getString(it, null) }?.takeIf(receiptId::matches)) }
    var absentReads by remember(identity) { mutableIntStateOf(0) }
    var error by remember(identity) { mutableStateOf<String?>(null) }
    var selected by remember(identity) { mutableStateOf<String?>(null) }
    var showCa by remember(identity) { mutableStateOf(false) }
    var confirmation by remember(identity) { mutableStateOf<Pair<String, CertificateEndpoint?>?>(null) }
    var prompt by remember(identity) { mutableStateOf<CompletableDeferred<CharArray?>?>(null) }
    var loading by remember(identity) { mutableStateOf(false) }
    var submitting by remember(identity) { mutableStateOf(false) }
    var refresh by remember(identity) { mutableIntStateOf(0) }
    var exportPem by remember(identity) { mutableStateOf<String?>(null) }
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    val notify by rememberUpdatedState(onNotice)
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-x509-ca-cert")) { uri ->
        val pem = exportPem
        exportPem = null
        if (uri != null && pem != null) scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    checkNotNull(context.contentResolver.openOutputStream(uri)).use {
                        it.write(pem.toByteArray(Charsets.US_ASCII))
                    }
                }
            }
            if (result.isFailure) error = "Could not export the public certificate."
        }
    }
    fun savePublic(certificate: PublicCertificate, name: String) {
        exportPem = certificate.pem ?: return
        export.launch(name)
    }
    fun accept(result: CertificateSnapshot, id: String?) {
        snapshot = result
        error = result.error
        val matching = result.jobs.firstOrNull { it.id == id }
        absentReads = if (id != null && result.error == null && matching == null) absentReads + 1 else 0
        if (id != null && (matching?.active == false || absentReads >= 2)) {
            pendingId = null
            identity?.let { receipts.edit().remove(it).apply() }
        }
    }
    LaunchedEffect(target, demo, refresh) {
        if (target == null || demo) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                if (!submitting) {
                    val original = pendingId
                    loading = true
                    try {
                        accept(CertificateSnapshot.decode(target.read(original)), original)
                        snapshot?.let { certificateNotices(it).forEach(notify) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        error = "Certificate status unavailable. Refresh to recover an accepted operation."
                    } finally {
                        loading = false
                    }
                }
                delay(if (snapshot?.jobs?.any(CertificateJob::active) == true || pendingId != null) 3_000 else 20_000)
            }
        }
    }
    fun submit(action: String, endpoint: CertificateEndpoint?) {
        confirmation = null
        if (submitting) return
        if (demo) {
            snapshot = simulateCertificate(snapshot ?: demoCertificates(), action, endpoint?.id)
            return
        }
        val connection = target ?: return
        val id = UUID.randomUUID().toString().replace("-", "")
        submitting = true
        scope.launch {
            try {
                if (!withContext(Dispatchers.IO) { receipts.edit().putString(connection.identity, id).commit() }) {
                    error = "Could not save the certificate operation on this device."
                    return@launch
                }
                pendingId = id
                absentReads = 0
                val result = connection.submit(CertificateRequest(id, action, endpoint?.id)) {
                    withContext(Dispatchers.Main.immediate) {
                        val request = CompletableDeferred<CharArray?>()
                        prompt = request
                        try { request.await() } finally { prompt = null }
                    }
                }
                val acceptedId = result.optString("id").takeIf(receiptId::matches)
                if (acceptedId != null && acceptedId != id) {
                    pendingId = acceptedId
                    withContext(Dispatchers.IO) { receipts.edit().putString(connection.identity, acceptedId).commit() }
                }
                if (result.has("applications")) accept(CertificateSnapshot.decode(result), acceptedId ?: id)
                else if (acceptedId == null) error = "The server did not return a certificate operation ID."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "Could not confirm certificate operation. Refresh to check whether it was accepted."
            } finally {
                submitting = false
                refresh++
            }
        }
    }
    val apps = snapshot?.apps.orEmpty()
    val app = apps.firstOrNull { it.id == selected }
    val secured = apps.count { it.endpoints.any(CertificateEndpoint::secured) }
    val job = snapshot?.jobs?.maxByOrNull(CertificateJob::updatedAt)
    val busy = submitting || pendingId != null || job?.active == true
    val online = demo || target != null && snapshot != null && error == null
    BackHandler(enabled = showCa || selected != null) { showCa = false; selected = null }
    LazyColumn(modifier, contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                SectionTitle(if (showCa) "Certificate authority" else app?.name ?: "Certificates")
                if (showCa || selected != null) MotionTextButton(onClick = { showCa = false; selected = null }) { Text("Back") }
                else MotionTextButton(onClick = { refresh++ }, enabled = target != null && !loading && !submitting) {
                    Text(if (loading) "Refreshing" else "Refresh")
                }
            }
        }
        error?.let { message -> item { MetricLabel(message) } }
        job?.let { receipt -> item {
            MetricLabel(when {
                receipt.active -> receipt.stage.ifBlank { "Certificate operation in progress" }
                receipt.state in setOf("completed", "succeeded") -> "Certificate operation completed"
                else -> receipt.error.ifBlank { "Certificate operation failed" }
            })
        } }
        if (target == null && !demo) item { MetricLabel("Pair a server with native SSH to manage certificates.") }
        if (showCa) item {
            MonitorPanel {
                val ca = snapshot?.ca
                if (ca == null) MetricLabel("The server has no application CA report.")
                else {
                    CertificateFields(ca)
                    MetricLabel("Verify the SHA-256 fingerprint before installing the exported CA on a trusted device. Android apps may use different trust settings.")
                    MotionOutlinedButton(onClick = { savePublic(ca, "nexora-application-ca.crt") }, enabled = ca.pem != null) {
                        Text("Export public CA")
                    }
                    ca.pem?.let { pem ->
                        MotionTextButton(onClick = {
                            val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, pem)
                            context.startActivity(Intent.createChooser(share, null))
                        }) { Text("Share public CA") }
                    }
                    val hasRoutes = apps.any { application -> application.endpoints.any(CertificateEndpoint::managed) }
                    MotionTextButton(onClick = { confirmation = "rotate" to null }, enabled = online && !busy && !hasRoutes) {
                        Text("Rotate CA")
                    }
                    if (hasRoutes) MetricLabel("Remove managed HTTPS routes before rotating the CA.")
                }
            }
        } else if (app != null) {
            items(app.endpoints, key = CertificateEndpoint::id) { endpoint ->
                MonitorPanel {
                    SectionTitle("Host port " + endpoint.hostPort)
                    MetricLabel(endpoint.label)
                    if (endpoint.binding.isNotBlank()) MetricLabel("Host binding " + endpoint.binding)
                    if (endpoint.containerPort > 0) MetricLabel("Container port " + endpoint.containerPort)
                    if (endpoint.exposed) MetricLabel("The upstream accepts direct connections. Review a loopback-only binding in the application’s deployment settings.")
                    endpoint.certificate?.let { CertificateFields(it) }
                    if (endpoint.managed) MetricLabel(if (endpoint.autoRenew) "Automatic renewal enabled" else "Manual renewal only")
                    endpoint.url?.let { url ->
                        MetricLabel(url)
                        if (endpoint.managed) MetricLabel("The client device must trust this server’s application CA to open the URL.")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MotionOutlinedButton(onClick = { runCatching { uriHandler.openUri(url) } },
                                enabled = !demo && endpoint.secured) { Text("Open") }
                            MotionTextButton(onClick = { clipboard.setText(AnnotatedString(url)) }) { Text("Copy URL") }
                        }
                    }
                    endpoint.certificate?.takeIf { it.pem != null }?.let { leaf ->
                        MotionTextButton(onClick = { savePublic(leaf, "nexora-application.crt") }) { Text("Export public certificate") }
                    }
                    EndpointActions(endpoint, online && !busy) { action -> confirmation = action to endpoint }
                    if (endpoint.managed) MotionTextButton(onClick = { confirmation = "remove" to endpoint },
                        enabled = online && !busy) { Text("Remove HTTPS") }
                }
            }
        } else {
            item {
                MonitorPanel {
                    if (snapshot != null) MetricLabel("%d detected · %d secured · %d unsecured".format(apps.size, secured, apps.size - secured))
                    MotionOutlinedButton(onClick = { showCa = true }) { Text("Certificate authority") }
                }
            }
            if (snapshot != null && apps.isEmpty()) item { MetricLabel("No web applications detected.") }
            items(apps, key = CertificateApp::id) { application ->
                val endpoint = application.endpoints.singleOrNull()
                MonitorPanel {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_apps_container), null, Modifier.size(26.dp))
                        Column {
                            SectionTitle(application.name)
                            MetricLabel(endpoint?.let { "Port %d · %s".format(it.hostPort, it.label) }
                                ?: "%d web endpoints".format(application.endpoints.size))
                        }
                    }
                    if (endpoint != null) EndpointActions(endpoint, online && !busy) { action -> confirmation = action to endpoint }
                    MotionTextButton(onClick = { selected = application.id }) { Text("View details") }
                }
            }
        }
    }
    confirmation?.let { (action, endpoint) ->
        val (title, body) = when (action) {
            "enable" -> "Enable private HTTPS?" to ("Create a private HTTPS URL for host port " + endpoint?.hostPort + ".")
            "renew" -> "Renew certificate?" to "Replace this application’s certificate and keep its private URL."
            "remove" -> "Remove private HTTPS?" to "This application’s managed private HTTPS URL will stop working."
            else -> "Rotate application CA?" to "Clients will need to install the new public application CA."
        }
        NexoraDialog(
            onDismissRequest = { confirmation = null }, title = { Text(title) }, text = { Text(body) },
            confirmButton = { MotionTextButton(onClick = { submit(action, endpoint) }) { Text("Confirm") } },
            dismissButton = { MotionTextButton(onClick = { confirmation = null }) { Text("Cancel") } },
        )
    }
    prompt?.let { request ->
        BackupAdministratorDialog(target?.account, { answer ->
            if (!request.complete(answer)) answer?.fill('\u0000')
        }, purpose = "certificate operation")
    }
}

@Composable
private fun EndpointActions(endpoint: CertificateEndpoint, enabled: Boolean, request: (String) -> Unit) {
    if (endpoint.managed || endpoint.canEnable) MotionOutlinedButton(
        onClick = { request(if (endpoint.managed) "renew" else "enable") }, enabled = enabled,
    ) { Text(if (endpoint.managed) "Renew" else "Enable HTTPS") }
}

@Composable
private fun CertificateFields(certificate: PublicCertificate) {
    if (certificate.subject.isNotBlank()) MetricLabel("Subject " + certificate.subject)
    if (certificate.issuer.isNotBlank()) MetricLabel("Issuer " + certificate.issuer)
    if (certificate.names.isNotEmpty()) MetricLabel("Subject alternative names " + certificate.names.joinToString())
    certificate.notBefore?.let { MetricLabel("Valid from " + stampLabel.format(it)) }
    certificate.notAfter?.let {
        MetricLabel("Expires " + stampLabel.format(it))
        val days = Duration.between(Instant.now(), it).toDays()
        if (days >= 0) MetricLabel("$days days remaining")
    }
    if (certificate.fingerprint.isNotBlank()) MetricLabel("SHA-256 " + certificate.fingerprint)
}
