package com.u707t.panelfm.ui.preview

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

/**
 * 播放器专用的矢量符号（24×24 viewBox）。
 *
 * 视觉规则（设计稿 `final_v2`，见 commit 说明）：
 *  - **实心播放类**（播放 / 暂停 / 上一项 / 下一项）落在 y 4.2–19.8 这条 14 单位光学高度上，
 *    和 42dp 按钮内 26dp 的绘制区对齐；三角与竖条之间留 2 个单位以上的呼吸位。
 *  - **线性开关类**（随机 / 顺序 / 单曲循环 / 锁 / 音量）用 1.85–2.0 描边、圆角端点与连接，
 *    与顶栏的细线同一语言；外轮廓控制在 2–22 之间，16dp 下不糊边。
 *  - 所有路径自绘，不依赖 Material Icons 字体或额外图标库。几何只写在 `tools/icons/glyphs.py`，
 *    由它生成下面的条目；别手抄路径——2026-12-15 手写暂停竖条时弧线位移与条宽写岔，
 *    两条竖条叠成一根实心条，肉眼完全看不出来。
 */
internal class MediaGlyph(
    val paths: List<String>,
    val strokes: Boolean = false,
    val fill: Boolean = false,
    val strokeWidth: Float = 1.85f,
    val digits: String? = null,
    /** 数字字号（viewBox 单位）；null = 沿用 [drawMediaGlyph] 的默认 8.6 */
    val digitSize: Float? = null,
) {
    /** 字符串只解析一次：Path 可在 UI 线程重复绘制，不必每帧重新跑 [PathParser]。 */
    val parsed: List<Path> by lazy { paths.map { PathParser().parsePathString(it).toPath() } }
}

internal object MediaIcons {
    val Back = MediaGlyph(listOf("M15 18l-6-6 6-6"), strokes = true, strokeWidth = 2.3f)
    val More = MediaGlyph(listOf("M12 12h.01", "M19 12h.01", "M5 12h.01"), strokes = true, strokeWidth = 3f)
    val Play = MediaGlyph(
        listOf(
            "M11.12 6.3C10.08 5.6 8 6.7 8 7.95L8 16.05C8 17.3 10.08 18.4 11.12 17.7L17.13 13.66C18.14 12.98 18.14 11.02 17.13 10.34L11.12 6.3Z",
        ),
        fill = true,
    )
    val Pause = MediaGlyph(
        listOf(
            "M9.2 5.2H9.2A1.6 1.6 0 0 1 10.8 6.8V17.2A1.6 1.6 0 0 1 9.2 18.8H9.2A1.6 1.6 0 0 1 7.6 17.2V6.8A1.6 1.6 0 0 1 9.2 5.2ZM14.8 5.2H14.8A1.6 1.6 0 0 1 16.4 6.8V17.2A1.6 1.6 0 0 1 14.8 18.8H14.8A1.6 1.6 0 0 1 13.2 17.2V6.8A1.6 1.6 0 0 1 14.8 5.2Z",
        ),
        fill = true,
    )
    val Previous = MediaGlyph(
        listOf(
            "M15.1 7.34C16.03 6.58 18.2 7.61 18.2 8.81L18.2 15.19C18.2 16.39 16.03 17.42 15.1 16.66L11.2 13.47C10.34 12.77 10.34 11.23 11.2 10.53L15.1 7.34ZM6.4 5.4H6.4A1.1 1.1 0 0 1 7.5 6.5V17.5A1.1 1.1 0 0 1 6.4 18.6H6.4A1.1 1.1 0 0 1 5.3 17.5V6.5A1.1 1.1 0 0 1 6.4 5.4Z",
        ),
        fill = true,
    )
    val Next = MediaGlyph(
        listOf(
            "M8.9 7.34C7.97 6.58 5.8 7.61 5.8 8.81L5.8 15.19C5.8 16.39 7.97 17.42 8.9 16.66L12.8 13.47C13.66 12.77 13.66 11.23 12.8 10.53L8.9 7.34ZM17.6 5.4H17.6A1.1 1.1 0 0 1 18.7 6.5V17.5A1.1 1.1 0 0 1 17.6 18.6H17.6A1.1 1.1 0 0 1 16.5 17.5V6.5A1.1 1.1 0 0 1 17.6 5.4Z",
        ),
        fill = true,
    )
    val Shuffle = MediaGlyph(
        listOf(
            "M4 6.6h2.2c2.4 0 3.9 2.0 5.7 5.4C13.5 15.2 15 17.4 17.4 17.4",
            "M4 17.4h2.2c2.4 0 3.9-2.0 5.7-5.4C13.5 8.8 15 6.6 17.4 6.6",
            "M17.4 4.6 19.6 6.6 17.4 8.6",
            "M17.4 15.4 19.6 17.4 17.4 19.4",
        ),
        strokes = true,
        strokeWidth = 2f,
    )
    val PlayOrder = MediaGlyph(
        listOf(
            "M4 6.4h8.4",
            "M4 12h7.2",
            "M4 17.6h8.4",
            "M14.2 12h5.4",
            "M17.4 9.8 19.8 12l-2.4 2.2",
        ),
        strokes = true,
        strokeWidth = 2f,
    )
    val RepeatOne = MediaGlyph(
        listOf(
            "M17.2 3.4 20.4 6.6 17.2 9.8",
            "M3.6 12.6V11a4.4 4.4 0 0 1 4.4-4.4h12",
            "M6.8 20.6 3.6 17.4 6.8 14.2",
            "M20.4 11.4V13a4.4 4.4 0 0 1-4.4 4.4h-12",
        ),
        strokes = true,
        digits = "1",
        digitSize = 7f,
    )
    val Lock = MediaGlyph(
        listOf(
            "M8.6 10.6H15.4A2.4 2.4 0 0 1 17.8 13V17A2.4 2.4 0 0 1 15.4 19.4H8.6A2.4 2.4 0 0 1 6.2 17V13A2.4 2.4 0 0 1 8.6 10.6Z",
            "M8.9 10.6V9.9a3.1 3.1 0 0 1 6.2 0v.7",
            "M12 13.8v2.8",
        ),
        strokes = true,
    )
    val Unlocked = MediaGlyph(
        listOf(
            "M8.6 10.6H15.4A2.4 2.4 0 0 1 17.8 13V17A2.4 2.4 0 0 1 15.4 19.4H8.6A2.4 2.4 0 0 1 6.2 17V13A2.4 2.4 0 0 1 8.6 10.6Z",
            "M9.3 10.6V8.9a3.1 3.1 0 0 1 6.2 0",
            "M12 13.8v2.8",
        ),
        strokes = true,
    )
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
    val Close = MediaGlyph(listOf("M18 6 6 18", "m6 6 12 12"), strokes = true)
}

/** 统一绘制入口：填充与描边是两条独立路径，圆角端点 / 连接。 */
private fun DrawScope.drawMediaGlyph(glyph: MediaGlyph, tint: Color = Color.White) {
    val k = size.minDimension / 24f
    withTransform({ scale(k, k, pivot = Offset.Zero) }) {
        glyph.parsed.forEach { path ->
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
                textSize = glyph.digitSize ?: 8.6f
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
internal fun DrawScope.drawPlayOrderGlyph() = drawMediaGlyph(MediaIcons.PlayOrder)
internal fun DrawScope.drawRepeatOneGlyph() = drawMediaGlyph(MediaIcons.RepeatOne)
internal fun DrawScope.drawLockGlyph(locked: Boolean) = drawMediaGlyph(if (locked) MediaIcons.Lock else MediaIcons.Unlocked)
internal fun DrawScope.drawSpeakerGlyph(muted: Boolean) = drawMediaGlyph(if (muted) MediaIcons.Muted else MediaIcons.Volume)
