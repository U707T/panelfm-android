package com.u707t.panelfm.ui.preview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 播放器专用的矢量符号（24×24 viewBox）。
 *
 * 与 MtIcon 同构，但保留**描边**和**独立填充**：顶部工具栏是细线，中央播放键是实心大三角。
 * 线条路径取自 Lucide（ISC），不依赖 Material Icons 字体，也不需要新增图标库依赖。
 */
internal class MediaGlyph(
    val paths: List<String>,
    val strokes: Boolean = false,
    val fill: Boolean = false,
    val strokeWidth: Float = 1.85f,
    val digits: String? = null,
)

internal object MediaIcons {
    val Back = MediaGlyph(listOf("M15 18l-6-6 6-6"), strokes = true, strokeWidth = 2.3f)
    val More = MediaGlyph(listOf("M12 12h.01", "M19 12h.01", "M5 12h.01"), strokes = true, strokeWidth = 3f)
    val Volume = MediaGlyph(
        listOf(
            "M11 4.7a.7.7 0 0 0-1.2-.5L6.4 7.6a1.4 1.4 0 0 1-1 .4H3a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h2.4a1.4 1.4 0 0 1 1 .4l3.4 3.4a.7.7 0 0 0 1.2-.5z",
            "M16 9a5 5 0 0 1 0 6",
            "M19.4 18.4a9 9 0 0 0 0-12.8",
        ),
        strokes = true,
    )
    val Muted = MediaGlyph(
        listOf(
            "M11 4.7a.7.7 0 0 0-1.2-.5L6.4 7.6a1.4 1.4 0 0 1-1 .4H3a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h2.4a1.4 1.4 0 0 1 1 .4l3.4 3.4a.7.7 0 0 0 1.2-.5z",
            "M22 9l-6 6",
            "M16 9l6 6",
        ),
        strokes = true,
    )
    val Lock = MediaGlyph(listOf("M3 21h18v-11h-18z", "M7 10V7a5 5 0 0 1 10 0v3"), strokes = true)
    val Unlocked = MediaGlyph(listOf("M3 21h18v-11h-18z", "M7 10V7a5 5 0 0 1 9.9-1"), strokes = true)
    val Playlist = MediaGlyph(
        listOf("M12 12H3", "M16 6H3", "M12 18H3", "m16 12 5 3-5 3v-6Z"),
        strokes = true,
    )
    val Shuffle = MediaGlyph(
        listOf(
            "m18 14 4 4-4 4", "m18 2 4 4-4 4",
            "M2 18h1.97a4 4 0 0 0 3.3-1.7l5.45-8.6a4 4 0 0 1 3.3-1.7H22",
            "M2 6h1.97a4 4 0 0 1 3.6 2.2",
            "M22 18h-6.04a4 4 0 0 1-3.3-1.8l-.36-.45",
        ),
        strokes = true,
    )
    val RepeatOne = MediaGlyph(
        listOf("m17 2 4 4-4 4", "M3 11v-1a4 4 0 0 1 4-4h14", "m7 22-4-4 4-4", "M21 13v1a4 4 0 0 1-4 4H3"),
        strokes = true,
    )
    /** 上一项 / 下一项：三角形 + 竖条，实心描边。 */
    val Previous = MediaGlyph(
        listOf(
            "M18.2 19.2V4.8L7.2 12Z",
            "M5.4 5.2V18.8",
        ),
        fill = true,
    )
    val Next = MediaGlyph(
        listOf(
            "M5.8 19.2V4.8L16.8 12Z",
            "M18.6 5.2V18.8",
        ),
        fill = true,
    )
    /** 播放键：大圆润实心三角。 */
    val Play = MediaGlyph(
        listOf("M8 5.5C8 4.1 9.5 3.3 10.7 4.1L20.3 11.3C21.4 12.1 21.4 13.6 20.3 14.4L10.7 21.6C9.5 22.4 8 21.6 8 20.2Z"),
        fill = true,
    )
    /** 暂停键：两根圆角竖条。 */
    val Pause = MediaGlyph(
        listOf("M6.2 5.2h3.8v13.6H6.2z", "M14 5.2h3.8v13.6H14z"),
        fill = true,
    )
    val Replay10 = MediaGlyph(
        listOf("M9.2 3.2A7.2 7.2 0 0 0 3 10.2", "M3 3.6v6.6h6.6"),
        strokes = true,
    )
    val Forward15 = MediaGlyph(
        listOf("M14.8 3.2A7.2 7.2 0 0 1 21 10.2", "M21 3.6v6.6h-6.6"),
        strokes = true,
    )
    val Close = MediaGlyph(listOf("M18 6 6 18", "m6 6 12 12"), strokes = true)
}

/** v2.9.1 播放界面仍使用旧的 DrawScope 绘制入口；这里把这些入口转接到统一的新矢量图标。 */
private fun DrawScope.drawMediaGlyph(glyph: MediaGlyph, tint: Color = Color.White) {
    val parsed = glyph.paths.map { PathParser().parsePathString(it).toPath() }
    val k = size.minDimension / 24f
    withTransform({ scale(k, k, pivot = Offset.Zero) }) {
        parsed.forEach { path ->
            if (glyph.fill) drawPath(path, tint)
            if (glyph.strokes) {
                drawPath(
                    path,
                    tint,
                    style = Stroke(glyph.strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
        glyph.digits?.let { digits ->
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = tint.toArgb()
                textSize = 8.6f
                textAlign = android.graphics.Paint.Align.CENTER
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                isFakeBoldText = true
            }
            drawContext.canvas.nativeCanvas.drawText(
                digits,
                12f,
                12f - (paint.descent() + paint.ascent()) / 2f,
                paint,
            )
        }
    }
}

private fun Color.toArgb(): Int = android.graphics.Color.argb(
    (alpha * 255f + 0.5f).toInt(),
    (red * 255f + 0.5f).toInt(),
    (green * 255f + 0.5f).toInt(),
    (blue * 255f + 0.5f).toInt(),
)

internal fun DrawScope.drawPlayGlyph() = drawMediaGlyph(MediaIcons.Play)
internal fun DrawScope.drawPauseGlyph() = drawMediaGlyph(MediaIcons.Pause)
internal fun DrawScope.drawSkipGlyph(next: Boolean) = drawMediaGlyph(if (next) MediaIcons.Next else MediaIcons.Previous)
internal fun DrawScope.drawShuffleGlyph() = drawMediaGlyph(MediaIcons.Shuffle)
internal fun DrawScope.drawPlaylistGlyph() = drawMediaGlyph(MediaIcons.Playlist)
internal fun DrawScope.drawLockGlyph(locked: Boolean) = drawMediaGlyph(if (locked) MediaIcons.Lock else MediaIcons.Unlocked)
internal fun DrawScope.drawSpeakerGlyph(muted: Boolean) = drawMediaGlyph(if (muted) MediaIcons.Muted else MediaIcons.Volume)
internal fun DrawScope.drawReplayGlyph(forward: Boolean) = drawMediaGlyph(
    MediaGlyph(
        paths = (if (forward) MediaIcons.Forward15 else MediaIcons.Replay10).paths,
        strokes = true,
        digits = if (forward) "15" else "10",
    ),
)

/**
 * 绘制 [MediaGlyph]。填充与描边是两条独立绘制路径：播放三角不会因为描边设置被吃成空心，
 * 顶部音量也不会因为填充规则糊成一团。
 */
@Composable
internal fun MediaGlyphIcon(
    glyph: MediaGlyph,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    tint: Color = Color.Unspecified,
) {
    val color = if (tint == Color.Unspecified) LocalContentColor.current else tint
    val parsed: List<Path> = remember(glyph) {
        glyph.paths.map { PathParser().parsePathString(it).toPath() }
    }
    Canvas(modifier.size(size)) {
        val k = this.size.minDimension / 24f
        withTransform({ scale(k, k, pivot = Offset.Zero) }) {
            parsed.forEach { path ->
                if (glyph.fill) drawPath(path, color)
                if (glyph.strokes) {
                    drawPath(
                        path,
                        color,
                        style = Stroke(
                            width = glyph.strokeWidth,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        ),
                    )
                }
            }
        }
    }
}
