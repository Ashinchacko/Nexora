package io.nexora.mock.apps.store

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton

internal const val immichDescription =
    "Back up your photos and videos to your own server. Rediscover your memories with albums, timelines, facial recognition and smart search."

@Composable
internal fun AppDescription(summary: String, description: String, features: List<String> = emptyList()) {
    var more by rememberSaveable(summary) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(summary, style = MaterialTheme.typography.bodyMedium)
        if (summary != description || features.isNotEmpty()) {
            AnimatedVisibility(more) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (summary != description) {
                        Text(description, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (features.isNotEmpty()) {
                        Text(features.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            MotionTextButton({ more = !more }) { Text(if (more) "Read less" else "Read more") }
        }
    }
}

@Composable
internal fun AppsCurrentNotice(modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("✓", style = MaterialTheme.typography.headlineMedium)
        Text("All apps are up to date.", textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
    }
}
