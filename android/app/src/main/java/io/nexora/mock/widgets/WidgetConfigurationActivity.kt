package io.nexora.mock.widgets

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.NexoraLinks
import io.nexora.mock.R
import io.nexora.mock.auth.AuthState
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.design.NexoraTheme
import io.nexora.mock.design.ProvideNexoraMotion
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.SectionTitle
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.settings.Appearance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WidgetConfigurationActivity : ComponentActivity() {
    private val auth by lazy { PairedAuthRepository.forContext(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val provider = AppWidgetManager.getInstance(this).getAppWidgetInfo(id)?.provider
        val kind = provider?.takeIf { it.packageName == packageName }?.className?.let(::widgetKindFor)
        if (kind == null) {
            finish()
            return
        }
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, result)
        enableEdgeToEdge()
        val store = WidgetStore(applicationContext)
        setContent {
            ProvideNexoraMotion {
                val access by auth.state.collectAsState()
                val session = (access as? AuthState.SignedIn)?.session
                if (session != null && auth.hasCurrentAccess()) {
                    key(session.expiresAt) { Configure(id, kind, result, store) }
                } else {
                    NexoraTheme {
                        Scaffold { padding ->
                            Column(
                                Modifier.fillMaxSize().padding(padding).padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(stringResource(R.string.widget_sign_in_to_configure))
                                PrimaryButton(onClick = {
                                    startActivity(NexoraLinks.intent(this@WidgetConfigurationActivity, "home"))
                                    finish()
                                }) { Text(stringResource(R.string.widget_sign_in)) }
                            }
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                auth.beginChecking()
                auth.refresh()
                auth.state.collectLatest { access ->
                    if (access is AuthState.SignedIn) {
                        WidgetRefresh.scheduleAccessExpiry(applicationContext, access.session.expiresAt)
                        while (auth.hasCurrentAccess()) {
                            delay((access.session.expiresAt - System.currentTimeMillis()).coerceIn(100L, 10_000L))
                            auth.refresh()
                        }
                    } else {
                        WidgetRefresh.accessChanged(applicationContext)
                    }
                }
            }
        }
    }

    @Composable
    private fun Configure(id: Int, kind: WidgetKind, result: Intent, store: WidgetStore) {
        var initial by remember { mutableStateOf<WidgetConfigurationData?>(null) }
        var saving by remember { mutableStateOf(false) }
        var savingFailed by remember { mutableStateOf(false) }
        BackHandler(enabled = saving) {}
        LaunchedEffect(id) {
            WidgetRefresh.initialSnapshot(applicationContext)
            initial = withContext(Dispatchers.IO) {
                if (auth.hasCurrentAccess()) WidgetConfigurationData(store.readConfig(id), store.readSnapshot()) else null
            }
        }
        val data = initial
        if (data == null) {
            NexoraTheme {
                Scaffold { padding ->
                    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            }
        } else {
            WidgetConfiguration(
                kind = kind,
                initial = data.config,
                snapshot = data.snapshot,
                saving = saving,
                savingFailed = savingFailed,
                cancel = { finish() },
                save = { config ->
                    saving = true
                    savingFailed = false
                    lifecycleScope.launch {
                        val saved = withContext(Dispatchers.IO) { auth.hasCurrentAccess() && store.saveConfig(id, config) }
                        if (saved && auth.hasCurrentAccess()) {
                            WidgetRefresh.configurationChanged(applicationContext, id)
                            if (auth.hasCurrentAccess()) {
                                setResult(RESULT_OK, result)
                                finish()
                            }
                        } else {
                            savingFailed = true
                            saving = false
                        }
                    }
                },
            )
        }
    }
}

private data class WidgetConfigurationData(val config: WidgetConfig, val snapshot: WidgetSnapshot?)

@Composable
private fun WidgetConfiguration(
    kind: WidgetKind,
    initial: WidgetConfig,
    snapshot: WidgetSnapshot?,
    saving: Boolean,
    savingFailed: Boolean,
    cancel: () -> Unit,
    save: (WidgetConfig) -> Unit,
) {
    var theme by rememberSaveable { mutableStateOf(initial.theme) }
    var refresh by rememberSaveable { mutableStateOf(initial.refreshMinutes) }
    var storage by remember { mutableStateOf(initial.storageIds.toTypedArray()) }
    var networkInterface by remember { mutableStateOf(initial.interfaceId) }
    var metrics by rememberSaveable { mutableStateOf(initial.metrics.map { it.name }.toTypedArray()) }
    val appearance = when (theme) {
        WidgetTheme.Dark -> Appearance.Mocha
        WidgetTheme.Light -> Appearance.Latte
        WidgetTheme.System -> Appearance.System
    }
    val allowInterface = kind.hasInterface && (kind == WidgetKind.NetworkUsage || WidgetMetric.Network.name in metrics)
    NexoraTheme(appearance) {
        Scaffold { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp)) {
                Text(
                    stringResource(kind.title),
                    modifier = Modifier.padding(vertical = 16.dp),
                    style = MaterialTheme.typography.headlineSmall,
                )
                HorizontalDivider()
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (kind == WidgetKind.ResourceUsage) {
                        WidgetOptions(stringResource(R.string.widget_displayed_resources)) {
                            WidgetMetric.entries.forEach { metric ->
                                val selected = metric.name in metrics
                                val title = when (metric) {
                                    WidgetMetric.Cpu -> R.string.widget_cpu
                                    WidgetMetric.Ram -> R.string.widget_ram
                                    WidgetMetric.Network -> R.string.widget_network
                                }
                                WidgetToggle(stringResource(title), selected, enabled = !saving && (!selected || metrics.size > 1)) {
                                    metrics = if (selected) metrics.filterNot { it == metric.name }.toTypedArray()
                                    else metrics + metric.name
                                }
                            }
                        }
                    }
                    if (kind == WidgetKind.StorageRaid) {
                        val choices = snapshot?.storage.orEmpty()
                        WidgetOptions(stringResource(R.string.widget_storage_selection)) {
                            WidgetChoice(stringResource(R.string.widget_storage_automatic), storage.isEmpty(), !saving) {
                                storage = emptyArray()
                            }
                            choices.forEach { item ->
                                val selected = item.id in storage
                                WidgetToggle(item.name, selected, enabled = !saving && (selected || storage.size < 3)) {
                                    storage = if (selected) storage.filterNot { it == item.id }.toTypedArray()
                                    else storage + item.id
                                }
                            }
                            storage.filterNot { id -> choices.any { it.id == id } }.forEach { id ->
                                WidgetToggle(stringResource(R.string.widget_storage_missing), true, !saving) {
                                    storage = storage.filterNot { it == id }.toTypedArray()
                                }
                            }
                        }
                    }
                    if (allowInterface) {
                        val choices = snapshot?.interfaces.orEmpty()
                        WidgetOptions(stringResource(R.string.widget_interface)) {
                            WidgetChoice(stringResource(R.string.widget_interface_automatic), networkInterface == null, !saving) {
                                networkInterface = null
                            }
                            choices.forEach { item ->
                                WidgetChoice(item.name, networkInterface == item.id, !saving) { networkInterface = item.id }
                            }
                            if (networkInterface != null && choices.none { it.id == networkInterface }) {
                                WidgetChoice(stringResource(R.string.widget_interface_missing), true, false) {}
                            }
                        }
                    }
                    WidgetOptions(stringResource(R.string.widget_theme)) {
                        WidgetTheme.entries.forEach { choice ->
                            val label = when (choice) {
                                WidgetTheme.Dark -> R.string.widget_theme_dark
                                WidgetTheme.Light -> R.string.widget_theme_light
                                WidgetTheme.System -> R.string.widget_theme_system
                            }
                            WidgetChoice(stringResource(label), theme == choice, !saving) { theme = choice }
                        }
                    }
                    WidgetOptions(stringResource(R.string.widget_refresh_interval)) {
                        widgetRefreshIntervals.forEach { minutes ->
                            WidgetChoice(stringResource(R.string.widget_refresh_minutes, minutes), refresh == minutes, !saving) {
                                refresh = minutes
                            }
                        }
                        Text(
                            stringResource(R.string.widget_refresh_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                HorizontalDivider()
                if (savingFailed) {
                    Text(
                        stringResource(R.string.widget_save_failed),
                        Modifier.padding(top = 8.dp),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    MotionTextButton(onClick = cancel, enabled = !saving) { Text(stringResource(R.string.widget_cancel)) }
                    PrimaryButton(
                        enabled = !saving,
                        onClick = {
                            save(
                                initial.copy(
                                    storageIds = storage.toSet(),
                                    interfaceId = networkInterface,
                                    theme = theme,
                                    metrics = WidgetMetric.entries.filter { it.name in metrics }.toSet(),
                                    refreshMinutes = refresh,
                                )
                            )
                        },
                    ) { Text(stringResource(R.string.widget_save)) }
                }
            }
        }
    }
}

@Composable
private fun WidgetOptions(title: String, content: @Composable ColumnScope.() -> Unit) {
    ShadedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            SectionTitle(title)
            content()
        }
    }
}

@Composable
private fun WidgetChoice(text: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(
            selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick,
        ).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun WidgetToggle(text: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = selected, enabled = enabled, role = Role.Checkbox) {
            onClick()
        }.padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(selected, onCheckedChange = null, enabled = enabled)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
