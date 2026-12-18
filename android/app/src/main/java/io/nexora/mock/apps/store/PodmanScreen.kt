package io.nexora.mock.apps.store

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.nexora.mock.apps.data.AppsRepository
import io.nexora.mock.apps.management.PodmanPane

@Composable
fun PodmanScreen(repository: AppsRepository, modifier: Modifier = Modifier, onMessage: (String) -> Unit) {
    PodmanPane(repository = repository, modifier = modifier, onMessage = onMessage)
}
