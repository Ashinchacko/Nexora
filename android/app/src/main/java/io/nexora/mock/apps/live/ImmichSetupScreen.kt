package io.nexora.mock.apps.live

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.NexoraSegments
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.formatBytes
import io.nexora.mock.design.shadedSurface
import io.nexora.mock.files.live.FilesDataSource
import java.time.ZoneId

private enum class StoragePurpose(val title: String) {
    Media("Photo and video storage"),
    Database("Database storage"),
    Backup("Database backup storage"),
}

@Composable
internal fun ImmichSetupScreen(
    snapshot: DiscoverSnapshot,
    verified: Boolean,
    busy: Boolean,
    validation: DiscoverSnapshot?,
    submissionIssue: String?,
    statusHint: String?,
    files: FilesDataSource?,
    unlockFiles: (() -> Unit)?,
    back: () -> Unit,
    install: (ImmichSetup) -> Unit,
) {
    val mediaDefault = snapshot.mounts.maxByOrNull { it.availableBytes ?: -1 }?.id.orEmpty()
    val databaseDefault = snapshot.mounts.firstOrNull(DiscoverMount::database)?.id.orEmpty()
    var media by rememberSaveable { mutableStateOf(mediaDefault) }
    var database by rememberSaveable { mutableStateOf(databaseDefault) }
    var backup by rememberSaveable {
        mutableStateOf(snapshot.mounts.firstOrNull { it.id != databaseDefault }?.id ?: mediaDefault)
    }
    var mediaPath by rememberSaveable { mutableStateOf("") }
    var databasePath by rememberSaveable { mutableStateOf("") }
    var backupPath by rememberSaveable { mutableStateOf("") }
    var timezone by rememberSaveable { mutableStateOf(snapshot.defaultTimezone) }
    var ml by rememberSaveable { mutableStateOf(snapshot.mlSupported == true) }
    var port by rememberSaveable { mutableStateOf("2283") }
    var backupEnabled by rememberSaveable { mutableStateOf(true) }
    var backupFrequency by rememberSaveable { mutableStateOf("daily") }
    var retention by rememberSaveable { mutableStateOf("7") }
    var weeklyRetention by rememberSaveable { mutableStateOf("4") }
    var monthlyRetention by rememberSaveable { mutableStateOf("3") }
    var mountPicker by rememberSaveable { mutableStateOf<StoragePurpose?>(null) }
    var filePicker by rememberSaveable { mutableStateOf<StoragePurpose?>(null) }
    var timezonePicker by rememberSaveable { mutableStateOf(false) }

    fun selected(purpose: StoragePurpose) = snapshot.mounts.firstOrNull { mount ->
        mount.id == when (purpose) {
            StoragePurpose.Media -> media
            StoragePurpose.Database -> database
            StoragePurpose.Backup -> backup
        }
    }

    fun path(purpose: StoragePurpose) = when (purpose) {
        StoragePurpose.Media -> mediaPath
        StoragePurpose.Database -> databasePath
        StoragePurpose.Backup -> backupPath
    }

    fun changePath(purpose: StoragePurpose, value: String) {
        when (purpose) {
            StoragePurpose.Media -> mediaPath = value
            StoragePurpose.Database -> databasePath = value
            StoragePurpose.Backup -> backupPath = value
        }
    }

    fun changeMount(purpose: StoragePurpose, value: String) {
        if (selected(purpose)?.id != value) changePath(purpose, "")
        when (purpose) {
            StoragePurpose.Media -> media = value
            StoragePurpose.Database -> database = value
            StoragePurpose.Backup -> backup = value
        }
    }

    val setup = ImmichSetup(media, database, backup, mediaPath, databasePath, backupPath,
        timezone, ml && snapshot.mlSupported == true, port.toIntOrNull() ?: 0,
        backupEnabled, backupFrequency, retention.toIntOrNull() ?: -1, weeklyRetention.toIntOrNull() ?: -1,
        monthlyRetention.toIntOrNull() ?: -1)
    val databaseMount = selected(StoragePurpose.Database)
    val backupMount = selected(StoragePurpose.Backup)
    val sharedStorage = databaseMount != null && backupMount != null && (
        databaseMount.id == backupMount.id || (databaseMount.deviceGroup.isNotBlank() &&
            databaseMount.deviceGroup == backupMount.deviceGroup)
        )
    val compatibility = validation?.checks?.takeIf { it.isNotEmpty() } ?: snapshot.checks

    DiscoverPage("Set up Immich", back) {
        statusHint?.let { DiscoverSecondary(it) }
        if (compatibility.isNotEmpty()) {
            SetupSection("Compatibility") {
                compatibility.forEach { check ->
                    val status = when {
                        check.ok -> "Passed"
                        check.required -> "Required"
                        else -> "Recommended"
                    }
                    Text("${check.name} · $status", style = MaterialTheme.typography.bodyMedium,
                        color = if (!check.ok && check.required) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface)
                    if (check.message.isNotBlank()) DiscoverSecondary(check.message)
                }
            }
        }
        if (snapshot.mounts.isEmpty()) {
            DiscoverSecondary("No eligible writable storage locations were reported by the server.")
        }
        StorageField(StoragePurpose.Media, selected(StoragePurpose.Media), mediaPath, !busy, verified, files != null || unlockFiles != null,
            { mountPicker = StoragePurpose.Media }, { filePicker = StoragePurpose.Media },
            { changePath(StoragePurpose.Media, "") })
        StorageField(StoragePurpose.Database, databaseMount, databasePath, !busy, verified, files != null || unlockFiles != null,
            { mountPicker = StoragePurpose.Database }, { filePicker = StoragePurpose.Database },
            { changePath(StoragePurpose.Database, "") })

        SetupSection("Database backups") {
            ToggleSetting("Enable database backups", backupEnabled, !busy) { backupEnabled = it }
            if (backupEnabled) {
                StorageField(StoragePurpose.Backup, backupMount, backupPath, !busy, verified, files != null || unlockFiles != null,
                    { mountPicker = StoragePurpose.Backup }, { filePicker = StoragePurpose.Backup },
                    { changePath(StoragePurpose.Backup, "") })
                if (sharedStorage) {
                    DiscoverSecondary("The database and backups share storage. Use a separate drive for better protection.")
                }
                Text("Backup frequency", style = MaterialTheme.typography.bodyMedium)
                NexoraSegments(listOf("Daily", "Weekly"), if (backupFrequency == "daily") 0 else 1,
                    { if (!busy) backupFrequency = if (it == 0) "daily" else "weekly" }, Modifier.fillMaxWidth())
                if (backupFrequency == "daily") {
                    NumberSetting("Daily retention", retention, !busy, 1..30) { retention = it }
                }
                NumberSetting("Weekly retention", weeklyRetention, !busy, 0..52) { weeklyRetention = it }
                NumberSetting("Monthly retention", monthlyRetention, !busy, 0..24) { monthlyRetention = it }
                DiscoverSecondary("Database backups do not back up photos and videos. RAID does not replace independent backups.")
            }
        }
        SetupSection("Application settings") {
            MotionOutlinedButton({ timezonePicker = true }, enabled = !busy) { Text("Timezone · $timezone") }
            ToggleSetting("Machine learning", ml && snapshot.mlSupported == true, enabled = !busy && snapshot.mlSupported == true) {
                ml = it
            }
            DiscoverSecondary(when (snapshot.mlSupported) {
                true -> "Enables facial recognition and smart search using the server’s CPU."
                false -> "This server does not meet the selected release’s machine-learning requirements."
                null -> "Machine-learning compatibility has not been verified."
            })
        }
        SetupSection("Private application access") {
            NumberSetting("Local port", port, !busy, 1024..65535) { port = it }
            DiscoverSecondary("Immich opens over trusted private HTTPS when the server’s access configuration is verified.")
        }
        validation?.message?.takeIf { it.isNotBlank() }?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        submissionIssue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        PrimaryButton({ install(setup) }, Modifier.fillMaxWidth(), enabled = verified && !busy && setup.validFor(snapshot.mounts)) {
            Text(if (busy) "Checking setup…" else "Install Immich")
        }
    }
    mountPicker?.let { purpose ->
        val mounts = if (purpose == StoragePurpose.Database) snapshot.mounts.filter(DiscoverMount::database) else snapshot.mounts
        DiscoverMountPicker(purpose.title, mounts, selected(purpose)?.id,
            dismiss = { mountPicker = null }, choose = { mount ->
                changeMount(purpose, mount.id)
                mountPicker = null
            })
    }
    filePicker?.let { purpose ->
        selected(purpose)?.let { mount ->
            DiscoverDirectoryPicker(files, mount, path(purpose), unlockFiles, dismiss = { filePicker = null }) { folder ->
                changePath(purpose, folder)
                filePicker = null
            }
        }
    }
    if (timezonePicker) DiscoverTimezonePicker(timezone, { timezonePicker = false }) {
        timezone = it
        timezonePicker = false
    }
}

@Composable
private fun SetupSection(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().shadedSurface().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
private fun StorageField(
    purpose: StoragePurpose,
    mount: DiscoverMount?,
    folder: String,
    enabled: Boolean,
    verified: Boolean,
    browseAvailable: Boolean,
    chooseMount: () -> Unit,
    browse: () -> Unit,
    clearFolder: () -> Unit,
) {
    SetupSection(purpose.title) {
        MotionOutlinedButton(chooseMount, enabled = enabled && verified) { Text(mount?.name ?: "Choose storage") }
        mount?.let {
            if (it.name != it.path) DiscoverSecondary(it.path)
            DiscoverSecondary(mountSubtitle(it))
            if (folder.isNotBlank()) DiscoverSecondary(folder)
            if (folder.isNotBlank()) MotionTextButton(clearFolder, enabled = enabled) { Text("Use default location") }
            if (browseAvailable) MotionTextButton(browse, enabled = enabled && verified) { Text("Choose folder in Files") }
        }
        if (purpose == StoragePurpose.Database) DiscoverSecondary("An SSD is recommended for PostgreSQL.")
    }
}

private fun mountSubtitle(mount: DiscoverMount): String =
    listOf(mount.filesystem.takeIf { it.isNotBlank() }, mount.raid.takeIf { it.isNotBlank() },
        mount.availableBytes?.let { "${formatBytes(it)} available" })
        .filterNotNull().joinToString(" · ").ifEmpty { "Capacity unavailable" }

@Composable
private fun DiscoverMountPicker(
    title: String,
    mounts: List<DiscoverMount>,
    selected: String?,
    dismiss: () -> Unit,
    choose: (DiscoverMount) -> Unit,
) {
    NexoraDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                if (mounts.isEmpty()) item { Text("No compatible locations are available.") }
                items(mounts, key = DiscoverMount::id) { mount ->
                    PickerRow(mount.name, mount.id == selected, subtitle = listOfNotNull(
                        mount.path.takeIf { it != mount.name }, mountSubtitle(mount)).joinToString(" · ")) {
                        choose(mount)
                    }
                }
            }
        },
        confirmButton = { MotionTextButton(dismiss) { Text("Close") } },
    )
}

@Composable
private fun DiscoverTimezonePicker(active: String, dismiss: () -> Unit, choose: (String) -> Unit) {
    val zones = remember { ZoneId.getAvailableZoneIds().filter { '/' in it }.sorted() }
    var query by rememberSaveable { mutableStateOf("") }
    val results = remember(query, zones) { zones.filter { it.contains(query.trim(), ignoreCase = true) } }
    NexoraDialog(
        onDismissRequest = dismiss,
        title = { Text("Timezone") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                NexoraSearchBar(query, { query = it.take(80) }, prompt = "Search timezones")
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    if (results.isEmpty()) item { Text("No matching timezones.") }
                    items(results, key = { it }) { zone -> PickerRow(zone, zone == active) { choose(zone) } }
                }
            }
        },
        confirmButton = { MotionTextButton(dismiss) { Text("Close") } },
    )
}

@Composable
private fun PickerRow(title: String, selected: Boolean, subtitle: String? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = onClick)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            subtitle?.let { DiscoverSecondary(it) }
        }
    }
}

@Composable
private fun ToggleSetting(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, change, enabled = enabled)
    }
}

@Composable
private fun NumberSetting(label: String, value: String, enabled: Boolean, range: IntRange, change: (String) -> Unit) {
    val valid = value.toIntOrNull()?.let { it in range } ?: false
    OutlinedTextField(
        value, { change(it.filter { digit -> digit in '0'..'9' }.take(5)) }, Modifier.fillMaxWidth(),
        enabled = enabled, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        isError = !valid,
        supportingText = if (valid) null else { { Text("Enter ${range.first}–${range.last}.") } },
    )
}
