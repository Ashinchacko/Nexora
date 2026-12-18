package io.nexora.mock.design

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.ripple
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import io.nexora.mock.R
import kotlin.math.roundToInt
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon

@Composable
internal fun Modifier.shadedSurface(shape: Shape = NexoraShape.Card, elevated: Boolean = false): Modifier =
    clip(shape).background(surfaceBrush(elevated))

@Composable
internal fun ShadedCard(
    modifier: Modifier = Modifier,
    shape: Shape = NexoraShape.Card,
    colors: CardColors = CardDefaults.cardColors(),
    elevation: CardElevation = CardDefaults.cardElevation(),
    border: BorderStroke? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.shadedSurface(shape), shape = shape,
        colors = colors.copy(containerColor = Color.Transparent), elevation = elevation,
        border = border, content = content,
    )
}

@Composable
internal fun ShadedCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = NexoraShape.Card,
    colors: CardColors = CardDefaults.cardColors(),
    elevation: CardElevation = CardDefaults.cardElevation(),
    border: BorderStroke? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressSurface = if (enabled) {
        modifier.motionPress(interaction, scale = .98f).motionSheen(interaction, shape).shadedSurface(shape)
    } else modifier
    Card(
        onClick = onClick, modifier = pressSurface, enabled = enabled, shape = shape,
        colors = if (enabled) colors.copy(containerColor = Color.Transparent) else colors,
        elevation = elevation, border = border, interactionSource = interaction, content = content,
    )
}

@Composable
internal fun PrimaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = NexoraShape.Pill,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    elevation: ButtonElevation? = ButtonDefaults.buttonElevation(),
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val tinted = enabled && colors.containerColor == MaterialTheme.colorScheme.primary
    val background = if (tinted) Modifier.motionSheen(interaction, shape).background(actionBrush()) else Modifier
    Button(
        onClick = onClick, modifier = modifier.motionPress(interaction, enabled).then(background), enabled = enabled, shape = shape,
        colors = if (tinted) colors.copy(containerColor = Color.Transparent) else colors,
        elevation = if (tinted) null else elevation, border = border,
        contentPadding = contentPadding, interactionSource = interaction, content = content,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NexoraBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest, modifier = modifier, sheetState = sheetState,
        shape = NexoraShape.Sheet, containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 0.dp,
    ) {
        Column(Modifier.fillMaxWidth().background(surfaceBrush(elevated = true)), content = content)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NexoraDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    shape: Shape = MaterialTheme.shapes.extraLarge,
    properties: DialogProperties = DialogProperties(),
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            val motionEnabled = LocalNexoraMotionEnabled.current
            SideEffect { window?.setWindowAnimations(if (motionEnabled) R.style.NexoraDialogMotion else 0) }
            confirmButton()
        },
        modifier = modifier.shadedSurface(shape, elevated = true),
        dismissButton = dismissButton, icon = icon, title = title, text = text,
        shape = shape, containerColor = Color.Transparent, tonalElevation = 0.dp,
        iconContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        properties = properties,
    )
}

@Composable
internal fun NexoraSegments(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (labels.isEmpty()) return
    val position = selectionPosition(selectedIndex)
    val scheme = MaterialTheme.colorScheme
    Box(modifier.shadedSurface(NexoraShape.Card, elevated = true).padding(3.dp)) {
        SelectionTrack(
            count = labels.size, position = position, shape = NexoraShape.Small,
            modifier = Modifier.matchParentSize(),
        )
        Row(Modifier.selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
            labels.forEachIndexed { index, label ->
                val selected = index == selectedIndex
                val interaction = remember { MutableInteractionSource() }
                val color = animateColorAsState(
                    if (selected) scheme.onPrimary else scheme.onSurface,
                    NexoraMotion.spec(NexoraMotion.Fast), label = "Segment label",
                )
                Box(
                    Modifier.weight(1f).heightIn(min = 44.dp).motionPress(interaction).clip(NexoraShape.Small)
                        .selectable(selected = selected, interactionSource = interaction, indication = ripple(), role = Role.Tab, onClick = { onSelect(index) })
                        .padding(horizontal = 4.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = color.value,
                    )
                }
            }
        }
    }
}

@Composable
private fun selectionPosition(index: Int): () -> Float {
    val enabled = LocalNexoraMotionEnabled.current
    val animated = animateFloatAsState(index.toFloat(), NexoraMotion.spec(), label = "Selection position")
    return { if (enabled) animated.value else index.toFloat() }
}

@Composable
private fun SelectionTrack(
    count: Int,
    position: () -> Float,
    shape: Shape,
    modifier: Modifier,
    iconOnly: Boolean = false,
) {
    val fill = actionBrush()
    BoxWithConstraints(modifier) {
        val cell = maxWidth / count
        val width = if (iconOnly) 46.dp.coerceAtMost(cell) else cell
        val indicator = if (iconOnly) Modifier.height(27.dp) else Modifier.fillMaxHeight()
        Box(
            Modifier.padding(top = if (iconOnly) 3.dp else 0.dp)
                .offset { IntOffset((cell.toPx() * position() + (cell - width).toPx() / 2).roundToInt(), 0) }
                .width(width).then(indicator).background(fill, shape),
        )
    }
}

@Composable
internal fun NexoraNavigationBar(
    selectedIndex: Int,
    count: Int,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val position = selectionPosition(selectedIndex)
    Box(
        modifier.fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .shadedSurface(NexoraShape.Card, elevated = true)
            .padding(vertical = 3.dp),
    ) {
        SelectionTrack(count, position, NexoraShape.Pill, Modifier.matchParentSize(), iconOnly = true)
        Row(Modifier.selectableGroup(), content = content)
    }
}

@Composable
internal fun RowScope.NexoraNavigationItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    icon: @Composable (Color) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val motion = LocalNexoraMotionEnabled.current
    val tint = animateColorAsState(
        if (selected) scheme.onPrimary else scheme.onSurfaceVariant,
        NexoraMotion.spec(NexoraMotion.Fast), label = "Navigation icon tint",
    )
    val emphasis = animateFloatAsState(
        if (motion && selected) 1.07f else 1f,
        NexoraMotion.spec(), label = "Navigation icon emphasis",
    )
    Column(
        Modifier.weight(1f).heightIn(min = 50.dp).motionPress(interaction)
            .selectable(selected = selected, interactionSource = interaction, indication = ripple(), role = Role.Tab, onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(width = 46.dp, height = 27.dp)
                .graphicsLayer { scaleX = emphasis.value; scaleY = emphasis.value },
            contentAlignment = Alignment.Center,
        ) { icon(tint.value) }
        Text(
            label, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
            color = if (selected) scheme.onSurface else scheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun NexoraSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    prompt: String = "Search apps",
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    OutlinedTextField(
        value = query, onValueChange = onQueryChange, modifier = modifier.fillMaxWidth(),
        textStyle = MaterialTheme.typography.bodyMedium,
        label = { Text(prompt) },
        leadingIcon = { DashIcon(DashGlyph.Search, LocalContentColor.current, Modifier.size(20.dp)) },
        trailingIcon = trailingIcon ?: {
            AnimatedVisibility(
                visible = query.isNotEmpty(),
                enter = fadeIn(NexoraMotion.spec(NexoraMotion.Fast)),
                exit = fadeOut(NexoraMotion.spec(NexoraMotion.Instant)),
            ) {
                MotionIconButton(
                    onClick = { onQueryChange("") }, enabled = query.isNotEmpty(),
                    modifier = Modifier.semantics { contentDescription = "Clear search" },
                ) {
                    DashIcon(DashGlyph.Close, LocalContentColor.current, Modifier.size(20.dp))
                }
            }
        },
        singleLine = true, shape = NexoraShape.Small,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = scheme.surface,
            unfocusedContainerColor = scheme.surface,
            unfocusedBorderColor = scheme.outlineVariant,
        ),
    )
}
