package com.u707t.panelfm.core.common

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 图片查看器的缩放变换。
 *
 * [scale] 是**相对默认视图**的倍率（1f = 默认视图），不是相对 Fit 的倍率：
 * 默认视图本身由 [imageViewportMetrics] 决定 —— 小图按原始像素 1:1、大图适合屏幕。
 * 这样「小图标不再默认被拉满整屏」，而大图仍是原来的 Fit 观感。
 */
data class ImageTransform(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f)

/** 默认视图下允许缩到的最小倍率（小图可以捏到原始尺寸的 1/4） */
internal const val IMAGE_MIN_ZOOM = 0.25f

/** 默认视图下允许放大的最大倍率（大图 = Fit 的 5 倍；小图至少能放到原始像素的 5 倍） */
internal const val IMAGE_MAX_ZOOM = 5f

/** 双击放大的倍率（大图相对 Fit；小图直接铺满屏幕，见 [imageDoubleTapTransform]） */
internal const val IMAGE_DOUBLE_TAP_ZOOM = 2.5f

/**
 * 一张图在当前视口下的显示基准（纯计算，可单测）。
 *
 * - [fit]：`ContentScale.Fit` 的比例（视口像素 / 原图像素）；大图 < 1，小图 > 1
 * - [base]：**默认视图**的显示比例 —— 小图按原始像素 1:1（上限 1），大图按 [fit]
 * - [minScale]/[maxScale]：捏合倍率的上下限（相对默认视图，见 [ImageTransform.scale]）
 */
data class ImageViewportMetrics(
    val fit: Float,
    val base: Float,
    val minScale: Float,
    val maxScale: Float,
) {
    /** 当前倍率对应的显示比例（显示像素 / 原图像素） */
    fun renderScale(scale: Float): Float = base * scale

    /** 「铺满屏幕」相对默认视图的倍率（小图 > 1，大图 = 1） */
    val fillScale: Float get() = if (base > 0f) fit / base else 1f
}

/**
 * 计算显示基准。
 *
 * 关键取舍：**小图默认按原始像素显示**（base = 1），只有比视口还大的图才走 Fit。
 * 旧实现一律 `ContentScale.Fit` + 1–5 倍，等于把 48px 的应用图标放大二十多倍铺满屏幕，
 * 而且缩放下限锁死在 Fit —— 用户看到的就是「只能放大不能缩小」。
 */
fun imageViewportMetrics(
    imageWidth: Int,
    imageHeight: Int,
    viewportWidth: Int,
    viewportHeight: Int,
): ImageViewportMetrics {
    if (imageWidth <= 0 || imageHeight <= 0 || viewportWidth <= 0 || viewportHeight <= 0) {
        return ImageViewportMetrics(fit = 1f, base = 1f, minScale = 1f, maxScale = 1f)
    }
    val fit = minOf(viewportWidth.toFloat() / imageWidth, viewportHeight.toFloat() / imageHeight)
    val base = minOf(1f, fit)
    return if (fit < 1f) {
        // 大图：默认就是 Fit；不允许缩到比 Fit 更小（再小只会变成屏幕中间的一小块）
        ImageViewportMetrics(fit = fit, base = base, minScale = 1f, maxScale = IMAGE_MAX_ZOOM)
    } else {
        // 小图：默认 1:1 原始像素；可以缩到 1/4，最大放到铺满（铺满已 ≥ 5 倍时以铺满为准）
        ImageViewportMetrics(fit = fit, base = base, minScale = IMAGE_MIN_ZOOM, maxScale = maxOf(fit, IMAGE_MAX_ZOOM))
    }
}

/** 保持手指下的图像位置不变，并按实际显示边界限制平移。 */
fun imageTransform(
    imageWidth: Int, imageHeight: Int,
    viewportWidth: Int, viewportHeight: Int,
    current: ImageTransform,
    zoom: Float = 1f, panX: Float = 0f, panY: Float = 0f,
    focusX: Float = viewportWidth / 2f, focusY: Float = viewportHeight / 2f,
): ImageTransform {
    if (minOf(imageWidth, imageHeight, viewportWidth, viewportHeight) <= 0) return ImageTransform()
    val metrics = imageViewportMetrics(imageWidth, imageHeight, viewportWidth, viewportHeight)
    val currentScale = current.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
    val scale = (currentScale * (zoom.takeIf { it.isFinite() && it > 0f } ?: 1f))
        .coerceIn(metrics.minScale, metrics.maxScale)
    // 回到默认视图：居中，不留旧平移
    if (abs(scale - 1f) <= 0.01f) return ImageTransform()
    val render = metrics.renderScale(scale)
    val limitX = ((imageWidth * render - viewportWidth) / 2f).coerceAtLeast(0f)
    val limitY = ((imageHeight * render - viewportHeight) / 2f).coerceAtLeast(0f)
    val ratio = scale / currentScale
    val centerX = (focusX.takeIf { it.isFinite() } ?: (viewportWidth / 2f)) - viewportWidth / 2f
    val centerY = (focusY.takeIf { it.isFinite() } ?: (viewportHeight / 2f)) - viewportHeight / 2f
    return ImageTransform(
        scale,
        ((current.x - centerX) * ratio + centerX + panX).coerceIn(-limitX, limitX),
        ((current.y - centerY) * ratio + centerY + panY).coerceIn(-limitY, limitY),
    )
}

/**
 * 当前变换下画面是否**大到需要平移**（超出视口）。
 *
 * 翻页与缩放的争抢判定要用它，而不是 `scale > 1`：小图放到铺满时左右也可能没有可拖动的余量，
 * 这时不该把单指横滑从 Pager 手里抢走。
 */
fun imageIsPannable(
    imageWidth: Int,
    imageHeight: Int,
    viewportWidth: Int,
    viewportHeight: Int,
    transform: ImageTransform,
): Boolean {
    if (minOf(imageWidth, imageHeight, viewportWidth, viewportHeight) <= 0) return false
    val metrics = imageViewportMetrics(imageWidth, imageHeight, viewportWidth, viewportHeight)
    val scale = transform.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
    val render = metrics.renderScale(scale.coerceIn(metrics.minScale, metrics.maxScale))
    return imageWidth * render > viewportWidth + 0.5f || imageHeight * render > viewportHeight + 0.5f
}

/**
 * 双击：默认视图 ↔ 放大。
 * - 大图：2.5 倍 Fit（与旧行为一致）；
 * - 小图：**铺满屏幕**（旧行为是默认就铺满，现在改成双击才铺满）；本来就接近视口大小时
 *   铺满不到 2.5 倍，仍给 2.5 倍，保证双击一定有可见变化。
 */
fun imageDoubleTapTransform(
    imageWidth: Int,
    imageHeight: Int,
    viewportWidth: Int,
    viewportHeight: Int,
    current: ImageTransform,
    focusX: Float = viewportWidth / 2f,
    focusY: Float = viewportHeight / 2f,
): ImageTransform {
    val metrics = imageViewportMetrics(imageWidth, imageHeight, viewportWidth, viewportHeight)
    val from = current.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
    val target = when {
        from > 1.01f -> 1f
        metrics.fit < 1f -> IMAGE_DOUBLE_TAP_ZOOM
        else -> maxOf(metrics.fillScale, IMAGE_DOUBLE_TAP_ZOOM)
    }
    return imageTransform(
        imageWidth, imageHeight, viewportWidth, viewportHeight, current,
        zoom = target / from, focusX = focusX, focusY = focusY,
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
