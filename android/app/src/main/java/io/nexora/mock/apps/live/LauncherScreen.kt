package io.nexora.mock.apps.live

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.apps.launcher.safeWebUrl
import io.nexora.mock.apps.store.AppEmptyState
import io.nexora.mock.apps.store.ApplicationIcon
import io.nexora.mock.apps.store.LocalAppIconProfileHash
import io.nexora.mock.apps.store.ManagementActionRow
import io.nexora.mock.apps.store.ManagementGlyphs
import io.nexora.mock.apps.store.StoreIconPicker
import io.nexora.mock.apps.store.copyPickedAppIcon
import io.nexora.mock.apps.store.fetchAppFavicon
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.shadedSurface
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LauncherScreen(sessionId: String, serverId: String, repository: LiveAppsRepository, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember(serverId, repository) { mutableStateOf(repository.launcher.cached(serverId)) }
    var formId by rememberSaveable(serverId) { mutableStateOf<String?>(null) }
    var menuId by rememberSaveable(serverId) { mutableStateOf<String?>(null) }
    var removeId by rememberSaveable(serverId) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(serverId, repository) { entries = repository.launcher.entries(serverId) }

    fun open(url: String) {
        if (safeWebUrl(url)) {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
            }.onFailure { onMessage("No browser is available.") }
        }
    }
    fun change(action: suspend () -> Boolean, onSuccess: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (action()) {
                    entries = repository.launcher.entries(serverId)
                    onSuccess()
                } else onMessage("Could not save the launcher change.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                onMessage("Could not save the launcher change.")
            } finally {
                busy = false
            }
        }
    }

    CompositionLocalProvider(LocalAppIconProfileHash provides serverId) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item("add-app") {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    MotionTextButton({ formId = "new" }, Modifier.heightIn(min = 48.dp)) { Text("+ Add app") }
                }
            }
            if (entries == null) item("loading") { Text("Loading apps…", Modifier.padding(vertical = 12.dp)) }
            if (entries?.isEmpty() == true) item("empty") {
                AppEmptyState("No registered apps", "Add an existing server application to open it from Nexora.", null)
            }
            items(entries.orEmpty(), key = LauncherEntry::id) { app ->
                LauncherCard(app, { open(app.url) }, { menuId = app.id },
                    Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement,
                        NexoraMotion.spec(NexoraMotion.Fast)))
            }
        }
        menuId?.let { id -> entries?.firstOrNull { it.id == id } }?.let { app ->
            NexoraBottomSheet(onDismissRequest = { menuId = null }) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(app.name, style = MaterialTheme.typography.titleLarge)
                    ManagementActionRow("Edit app", ManagementGlyphs.Info) { menuId = null; formId = app.id }
                    ManagementActionRow("Copy link", ManagementGlyphs.Open) {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Application link", app.url))
                        menuId = null
                        onMessage(if (clipboard == null) "Clipboard unavailable." else "Link copied.")
                    }
                    ManagementActionRow("Remove from Nexora", ManagementGlyphs.Remove,
                        color = MaterialTheme.colorScheme.error) { menuId = null; removeId = app.id }
                }
            }
        }
        removeId?.let { id -> entries?.firstOrNull { it.id == id } }?.let { app ->
            NexoraDialog(
                onDismissRequest = { if (!busy) removeId = null },
                title = { Text("Remove ${app.name} from Nexora?") },
                text = { Text("This removes the launcher entry. Your server application and its data stay in place.") },
                confirmButton = {
                    MotionTextButton(enabled = !busy, onClick = {
                        change({ repository.launcher.remove(serverId, app.id) }) { removeId = null }
                    }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        Text("Remove")
                    }
                },
                dismissButton = { MotionTextButton({ removeId = null }, enabled = !busy) { Text("Cancel") } },
            )
        }
        val edit = entries?.firstOrNull { it.id == formId }
        if (formId == "new" || edit != null) key(formId) {
            LauncherForm(sessionId, repository, serverId, edit, busy, { open(it) }, { formId = null }) { entry ->
                change({ repository.launcher.save(serverId, entry) }) { formId = null }
            }
        }
    }
}

@Composable
private fun LauncherCard(app: LauncherEntry, onOpen: () -> Unit, onMenu: () -> Unit, modifier: Modifier) {
    Row(
        modifier.fillMaxWidth().shadedSurface().padding(start = 10.dp, top = 7.dp, end = 2.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Passing an empty fallback name ensures an explicitly generic icon never infers a brand.
        ApplicationIcon(app.iconKey, "", 40.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(app.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (app.description.isNotEmpty()) {
                Text(app.description, style = MaterialTheme.typography.bodySmall, maxLines = 2,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, overflow = TextOverflow.Ellipsis)
            }
        }
        MotionOutlinedButton(onOpen, Modifier.heightIn(min = 48.dp), shape = CircleShape,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            Text("Open", maxLines = 1, style = MaterialTheme.typography.labelMedium)
        }
        MotionIconButton(onMenu, Modifier.size(48.dp)) {
            Icon(painterResource(R.drawable.ic_more), "Manage ${app.name}", Modifier.size(20.dp))
        }
    }
}

@Composable
private fun LauncherForm(
    session: String,
    repository: LiveAppsRepository,
    serverId: String,
    entry: LauncherEntry?,
    busy: Boolean,
    testUrl: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: (LauncherEntry) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val id = rememberSaveable { entry?.id ?: UUID.randomUUID().toString() }
    var name by rememberSaveable { mutableStateOf(entry?.name.orEmpty()) }
    var url by rememberSaveable { mutableStateOf(entry?.url.orEmpty()) }
    var description by rememberSaveable { mutableStateOf(entry?.description.orEmpty()) }
    var icon by rememberSaveable { mutableStateOf(entry?.iconKey ?: "generic") }
    var persistedSelection by rememberSaveable {
        mutableStateOf(LauncherCodec.encode(listOf(LauncherEntry(id, name, url,
            associations = entry?.associations.orEmpty()))))
    }
    val associations = remember(persistedSelection) { LauncherCodec.decode(persistedSelection).single().associations }
    var chooseIcon by rememberSaveable { mutableStateOf(false) }
    var chooseAssociations by rememberSaveable { mutableStateOf(false) }
    var validate by rememberSaveable { mutableStateOf(false) }
    var iconError by remember { mutableStateOf<String?>(null) }
    var readingIcon by remember { mutableStateOf(false) }
    val validUrl = safeWebUrl(url.trim())
    val candidate = LauncherEntry(id, name, url, description, icon, associations)
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            readingIcon = true
            scope.launch {
                try {
                    val key = copyPickedAppIcon(context, uri, serverId)
                    iconError = "Choose a raster image up to 2 MB and 4096 pixels.".takeIf { key == null }
                    if (key != null) icon = key
                } finally {
                    readingIcon = false
                }
            }
        }
    }

    NexoraDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (entry == null) "Add app" else "Edit app") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it.take(100) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Application name") })
                OutlinedTextField(url, { url = it.take(2048); validate = false }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Application URL") }, isError = validate && !validUrl,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    supportingText = if (validate) {
                        { Text(if (validUrl) "Valid HTTP or HTTPS URL." else "Enter an HTTP or HTTPS URL with a valid host.") }
                    } else null)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    MotionTextButton({ validate = true }, modifier = Modifier.weight(1f)) { Text("Validate URL") }
                    MotionTextButton({ testUrl(url.trim()) }, modifier = Modifier.weight(1f), enabled = validUrl) {
                        Text("Test in browser")
                    }
                }
                OutlinedTextField(description, { description = it.take(400) }, Modifier.fillMaxWidth(), maxLines = 3,
                    label = { Text("Description (optional)") })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ApplicationIcon(icon, "", 40.dp)
                    MotionTextButton({ chooseIcon = true }, enabled = !readingIcon) { Text("Choose icon") }
                }
                if (validUrl && url.trim().startsWith("https://")) {
                    MotionTextButton(onClick = {
                        val site = url.trim()
                        readingIcon = true
                        scope.launch {
                            try {
                                val fetched = fetchAppFavicon(context, site, serverId)
                                if (url.trim() == site) {
                                    if (fetched != null) icon = fetched
                                    iconError = "No supported favicon could be retrieved over HTTPS.".takeIf { fetched == null }
                                }
                            } finally {
                                readingIcon = false
                            }
                        }
                    }, enabled = !readingIcon) { Text(if (readingIcon) "Reading image…" else "Fetch site favicon") }
                }
                iconError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                MotionTextButton({ chooseAssociations = true }) {
                    Text(if (associations.isEmpty()) "Link containers or services (optional)"
                        else "Edit linked resources (${associations.size})")
                }
            }
        },
        confirmButton = {
            MotionTextButton(onClick = { onSave(candidate) },
                enabled = !busy && !readingIcon && normalizedLauncherEntry(candidate, serverId) != null) {
                Text(if (entry == null) "Add app" else "Save")
            }
        },
        dismissButton = { MotionTextButton(onDismiss, enabled = !busy) { Text("Cancel") } },
    )
    if (chooseIcon) StoreIconPicker({ chooseIcon = false },
        { icon = it; iconError = null; chooseIcon = false },
        { chooseIcon = false; imagePicker.launch("image/*") }, launcherOnly = true)
    if (chooseAssociations) LauncherAssociationPicker(session, repository, associations, { chooseAssociations = false }) { value ->
        persistedSelection = LauncherCodec.encode(listOf(candidate.copy(associations = value)))
    }
}

@Composable
private fun LauncherAssociationPicker(
    session: String, repository: LiveAppsRepository, selected: List<AppAssociation>,
    onDismiss: () -> Unit, onChange: (List<AppAssociation>) -> Unit,
) {
    var contextId by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    val statusLoad = rememberPodmanLoad(repository, session, PodmanRequest.status(), refresh, maxAgeMillis = 30_000)
    val status = statusLoad.value?.let { runCatching { PodmanStatus.decode(it) }.getOrNull() }
    val contexts = status?.takeIf(PodmanStatus::installed)?.contexts.orEmpty()
    val chosen = contexts.firstOrNull { it.id == contextId } ?: contexts.firstOrNull()
    NexoraDialog(
        onDismissRequest = onDismiss,
        title = { Text("Linked resources") },
        confirmButton = { MotionTextButton(onDismiss) { Text("Done") } },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                item {
                    PodmanLoadHint(statusLoad, { refresh++ })
                    PodmanSetupHint(status)
                    if (chosen != null) {
                        PodmanContextPicker(contexts, chosen, { contextId = it })
                        NexoraSearchBar(query, { query = it }, prompt = "Search resources")
                    }
                }
                items(selected, key = { "selected:${it.context}:${it.kind}:${it.id}" }) { association ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(true, { onChange(selected - association) })
                        Text(association.name, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (chosen != null) {
                    listOf(PodmanKind.Containers, PodmanKind.Services).forEach { kind ->
                        item("available:${kind.path}") {
                            val load = rememberPodmanLoad(repository, session, PodmanRequest.inventory(chosen.id, kind),
                                refresh, maxAgeMillis = 30_000)
                            Text(kind.label, style = MaterialTheme.typography.titleSmall)
                            val rows = load.value.inventory(chosen.id, kind)
                            PodmanLoadHint(load, { refresh++ }, empty = "No ${kind.path}.".takeIf { rows.isEmpty() })
                            rows.filter { it.name.contains(query.trim(), true) }.filter { row ->
                                selected.none { it.kind == kind && it.context == chosen.id && it.id == row.id }
                            }.take(80).forEach { row ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(false, {
                                        onChange(selected + AppAssociation(chosen.id, kind, row.id, row.name))
                                    }, enabled = selected.size < 32 && load.error == null)
                                    Text(row.name, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
            }
        },
    )
}
