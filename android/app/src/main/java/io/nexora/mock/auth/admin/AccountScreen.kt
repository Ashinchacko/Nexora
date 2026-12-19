package io.nexora.mock.auth.admin

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.auth.AuthSession
import io.nexora.mock.auth.AuthState
import io.nexora.mock.auth.PairedConnection
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraShape
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.shadedSurface
import io.nexora.mock.design.SectionTitle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun AccountScreen(
    auth: AuthState.SignedIn,
    connection: PairedConnection,
    onReconnect: () -> Unit,
    onSignOut: () -> Unit,
    onChangeServer: () -> Unit,
    onForgetServer: () -> Unit,
    modifier: Modifier = Modifier,
) = key(auth.session.id) {
    AccountListPage(modifier, rememberLazyListState()) {
        item { SectionTitle("Signed-in account") }
        item {
            AccountInformationCard(
                glyph = AccountGlyph.Person,
                title = auth.account.displayName,
                detail = "@${auth.account.username}",
            )
        }
        item { SectionTitle("Connected server") }
        item {
            AccountInformationCard(
                glyph = AccountGlyph.Server,
                title = connection.server?.name ?: "Nexora server",
                detail = "${connection.pairing.ip} · HTTPS port ${connection.pairing.port}",
            )
        }
        item { AccountInformationCard(glyph = AccountGlyph.Lock, title = "Certificate verified", detail = "Connected over NetBird") }
        item { SectionTitle("Current session") }
        item { AccountSessionRow(auth.session, current = true, enabled = false, modifier = Modifier, onRevoke = {}) }
        item { AccountPrimaryAction("Reconnect", enabled = true, onClick = onReconnect) }
        item { MotionTextButton(onClick = onSignOut) { Text("Sign out") } }
        item { MotionTextButton(onClick = onChangeServer) { Text("Change server") } }
        item { MotionTextButton(onClick = onForgetServer) { Text("Forget server") } }
    }
}

@Composable
private fun AccountInformationCard(glyph: AccountGlyph, title: String, detail: String? = null, onClick: (() -> Unit)? = null) {
    val content: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            AccountBadge(glyph)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (detail != null) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (onClick != null) AccountIcon(AccountGlyph.Arrow, Modifier.size(16.dp))
        }
    }
    val border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    if (onClick == null) {
        ShadedCard(Modifier.fillMaxWidth(), border = border) { content() }
    } else {
        ShadedCard(onClick, Modifier.fillMaxWidth(), border = border) { content() }
    }
}

@Composable
private fun AccountBadge(glyph: AccountGlyph) {
    Box(
        Modifier.size(38.dp).shadedSurface(NexoraShape.Small, elevated = true),
        contentAlignment = Alignment.Center,
    ) {
        AccountIcon(glyph, Modifier.size(20.dp))
    }
}

@Composable
private fun AccountSessionRow(session: AuthSession, current: Boolean, enabled: Boolean, modifier: Modifier, onRevoke: () -> Unit) {
    val expiry = remember(session.expiresAt) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(session.expiresAt))
    }
    ShadedCard(
        modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            AccountBadge(AccountGlyph.Device)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (current) "This device" else if (session.remembered) "Remembered session" else "Session",
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                )
                Text("Expires $expiry", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (current) AccountLabel("Current session")
                else MotionTextButton(onClick = onRevoke, enabled = enabled) { Text("Revoke session") }
            }
        }
    }
}
