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

/** ARGB target: at most 4M pixels (~16 MiB), with no edge above 4096. */
fun pdfRenderSize(width: Int, height: Int): Pair<Int, Int> = pdfRenderSize(width, height, zoom = 1f)

/**
 * 按缩放档渲染：目标线性尺寸乘 [zoom]，再套用同一套「像素 / 边长上限」。
 *
 * 为什么不是「渲染完再放大位图」：那是插值拉伸，放大 3 倍就是糊的。
 * 这里改的是 `PdfRenderer.Page.render()` 的目标位图尺寸 —— 系统按新尺寸**重新光栅化**，
 * 文字边缘仍然清晰（代价是换档要重渲染当前页，见 `PdfScreen` 的缓存策略）。
 *
 * ## 缩放的实际上限（如实说明）
 *
 * 整页渲染受**内存**约束：4M 像素 × 4 字节 = 16 MiB 是单张位图的预算
 * （`largeHeap` 下再多就得跟播放器 / 缩略图抢内存）。一张 A4 页面在 1 倍时
 * 已经占掉 3.6M 像素，所以：
 *  - **小页面**（截图、单栏文档）能真正放大到 4 倍；
 *  - **A4 / Letter 整页**只能再涨约 5%（1600 → 1681 px 宽），之后被像素预算卡住。
 *
 * 想要「整页 3 倍清晰」必须改成**按视口裁剪渲染**（只画当前可见区域），
 * 那是另一套滚动容器 + 每页偏移量的实现，不在本版范围内。
 * 这里的公式保证：**放大只会让尺寸变大或持平，永远不会变小** ——
 * 旧写法把 zoom 也算进面积上限，结果 2 倍反而比 1 倍更小（越放大越糊）。
 */
fun pdfRenderSize(width: Int, height: Int, zoom: Float): Pair<Int, Int> {
    require(width > 0 && height > 0) { "PDF 页面尺寸无效" }
    val z = zoom.coerceIn(1f, 4f)
    // 目标线性倍率：想放大到 z 倍，同时单边不超过 1600*z（小页面用得上）
    val desired = minOf(3.0 * z, 1600.0 * z / width, 4096.0 / height)
    // 内存上限：整页像素数不超过 4M（与 1 倍档同一个预算）
    val memoryCap = sqrt(4_000_000.0 / (width.toDouble() * height))
    val scale = minOf(desired, memoryCap).coerceAtLeast(0.01)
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
