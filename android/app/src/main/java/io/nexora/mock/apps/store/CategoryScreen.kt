package io.nexora.mock.apps.store

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.AppCategory
import io.nexora.mock.design.MotionIconButton

@Composable
fun CategoryScreen(
    category: AppCategory,
    apps: List<StoreApp>,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    onInstall: (String) -> Unit,
    modifier: Modifier = Modifier,
    onLaunch: (String) -> Unit = onOpen
) {
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MotionIconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                val mirror = LocalLayoutDirection.current == LayoutDirection.Rtl
                Icon(
                    imageVector = categoryBackArrow,
                    contentDescription = "Back",
                    modifier = Modifier.size(24.dp).scale(if (mirror) -1f else 1f, 1f),
                    tint = StoreColors.Text
                )
            }
            Text(
                text = category.label,
                modifier = Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                color = StoreColors.Text
            )
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (apps.isEmpty()) {
                item(key = "empty-category") {
                    AppEmptyState(
                        title = "No apps in this category",
                        message = "Go back to browse another category.",
                        icon = null
                    )
                }
            } else {
                browseAppItems(apps, onOpen, onInstall, onLaunch)
            }
        }
    }
}

private val categoryBackArrow = storeLineVector("Back") {
    moveTo(20f, 12f); lineTo(4f, 12f)
    moveTo(12f, 4f); lineTo(4f, 12f); lineTo(12f, 20f)
}
