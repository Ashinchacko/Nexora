package io.nexora.mock.auth.admin

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import io.nexora.mock.auth.AdministratorAccount

@Composable
internal fun AdministratorForm(
    modifier: Modifier,
    account: AdministratorAccount?,
    reset: Boolean,
    operation: AccountOperation,
    onBack: () -> Unit,
    onSubmit: (
        name: String,
        username: String,
        password: String,
        requireChange: Boolean,
        onCommitted: () -> Unit,
    ) -> Unit,
) {
    val creating = account == null
    val changesPassword = creating || reset
    val focus = LocalFocusManager.current
    var name by remember { mutableStateOf(account?.displayName.orEmpty()) }
    var username by remember { mutableStateOf(account?.username.orEmpty()) }
    // These fields intentionally never use a saveable TextFieldState.
    val password = remember { TextFieldState() }
    val confirmation = remember { TextFieldState() }
    var requireChange by remember { mutableStateOf(reset) }
    var confirming by remember { mutableStateOf(false) }
    val enabled = !operation.busy && !confirming
    val label = when {
        reset -> "Reset password"
        creating -> "Create administrator"
        else -> "Save changes"
    }

    fun submit() {
        onSubmit(name.trim(), username.trim(), password.text.toString(), requireChange) {
            password.clearText()
            confirmation.clearText()
        }
    }

    AccountPage(modifier) {
        AccountFormTitle(
            when {
                reset -> "Reset password"
                creating -> "Add administrator"
                else -> "Edit administrator"
            },
            onBack = onBack, backEnabled = enabled,
        )
        if (reset) AccountNote("Set a new demo password for @${account?.username}.")
        if (!reset) {
            AccountField(
                label = "Display name", value = name, enabled = enabled,
                onValueChange = {
                    name = it
                    operation.clearFeedback()
                },
            )
            AccountField(
                label = "Username",
                value = username,
                onValueChange = {
                    username = it
                    operation.clearFeedback()
                },
                enabled = enabled,
                username = true,
                imeAction = if (creating) ImeAction.Next else ImeAction.Done,
            )
        }
        if (changesPassword) {
            AccountPasswordField(
                label = if (reset) "New password" else "Password",
                state = password, enabled = enabled, supportingText = PasswordLengthHint,
            )
            AccountPasswordField("Confirm password", confirmation, enabled, ImeAction.Done)
            PasswordChangeSwitch(
                checked = requireChange, enabled = enabled,
                label = if (creating) "Require password change on first sign-in" else "Require password change on next sign-in",
                onChange = { requireChange = it },
            )
        }
        if (creating) AccountNote("This account will have full access to Nexora's server management features.")
        AccountFeedback(operation.feedback, operation.busy)
        AccountPrimaryAction(label, enabled) {
            val identityError = if (reset) null else validateAccountIdentity(name, username)
            val passwordError = if (changesPassword) validateAccountPassword(password.text, confirmation.text) else null
            val error = identityError ?: passwordError
            if (error != null) {
                operation.showError(error)
            } else {
                focus.clearFocus()
                if (changesPassword) confirming = true else submit()
            }
        }
    }

    if (confirming) {
        ConfirmAccountAction(
            title = if (creating) "Create administrator?" else "Reset password for ${account.username}?",
            message = if (creating) {
                "@${username.trim()} will receive full administrator access to Nexora."
            } else {
                "The previous password will stop working and this administrator’s active sessions will end."
            },
            action = label,
            onDismiss = { confirming = false },
            destructive = reset,
        ) {
            confirming = false
            submit()
        }
    }
}
