@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package io.nexora.mock.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.connectbot.terminal.ScrollController
import org.connectbot.terminal.TerminalEmulatorImpl
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalSnapshot
import org.connectbot.terminal.TerminalTextPaint
import kotlin.math.ceil
import kotlin.math.roundToInt

private data class TerminalCell(val row: Int, val column: Int) : Comparable<TerminalCell> {
    override fun compareTo(other: TerminalCell): Int = compareValuesBy(this, other, TerminalCell::row, TerminalCell::column)
}

internal data class TerminalAnchor(val row: Int, val column: Int, val line: TerminalLine)
internal data class TerminalRange(val start: TerminalAnchor, val end: TerminalAnchor)

/** Uses the same cells, shaping and scroll position as ConnectBot 0.2.0's ANSI canvas. */
@Composable
internal fun SelectableTerminal(
    buffer: TerminalBuffer,
    enabled: Boolean,
    onPaste: () -> Unit,
    terminal: @Composable (Modifier, (ScrollController) -> Unit) -> Unit,
) {
    val emulator = buffer.emulator as? TerminalEmulatorImpl ?: return
    val snapshot by emulator.snapshot.collectAsState()
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    val fontPixels = with(density) { 12.sp.toPx() }
    val paint = remember(fontPixels) { TerminalTextPaint(Typeface.MONOSPACE, fontPixels) }
    val cellWidth = paint.measureText("M")
    val cellHeight = ceil(paint.fontMetrics.descent - paint.fontMetrics.ascent)
    var scroll by remember(buffer) { mutableStateOf<ScrollController?>(null) }
    val selection = buffer.clipboardSelection
    var dragging by remember(buffer) { mutableStateOf(false) }
    val rows = remember(snapshot) { snapshot.scrollback + snapshot.lines }
    val topRow = (snapshot.scrollback.size - (scroll?.scrollbackPosition ?: 0)).coerceAtLeast(0)
    val frame by rememberUpdatedState(Triple(snapshot, rows, topRow))

    fun anchor(position: Offset): TerminalAnchor? {
        val (current, lines, top) = frame
        val bottom = (top + current.rows - 1).coerceAtMost(lines.lastIndex)
        if (bottom < top || cellWidth <= 0f || cellHeight <= 0f) return null
        val row = (top + (position.y / cellHeight).toInt()).coerceIn(top, bottom)
        val line = lines.getOrNull(row)?.takeIf { it.cells.size > 0 } ?: return null
        val visual = (position.x / cellWidth).toInt().coerceIn(0, line.cells.lastIndex)
        val logical = paint.layout(line.cells, cellWidth)?.logicalColumn(visual) ?: visual
        val column = if (logical > 0 && line.cells.width(logical) == 0) logical - 1 else logical
        return TerminalAnchor(row, column, line)
    }

    // A snapshot keeps unchanged line objects. If a row scrolls into history, the original
    // cell content is also checked at nearby indices before clearing an obsolete highlight.
    fun resolve(mark: TerminalAnchor): TerminalCell? {
        val same = rows.indexOfFirst { it === mark.line }
        if (same >= 0) return TerminalCell(same, mark.column.coerceAtMost(rows[same].cells.lastIndex))
        val nearby = ((mark.row - 1).coerceAtLeast(0)..(mark.row + 1).coerceAtMost(rows.lastIndex))
            .filter { rows[it].text == mark.line.text && rows[it].softWrapped == mark.line.softWrapped }
        return nearby.singleOrNull()?.let { TerminalCell(it, mark.column) }
    }

    val edgeA = selection?.let { resolve(it.start) }
    val edgeB = selection?.let { resolve(it.end) }
    val start = if (edgeA != null && edgeB != null) minOf(edgeA, edgeB) else null
    val end = if (edgeA != null && edgeB != null) maxOf(edgeA, edgeB) else null

    LaunchedEffect(buffer, selection != null) {
        if (selection != null) snapshotFlow { buffer.selection?.isSelectionActive == true }.collect { nativeActive ->
            if (nativeActive) buffer.selection?.clearSelection()
        }
    }
    LaunchedEffect(enabled, selection, start, end) {
        if (!enabled || (selection != null && (start == null || end == null))) buffer.clipboardSelection = null
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val boundsWidth = constraints.maxWidth.toFloat()
        val boundsHeight = constraints.maxHeight.toFloat()
        val gestures = Modifier.pointerInput(buffer, enabled, cellWidth, cellHeight) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val released = withTimeoutOrNull((viewConfiguration.longPressTimeoutMillis - 20L).coerceAtLeast(1L)) {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null || event.changes.count { it.pressed } > 1 ||
                            (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                        if (!change.pressed) {
                            if (buffer.clipboardSelection != null) {
                                buffer.clipboardSelection = null
                                change.consume()
                            }
                            break
                        }
                    }
                    true
                }
                if (released == null) {
                    val hit = anchor(down.position) ?: return@awaitEachGesture
                    fun wordAt(col: Int) = hit.line.cells.charAt(col).let { it.isLetterOrDigit() || it == '_' }
                    var first = hit.column
                    var last = hit.column
                    if (wordAt(hit.column)) {
                        while (first > 0 && wordAt(first - 1)) first--
                        while (last < hit.line.cells.lastIndex && wordAt(last + 1)) last++
                    }
                    buffer.selection?.clearSelection()
                    buffer.clipboardSelection = TerminalRange(hit.copy(column = first), hit.copy(column = last))
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                }
            }
        }
        terminal(Modifier.fillMaxSize().then(gestures)) { scroll = it }

        if (start != null && end != null) {
            Canvas(Modifier.fillMaxSize()) {
                for (index in maxOf(start.row, topRow)..minOf(end.row, topRow + snapshot.rows - 1)) {
                    val line = rows[index]
                    val from = if (index == start.row) start.column else 0
                    val to = if (index == end.row) end.column else line.cells.lastIndex
                    val shape = paint.layout(line.cells, cellWidth)
                    for (column in from..to.coerceAtMost(line.cells.lastIndex)) {
                        val width = line.cells.width(column)
                        if (width > 0) {
                            val visual = shape?.visualColumn(column) ?: column
                            drawRect(Color(0x7796BCEE), Offset(visual * cellWidth, (index - topRow) * cellHeight),
                                Size(width * cellWidth, cellHeight))
                        }
                    }
                }
            }

            fun position(cell: TerminalCell, trailing: Boolean): Offset {
                val line = rows[cell.row]
                val visual = paint.layout(line.cells, cellWidth)?.visualColumn(cell.column) ?: cell.column
                val width = if (trailing) line.cells.width(cell.column).coerceAtLeast(1) else 0
                return Offset((visual + width) * cellWidth, (cell.row - topRow + 1) * cellHeight)
            }

            val range = selection
            if (range != null) {
                listOf(true to edgeA, false to edgeB).forEach { (first, cell) ->
                    if (cell != null && cell.row in topRow until topRow + snapshot.rows) {
                        val point = position(cell, trailing = if (first) cell == end && start != end else cell == end)
                        val handleRadius = with(density) { 13.dp.toPx() }
                        Box(
                            Modifier.offset { IntOffset((point.x - handleRadius).roundToInt(), point.y.roundToInt()) }
                                .size(26.dp).semantics { contentDescription = if (first) "Selection start" else "Selection end" }
                                .pointerInput(buffer, first, cellWidth, cellHeight) {
                                    var pointer = Offset.Zero
                                    detectDragGestures(
                                        onDragStart = { local ->
                                            pointer = Offset(point.x - handleRadius + local.x, point.y + local.y - cellHeight)
                                            dragging = true
                                        },
                                        onDragCancel = { dragging = false },
                                        onDragEnd = { dragging = false },
                                    ) { change, amount ->
                                        change.consume()
                                        pointer += amount
                                        if (pointer.y < cellHeight / 2) scroll?.scrollBy(1)
                                        if (pointer.y >= boundsHeight - cellHeight / 2) scroll?.scrollBy(-1)
                                        anchor(pointer)?.let { moved ->
                                            buffer.clipboardSelection = buffer.clipboardSelection?.let { if (first) it.copy(start = moved) else it.copy(end = moved) }
                                        }
                                    }
                                }.padding(6.dp).background(Color(0xFFB9D4FA), CircleShape),
                        )
                    }
                }
            }

            if (!dragging && start.row < topRow + snapshot.rows && end.row >= topRow) {
                val menuWidth = with(density) { 224.dp.toPx() }
                val menuHeight = with(density) { 48.dp.toPx() }
                val handleSpace = with(density) { 24.dp.toPx() }
                val shownRows = topRow until (topRow + snapshot.rows)
                val point = when {
                    end.row in shownRows -> position(end, true)
                    start.row in shownRows -> position(start, false)
                    else -> Offset(0f, cellHeight)
                }
                val x = (point.x - menuWidth / 2).coerceIn(0f, (boundsWidth - menuWidth).coerceAtLeast(0f))
                val y = if (point.y + handleSpace + menuHeight <= boundsHeight) point.y + handleSpace
                    else (point.y - cellHeight - menuHeight).coerceAtLeast(0f)
                Surface(
                    Modifier.offset { IntOffset(x.roundToInt(), y.roundToInt()) }.widthIn(max = 224.dp),
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 6.dp,
                ) {
                    Row {
                        TextButton(onClick = {
                            val selected = buildString {
                                for (row in start.row..end.row) {
                                    val line = rows[row]
                                    val from = if (row == start.row) start.column else 0
                                    val last = if (row == end.row) end.column else line.cells.lastIndex
                                    if (line.cells.size > 0) {
                                        val begin = from.coerceIn(0, line.cells.size)
                                        val finish = (last + line.cells.width(last.coerceIn(0, line.cells.lastIndex))
                                            .coerceAtLeast(1)).coerceIn(begin, line.cells.size)
                                        val text = line.cells.text(begin, finish)
                                        append(if (line.softWrapped && row < end.row) text else text.trimEnd())
                                    }
                                    if (row < end.row && !line.softWrapped) append('\n')
                                }
                            }
                            if (selected.isNotEmpty()) clipboard.setPrimaryClip(ClipData.newPlainText("Terminal output", selected))
                            buffer.clipboardSelection = null
                        }) { Text("Copy") }
                        TextButton(onClick = { buffer.clipboardSelection = null; onPaste() }) { Text("Paste") }
                        TextButton(onClick = {
                            buffer.clipboardSelection = TerminalRange(
                                TerminalAnchor(0, 0, rows.first()),
                                TerminalAnchor(rows.lastIndex, rows.last().cells.lastIndex, rows.last()),
                            )
                        }) { Text("Select all") }
                    }
                }
            }
        }
    }
}
