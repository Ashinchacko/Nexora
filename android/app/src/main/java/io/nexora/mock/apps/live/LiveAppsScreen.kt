package io.nexora.mock.apps.live

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.apps.store.AppEmptyState
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.NexoraSegments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject

@Composable
internal fun LiveAppsScreen(
    sessionId: String,
    serverId: String,
    repository: LiveAppsRepository,
    appTab: Int,
    onTabChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onMessage: (String) -> Unit = {},
    onUpdateSnapshot: (JSONObject) -> Unit,
    discover: DiscoverRepository? = null,
) {
    val tab = appTab.coerceIn(0, 2)
    val holder = rememberSaveableStateHolder()
    var direction by remember { mutableIntStateOf(0) }
    var requestedCheck by rememberSaveable { mutableStateOf<String?>(null) }
    fun select(destination: Int) {
        direction = destination.compareTo(tab)
        onTabChange(destination)
    }
    Column(modifier) {
        Text(
            "Apps", modifier = Modifier.padding(start = 14.dp, top = 4.dp, bottom = 8.dp),
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
        )
        NexoraSegments(
            listOf("Discover", "Updates", "Podman"),
            tab, ::select, Modifier.fillMaxWidth().padding(horizontal = 14.dp),
        )
        MotionDestination(tab, direction, Modifier.weight(1f).fillMaxWidth()) {
            holder.SaveableStateProvider(tab) {
                when (tab) {
                    0 -> DiscoverScreen(sessionId, serverId, repository, discover, { select(2) }, onMessage)
                    1 -> LiveUpdatesScreen(sessionId, serverId, repository, requestedCheck, { requestedCheck = null },
                        onMessage, onUpdateSnapshot, discover = discover)
                    2 -> LivePodmanScreen(sessionId, repository, onMessage) { context, id ->
                        requestedCheck = "$context:$id"
                        select(1)
                    }
                }
            }
        }
    }
}

internal data class PodmanLoad(
    val value: JSONObject? = null,
    val loading: Boolean = true,
    val error: String? = null,
    val completedRefresh: Int = 0,
)

@Composable
internal fun rememberPodmanLoad(
    repository: LiveAppsRepository,
    sessionId: String,
    request: PodmanRequest,
    refresh: Int = 0,
    maxAgeMillis: Long = 15_000,
    pollMillis: Long? = null,
    transient: Boolean = false,
): PodmanLoad {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var result by remember(repository, sessionId, request.path) {
        mutableStateOf(PodmanLoad(if (transient) null else repository.cached(sessionId, request)?.value))
    }
    LaunchedEffect(repository, sessionId, request.path, lifecycle, refresh, pollMillis) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var force = refresh != 0
            do {
                result = result.copy(loading = true)
                result = try {
                    val value = if (transient) repository.transient(sessionId, request) else {
                        repository.load(sessionId, request, maxAgeMillis, force = force)
                    }
                    PodmanLoad(value, false, completedRefresh = refresh)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    result.copy(loading = false, error = podmanError(failure), completedRefresh = refresh)
                }
                force = false
                if (pollMillis != null) delay(pollMillis)
            } while (pollMillis != null)
        }
    }
    return result
}

@Composable
internal fun PodmanLoadHint(load: PodmanLoad, onRefresh: (() -> Unit)? = null, empty: String? = null) {
    val text = when {
        load.error != null && load.value != null -> "Showing cached data. ${load.error}"
        load.error != null -> load.error
        load.loading && load.value == null -> "Loading…"
        else -> empty
    }
    if (text != null) {
        Text(text, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (load.error != null && onRefresh != null) {
        io.nexora.mock.design.MotionTextButton(onClick = onRefresh) { Text("Retry") }
    }
}

@Composable
internal fun PodmanSetupHint(status: PodmanStatus?) {
    when {
        status == null -> Unit
        !status.installed -> AppEmptyState("Podman is not installed",
            "Run the Nexora installer on your Arch server and choose the optional Podman setup.", null)
        status.contexts.isEmpty() -> AppEmptyState("No Podman runtimes configured",
            "Authorize a rootless owner or rootful context in the Nexora Podman configuration on the server.", null)
    }
}
