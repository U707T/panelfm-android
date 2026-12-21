package com.u707t.panelfm.ui.preview

import java.util.Locale
import kotlin.math.roundToLong

/** 秒表格式：m:ss / h:mm:ss（负数按 0 处理）。 */
internal fun clock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    // Locale.ROOT：数字格式不能跟随系统 locale（如阿拉伯语会把 0 显示成 ٠）
    return if (h > 0) "%d:%02d:%02d".format(Locale.ROOT, h, m, s)
    else "%d:%02d".format(Locale.ROOT, m, s)
}

/**
 * 时间列等宽，跨过 9:59 或 59:59 时轨道和手指的对应关系不变。
 *
 * 底栏左右两列都走这里（`MediaBottomBar`）。补零宽度由**总时长**决定，而不是当前位置：
 * 旧实现直接把 `clock(position)` 塞进 Text，播到 10:00 时左侧多出一个字符，
 * 进度条被挤动 —— 手指还停在原处，轨道已经移位。
 */
internal fun elapsedLabel(positionMs: Long, durationMs: Long): String = when {
    // ≥ 1 小时：h:mm:ss；小时位宽度跟总时长走（10 小时以上的片源最后一小时会变两位小时，
    // 按原始字符数硬补零会把 "0:00" 补成 "00000:00" 这种畸形标签）
    durationMs >= 3_600_000 -> alignedClock(positionMs, hourDigits(durationMs))
    // 10 分钟起补成 5 位（"09:59"）：跨到 "10:00" 时不增加字符
    durationMs >= 600_000 -> clock(positionMs).padStart(5, '0')
    else -> clock(positionMs)
}

/** 总时长的小时位数（1 小时以下按 1 位），决定小时列的补零宽度。 */
private fun hourDigits(durationMs: Long): Int =
    (durationMs / 3_600_000).toString().length.coerceAtLeast(1)

/** 与 [clock] 同规格，但小时位按 [digits] 补零（"0:09:59" / "00:09:59"）。 */
private fun alignedClock(ms: Long, digits: Int): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    // 位置越过总时长时也不能变窄（宽度只增不减）
    val width = maxOf(digits, h.toString().length)
    return String.format(Locale.ROOT, "%0${width}d:%02d:%02d", h, m, s)
}

internal fun speedLabel(speed: Float): String = speed.toString().removeSuffix(".0") + "×"

internal fun timelineFraction(ms: Long, durationMs: Long): Float =
    if (durationMs > 0L) (ms.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

internal fun timelineTarget(fraction: Float, durationMs: Long): Long =
    (fraction.coerceIn(0f, 1f).toDouble() * durationMs.coerceAtLeast(0L)).roundToLong()
