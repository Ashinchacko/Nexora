package io.nexora.mock.apps.store

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.validWebUrl
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.PrimaryButton

@Composable
fun AddWebAppScreen(
    onBack: () -> Unit,
    onSave: (name: String, url: String, iconKey: String?) -> Unit,
    modifier: Modifier = Modifier,
    onPickIcon: () -> Unit = {},
    selectedIconKey: String? = null
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var bundledIcon by remember { mutableStateOf<String?>(null) }
    var choosingIcon by remember { mutableStateOf(false) }
    val icon = selectedIconKey ?: bundledIcon
    val cleanUrl = url.trim()
    val validUrl = remember(cleanUrl) { validWebUrl(cleanUrl) }
    val valid = name.isNotBlank() && validUrl

    Column(modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MotionTextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("‹ Back") }
        Text("Add web app", style = MaterialTheme.typography.titleLarge, color = StoreColors.Text)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ApplicationIcon(icon, name.ifBlank { "Web app" }, size = 64.dp)
                MotionOutlinedButton(onClick = { choosingIcon = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Choose image")
                }
            }
            OutlinedTextField(name, { name = it }, label = { Text("Name") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(
                url, { url = it }, label = { Text("Website URL") }, modifier = Modifier.fillMaxWidth(),
                singleLine = true, isError = cleanUrl.isNotEmpty() && !validUrl,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
            )
            if (cleanUrl.isNotEmpty() && !validUrl) {
                Text("Enter a valid http(s) website URL", color = StoreColors.Error, style = MaterialTheme.typography.bodySmall)
            }
            Text("Save a shortcut to an existing website. Nothing is installed.", color = StoreColors.SecondaryText,
                style = MaterialTheme.typography.bodySmall)
        }
        PrimaryButton(onClick = { onSave(name.trim(), cleanUrl, icon) }, enabled = valid,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Add App")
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

