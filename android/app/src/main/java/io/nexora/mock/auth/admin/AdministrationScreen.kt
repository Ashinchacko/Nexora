package io.nexora.mock.auth.admin

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.auth.AuthState
import io.nexora.mock.design.NexoraShape
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.shadedSurface

@Composable
internal fun AdministrationScreen(auth: AuthState.SignedIn, modifier: Modifier = Modifier) = key(auth.session.id) {
    AccountListPage(modifier, rememberLazyListState()) {
        item { AccountFormTitle("Administration") }
        item { AdministratorCount(1) }
        item {
            val account = auth.account
            ShadedCard(Modifier.fillMaxWidth(), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(42.dp).shadedSurface(CircleShape, elevated = true),
                        contentAlignment = Alignment.Center) { AccountIcon(AccountGlyph.Person) }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(account.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text("@${account.username}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            AccountLabel("Active", dot = true)
                            AccountLabel("You")
                        }
                    }
                }
            }
        }
        item { AccountNote("Manage the administrator account on the Arch server.") }
    }
}

@Composable
private fun AdministratorCount(count: Int) {
    val label = if (count == 1) "1 administrator" else "$count administrators"
    Surface(
        modifier = Modifier.shadedSurface(NexoraShape.Small, elevated = true),
        color = Color.Transparent,
        shape = NexoraShape.Small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AccountIcon(AccountGlyph.People, Modifier.size(20.dp))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun AccountLabel(text: String, dot: Boolean = false, subdued: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val tint = if (subdued) scheme.onSurfaceVariant else scheme.onSurface
    Row(
        Modifier.background(scheme.surfaceVariant, NexoraShape.Pill).padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (dot) Box(Modifier.size(6.dp).background(tint, CircleShape))
        Text(text, style = MaterialTheme.typography.labelSmall, color = tint)
    }
}
