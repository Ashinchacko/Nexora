package io.nexora.mock.files.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.LocalNexoraMotionEnabled
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.shadedSurface
import io.nexora.mock.files.data.FileKind
import io.nexora.mock.files.data.VirtualFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class Mark(val path: String) {
    Folder("M3 6 H9 L11 8 H21 V19 H3 Z"), File("M5 3 H14 L19 8 V21 H5 Z M14 3 V9 H19 M8 13 H16 M8 16 H14"),
    Config("M7 6 L2 12 L7 18 M17 6 L22 12 L17 18 M14 4 L10 20"), Script("M3 5 H21 V19 H3 Z M6 9 L9 12 L6 15 M12 15 H17"),
    Log("M5 3 H19 V21 H5 Z M8 7 H16 M8 11 H16 M8 15 H13"), Image("M3 4 H21 V20 H3 Z M4 18 L10 12 L13 15 L16 10 L21 16 M7 8 H8"),
    Archive("M3 4 H21 V9 H3 Z M5 9 V20 H19 V9 M9 13 H15"), Media("M6 4 L20 12 L6 20 Z"), Binary("M4 4 H20 V20 H4 Z M7 8 V16 H10 V8 Z M14 10 L16 8 V16"),
    Back("M20 12 H4 M11 5 L4 12 L11 19"), Home("M2 11 L12 3 L22 11 M5 10 V21 H19 V10 M10 21 V14 H14 V21"),
    Star("M12 2 L15 8.5 L22 9.5 L17 14.5 L18.2 22 L12 18.5 L5.8 22 L7 14.5 L2 9.5 L9 8.5 Z"),
    More("M12 4 V5 M12 11.5 V12.5 M12 19 V20"), Plus("M12 4 V20 M4 12 H20"),
    Search("M17 17 L22 22 M18 10.5 A7.5 7.5 0 1 1 3 10.5 A7.5 7.5 0 1 1 18 10.5"),
    Eye("M2 12 Q12 0 22 12 Q12 24 2 12 Z M15 12 A3 3 0 1 1 9 12 A3 3 0 1 1 15 12"),
    EyeOff("M2 12 Q5 8 8 7 M11 6 Q17 6 22 12 Q20 15 17 17 M14 18 Q8 20 2 12 M3 3 L21 21"),
    Transfer("M7 20 V4 M2 9 L7 4 L12 9 M17 4 V20 M12 15 L17 20 L22 15"),
    Next("M9 5 L16 12 L9 19"), Up("M12 20 V4 M5 11 L12 4 L19 11"), Grid("M3 3 H10 V10 H3 Z M14 3 H21 V10 H14 Z M3 14 H10 V21 H3 Z M14 14 H21 V21 H14 Z"),
    ListView("M3 5 H6 M10 5 H21 M3 12 H6 M10 12 H21 M3 19 H6 M10 19 H21"), Check("M3 12 L9 18 L21 5"), Close("M5 5 L19 19 M19 5 L5 19"),
    Drive("M6 5 H18 L22 15 V19 H2 V15 Z M2 15 H22 M16 17 H19"), Clock("M21 12 A9 9 0 1 1 3 12 A9 9 0 1 1 21 12 M12 6 V12 L16 15"),
    Audio("M9 18 V5 L20 3 V16 M9 18 A3 3 0 1 1 3 18 A3 3 0 1 1 9 18 M20 16 A3 3 0 1 1 14 16 A3 3 0 1 1 20 16"),
    Link("M10 7 L13 4 A5 5 0 0 1 20 11 L17 14 M14 17 L11 20 A5 5 0 0 1 4 13 L7 10 M9 15 L15 9")
}

@Composable internal fun Glyph(mark: Mark, modifier: Modifier = Modifier.size(22.dp), color: Color = LocalContentColor.current, filled: Boolean = false) {
    val path = remember(mark) { PathParser().parsePathString(mark.path).toPath() }
    Canvas(modifier) { withTransform({ scale(size.width / 24f, size.height / 24f, Offset.Zero) }) {
        if (filled) drawPath(path, color.copy(alpha = .23f))
        drawPath(path, color, style = Stroke(if (mark == Mark.More) 3f else 1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    } }
}
@Composable
internal fun Tool(
    mark: Mark, label: String, onClick: () -> Unit, filled: Boolean = false, enabled: Boolean = true
) = MotionIconButton(
    onClick = onClick, modifier = Modifier.semantics { contentDescription = label }, enabled = enabled
) { Glyph(mark, filled = filled) }
internal val FileKind.mark: Mark get() = when (this) {
    FileKind.Folder -> Mark.Folder; FileKind.Text -> Mark.File; FileKind.Config -> Mark.Config; FileKind.Script -> Mark.Script; FileKind.Log -> Mark.Log; FileKind.Image -> Mark.Image; FileKind.Archive -> Mark.Archive; FileKind.Media -> Mark.Media; FileKind.Binary -> Mark.Binary
}
@Composable internal fun TypeIcon(file: VirtualFile, selected: Boolean = false) = FileIconBadge(file.kind.mark, selected)

@Composable internal fun FileIconBadge(mark: Mark, selected: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    val targetAlpha = if (selected) 1f else 0f
    val motion = LocalNexoraMotionEnabled.current
    val highlight = animateFloatAsState(targetAlpha, NexoraMotion.spec(NexoraMotion.Fast), label = "File selection")
    Box(Modifier.size(38.dp).shadedSurface(shape, elevated = true), contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().graphicsLayer { alpha = if (motion) highlight.value else targetAlpha }
            .background(scheme.primary, shape))
        MotionDestination(selected, direction = 0, duration = NexoraMotion.Fast) {
            Glyph(if (selected) Mark.Check else mark, Modifier.size(21.dp), if (selected) scheme.onPrimary else scheme.onSurface)
        }
    }
}
@Composable internal fun Kicker(text: String) = Text(text.uppercase(Locale.ROOT), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
internal fun dateLabel(value: Long): String = Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MMM d, yyyy · HH:mm", Locale.getDefault()))

/** Original procedural sample art. Never decodes bytes or opens the path on the device. */
@Composable internal fun SampleImage(file: VirtualFile) {
    val landscape = file.metadata["format"] == "JPEG" || file.name.contains("mountain", true)
    val dashboard = file.metadata["dimensions"] == "1920 × 1080" && file.metadata["format"] == "PNG"
    val title = if (landscape) "Alpine dusk" else if (dashboard) "Observatory" else "Color study"
    Box(Modifier.fillMaxWidth().aspectRatio(16f/9f).clip(RoundedCornerShape(16.dp)).semantics { contentDescription = "$title, illustrated sample image" }) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width; val h = size.height
            drawRect(Brush.verticalGradient(listOf(Color(0xff29294e), Color(0xffb183bb), Color(0xffedaa8c))))
            if (dashboard) {
                drawRect(Color(0xff202032)); drawRoundRect(Color(0xff37344e), Offset(w*.06f,h*.12f), androidx.compose.ui.geometry.Size(w*.88f,h*.76f), androidx.compose.ui.geometry.CornerRadius(12f))
                repeat(4) { i -> drawLine(Color(0xff51495e), Offset(w*.12f,h*(.32f+i*.13f)),Offset(w*.89f,h*(.32f+i*.13f)),2f) }
                val heights = listOf(.68f,.62f,.64f,.41f,.5f,.35f,.49f,.36f,.39f,.25f,.31f)
                heights.zipWithNext().forEachIndexed { i, (a,b) -> drawLine(Color(0xffcba6f7),Offset(w*(.12f+i*.076f),h*a),Offset(w*(.12f+(i+1)*.076f),h*b),4f,StrokeCap.Round) }
            } else if (landscape) {
                drawCircle(Color(0xffffd4b6),h*.11f,Offset(w*.75f,h*.32f))
                fun ridge(color: Color, vararg points: Pair<Float, Float>) { val p = Path().apply { moveTo(0f,h); points.forEach { (x,y) -> lineTo(w*x,h*y) }; lineTo(w,h); close() }; drawPath(p,color) }
                ridge(Color(0xff82799f),0f to .64f,.16f to .45f,.30f to .61f,.47f to .34f,.68f to .59f,.81f to .44f,1f to .6f)
                ridge(Color(0xff554d75),0f to .8f,.21f to .64f,.38f to .74f,.57f to .46f,.81f to .72f,1f to .58f)
                ridge(Color(0xff34344c),0f to .86f,.18f to .75f,.46f to .88f,.70f to .73f,.84f to .79f,1f to .69f)
            } else repeat(7) { i -> drawCircle(Color(0x66f7c8dc), h*(.08f+i*.028f), Offset(w*i/6f,h*(if(i%2==0) .32f else .67f))) }
        }
        Text(title, Modifier.align(Alignment.BottomStart).padding(14.dp).background(Color(0xaa222236), RoundedCornerShape(20.dp)).padding(horizontal=10.dp, vertical=4.dp), style=MaterialTheme.typography.labelMedium, color=Color.White)
    }
}
