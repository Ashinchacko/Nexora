package io.nexora.mock.auth.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.design.LocalNexoraMotionEnabled
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.MotionValue
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraShape
import io.nexora.mock.design.NexoraTheme
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.shadedSurface
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon

internal data class DemoSignInAccount(val username: String, val password: String)

@Composable
internal fun SignInScreen(
    serverName: String,
    serverAddress: String,
    serverPlatform: String,
    initialUsername: String,
    initialRemember: Boolean,
    error: String?,
    busy: Boolean,
    demoAccounts: List<DemoSignInAccount>,
    onSignIn: (String, String, Boolean) -> Unit,
    onConfigureServer: (String, String) -> String?,
    showBrand: Boolean = true,
    demoServerAvailable: Boolean = true,
    onDemoServerAvailableChange: (Boolean) -> Unit = {},
    onPairServer: (() -> Unit)? = null,
    paired: Boolean = false,
) {
    var username by rememberSaveable(initialUsername) { mutableStateOf(initialUsername) }
    var password by remember { mutableStateOf("") }
    var remembered by rememberSaveable(initialRemember) { mutableStateOf(initialRemember) }
    var serverMenu by remember { mutableStateOf(false) }
    var configure by rememberSaveable { mutableStateOf(false) }
    var recovery by rememberSaveable { mutableStateOf(false) }
    var showDemoAccounts by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val canSubmit = !busy && username.isNotBlank() && password.isNotEmpty()
    val submit = {
        if (canSubmit) {
            focus.clearFocus()
            val submittedPassword = password
            password = ""
            onSignIn(username, submittedPassword, remembered)
        }
    }
    NexoraTheme {
        if (configure) {
            ConfigureServerScreen(serverName, serverAddress, onConfigureServer) { configure = false }
            return@NexoraTheme
        }
        val scheme = MaterialTheme.colorScheme
        Box(Modifier.fillMaxSize().background(scheme.background)) {
            AuthBackdrop(Modifier.fillMaxSize())
            Box(
                Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    Modifier.widthIn(max = 460.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(start = 26.dp, end = 26.dp, bottom = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(Modifier.height(SignInLogoTop))
                    if (showBrand) {
                        NexoraBrandLogo(Modifier.size(SignInLogoSize))
                        Spacer(Modifier.height(SignInWordmarkGap))
                        NexoraWordmark(Modifier.size(SignInWordmarkWidth, SignInWordmarkHeight))
                    } else {
                        Spacer(Modifier.height(SignInLogoSize + SignInWordmarkGap + SignInWordmarkHeight))
                    }
                    Spacer(Modifier.height(17.dp))
                    Box(Modifier.fillMaxWidth()) {
                        ShadedCard(
                            onClick = { serverMenu = true },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            shape = NexoraShape.Small,
                            border = BorderStroke(1.dp, scheme.outlineVariant),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 64.dp)
                                    .padding(horizontal = 13.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    Modifier.size(40.dp).shadedSurface(NexoraShape.Small, elevated = true),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(painterResource(R.drawable.ic_widget_server), null, Modifier.size(24.dp))
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(serverName, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(listOf(serverPlatform, serverAddress).filter(String::isNotBlank).joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                                }
                                DashIcon(DashGlyph.Arrow, scheme.onSurface, Modifier.size(17.dp)
                                    .rotate(90f))
                            }
                        }
                        DropdownMenu(expanded = serverMenu, onDismissRequest = { serverMenu = false },
                            containerColor = scheme.surfaceContainerHigh) {
                            if (!paired) DropdownMenuItem(
                                text = { Text("Configure server") },
                                onClick = { serverMenu = false; configure = true },
                            )
                            if (paired && onPairServer != null) DropdownMenuItem(
                                text = { Text("Manage pairing") },
                                onClick = { serverMenu = false; onPairServer() },
                            )
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Column(Modifier.fillMaxWidth()) {
                        Text("Welcome back", Modifier.semantics { heading() },
                            style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                        Text("Sign in to manage your server.", style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(12.dp))
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SignInField(
                            username, { username = it }, "Username",
                            modifier = Modifier.semantics { contentType = ContentType.Username },
                            enabled = !busy, isError = error != null,
                            icon = AuthGlyph.Person, keyboardOptions = KeyboardOptions(
                                autoCorrectEnabled = false, imeAction = ImeAction.Next,
                            ),
                        )
                        PasswordField(password, { password = it }, "Password", isError = error != null,
                            enabled = !busy, onDone = submit)
                        FieldError(error)
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(value = remembered, enabled = !busy, role = Role.Checkbox) { remembered = it },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Checkbox(checked = remembered, onCheckedChange = null, enabled = !busy)
                        Text("Remember me", style = MaterialTheme.typography.bodyMedium)
                    }
                    PrimaryButton(
                        onClick = submit, enabled = canSubmit, shape = NexoraShape.Small,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                    ) {
                        MotionValue(busy) { signingIn ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                if (signingIn) {
                                    val modifier = Modifier.size(15.dp).clearAndSetSemantics {}
                                    if (LocalNexoraMotionEnabled.current) {
                                        CircularProgressIndicator(modifier, strokeWidth = 2.dp, color = scheme.onSurfaceVariant)
                                    } else {
                                        Canvas(modifier) {
                                            drawArc(scheme.onSurfaceVariant, startAngle = -90f, sweepAngle = 255f,
                                                useCenter = false, style = Stroke(2.dp.toPx()))
                                        }
                                    }
                                }
                                Text(if (signingIn) "Signing in…" else "Sign in",
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    MotionTextButton(onClick = { recovery = true }, enabled = !busy) {
                        Text("Forgot password?", color = scheme.onSurfaceVariant)
                    }
                    if (demoAccounts.isNotEmpty()) {
                        MotionTextButton(onClick = { showDemoAccounts = true }, enabled = !busy) { Text("Demo accounts") }
                    }
                    if (!paired && onPairServer != null) {
                        MotionTextButton(onClick = onPairServer, enabled = !busy) { Text("Pair a Nexora server") }
                    }
                }
            }
        }

        if (recovery) {
            NexoraDialog(
                onDismissRequest = { recovery = false },
                title = { Text("Forgot password?") },
                text = { Text(if (paired) "Contact the server owner for local administrator recovery."
                    else "Ask another administrator to reset your password, or follow your server’s secure recovery procedure.") },
                confirmButton = { MotionTextButton(onClick = { recovery = false }) { Text("Done") } },
            )
        }
        if (showDemoAccounts && demoAccounts.isNotEmpty()) {
            NexoraDialog(
                onDismissRequest = { showDemoAccounts = false },
                title = { Text("Demo accounts") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        demoAccounts.forEach { account ->
                            MotionTextButton(onClick = {
                                username = account.username
                                password = account.password
                                showDemoAccounts = false
                            }) { Text("Use " + account.username) }
                        }
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .toggleable(
                                    value = demoServerAvailable, role = Role.Switch,
                                    onValueChange = onDemoServerAvailableChange,
                                ),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Demo server available", Modifier.weight(1f))
                            Switch(checked = demoServerAvailable, onCheckedChange = null)
                        }
                        if (!demoServerAvailable) {
                            Text(
                                "The demo server is unavailable.",
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                },
                confirmButton = { MotionTextButton(onClick = { showDemoAccounts = false }) { Text("Done") } },
            )
        }
    }
}

@Composable
private fun ConfigureServerScreen(
    currentName: String,
    currentAddress: String,
    onSave: (String, String) -> String?,
    onBack: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(currentName) }
    var address by rememberSaveable { mutableStateOf(currentAddress) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    val valid = name.isNotBlank() && address.isNotBlank()
    val submit = {
        if (valid) {
            val failure = onSave(name, address)
            if (failure == null) onBack() else error = failure
        }
    }
    BackHandler(onBack = onBack)
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        AuthBackdrop(Modifier.fillMaxSize())
        Column(
            Modifier.align(Alignment.TopCenter).widthIn(max = 460.dp).fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing).imePadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MotionIconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = "Back" }) {
                    DashIcon(DashGlyph.Arrow, MaterialTheme.colorScheme.onSurface, Modifier.size(22.dp).rotate(180f))
                }
                Text("Configure server", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            }
            Text("Edit the name and address for this offline demo profile.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            SignInField(name, { name = it; error = null }, "Server name",
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
            SignInField(address, { address = it; error = null }, "Server address",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }))
            FieldError(error)
            PrimaryButton(submit, Modifier.fillMaxWidth(), enabled = valid, shape = NexoraShape.Small) { Text("Save server") }
        }
    }
}

@Composable
internal fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    newPassword: Boolean = false,
    isError: Boolean = false,
    enabled: Boolean = true,
    imeAction: ImeAction = ImeAction.Done,
    onDone: () -> Unit = {},
) {
    var visible by remember { mutableStateOf(false) }
    SignInField(
        value, onValueChange, label, modifier.semantics {
            contentType = if (newPassword) ContentType.NewPassword else ContentType.Password
        },
        enabled = enabled,
        isError = isError,
        icon = AuthGlyph.Lock,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = imeAction,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            val description = if (visible) "Hide $label" else "Show $label"
            MotionIconButton(onClick = { visible = !visible }, enabled = enabled,
                modifier = Modifier.semantics { contentDescription = description }) {
                MotionValue(visible) { revealed -> AuthIcon(if (revealed) AuthGlyph.Hidden else AuthGlyph.Eye) }
            }
        },
    )
}

@Composable
private fun SignInField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isError: Boolean = false,
    icon: AuthGlyph? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    OutlinedTextField(
        value, onValueChange, modifier.fillMaxWidth(),
        label = { Text(label) },
        enabled = enabled, isError = isError, singleLine = true,
        keyboardOptions = keyboardOptions, keyboardActions = keyboardActions,
        visualTransformation = visualTransformation,
        leadingIcon = icon?.let { { AuthIcon(it) } },
        trailingIcon = trailingIcon,
        shape = NexoraShape.Small,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = scheme.surfaceContainer,
            unfocusedContainerColor = scheme.surface,
            disabledContainerColor = scheme.surfaceDim,
            errorContainerColor = scheme.surface,
            unfocusedBorderColor = scheme.outline,
        ),
    )
}

@Composable
private fun FieldError(error: String?) {
    val motion = LocalNexoraMotionEnabled.current
    if (!motion) {
        if (error != null) ErrorMessage(error, current = true)
        return
    }
    AnimatedContent(
        targetState = error,
        transitionSpec = {
            (fadeIn(NexoraMotion.spec(NexoraMotion.Fast)) togetherWith fadeOut(NexoraMotion.spec(NexoraMotion.Fast)))
                .using(SizeTransform { _, _ -> NexoraMotion.spec(NexoraMotion.Standard) })
        },
        label = "Field error",
    ) { message ->
        if (message != null) ErrorMessage(message, current = message == error)
    }
}

@Composable
private fun ErrorMessage(message: String, current: Boolean) {
    val semantics = if (current) Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        else Modifier.clearAndSetSemantics { hideFromAccessibility() }
    Text(message, semantics, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

private enum class AuthGlyph(val resource: Int) {
    Person(R.drawable.ic_auth_person),
    Lock(R.drawable.ic_auth_lock),
    Eye(R.drawable.ic_auth_eye),
    Hidden(R.drawable.ic_auth_eye_off),
}

@Composable
private fun AuthIcon(glyph: AuthGlyph, description: String? = null) {
    Icon(painterResource(glyph.resource), description, Modifier.size(22.dp))
}
