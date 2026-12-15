package com.u707t.panelfm.ui.preview

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser

/**
 * 播放器专用的矢量符号（24×24 viewBox）。
 *
 * 视觉规则见 docs/PLAYER-ICONS-2026-12-15.md：
 *  - 播放和暂停在白色圆底上用深色填充，上下项镜像生成。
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
) {
    /** 字符串只解析一次：Path 可在 UI 线程重复绘制，不必每帧重新跑 [PathParser]。 */
    val parsed: List<Path> by lazy { paths.map { PathParser().parsePathString(it).toPath() } }
}

internal object MediaIcons {
    val Back = MediaGlyph(listOf("M15 18l-6-6 6-6"), strokes = true, strokeWidth = 2.3f)
    val More = MediaGlyph(listOf("M12 12h.01", "M19 12h.01", "M5 12h.01"), strokes = true, strokeWidth = 3f)
    val Play = MediaGlyph(
        listOf(
            "M9.78 4.89C8.83 4.28 7 5.28 7 6.4L7 17.6C7 18.72 8.83 19.72 9.78 19.11L18.45 13.51C19.38 12.92 19.38 11.08 18.45 10.49L9.78 4.89Z",
        ),
        fill = true,
    )
    val Pause = MediaGlyph(
        listOf(
            "M9.1 4.8H9.1A1.6 1.6 0 0 1 10.7 6.4V17.6A1.6 1.6 0 0 1 9.1 19.2H9.1A1.6 1.6 0 0 1 7.5 17.6V6.4A1.6 1.6 0 0 1 9.1 4.8ZM14.9 4.8H14.9A1.6 1.6 0 0 1 16.5 6.4V17.6A1.6 1.6 0 0 1 14.9 19.2H14.9A1.6 1.6 0 0 1 13.3 17.6V6.4A1.6 1.6 0 0 1 14.9 4.8Z",
        ),
        fill = true,
    )
    val Previous = MediaGlyph(
        listOf(
            "M16.65 6.38C17.41 5.88 18.9 6.68 18.9 7.59L18.9 16.41C18.9 17.32 17.41 18.12 16.65 17.62L9.94 13.21C9.21 12.73 9.21 11.27 9.94 10.79L16.65 6.38ZM5.9 5.85H5.9A1.1 1.1 0 0 1 7 6.95V17.05A1.1 1.1 0 0 1 5.9 18.15H5.9A1.1 1.1 0 0 1 4.8 17.05V6.95A1.1 1.1 0 0 1 5.9 5.85Z",
        ),
        fill = true,
    )
    val Next = MediaGlyph(
        listOf(
            "M7.35 6.38C6.59 5.88 5.1 6.68 5.1 7.59L5.1 16.41C5.1 17.32 6.59 18.12 7.35 17.62L14.06 13.21C14.79 12.73 14.79 11.27 14.06 10.79L7.35 6.38ZM18.1 5.85H18.1A1.1 1.1 0 0 1 19.2 6.95V17.05A1.1 1.1 0 0 1 18.1 18.15H18.1A1.1 1.1 0 0 1 17 17.05V6.95A1.1 1.1 0 0 1 18.1 5.85Z",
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
            "M4 7.5H20M17.3 5 20 7.5 17.3 10",
            "M4 16.5H20M17.3 14 20 16.5 17.3 19",
        ),
        strokes = true,
    )
    val RepeatAll = MediaGlyph(
        listOf(
            "M17.2 3.4 20.4 6.6 17.2 9.8",
            "M3.6 12.6V11a4.4 4.4 0 0 1 4.4-4.4h12",
            "M6.8 20.6 3.6 17.4 6.8 14.2",
            "M20.4 11.4V13a4.4 4.4 0 0 1-4.4 4.4h-12",
        ),
        strokes = true,
    )
    val RepeatOne = MediaGlyph(
        listOf(
            "M17.2 3.4 20.4 6.6 17.2 9.8",
            "M3.6 12.6V11a4.4 4.4 0 0 1 4.4-4.4h12",
            "M6.8 20.6 3.6 17.4 6.8 14.2",
            "M20.4 11.4V13a4.4 4.4 0 0 1-4.4 4.4h-12",
            "M10.5 11.1 12.35 10V14",
        ),
        strokes = true,
    )
    val Playlist = MediaGlyph(
        listOf(
            "M4 5.5H20A1 1 0 0 1 21 6.5V6.5A1 1 0 0 1 20 7.5H4A1 1 0 0 1 3 6.5V6.5A1 1 0 0 1 4 5.5Z",
            "M4 11H11A1 1 0 0 1 12 12V12A1 1 0 0 1 11 13H4A1 1 0 0 1 3 12V12A1 1 0 0 1 4 11Z",
            "M4 16.5H11A1 1 0 0 1 12 17.5V17.5A1 1 0 0 1 11 18.5H4A1 1 0 0 1 3 17.5V17.5A1 1 0 0 1 4 16.5Z",
            "M15.69 10.46C15.11 10.1 14 10.71 14 11.39L14 18.11C14 18.79 15.11 19.4 15.69 19.04L21.02 15.68C21.59 15.32 21.59 14.18 21.02 13.82L15.69 10.46Z",
        ),
        fill = true,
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
internal fun DrawScope.drawMediaGlyph(glyph: MediaGlyph, tint: Color = Color.White) {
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
    }
}

internal val PlaybackMode.glyph: MediaGlyph
    get() = when (this) {
        PlaybackMode.ORDERED -> MediaIcons.PlayOrder
        PlaybackMode.REPEAT_ALL -> MediaIcons.RepeatAll
        PlaybackMode.REPEAT_ONE -> MediaIcons.RepeatOne
        PlaybackMode.SHUFFLE -> MediaIcons.Shuffle
    }

internal fun DrawScope.drawLockGlyph(locked: Boolean) = drawMediaGlyph(if (locked) MediaIcons.Lock else MediaIcons.Unlocked)
internal fun DrawScope.drawSpeakerGlyph(muted: Boolean) = drawMediaGlyph(if (muted) MediaIcons.Muted else MediaIcons.Volume)
