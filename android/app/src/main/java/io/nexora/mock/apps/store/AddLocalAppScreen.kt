package io.nexora.mock.apps.store

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.ShadedCard

@Composable
fun AddLocalAppScreen(
    onBack: () -> Unit,
    onPickFile: () -> Unit,
    pickedName: String?,
    onAdd: (name: String, iconKey: String?) -> Unit,
    modifier: Modifier = Modifier,
    pickedType: String? = null,
    validationError: String? = null,
    onPickIcon: () -> Unit = {},
    selectedIconKey: String? = null
) {
    var name by remember(pickedName) { mutableStateOf(pickedName?.substringBeforeLast('.') ?: "") }
    var bundledIcon by remember { mutableStateOf<String?>(null) }
    var choosingIcon by remember { mutableStateOf(false) }
    val icon = selectedIconKey ?: bundledIcon
    val canAdd = name.isNotBlank() && pickedName != null && pickedType != null && validationError == null

    Column(modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MotionTextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("‹ Back") }
        Text("Add local app", style = MaterialTheme.typography.titleLarge, color = StoreColors.Text)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ShadedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Choose a local package", color = StoreColors.Text, style = MaterialTheme.typography.titleSmall)
                    Text(pickedName ?: "No file selected", color = StoreColors.SecondaryText,
                        style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (pickedType != null && validationError == null) {
                        Text("Validated · $pickedType", color = StoreColors.Text, style = MaterialTheme.typography.bodySmall)
                    }
                    if (validationError != null) {
                        Text(validationError, color = StoreColors.Error, style = MaterialTheme.typography.bodySmall)
                    }
                    MotionOutlinedButton(onClick = onPickFile, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (pickedName == null) "Choose file" else "Choose another file")
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ApplicationIcon(icon, name.ifBlank { "Local app" }, size = 64.dp)
                MotionOutlinedButton(onClick = { choosingIcon = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Choose image")
                }
            }
            OutlinedTextField(name, { name = it }, label = { Text("Name") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            Text("Only supported files are accepted. This saves a demo app reference; it does not install a package.",
                color = StoreColors.SecondaryText, style = MaterialTheme.typography.bodySmall)
        }
        PrimaryButton(onClick = { onAdd(name.trim(), icon) }, enabled = canAdd,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Add")
        }
    }
    if (choosingIcon) {
        StoreIconPicker(
            onDismiss = { choosingIcon = false },
            onSelect = { bundledIcon = it; choosingIcon = false },
            onPickImage = { choosingIcon = false; onPickIcon() }
        )
    }
}
