package com.u707t.panelfm.core.common

import java.io.FilterInputStream
import java.io.InputStream
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.sqrt

/** Copies at most [max] bytes and probes one more byte. True means truncated, never complete. */
suspend fun copyPreviewBounded(
    max: Long,
    read: suspend (ByteArray, Int, Int) -> Int,
    write: (ByteArray, Int) -> Unit,
): Boolean {
    require(max >= 0 && max < Long.MAX_VALUE)
    val buffer = ByteArray(64 * 1024)
    var copied = 0L
    var zeroReads = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = read(buffer, 0, minOf(buffer.size.toLong(), max - copied + 1).toInt())
        if (count < 0) return false
        if (count == 0) {
            if (++zeroReads >= 3) throw IOException("读取无进展（已读 $copied 字节）")
            continue
        }
        zeroReads = 0
        currentCoroutineContext().ensureActive()
        val accepted = minOf(count.toLong(), max - copied).toInt()
        if (accepted > 0) write(buffer, accepted)
        copied += count
        if (copied > max) return true
    }
}

/** Enforces actual consumed bytes, including one EOF probe, rather than trusting metadata. */
class PreviewLimitedInputStream(
    input: InputStream,
    private val max: Long,
    private val checkCancelled: () -> Unit = {},
) : FilterInputStream(input) {
    private var consumed = 0L
    init { require(max >= 0 && max < Long.MAX_VALUE) }
    override fun read(): Int {
        checkCancelled()
        val value = super.read()
        if (value >= 0 && ++consumed > max) throw IOException("预览输入超过 $max 字节上限")
        return value
    }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        checkCancelled()
        if (length == 0) return 0
        val count = `in`.read(bytes, offset, minOf(length.toLong(), max - consumed + 1).toInt())
        if (count > 0) {
            consumed += count
            if (consumed > max) throw IOException("预览输入超过 $max 字节上限")
        }
        return count
    }
    override fun skip(count: Long): Long {
        if (count <= 0) return 0
        val buffer = ByteArray(minOf(count, 8192).toInt())
        var skipped = 0L
        while (skipped < count) {
            val n = read(buffer, 0, minOf(buffer.size.toLong(), count - skipped).toInt())
            if (n < 0) break
            if (n == 0) throw IOException("读取无进展")
            skipped += n
        }
        return skipped
    }
    override fun markSupported(): Boolean = false
    override fun reset() { throw IOException("不支持重置有界输入") }
}

/**
 * ARGB target: at most 4M pixels (~16 MiB), with no edge above 4096.
 *
 * 这是**既有护栏**（`PreviewSafetyTest` 钉住），本版一字未改。
 * 缩放版见 [pdfRenderSize] 的 3 参数重载。
 */
fun pdfRenderSize(width: Int, height: Int): Pair<Int, Int> {
    require(width > 0 && height > 0) { "PDF 页面尺寸无效" }
    val area = width.toDouble() * height
    val scale = minOf(3.0, 1600.0 / width, 4096.0 / height, sqrt(4_000_000.0 / area))
    return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
}

/**
 * 按缩放档渲染（v2.7.0）。
 *
 * ## 为什么是两个函数而不是一个
 *
 * 无参的 [pdfRenderSize] 是**既有护栏**：宽 ≤ 1600、高 ≤ 4096、像素 ≤ 4M、放大 ≤ 3 倍，
 * 由 `PreviewSafetyTest` 钉住，**本版一字未改**。
 *
 * 缩放版在它之上**只放宽宽度上限**（1600 → 1600×zoom），因为「放大看细节」本来就意味着
 * 更多横向像素；高度上限与 4M 像素预算**保持绝对**（那是内存红线，不随缩放放宽）。
 *
 * ## 缩放的实际上限（如实说明）
 *
 * 4M 像素 ≈ 16 MiB 是单张位图预算。A4 在 zoom=1 时已被「宽 1600」卡住（1600×2070 ≈ 3.3M 像素），
 * 所以放大空间很小；**小页面**（截图 / 单栏文档）离护栏远，能真正放大到 4 倍。
 * 想要「整页 A4 3 倍清晰」必须改成按视口裁剪渲染（只画可见区域），那是另一套滚动容器实现。
 *
 * ## 关键不变量
 *
 * **放大只会变大或持平，永不缩小**（第一版把 zoom 乘进面积上限，2 倍反而比 1 倍小 —— 越放大越糊）。
 */
fun pdfRenderSize(width: Int, height: Int, zoom: Float): Pair<Int, Int> {
    require(width > 0 && height > 0) { "PDF 页面尺寸无效" }
    val z = zoom.coerceIn(1f, 4f)
    // zoom = 1 时严格走旧公式（逐字节等价，不能有 base * 1f 的浮点漂移）
    if (z <= 1f) return pdfRenderSize(width, height)
    val scale = minOf(
        3.0 * z,                              // 放大上限随档位走
        1600.0 * z / width,                   // 宽度上限随档位走
        4096.0 / height,                      // 高度上限保持绝对
        sqrt(4_000_000.0 / (width.toDouble() * height)),   // 像素预算保持绝对
    )
    return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
}

/**
 * 缩放档的下一档 / 上一档（PDF 查看器的「放大 / 缩小」按钮）。
 *
 * 档位是离散的（1 / 1.5 / 2 / 3 / 4）：连续手势缩放要每次 onScale 都重渲染，
 * 在手机上既卡又费内存；离散档位每次点一下重渲染一次，体验反而稳定。
 * 已在两端时返回原值（调用方据此禁用按钮）。
 */
fun nextPdfZoom(current: Float, steps: List<Float>, zoomIn: Boolean): Float {
    if (steps.isEmpty()) return current
    val sorted = steps.sorted()
    return if (zoomIn) {
        sorted.firstOrNull { it > current + 0.01f } ?: sorted.last()
    } else {
        sorted.lastOrNull { it < current - 0.01f } ?: sorted.first()
    }
}
