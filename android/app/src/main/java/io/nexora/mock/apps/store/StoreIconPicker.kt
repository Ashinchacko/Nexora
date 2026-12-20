package io.nexora.mock.apps.store

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.AppCategory
import io.nexora.mock.apps.data.AppsCatalog
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog

/** Bundled artwork remains available offline; custom images are copied into app-private storage by the caller. */
@Composable
internal fun StoreIconPicker(onDismiss: () -> Unit, onSelect: (String) -> Unit, onPickImage: () -> Unit, launcherOnly: Boolean = false) {
    NexoraDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose an app icon") },
        text = {
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    MotionOutlinedButton(
                        onClick = onPickImage,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, StoreColors.Primary.copy(alpha = 0.45f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = StoreColors.Primary)
                    ) { Text("Choose image from device") }
                }
                item { Text("Or use a bundled icon", color = StoreColors.SecondaryText) }
                if (launcherOnly) {
                    item {
                        ManagementActionRow("Generic app", categoryIconFor(AppCategory.Utilities)) {
                            onSelect("generic")
                        }
                    }
                    items(launcherIconCategories.entries.toList(), key = { it.key }) { (key, category) ->
                        ManagementActionRow(category.label, categoryIconFor(category)) { onSelect(key) }
                    }
                } else {
                    items(AppsCatalog.entries.chunked(3)) { row ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { entry ->
                                MotionOutlinedButton(
                                    onClick = { onSelect(entry.iconKey) },
                                    modifier = Modifier.size(56.dp).semantics { contentDescription = "Use ${entry.name} icon" },
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(4.dp),
                                    border = BorderStroke(1.dp, StoreColors.SecondaryText.copy(alpha = 0.4f))
                                ) { ApplicationIcon(entry.iconKey, entry.name, size = 36.dp) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            MotionTextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    )
}
