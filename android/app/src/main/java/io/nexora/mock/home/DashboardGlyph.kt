package io.nexora.mock.home

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser

/** Local 24-unit line icons; avoids a large icon-pack dependency. Labels live in the parent. */
internal enum class DashGlyph(val outline: String) {
    Host("M3 18 L10 4 L13 10 L11 10 L15 17 L12 15 L9 16 L6 19 Z M16 11 L21 20 L17 18"),
    Terminal("M3 5 H21 V19 H3 Z M6 9 L9 12 L6 15 M12 15 H17"),
    Services("M4 6 H6 M9 6 H21 M4 12 H6 M9 12 H21 M4 18 H6 M9 18 H21"),
    Apps("M12 2 L21 7 V17 L12 22 L3 17 V7 Z M3 7 L12 12 L21 7 M12 12 V22"),
    Files("M3 6 H9 L11 8 H21 V19 H3 Z"),
    Certificates("M5 3 H19 V16 H5 Z M8 7 H16 M8 10 H13 M10 16 L9 22 L12 20 L15 22 L14 16"),
    Logs("M5 3 H19 V21 H5 Z M8 8 H16 M8 12 H16 M8 16 H13"),
    Power("M12 2 V12 M7 5 A8 8 0 1 0 17 5"),
    Storage("M6 5 H18 L22 15 V19 H2 V15 Z M2 15 H22 M16 17 H19"),
    Account("M15.5 8 A3.5 3.5 0 1 1 8.5 8 A3.5 3.5 0 1 1 15.5 8 M5 20 V18 C5 14 19 14 19 18 V20 Z"),
    Search("M17 10.5 A6.5 6.5 0 1 1 4 10.5 A6.5 6.5 0 1 1 17 10.5 M15 15 L20.5 20.5"),
    Close("M6 6 L18 18 M6 18 L18 6"),
    Arrow("M9 5 L16 12 L9 19"),
    Alert("M12 3 L22 20 H2 Z M12 8 V13 M12 16 V16.5"),
    Shield("M12 2 L20 5 V12 Q20 17 12 22 Q4 17 4 12 V5 Z M12 7 V13 M12 16 V16.5"),
}
@Composable internal fun DashIcon(glyph: DashGlyph, color: Color, modifier: Modifier) {
    val path = remember(glyph) { PathParser().parsePathString(glyph.outline).toPath() }
    Canvas(modifier) {
        withTransform({ scale(size.width / 24, size.height / 24, pivot = androidx.compose.ui.geometry.Offset.Zero) }) {
            drawPath(path, color, style = Stroke(1.65f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
