package io.nexora.mock.certificates

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.backup.BackupAdministratorDialog
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraRefreshBox
import io.nexora.mock.design.SectionTitle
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
    onNotice: (CertificateNotice) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val identity = target?.identity
    val receipts = remember(context) { context.getSharedPreferences("nexora-certificate-jobs", 0) }
    var snapshot by remember(identity) { mutableStateOf<CertificateSnapshot?>(null) }
    var pendingId by remember(identity) { mutableStateOf(identity?.let { receipts.getString(it, null) }?.takeIf(receiptId::matches)) }
    var absentReads by remember(identity) { mutableIntStateOf(0) }
    var error by remember(identity) { mutableStateOf<String?>(null) }
    var selected by rememberSaveable(identity) { mutableStateOf<String?>(null) }
    var showCa by rememberSaveable(identity) { mutableStateOf(false) }
    var showTrust by remember(identity) { mutableStateOf(false) }
    val snackbar = remember(identity) { SnackbarHostState() }
    fun feedback(message: String) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(message)
        }
    }
    var confirmation by remember(identity) { mutableStateOf<Pair<String, CertificateEndpoint?>?>(null) }
    var prompt by remember(identity) { mutableStateOf<CompletableDeferred<CharArray?>?>(null) }
    var loading by remember(identity) { mutableStateOf(false) }
    var manualRefresh by remember(identity) { mutableStateOf(false) }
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
            if (result.isFailure) feedback("Could not save the public CA certificate.")
        }
    }
    fun savePublic(certificate: PublicCertificate, name: String) {
        exportPem = certificate.pem ?: return
        export.launch(name)
    }
    fun accept(result: CertificateSnapshot, id: String?) {
        if (result.error == null || snapshot == null) snapshot = result
        error = result.error
        val matching = result.jobs.firstOrNull { it.id == id }
        absentReads = if (id != null && result.error == null && matching == null) absentReads + 1 else 0
        if (id != null && (matching?.active == false || absentReads >= 2)) {
            pendingId = null
            identity?.let { receipts.edit().remove(it).apply() }
            feedback(matching?.let(::certificateResultMessage) ?: "The operation could not be found on the server.")
        }
    }
    LaunchedEffect(target, refresh) {
        if (target == null) return@LaunchedEffect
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
                        manualRefresh = false
                    }
                }
                delay(if (snapshot?.jobs?.any(CertificateJob::active) == true || pendingId != null) 3_000 else 20_000)
            }
        }
    }
    fun submit(action: String, endpoint: CertificateEndpoint?) {
        confirmation = null
        if (submitting) return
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
    fun refreshStatus() {
        if (target == null || loading || manualRefresh || submitting) return
        manualRefresh = true
        refresh++
    }
    val apps = snapshot?.apps.orEmpty()
    val app = apps.firstOrNull { it.id == selected }
    val job = snapshot?.jobs.orEmpty().filter(CertificateJob::active).maxByOrNull(CertificateJob::updatedAt)
    val busy = submitting || pendingId != null || job != null
    val online = target != null && snapshot != null && error == null
    fun back() { showCa = false; selected = null }
    BackHandler(enabled = showCa || selected != null, onBack = ::back)
    Box(modifier) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    SectionTitle(if (showCa) "Certificate authority" else app?.name ?: "Certificates")
                }
                if (showCa || selected != null) MotionTextButton(onClick = ::back) { Text("Back") }
            }
            NexoraRefreshBox(manualRefresh, ::refreshStatus, Modifier.weight(1f),
                enabled = target != null && !loading && !submitting) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp,
                    top = 6.dp, bottom = 72.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    error?.let { message ->
                        item {
                            MetricLabel(message)
                            MotionTextButton(onClick = ::refreshStatus,
                                enabled = !loading && !manualRefresh && !submitting) { Text("Retry") }
                        }
                    }
                    if (busy) item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            MetricLabel(when (job?.action) {
                                "renew" -> "Renewing certificate…"
                                "remove" -> "Deleting certificate…"
                                "enable" -> "Enabling HTTPS…"
                                "rotate" -> "Updating certificate authority…"
                                else -> if (submitting) "Authorizing operation…" else "Checking operation status…"
                            })
                        }
                    }
                    if (target == null) item { MetricLabel("Pair a server with native SSH to manage certificates.") }
                    when {
                        showCa -> item {
                            val ca = snapshot?.ca
                            if (ca == null) MetricLabel("The server has no application CA report.")
                            else {
                                val managed = apps.sumOf { application -> application.endpoints.count(CertificateEndpoint::managed) }
                                AuthorityCard(ca, managed, online && !busy, { showTrust = true },
                                    { confirmation = "rotate" to null })
                            }
                        }
                        app != null -> {
                            items(app.endpoints, key = CertificateEndpoint::id) { endpoint ->
                                EndpointDetails(app, endpoint, open = { url ->
                                    runCatching { uriHandler.openUri(url) }.onFailure { feedback("Could not open the application URL.") }
                                }, copy = { url ->
                                    clipboard.setText(AnnotatedString(url))
                                    feedback("URL copied")
                                })
                            }
                            if (app.endpoints.isEmpty()) item { MetricLabel("No web endpoints detected.") }
                        }
                        else -> {
                            if (snapshot != null && apps.isEmpty()) item { MetricLabel("No web applications detected.") }
                            items(apps, key = CertificateApp::id) { application ->
                                ApplicationCertificateCard(application, online && !busy,
                                    onOpen = { selected = application.id },
                                    onAction = { action, endpoint -> confirmation = action to endpoint })
                            }
                            item {
                                MotionTextButton(onClick = { showCa = true }, enabled = snapshot != null) {
                                    Text("Certificate authority")
                                }
                            }
                        }
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
    confirmation?.let { (action, endpoint) ->
        val name = apps.firstOrNull { application -> application.endpoints.any { it.id == endpoint?.id } }?.name
            ?: "the application"
        val (title, body, button) = when (action) {
            "enable" -> Triple("Enable HTTPS for $name?", "Create a private HTTPS URL for $name on application port ${endpoint?.hostPort}.", "Enable HTTPS")
            "renew" -> Triple("Renew $name certificate?", "Renew the certificate and verify the existing private HTTPS URL.", "Renew")
            "remove" -> Triple("Delete $name certificate?",
                "This will remove HTTPS access for $name. Your application, photos, videos and database will not be deleted.",
                "Delete certificate")
            else -> Triple("Rotate application CA?", "Clients will need to install the new public application CA.", "Rotate CA")
        }
        NexoraDialog(
            onDismissRequest = { confirmation = null }, title = { Text(title) }, text = { Text(body) },
            confirmButton = { MotionTextButton(onClick = { submit(action, endpoint) }, enabled = online && !busy) {
                Text(button, color = if (action == "remove") MaterialTheme.colorScheme.error else Color.Unspecified)
            } },
            dismissButton = { MotionTextButton(onClick = { confirmation = null }) { Text("Cancel") } },
        )
    }
    if (showTrust) snapshot?.ca?.let { ca ->
        NexoraDialog(onDismissRequest = { showTrust = false }, title = { Text("Trust this server") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Save the public CA certificate and compare its fingerprint with the one on your server.")
                    MetricLabel(ca.fingerprint)
                    Text("In Android Settings, search for Install a certificate, choose CA certificate, then select the saved file. On another device, use its certificate trust settings.")
                }
            },
            confirmButton = { MotionTextButton(onClick = { savePublic(ca, "nexora-application-ca.crt") },
                enabled = ca.pem != null) { Text("Save public CA") } },
            dismissButton = { MotionTextButton(onClick = { showTrust = false }) { Text("Close") } })
    }
    prompt?.let { request ->
        BackupAdministratorDialog(target?.account, { answer ->
            if (!request.complete(answer)) answer?.fill('\u0000')
        }, purpose = "certificate operation")
    }
}
