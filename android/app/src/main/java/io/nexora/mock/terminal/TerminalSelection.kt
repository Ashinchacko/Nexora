@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package io.nexora.mock.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.ScrollController
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorImpl
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalSnapshot
import org.connectbot.terminal.TerminalTextPaint
import org.connectbot.terminal.TerminalWithAccessibility

internal fun terminalPasteText(text: String): String? {
    if (text.length > 16_384 || text.any { it.isISOControl() && it !in "\t\r\n" }) return null
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')
    // An unbracketed terminal can interpret embedded LF as submission. Make
    // Nexora's clipboard action single-line, with explicit review in the UI.
    return normalized.replace('\n', ' ').takeIf(String::isNotEmpty)
}

internal fun terminalCellAt(position: Float, pitch: Float, count: Int): Int? =
    if (pitch > 0f && position >= 0f && position < pitch * count) floor(position / pitch).toInt() else null

internal fun terminalToolbarTop(top: Float, bottom: Float, height: Float, toolbar: Float, gap: Float): Float {
    val above = top - gap - toolbar
    val below = bottom + gap
    val preferred = if (above >= 0f) above else below
    return preferred.coerceIn(0f, (height - toolbar).coerceAtLeast(0f))
}

private data class CellAnchor(val row: Int, val column: Int, val line: TerminalLine)
private data class TerminalSelection(val first: CellAnchor, val second: CellAnchor)

private val anchorOrder = compareBy<CellAnchor>({ it.row }, { it.column })
private val TerminalSelection.start get() = minOf(first, second, anchorOrder)
private val TerminalSelection.end get() = maxOf(first, second, anchorOrder)

private fun TerminalSnapshot.line(row: Int) =
    if (row < scrollback.size) scrollback.getOrNull(row) else lines.getOrNull(row - scrollback.size)

private fun TerminalSnapshot.rebase(anchor: CellAnchor, viewportStart: Int): CellAnchor? {
    if (line(anchor.row) === anchor.line) return anchor
    val rowRange = (viewportStart until viewportStart + rows).firstOrNull { line(it) === anchor.line }
        ?: (0 until scrollback.size + lines.size).firstOrNull { line(it) === anchor.line }
    return rowRange?.let { anchor.copy(row = it) }
}

private fun TerminalSnapshot.rebase(selection: TerminalSelection?, viewportStart: Int): TerminalSelection? {
    val first = rebase(selection?.first ?: return null, viewportStart) ?: return null
    val second = rebase(selection.second, viewportStart) ?: return null
    return TerminalSelection(first, second)
}

private fun TerminalLine.lastContentColumn(): Int =
    cells.indices.lastOrNull { cells.width(it) == 0 || !cells.blank(it) && !cells.placeholder(it) } ?: -1

private fun TerminalLine.leadingCell(column: Int): Int =
    if (column > 0 && cells.width(column) == 0) column - 1 else column

private fun TerminalSelection.rowColumns(row: Int, line: TerminalLine): IntRange {
    val start = start
    val end = end
    if (row !in start.row..end.row) return IntRange.EMPTY
    val from = if (row == start.row) start.column else 0
    val to = if (row == end.row) {
        end.column + line.cells.width(end.column).coerceAtLeast(1) - 1
    } else line.lastContentColumn()
    return from..to.coerceAtMost(line.cells.lastIndex)
}

private fun TerminalSnapshot.selectedText(selection: TerminalSelection): String = buildString {
    for (row in selection.start.row..selection.end.row) {
        val line = line(row) ?: continue
        val columns = selection.rowColumns(row, line)
        if (!columns.isEmpty()) append(line.cells.text(columns.first, columns.last + 1).replace('\u0000', ' '))
        if (row < selection.end.row && !line.softWrapped) append('\n')
    }
}

private fun TerminalSnapshot.selectAll(): TerminalSelection? {
    val rows = 0 until scrollback.size + lines.size
    val first = rows.firstOrNull { line(it)?.lastContentColumn()?.let { col -> col >= 0 } == true } ?: return null
    val last = rows.last { line(it)?.lastContentColumn()?.let { col -> col >= 0 } == true }
    val firstLine = line(first) ?: return null
    val lastLine = line(last) ?: return null
    return TerminalSelection(CellAnchor(first, 0, firstLine),
        CellAnchor(last, lastLine.leadingCell(lastLine.lastContentColumn()), lastLine))
}

/**
 * ConnectBot 0.2.0's built-in overlay clamps touches and resize to current
 * viewport indices and places the toolbar using the logical column. This
 * wrapper keeps the existing renderer and resolves actions with that same
 * renderer's snapshots, scroll position, and pixel font metrics.
 */
@Composable
internal fun SelectableTerminal(
    emulator: TerminalEmulator,
    enabled: Boolean,
    modifiers: ModifierManager,
    onTap: () -> Unit,
    hasClipboardText: () -> Boolean,
    onPaste: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val native = emulator as? TerminalEmulatorImpl ?: return
    var scroll by remember(emulator) { mutableStateOf<ScrollController?>(null) }
    val snapshot by native.snapshot.collectAsState()
    val density = LocalDensity.current
    var textSize by remember(emulator) { mutableFloatStateOf(12f) }
    val fontSize = with(density) { textSize.sp.toPx() }
    val paint = remember(fontSize) { TerminalTextPaint(Typeface.MONOSPACE, fontSize) }
    DisposableEffect(paint) { onDispose { paint.clearShaping() } }
    val characterWidth = remember(paint) { paint.measureText("M") }
    val characterHeight = remember(paint) { ceil(paint.fontMetrics.descent - paint.fontMetrics.ascent).coerceAtLeast(1f) }
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val currentTap by rememberUpdatedState(onTap)
    val clipboardAvailable by rememberUpdatedState(hasClipboardText)
    var requested by remember(emulator) { mutableStateOf<TerminalSelection?>(null) }
    var dragging by remember(emulator) { mutableStateOf(false) }
    var pastePoint by remember(emulator) { mutableStateOf<Offset?>(null) }
    var pan by remember(emulator) { mutableFloatStateOf(0f) }
    var toolbarSize by remember { mutableStateOf(IntSize.Zero) }
    val firstRow = snapshot.scrollback.size - (scroll?.scrollbackPosition ?: 0)
    val selection = remember(requested, snapshot, firstRow) { snapshot.rebase(requested, firstRow) }
    val latestSnapshot by rememberUpdatedState(snapshot)
    val latestFirstRow by rememberUpdatedState(firstRow)
    LaunchedEffect(snapshot.rows, snapshot.cols, firstRow, enabled) { pastePoint = null }
    LaunchedEffect(requested, selection) { if (selection == null) requested = null }

    fun visualColumn(line: TerminalLine, column: Int): Int =
        paint.layout(line.cells, characterWidth)?.visualColumn(column) ?: column

    fun anchorAt(offset: Offset, allowEdge: Boolean): CellAnchor? {
        val frame = latestSnapshot
        val viewportStart = latestFirstRow
        val row = terminalCellAt(offset.y, characterHeight, frame.rows)
            ?: if (allowEdge && frame.rows > 0) {
                if (offset.y < 0) 0 else frame.rows - 1
            } else return null
        val absolute = viewportStart + row
        val line = frame.line(absolute) ?: return null
        val count = minOf(line.cells.size, frame.cols)
        if (count == 0) return null
        val visual = terminalCellAt(offset.x, characterWidth, count)
            ?: if (allowEdge) (offset.x / characterWidth).toInt().coerceIn(0, count - 1) else return null
        val logical = (paint.layout(line.cells, characterWidth)?.logicalColumn(visual) ?: visual)
            .coerceIn(0, count - 1)
        val last = line.lastContentColumn()
        if (last < 0 || !allowEdge && line.cells.blank(logical)) return null
        val col = line.leadingCell(logical.coerceAtMost(last))
        return CellAnchor(absolute, col, line)
    }

    fun copy() {
        val text = selection?.let(snapshot::selectedText)?.takeIf(String::isNotEmpty) ?: return
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("Terminal selection", text))
        requested = null
    }

    val scrollable = rememberScrollableState { delta ->
        pastePoint = null
        val controller = scroll ?: return@rememberScrollableState 0f
        if (delta > 0 && controller.scrollbackPosition == controller.maxScrollback ||
            delta < 0 && controller.scrollbackPosition == 0) {
            pan = 0f
            return@rememberScrollableState 0f
        }
        pan += delta
        val lines = (pan / characterHeight).toInt()
        if (lines != 0) {
            controller.scrollBy(lines)
            pan -= lines * characterHeight
        }
        delta
    }

    var pendingSize by remember(emulator) { mutableFloatStateOf(textSize) }
    val zoom = rememberTransformableState { scale, _, _ ->
        pendingSize = (pendingSize * scale).coerceIn(6f, 30f)
    }
    LaunchedEffect(zoom.isTransformInProgress) {
        if (!zoom.isTransformInProgress && pendingSize != textSize) {
            requested = null
            pastePoint = null
            textSize = pendingSize
        }
    }

    BoxWithConstraints(modifier.clipToBounds()) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        TerminalWithAccessibility(
            terminalEmulator = emulator,
            modifier = Modifier.fillMaxSize(),
            initialFontSize = textSize.sp,
            backgroundColor = Color.Black,
            foregroundColor = Color(0xFFF4F4F4),
            keyboardEnabled = enabled,
            showSoftKeyboard = false,
            onTerminalTap = onTap,
            modifierManager = modifiers,
            onScrollControllerAvailable = { scroll = it },
        )

        // This sibling owns touch input so the stock renderer does not start
        // a second selection. Its native editor still handles all keyboard input.
        Box(Modifier.fillMaxSize()
            .transformable(zoom, canPan = { false })
            .scrollable(scrollable, Orientation.Vertical)
            .pointerInput(emulator, enabled, characterWidth, characterHeight) {
                detectTapGestures(
                    onTap = {
                        if (requested != null || pastePoint != null) {
                            requested = null
                            pastePoint = null
                        } else if (enabled) currentTap()
                    },
                    onLongPress = { point ->
                        pastePoint = null
                        val chosen = anchorAt(point, allowEdge = false)
                        if (chosen != null) {
                            val cells = chosen.line.cells
                            var left = chosen.column
                            var right = left
                            while (left > 0 && !cells.blank(left - 1)) left--
                            while (right < cells.lastIndex && !cells.blank(right + 1)) right++
                            requested = TerminalSelection(chosen.copy(column = chosen.line.leadingCell(left)),
                                chosen.copy(column = chosen.line.leadingCell(right)))
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        } else if (requested == null && enabled) {
                            val frame = latestSnapshot
                            val row = terminalCellAt(point.y, characterHeight, frame.rows)
                            if (!frame.alternateScreen && latestFirstRow == frame.scrollback.size &&
                                row == frame.cursorRow && point.x >= frame.cursorCol * characterWidth && clipboardAvailable()) {
                                pastePoint = Offset(frame.cursorCol * characterWidth, frame.cursorRow * characterHeight)
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                        }
                    },
                )
            }
            .semantics {
                customActions = buildList {
                    add(CustomAccessibilityAction("Select all terminal text") {
                        requested = snapshot.selectAll()
                        requested != null
                    })
                    if (selection != null) add(CustomAccessibilityAction("Copy terminal selection") { copy(); true })
                }
            })

        if (selection != null) {
            val shade = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
            Canvas(Modifier.fillMaxSize()) {
                for (relative in 0 until snapshot.rows) {
                    val absolute = firstRow + relative
                    val line = snapshot.line(absolute) ?: continue
                    for (column in selection.rowColumns(absolute, line)) {
                        val x = visualColumn(line, column) * characterWidth
                        drawRect(shade, Offset(x, relative * characterHeight), Size(characterWidth, characterHeight))
                    }
                }
            }
            for ((first, anchor) in listOf(true to selection.first, false to selection.second)) {
                val row = anchor.row - firstRow
                if (row !in 0 until snapshot.rows) continue
                val startsRange = anchor == selection.start && (selection.first != selection.second || first)
                val column = visualColumn(anchor.line, anchor.column) +
                    if (startsRange) 0 else anchor.line.cells.width(anchor.column).coerceAtLeast(1)
                val anchorPoint = Offset(column * characterWidth, (row + 1) * characterHeight)
                TerminalHandle(anchorPoint, width, height, if (first) "Selection start" else "Selection end",
                    onDragState = { dragging = it }) { point ->
                    val controller = scroll
                    if (point.y < 0f) controller?.scrollBy(1)
                    else if (point.y >= height - characterHeight / 2) controller?.scrollBy(-1)
                    val moved = anchorAt(Offset(point.x, point.y - characterHeight / 2), allowEdge = true)
                    val current = latestSnapshot.rebase(requested, latestFirstRow)
                    if (current != null && moved != null) {
                        requested = if (first) current.copy(first = moved) else current.copy(second = moved)
                    }
                }
            }
        }

        val inView = selection?.let { it.end.row >= firstRow && it.start.row < firstRow + snapshot.rows } == true
        if (!dragging && (inView || pastePoint != null)) {
            val tip = pastePoint ?: selection?.end?.let { end ->
                Offset(visualColumn(end.line, end.column) * characterWidth,
                    ((end.row - firstRow).coerceIn(0, snapshot.rows - 1)) * characterHeight)
            } ?: Offset.Zero
            val menuHeight = toolbarSize.height.takeIf { it > 0 }?.toFloat() ?: with(density) { 44.dp.toPx() }
            val menuWidth = toolbarSize.width.takeIf { it > 0 }?.toFloat() ?: with(density) { 155.dp.toPx() }
            val gap = with(density) { 12.dp.toPx() }
            val top = selection?.start?.let { (it.row - firstRow).coerceAtLeast(0) * characterHeight } ?: tip.y
            Row(Modifier.absoluteOffset {
                IntOffset((tip.x - menuWidth / 2).coerceIn(0f, (width - menuWidth).coerceAtLeast(0f)).roundToInt(),
                    terminalToolbarTop(top, tip.y + characterHeight, height, menuHeight, gap).roundToInt())
            }.onSizeChanged { toolbarSize = it }.background(Color(0xFF282828), RoundedCornerShape(12.dp))) {
                val textColor = Color.White
                if (pastePoint != null) {
                    TextButton(onClick = { pastePoint = null; onPaste() }) { Text("Paste", color = textColor) }
                } else {
                    TextButton(onClick = ::copy) { Text("Copy", color = textColor) }
                    TextButton(onClick = { requested = snapshot.selectAll() }) { Text("Select all", color = textColor) }
                }
            }
        }
    }
}

@Composable
private fun TerminalHandle(point: Offset, width: Float, height: Float, label: String,
    onDragState: (Boolean) -> Unit, onDrag: (Offset) -> Unit) {
    val density = LocalDensity.current
    val touchWidth = with(density) { 40.dp.toPx() }
    val left = (point.x - touchWidth / 2).coerceIn(0f, (width - touchWidth).coerceAtLeast(0f))
    val top = (point.y - touchWidth / 4).coerceIn(0f, (height - touchWidth).coerceAtLeast(0f))
    val currentPoint by rememberUpdatedState(point)
    val move by rememberUpdatedState(onDrag)
    val changeDragState by rememberUpdatedState(onDragState)
    Box(Modifier.absoluteOffset { IntOffset(left.roundToInt(), top.roundToInt()) }.size(40.dp)
        .semantics { contentDescription = label }
        .pointerInput(Unit) {
            var absolute = Offset.Zero
            detectDragGestures(
                onDragStart = { absolute = currentPoint; changeDragState(true) },
                onDragEnd = { changeDragState(false) },
                onDragCancel = { changeDragState(false) },
            ) { change, displacement ->
                change.consume()
                absolute += displacement
                move(absolute)
            }
        }) {
        Box(Modifier.absoluteOffset {
            IntOffset((point.x - left - 5.dp.toPx()).roundToInt(),
                (point.y - top - 3.dp.toPx()).roundToInt())
        }.size(10.dp).background(Color(0xFFD6D6D6), CircleShape))
    }
}
