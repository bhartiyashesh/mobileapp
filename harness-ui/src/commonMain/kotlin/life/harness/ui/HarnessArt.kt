package life.harness.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class Mark {
    Today, Doing, Library, Watch, Back, Next, Arrow, Open, Plus, Ask, Audio, Slides, Text, Check,
}

// Each icon is decorative. Its enclosing control provides the accessible label.
@Composable
internal fun Glyph(mark: Mark, ink: Color = Ink) {
    Canvas(Modifier.size(22.dp)) {
        scale(size.width / 24, pivot = Offset.Zero) {
            val stroke = Stroke(width = 1.65f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun path(vararg points: Int) {
                val path = Path()
                path.moveTo(points[0].toFloat(), points[1].toFloat())
                for (i in 2 until points.size step 2) {
                    path.lineTo(points[i].toFloat(), points[i + 1].toFloat())
                }
                drawPath(path, ink, style = stroke)
            }
            fun frame(x: Float, y: Float, w: Float, h: Float) {
                drawRoundRect(ink, Offset(x, y), Size(w, h), CornerRadius(2f), style = stroke)
            }
            when (mark) {
                Mark.Today -> path(3, 21, 3, 10, 12, 3, 21, 10, 21, 21, 15, 21, 15, 14, 9, 14, 9, 21, 3, 21)
                Mark.Doing -> {
                    drawArc(ink, -153f, 322f, false, Offset(3f, 3f), Size(18f, 18f), style = stroke)
                    path(3, 4, 3, 9, 8, 9)
                    path(12, 7, 12, 12, 15, 14)
                }
                Mark.Library -> {
                    for (x in 4..12 step 4) path(x, 4, x, 20)
                    path(16, 4, 21, 20)
                }
                Mark.Watch -> {
                    frame(5f, 6f, 14f, 12f)
                    path(8, 6, 9, 2, 15, 2, 16, 6)
                    path(8, 18, 9, 22, 15, 22, 16, 18)
                    path(20, 10, 20, 12)
                }
                Mark.Back -> path(15, 5, 8, 12, 15, 19)
                Mark.Next -> path(9, 6, 15, 12, 9, 18)
                Mark.Arrow -> {
                    path(3, 12, 21, 12)
                    path(14, 5, 21, 12, 14, 19)
                }
                Mark.Open -> {
                    path(5, 19, 19, 5)
                    path(6, 5, 19, 5, 19, 18)
                }
                Mark.Plus -> {
                    path(4, 12, 20, 12)
                    path(12, 4, 12, 20)
                }
                Mark.Ask -> path(12, 2, 15, 9, 22, 12, 15, 15, 12, 22, 9, 15, 2, 12, 9, 9, 12, 2)
                Mark.Audio -> {
                    intArrayOf(2, 6, 10, 5, 3).forEachIndexed { i, h ->
                        path(i * 4 + 4, 12 - h, i * 4 + 4, 12 + h)
                    }
                }
                Mark.Slides -> {
                    frame(3f, 4f, 18f, 13f)
                    path(7, 13, 10, 10, 13, 12, 17, 8)
                    path(9, 21, 12, 17, 15, 21)
                }
                Mark.Text -> {
                    path(5, 3, 14, 3, 19, 8, 19, 21, 5, 21, 5, 3)
                    path(14, 3, 14, 8, 19, 8)
                    for (y in 12..16 step 4) path(9, y, 15, y)
                }
                Mark.Check -> path(3, 12, 9, 18, 21, 5)
            }
        }
    }
}

// The sample meeting's Chicago riverfront, drawn on the prototype's 180 × 60 pixel grid.
// Static, deterministic, and entirely local. No image files or animation clock.
@Composable
internal fun Skyline() {
    Canvas(Modifier.fillMaxWidth().aspectRatio(3f).clipToBounds()) {
        val navy = Color(0xFF151E60)
        val water = Color(0xFF3944CF)
        val violet = Color(0xFF858BE9)
        val sun = Color(0xFFFFF29B)
        val unit = size.width / 180
        fun rect(x: Int, y: Int, w: Int, h: Int, color: Color) {
            val left = (x * unit).roundToInt()
            val top = (y * unit).roundToInt()
            drawRect(
                color, Offset(left.toFloat(), top.toFloat()),
                Size(((x + w) * unit).roundToInt() - left.toFloat(), ((y + h) * unit).roundToInt() - top.toFloat()),
            )
        }
        var seed = 724L
        fun random(n: Int): Int {
            seed = (seed * 48271L) % 2147483647L
            return (seed * n / 2147483647L).toInt()
        }
        for (y in -13..13) {
            val w = sqrt(169.0 - y * y).roundToInt()
            rect(130 - w, 19 + y, w * 2 + 1, 1, sun)
        }
        for ((x, y) in listOf(14 to 10, 53 to 18, 149 to 11, 90 to 6)) {
            rect(x, y, 12, 1, Color.White)
            rect(x + 4, y - 1, 6, 1, Color.White)
            rect(x + 5, y - 2, 3, 1, Color.White)
        }
        for (near in listOf(false, true)) {
            var x = -3
            val wall = if (near) navy else violet
            while (x < 180) {
                val w = 4 + random(11)
                val h = if (near) 4 + random(10) else 6 + random(19)
                val y = 39 - h
                rect(x, y, w, h, wall)
                rect(x + 1, y - 2, 3, 3, wall)
                rect(x + w - 3, y, 3, h, if (near) water else Color(0xFFB0B6FF))
                for (a in x + 1 until x + w - 3 step 3) {
                    for (b in y + 2 until 38 step 3) {
                        if (random(2) == 1) rect(a, b, 1, 1, if (near) violet else Lilac)
                    }
                }
                x += w + 1
            }
        }
        val towers = listOf(
            Triple(19, 17, 18), Triple(21, 10, 13), Triple(23, 6, 8), Triple(69, 18, 7),
            Triple(77, 12, 10), Triple(98, 20, 8), Triple(150, 19, 9), Triple(153, 15, 4), Triple(169, 8, 13),
        )
        for ((x, y, w) in towers) {
            rect(x, y, w, 39 - y, navy)
            for (i in x + 1 until x + w - 3 step 2) rect(i, y + 2, 1, 37 - y, water)
            rect(x + w - 3, y, 3, 39 - y, water)
        }
        for (x in listOf(24, 29, 171, 178)) rect(x, 1, 1, 9, navy)
        rect(0, 38, 180, 22, water)
        repeat(85) { rect(random(180), 39 + random(21), random(10) + 1, 1, if (random(100) > 45) violet else navy) }
        repeat(10) { rect(118 + random(17), 39 + it * 2, 3 + random(8), 1, sun) }
        for (x in 0..98) {
            val h = (10 * sin(x * PI / 99)).roundToInt()
            rect(x, 42 - h, 1, 2, navy)
            if (x % 8 == 0) rect(x, 43 - h, 1, h, navy)
        }
        rect(0, 43, 103, 3, navy)
        rect(0, 46, 104, 1, violet)
        for (x in listOf(17, 84)) rect(x, 45, 6, 11, navy)
        for (x in 3..70 step 18) {
            rect(x, 37, 17, 6, Color(0xFFFDF9EB))
            rect(x, 41, 17, 1, Color(0xFFFD6939))
            repeat(4) { rect(x + 2 + it * 4, 38, 2, 2, navy) }
        }
        rect(134, 50, 22, 2, Color.White)
        rect(135, 52, 19, 1, Color.White)
        rect(138, 47, 13, 3, Lilac)
        rect(139, 48, 11, 1, navy)
        rect(142, 45, 5, 2, navy)
        rect(128, 54, 30, 1, violet)
        for ((x, y) in listOf(45 to 8, 52 to 5, 107 to 11)) {
            rect(x, y, 2, 1, navy)
            rect(x + 2, y + 1, 2, 1, navy)
            rect(x + 4, y, 2, 1, navy)
        }
    }
}
