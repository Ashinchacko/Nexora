package io.nexora.mock.apps.store

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.apps.data.AppCategory
import io.nexora.mock.apps.data.AppsCatalog

@Composable
fun DiscoverScreen(
    apps: List<StoreApp>,
    query: String,
    onQueryChange: (String) -> Unit,
    onCategory: (AppCategory) -> Unit,
    onAllApps: () -> Unit,
    onOpen: (String) -> Unit,
    onInstall: (String) -> Unit,
    modifier: Modifier = Modifier,
    onLaunch: (String) -> Unit = onOpen
) {
    val term = query.trim()
    // Rank the way people actually search: name prefix, then name, then category, then prose.
    val results = remember(apps, term) {
        if (term.isEmpty()) return@remember emptyList<StoreApp>()
        apps.mapNotNull { app ->
            val rank = when {
                app.name.startsWith(term, ignoreCase = true) -> 0
                app.name.contains(term, ignoreCase = true) -> 1
                app.category.label.contains(term, ignoreCase = true) -> 2
                app.summary.contains(term, ignoreCase = true) -> 3
                app.description.contains(term, ignoreCase = true) -> 4
                else -> return@mapNotNull null
            }
            rank to app
        }.sortedWith(compareBy({ it.first }, { it.second.name.lowercase() })).map { it.second }
    }

    Column(modifier = modifier.fillMaxSize().padding(top = 12.dp)) {
        NexoraSearchBar(
            query = query,
            onQueryChange = onQueryChange,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (term.isEmpty()) {
                item(key = "categories-heading") {
                    SectionHeading(
                        text = "Categories", action = "All apps ›", onAction = onAllApps,
                        modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)).padding(horizontal = 16.dp)
                    )
                }
                items(AppsCatalog.categories(), key = { "category:${it.name}" }) { category ->
                    CategoryListItem(
                        category = category,
                        onClick = { onCategory(category) },
                        modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)).padding(horizontal = 16.dp)
                    )
                }
            } else if (results.isEmpty()) {
                item(key = "no-results") {
                    AppEmptyState(
                        title = "No apps found",
                        message = "Try a different app name or category.",
                        icon = null,
                        modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))
                    )
                }
            } else {
                item(key = "result-count") {
                    Text(
                        text = if (results.size == 1) "1 result for \"$term\"" else "${results.size} results for \"$term\"",
                        style = MaterialTheme.typography.labelMedium,
                        color = StoreColors.SecondaryText,
                        modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                }
                browseAppItems(results, onOpen, onInstall, onLaunch)
            }
        }
    }
}

internal fun LazyListScope.browseAppItems(
    apps: List<StoreApp>,
    onOpen: (String) -> Unit,
    onInstall: (String) -> Unit,
    onLaunch: (String) -> Unit = onOpen
) {
    items(apps, key = { "app:${it.catalogId}" }) { app ->
        ApplicationListItem(
            app = app,
            onOpen = { onOpen(app.catalogId) },
            onInstall = { onInstall(app.catalogId) },
            modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)).padding(horizontal = 16.dp),
            onLaunch = { onLaunch(app.catalogId) }
        )
    }
}
