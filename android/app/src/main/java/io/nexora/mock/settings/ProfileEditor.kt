package io.nexora.mock.settings

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.MetricLabel

@Composable internal fun ServerSetup(initialName: String, initialAddress: String, canCancel: Boolean,
    onCancel: () -> Unit, onContinue: (String, String) -> Unit, modifier: Modifier) {
    var name by rememberSaveable(initialName) { mutableStateOf(if (canCancel) initialName else "arch-home") }
    var address by rememberSaveable(initialAddress) { mutableStateOf(initialAddress) }
    var error by rememberSaveable { mutableStateOf(false) }
    Box(modifier.imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (canCancel) "Local profile" else "Set up your dashboard", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            MetricLabel("Your profile labels a simulated Arch Linux host. No connection or credentials required.")
            OutlinedTextField(name, { name = it; error = false }, label = { Text("Display name") }, isError = error,
                supportingText = if (error) ({ Text("Enter a nonblank name") }) else null, singleLine = true,
                modifier = Modifier.fillMaxWidth().animateContentSize(NexoraMotion.spec()))
            OutlinedTextField(address, { address = it }, label = { Text("Address label (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            PrimaryButton(onClick = { if (name.isBlank()) error = true else onContinue(name.trim(), address.trim()) }, modifier = Modifier.fillMaxWidth()) { Text(if (canCancel) "Save profile" else "Open dashboard") }
            if (canCancel) MotionTextButton(onClick = onCancel, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Cancel") }
        }
    }
}
