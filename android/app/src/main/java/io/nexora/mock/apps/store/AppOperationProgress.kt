package io.nexora.mock.apps.store

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionProgress
import io.nexora.mock.design.ShadedCard

@Composable
internal fun AppOperationProgress(
    operation: String,
    stage: String?,
    percent: Int?,
    active: Boolean,
    downloadedBytes: Long? = null,
    totalBytes: Long? = null,
) {
    ShadedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(operation, style = MaterialTheme.typography.titleMedium)
            if (percent != null) {
                Text("$percent%", style = MaterialTheme.typography.displaySmall)
                MotionProgress(percent / 100f, Modifier.fillMaxWidth().height(8.dp))
            } else if (active) {
                LinearProgressIndicator(Modifier.fillMaxWidth().height(8.dp))
            }
            if (!stage.isNullOrBlank() && stage != operation) {
                Text(stage, style = MaterialTheme.typography.bodyMedium)
            }
            if (downloadedBytes != null && totalBytes != null) {
                val context = LocalContext.current
                val downloaded = Formatter.formatShortFileSize(context, downloadedBytes)
                val total = Formatter.formatShortFileSize(context, totalBytes)
                Text("$downloaded / $total", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
