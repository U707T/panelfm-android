package com.u707t.panelfm.core.common

import kotlin.math.sqrt

data class ImageTransform(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f)

/** 保持手指下的图像位置不变，并按实际 Fit 后的图像边界限制平移。 */
fun imageTransform(
    imageWidth: Int, imageHeight: Int,
    viewportWidth: Int, viewportHeight: Int,
    current: ImageTransform,
    zoom: Float = 1f, panX: Float = 0f, panY: Float = 0f,
    focusX: Float = viewportWidth / 2f, focusY: Float = viewportHeight / 2f,
): ImageTransform {
    if (minOf(imageWidth, imageHeight, viewportWidth, viewportHeight) <= 0) return ImageTransform()
    val baseScale = current.scale.takeIf { it.isFinite() && it >= 1f } ?: 1f
    val scale = (baseScale * (zoom.takeIf { it.isFinite() && it > 0f } ?: 1f)).coerceIn(1f, 5f)
    if (scale <= 1.01f) return ImageTransform()
    val fit = minOf(viewportWidth.toFloat() / imageWidth, viewportHeight.toFloat() / imageHeight)
    val limitX = ((imageWidth * fit * scale - viewportWidth) / 2f).coerceAtLeast(0f)
    val limitY = ((imageHeight * fit * scale - viewportHeight) / 2f).coerceAtLeast(0f)
    val ratio = scale / baseScale
    val centerX = (focusX.takeIf { it.isFinite() } ?: (viewportWidth / 2f)) - viewportWidth / 2f
    val centerY = (focusY.takeIf { it.isFinite() } ?: (viewportHeight / 2f)) - viewportHeight / 2f
    return ImageTransform(
        scale,
        ((current.x - centerX) * ratio + centerX + panX).coerceIn(-limitX, limitX),
        ((current.y - centerY) * ratio + centerY + panY).coerceIn(-limitY, limitY),
    )
}

/** PDF 按实际视口像素渲染；单页仍限制到 4M 像素、最长边 4096。 */
fun pdfViewportRenderSize(width: Int, height: Int, viewportWidth: Int, zoom: Float): Pair<Int, Int> {
    require(width > 0 && height > 0 && viewportWidth > 0)
    val scale = minOf(
        viewportWidth.toDouble() * zoom.coerceIn(1f, 4f) / width,
        4096.0 / maxOf(width, height),
        sqrt(4_000_000.0 / (width.toDouble() * height)),
    )
    return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
}

/** 表格按少量真实内容估算列宽；短表铺满视口，宽表保留横向滚动。 */
fun previewColumnWidths(headers: List<String>, rows: List<List<String>>, viewportWidth: Float): List<Float> {
    if (headers.isEmpty()) return emptyList()
    fun units(text: String): Int = text.take(80).sumOf { if (it.code > 0xFF) 2 else 1 }
    val widths = headers.mapIndexed { index, name ->
        val length = maxOf(units(name), rows.take(40).maxOfOrNull { units(it.getOrElse(index) { "" }) } ?: 0)
        (length * 7f + 24f).coerceIn(96f, 280f)
    }
    val extra = ((viewportWidth - widths.sum()) / widths.size).coerceAtLeast(0f)
    return widths.map { it + extra }
}
