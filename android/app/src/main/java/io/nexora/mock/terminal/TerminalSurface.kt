package io.nexora.mock.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.SelectionController
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.connectbot.terminal.VTermKey

/** Kept with the SSH shell. Removing the Compose view leaves the emulator and scrollback alive. */
internal class TerminalBuffer(
    onInput: (ByteArray) -> Unit,
    onResize: (columns: Int, rows: Int, width: Int, height: Int) -> Unit,
) : AutoCloseable {
    @Volatile private var closed = false
    internal var emulator: TerminalEmulator? by mutableStateOf(TerminalEmulatorFactory.create(
        onKeyboardInput = { if (!closed) onInput(it) },
        onResize = {
            if (!closed) onResize(it.columns, it.rows, it.widthPixels, it.heightPixels)
        },
        // Remote OSC 52 sequences cannot write the Android clipboard.
        onClipboardCopy = null,
    ))
        private set

    internal var selection: SelectionController? = null

    fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        if (length > 0 && !closed) emulator?.writeInput(bytes, offset, length)
    }

    fun clearScrollback() {
        // CSI 3 J clears saved lines without sending a command to the remote shell.
        if (!closed) emulator?.writeInput(byteArrayOf(27, 91, 51, 74))
    }

    fun copySelection(): Boolean = !closed && selection?.copySelection()?.isNotEmpty() == true

    /** Paste through libvterm so shells that request bracketed paste receive correct framing. */
    fun paste(text: String): Boolean {
        if (text.isEmpty() || text.length > 65_536 || text.any { it.isISOControl() && it !in "\t\r\n" }) {
            return false
        }
        val active = emulator?.takeUnless { closed } ?: return false
        // Leave final submission to the user, including when bracketed paste is inactive.
        val content = text.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')
        if (content.isEmpty()) return false
        active.pasteText(content)
        return true
    }

    internal fun key(key: Int, modifiers: Int) {
        if (!closed) emulator?.dispatchKey(modifiers, key)
    }

    override fun close() {
        closed = true
        selection = null
        emulator = null
    }
}

private class ExtraModifiers : ModifierManager {
    var ctrl by mutableStateOf(false)
    var alt by mutableStateOf(false)
    override fun isCtrlActive() = ctrl
    override fun isAltActive() = alt
    override fun isShiftActive() = false
    override fun clearTransients() {
        ctrl = false
        alt = false
    }

    fun consumeMask(): Int {
        val mask = (if (alt) 2 else 0) or (if (ctrl) 4 else 0)
        clearTransients()
        return mask
    }
}

private data class ExtraKey(val symbol: String, val accessibilityLabel: String, val code: Int)
private val beforeModifiers = listOf(ExtraKey("ESC", "Escape", VTermKey.ESCAPE))
private val afterModifiers = listOf(
    ExtraKey("TAB", "Tab", VTermKey.TAB),
    ExtraKey("↑", "Up arrow", VTermKey.UP),
    ExtraKey("↓", "Down arrow", VTermKey.DOWN),
    ExtraKey("←", "Left arrow", VTermKey.LEFT),
    ExtraKey("→", "Right arrow", VTermKey.RIGHT),
)

@Composable
internal fun TerminalSurface(
    buffer: TerminalBuffer,
    enabled: Boolean,
    onPasteRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val emulator = buffer.emulator ?: return
    val modifiers = remember(buffer) { ExtraModifiers() }
    DisposableEffect(buffer) {
        onDispose { buffer.selection = null }
    }
    Column(modifier.background(Color.Black)) {
        Terminal(
            terminalEmulator = emulator,
            modifier = Modifier.weight(1f).fillMaxSize(),
            initialFontSize = 12.sp,
            backgroundColor = Color.Black,
            foregroundColor = Color(0xFFF4F4F4),
            selectionBackgroundColor = Color(0xFFBDBDBD),
            selectionForegroundColor = Color.Black,
            keyboardEnabled = enabled,
            showSoftKeyboard = enabled,
            modifierManager = modifiers,
            onSelectionControllerAvailable = { buffer.selection = it },
            onPasteRequest = { if (enabled) onPasteRequest() },
        )
        Row(Modifier.fillMaxWidth().background(Color(0xFF141414))) {
            for (key in beforeModifiers) KeyButton(key, buffer, modifiers, enabled)
            ModifierButton("CTRL", enabled, modifiers.ctrl) { modifiers.ctrl = it }
            ModifierButton("ALT", enabled, modifiers.alt) { modifiers.alt = it }
            for (key in afterModifiers) KeyButton(key, buffer, modifiers, enabled)
        }
    }
}

@Composable
private fun RowScope.KeyButton(key: ExtraKey, buffer: TerminalBuffer, modifiers: ExtraModifiers, enabled: Boolean) {
    TextButton(
        onClick = { buffer.key(key.code, modifiers.consumeMask()) },
        enabled = enabled,
        modifier = Modifier.weight(1f).semantics { contentDescription = key.accessibilityLabel },
        contentPadding = PaddingValues(0.dp),
    ) { Text(key.symbol, style = MaterialTheme.typography.labelMedium) }
}

@Composable
private fun RowScope.ModifierButton(label: String, enabled: Boolean, checked: Boolean, update: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    TextButton(
        onClick = { update(!checked) },
        enabled = enabled,
        modifier = Modifier.weight(1f).semantics {
            stateDescription = if (checked) "Active" else "Inactive"
        },
        contentPadding = PaddingValues(0.dp),
    ) {
        Text(
            label,
            color = if (checked && enabled) colors.onPrimary else Color.Unspecified,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.background(if (checked && enabled) colors.primary else Color.Transparent),
        )
    }
}
