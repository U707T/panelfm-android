package com.u707t.panelfm.ui.preview

import java.util.Locale
import kotlin.math.roundToLong

/** 时间列等宽，跨过 9:59 或 59:59 时轨道和手指的对应关系不变。 */
internal fun elapsedLabel(positionMs: Long, durationMs: Long): String {
    val elapsed = clock(positionMs)
    return when {
        durationMs >= 3_600_000 && positionMs < 3_600_000 -> "0:${elapsed.padStart(5, '0')}"
        durationMs >= 600_000 -> elapsed.padStart(5, '0')
        else -> elapsed
    }
}

internal fun speedLabel(speed: Float): String = speed.toString().removeSuffix(".0") + "×"

internal fun timelineFraction(ms: Long, durationMs: Long): Float =
    if (durationMs > 0L) (ms.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

internal fun timelineTarget(fraction: Float, durationMs: Long): Long =
    (fraction.coerceIn(0f, 1f).toDouble() * durationMs.coerceAtLeast(0L)).roundToLong()
