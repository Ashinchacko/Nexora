package io.nexora.mock

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.raid.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@Composable internal fun StorageClock(raid: RaidRepository) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(raid, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            raid.state.map { s -> s.jobs.any { it.status == RaidJobStatus.Running } }.distinctUntilChanged().collectLatest { active ->
                if (active) while (isActive) { delay(1000); withContext(Dispatchers.IO) { raid.advance(1) } }
            }
        }
    }
}
