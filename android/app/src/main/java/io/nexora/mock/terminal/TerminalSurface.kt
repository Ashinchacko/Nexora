package io.nexora.mock.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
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
    keyboard: TerminalKeyboard,
    keyboardVisible: Boolean,
    onPasteRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val emulator = buffer.emulator ?: return
    val modifiers = remember(buffer) { ExtraModifiers() }
    DisposableEffect(buffer) {
        onDispose { buffer.selection = null }
    }
    Column(modifier.background(Color.Black)) {
        Box(Modifier.weight(1f).fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 4.dp)) {
            Terminal(
                terminalEmulator = emulator,
                modifier = Modifier.fillMaxSize(),
                initialFontSize = 12.sp,
                backgroundColor = Color.Black,
                foregroundColor = Color(0xFFF4F4F4),
                selectionBackgroundColor = Color(0xFFBDBDBD),
                selectionForegroundColor = Color.Black,
                keyboardEnabled = enabled,
                showSoftKeyboard = false,
                onTerminalTap = { if (enabled) keyboard.show() },
                modifierManager = modifiers,
                onSelectionControllerAvailable = { buffer.selection = it },
                onPasteRequest = { if (enabled) onPasteRequest() },
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth().background(Color(0xFF101010))) {
            val keyWidth = (maxWidth / 8).coerceAtLeast(48.dp)
            val restoreInput = { if (keyboardVisible) keyboard.show() }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                for (key in beforeModifiers) KeyButton(key, buffer, modifiers, enabled, keyWidth, restoreInput)
                ModifierButton("CTRL", enabled, modifiers.ctrl, keyWidth) { modifiers.ctrl = it; restoreInput() }
                ModifierButton("ALT", enabled, modifiers.alt, keyWidth) { modifiers.alt = it; restoreInput() }
                for (key in afterModifiers) KeyButton(key, buffer, modifiers, enabled, keyWidth, restoreInput)
            }
        }
    }
}

@Composable
private fun KeyButton(key: ExtraKey, buffer: TerminalBuffer, modifiers: ExtraModifiers, enabled: Boolean,
    width: Dp, restoreInput: () -> Unit) {
    TextButton(
        onClick = { buffer.key(key.code, modifiers.consumeMask()); restoreInput() },
        enabled = enabled,
        modifier = Modifier.width(width).semantics { contentDescription = key.accessibilityLabel },
        contentPadding = PaddingValues(0.dp),
    ) { KeyLabel(key.symbol) }
}

@Composable
private fun ModifierButton(label: String, enabled: Boolean, checked: Boolean, width: Dp, update: (Boolean) -> Unit) {
    TextButton(
        onClick = { update(!checked) },
        enabled = enabled,
        modifier = Modifier.width(width).semantics {
            stateDescription = if (checked) "Active" else "Inactive"
        },
        contentPadding = PaddingValues(0.dp),
    ) {
        KeyLabel(label, checked && enabled)
    }
}

@Composable
private fun KeyLabel(label: String, active: Boolean = false) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = if (active) MaterialTheme.colorScheme.onPrimary else Color.Unspecified,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = 3.dp)
            .background(
                if (active) MaterialTheme.colorScheme.primary else Color(0xff242424),
                RoundedCornerShape(5.dp),
            )
            .padding(vertical = 3.dp),
    )
}
