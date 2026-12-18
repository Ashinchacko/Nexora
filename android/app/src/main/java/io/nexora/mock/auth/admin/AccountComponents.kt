package io.nexora.mock.auth.admin

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.nexora.mock.auth.AuthResult
import io.nexora.mock.auth.ui.AuthBackdrop
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.LocalNexoraDark
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraShape
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.shadedSurface
import kotlinx.coroutines.CancellationException

internal enum class AccountGlyph(val outline: String) {
    Person("M16 8 A4 4 0 1 1 8 8 A4 4 0 1 1 16 8 M4 21 V20 A4 4 0 0 1 8 16 H16 A4 4 0 0 1 20 20 V21 Z"),
    People("M14 7 A3 3 0 1 1 8 7 A3 3 0 1 1 14 7 M4 20 V18 A4 4 0 0 1 8 14 H14 A4 4 0 0 1 18 18 V20 Z M17 4 A3 3 0 0 1 17 10 M19 14 Q22 15 22 19"),
    Lock("M6 10 H18 Q20 10 20 12 V19 Q20 21 18 21 H6 Q4 21 4 19 V12 Q4 10 6 10 Z M8 10 V7 A4 4 0 1 1 16 7 V10 M12 14 V17"),
    Eye("M2 12 Q12 0 22 12 Q12 24 2 12 Z M15 12 A3 3 0 1 1 9 12 A3 3 0 1 1 15 12"),
    EyeOff("M2 12 Q5 8 8 7 M11 6 Q17 6 22 12 Q20 15 17 17 M14 18 Q8 20 2 12 M3 3 L21 21"),
    Plus("M12 4 V20 M4 12 H20"),
    Info("M21 12 A9 9 0 1 1 3 12 A9 9 0 1 1 21 12 M12 11 V16 M12 8 V8.1"),
    Server("M3 4 H21 V10 H3 Z M3 14 H21 V20 H3 Z M6 7 H7 M6 17 H7"),
    Device("M8 3 H16 Q18 3 18 5 V19 Q18 21 16 21 H8 Q6 21 6 19 V5 Q6 3 8 3 Z M11 18 H13"),
    Arrow("M9 5 L16 12 L9 19"),
}

@Composable
internal fun AccountIcon(glyph: AccountGlyph, modifier: Modifier = Modifier) {
    val path = remember(glyph) { PathParser().parsePathString(glyph.outline).toPath() }
    val color = LocalContentColor.current
    Canvas(modifier.size(22.dp)) {
        withTransform({ scale(size.width / 24, size.height / 24, pivot = Offset.Zero) }) {
            drawPath(path, color, style = Stroke(1.65f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
internal fun AccountPage(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Box(modifier.fillMaxSize()) {
        if (LocalNexoraDark.current) AuthBackdrop(Modifier.matchParentSize())
        Column(
            Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun AccountListPage(modifier: Modifier, state: LazyListState, content: LazyListScope.() -> Unit) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        if (LocalNexoraDark.current) AuthBackdrop(Modifier.matchParentSize())
        LazyColumn(
            Modifier.widthIn(max = 596.dp).fillMaxSize().imePadding(),
            state = state,
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
internal fun AccountFormTitle(title: String, onBack: (() -> Unit)? = null, backEnabled: Boolean = true) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (onBack != null) {
            MotionIconButton(
                onClick = onBack, enabled = backEnabled,
                modifier = Modifier.semantics { contentDescription = "Back to administrators" },
            ) {
                AccountIcon(AccountGlyph.Arrow, Modifier.size(20.dp).rotate(180f))
            }
        }
        Text(
            title, Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
internal fun AccountField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    username: Boolean = false,
    imeAction: ImeAction = ImeAction.Next,
) {
    OutlinedTextField(
        value, onValueChange,
        modifier = Modifier.fillMaxWidth().shadedSurface(NexoraShape.Small),
        enabled = enabled, singleLine = true, label = { Text(label) },
        leadingIcon = { AccountIcon(AccountGlyph.Person, Modifier.size(20.dp)) },
        shape = NexoraShape.Small,
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = !username,
            keyboardType = if (username) KeyboardType.Ascii else KeyboardType.Text,
            imeAction = imeAction,
        ),
        colors = accountFieldColors(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountPasswordField(
    label: String,
    state: TextFieldState,
    enabled: Boolean,
    imeAction: ImeAction = ImeAction.Next,
    supportingText: String? = null,
) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) visible = false }
    OutlinedSecureTextField(
        state = state,
        modifier = Modifier.fillMaxWidth().shadedSurface(NexoraShape.Small),
        enabled = enabled,
        label = { Text(label) },
        leadingIcon = { AccountIcon(AccountGlyph.Lock, Modifier.size(20.dp)) },
        trailingIcon = {
            MotionIconButton(
                onClick = { visible = !visible },
                enabled = enabled,
                modifier = Modifier.semantics {
                    contentDescription = if (visible) "Hide ${label.lowercase()}" else "Show ${label.lowercase()}"
                },
            ) {
                AccountIcon(if (visible) AccountGlyph.EyeOff else AccountGlyph.Eye, Modifier.size(20.dp))
            }
        },
        supportingText = supportingText?.let { supporting -> { Text(supporting) } },
        inputTransformation = InputTransformation.maxLength(128),
        textObfuscationMode = if (visible && enabled) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = imeAction),
        shape = NexoraShape.Small,
        colors = accountFieldColors(),
    )
}

@Composable
private fun accountFieldColors() =
    OutlinedTextFieldDefaults.colors(unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant)

@Composable
internal fun PasswordChangeSwitch(checked: Boolean, enabled: Boolean, label: String, onChange: (Boolean) -> Unit) {
    ShadedCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp)
                .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Switch(checked, onCheckedChange = null, enabled = enabled)
        }
    }
}

@Composable
internal fun AccountNote(message: String) {
    Row(
        Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        AccountIcon(AccountGlyph.Info, Modifier.size(18.dp))
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun AccountPrimaryAction(label: String, enabled: Boolean, glyph: AccountGlyph? = null, onClick: () -> Unit) {
    PrimaryButton(
        onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp),
        enabled = enabled, shape = NexoraShape.Small,
    ) {
        if (glyph != null) AccountIcon(glyph, Modifier.padding(end = 8.dp).size(18.dp))
        Text(label, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun AccountFeedback(feedback: AuthResult?, busy: Boolean) {
    AnimatedVisibility(
        visible = busy,
        enter = expandVertically(animationSpec = NexoraMotion.spec()) + fadeIn(NexoraMotion.spec()),
        exit = shrinkVertically(animationSpec = NexoraMotion.spec()) + fadeOut(NexoraMotion.spec(NexoraMotion.Fast)),
    ) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    MotionDestination(feedback?.message, direction = 0, duration = NexoraMotion.Fast) {
        if (feedback != null) {
            Text(
                feedback.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = if (feedback.success) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
internal fun ConfirmAccountAction(
    title: String,
    message: String,
    action: String,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
    onConfirm: () -> Unit,
) {
    NexoraDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) }, text = { Text(message) },
        dismissButton = { MotionTextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            MotionTextButton(onClick = onConfirm) {
                Text(action, color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        },
    )
}

internal suspend fun <T> authRequest(request: suspend () -> T): Result<T> =
    try {
        Result.success(request())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }

internal class AccountOperation {
    var busy by mutableStateOf(false)
        private set
    var feedback by mutableStateOf<AuthResult?>(null)
        private set

    fun clearFeedback() {
        feedback = null
    }

    fun showError(message: String) {
        feedback = AuthResult(false, message)
    }

    suspend fun perform(
        failureMessage: String,
        request: suspend () -> AuthResult,
        onSuccess: suspend () -> Unit,
    ) {
        if (busy) return
        busy = true
        clearFeedback()
        try {
            val response = authRequest(request).getOrElse { AuthResult(false, failureMessage) }
            if (response.success) onSuccess()
            feedback = response
        } finally {
            busy = false
        }
    }
}

internal const val PasswordLengthHint = "10 to 128 characters"
private val UsernamePattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{1,31}")

internal fun validateAccountIdentity(displayName: String, username: String): String? = when {
    displayName.trim().isEmpty() -> "Enter a display name."
    displayName.trim().length > 80 -> "Use 80 characters or fewer for the display name."
    displayName.any(Char::isISOControl) -> "Use printable characters in the display name."
    !UsernamePattern.matches(username.trim()) ->
        "Use 2 to 32 letters, digits, periods, underscores, or hyphens. Start with a letter or digit."
    else -> null
}

internal fun validateAccountPassword(password: CharSequence, confirmation: CharSequence): String? = when {
    password.length !in 10..128 -> "Enter a password with 10 to 128 characters."
    password.isBlank() -> "Enter a password with at least one non-whitespace character."
    !password.contentEquals(confirmation) -> "The passwords do not match."
    else -> null
}
