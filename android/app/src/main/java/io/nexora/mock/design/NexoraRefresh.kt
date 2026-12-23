package io.nexora.mock.design

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NexoraRefreshBox(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val state = rememberPullToRefreshState()
    val haptic = rememberNexoraHaptics()
    val refreshing = rememberUpdatedState(isRefreshing)
    val currentRefresh = rememberUpdatedState(onRefresh)
    val currentEnabled = rememberUpdatedState(enabled)
    val motion = LocalNexoraMotionEnabled.current
    LaunchedEffect(state, haptic) {
        var crossed = false
        snapshotFlow { state.distanceFraction }.collect { fraction ->
            if (fraction == 0f) crossed = false
            if (fraction >= 1f && !crossed && !refreshing.value && currentEnabled.value) {
                crossed = true
                haptic(HapticFeedbackType.GestureThresholdActivate)
            }
        }
    }
    val refresh = {
        if (currentEnabled.value && !refreshing.value) currentRefresh.value()
    }
    val gesture = if (enabled) Modifier.pullToRefresh(isRefreshing, state, onRefresh = refresh) else Modifier
    val actions = if (!enabled || isRefreshing) Modifier else Modifier.semantics {
        customActions = listOf(CustomAccessibilityAction("Refresh") { refresh(); true })
    }
    Box(modifier.clipToBounds().then(gesture).then(actions)) {
        content()
        val fraction = state.distanceFraction.coerceIn(0f, 1f)
        if (isRefreshing || fraction > 0f) {
            val tint = MaterialTheme.colorScheme.onSurface
            Box(
                Modifier.align(Alignment.TopCenter).offset(y = (if (isRefreshing) 8f else 36f * fraction - 28f).dp)
                    .size(32.dp).shadedSurface(), contentAlignment = Alignment.Center,
            ) {
                if (isRefreshing && motion) {
                    CircularProgressIndicator(Modifier.size(17.dp), color = tint, strokeWidth = 2.dp)
                } else {
                    CircularProgressIndicator({ if (isRefreshing) .8f else fraction },
                        Modifier.size(17.dp), color = tint, strokeWidth = 2.dp)
                }
            }
        }
    }
}
