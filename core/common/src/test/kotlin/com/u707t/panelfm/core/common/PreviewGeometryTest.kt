package com.u707t.panelfm.core.common

import org.junit.Assert.*
import org.junit.Test

class PreviewGeometryTest {
    @Test fun `wide picture cannot be dragged vertically into empty space`() {
        val out = imageTransform(2000, 500, 400, 800, ImageTransform(), zoom = 2f, panX = 999f, panY = 999f)
        assertEquals(200f, out.x, 0.01f)
        assertEquals(0f, out.y, 0.01f)
    }

    @Test fun `portrait picture cannot be dragged sideways beyond its fitted width`() {
        val out = imageTransform(500, 2000, 800, 400, ImageTransform(), zoom = 2f, panX = -999f, panY = -999f)
        assertEquals(0f, out.x, 0.01f)
        assertEquals(-200f, out.y, 0.01f)
    }

    @Test fun `zoom keeps the tapped point under the finger`() {
        val out = imageTransform(1000, 1000, 400, 400, ImageTransform(), zoom = 2f, focusX = 300f, focusY = 100f)
        assertEquals(-100f, out.x, 0.01f)
        assertEquals(100f, out.y, 0.01f)
    }

    @Test fun `return to fit recenters and rotation reclamps pan`() {
        assertEquals(ImageTransform(), imageTransform(1000, 1000, 400, 800, ImageTransform(2f, 100f, 80f), zoom = 0.5f))
        val out = imageTransform(2000, 500, 800, 400, ImageTransform(2f, 999f, 999f))
        assertEquals(400f, out.x, 0.01f)
        assertEquals(0f, out.y, 0.01f)
    }

    @Test fun `lifting all fingers keeps a finite transform without a gesture centroid`() {
        val before = ImageTransform(2f, 40f, -20f)
        val after = imageTransform(1000, 1000, 400, 400, before, focusX = Float.NaN, focusY = Float.NaN)
        assertEquals(before, after)
    }

    // ------------------------------------------------------------------ 小图默认尺寸（v2.8.8）

    @Test fun `small icon shows at its own pixels instead of filling the screen`() {
        val metrics = imageViewportMetrics(48, 48, 1080, 1920)
        assertEquals(22.5f, metrics.fit, 0.001f)
        assertEquals(1f, metrics.base, 0.001f)
        // 默认视图 = 原图 48 px（旧实现是 fit × 1 = 1080 px，铺满整屏）
        assertEquals(48f, 48 * metrics.renderScale(1f), 0.001f)
        assertEquals(1f, metrics.renderScale(1f), 0.001f)
    }

    @Test fun `small icon can be pinched smaller than its default view but not past a quarter`() {
        val half = imageTransform(48, 48, 1080, 1920, ImageTransform(), zoom = 0.5f)
        assertEquals(0.5f, half.scale, 0.001f)
        assertEquals(0f, half.x, 0.001f)
        assertEquals(0f, half.y, 0.001f)
        assertEquals(IMAGE_MIN_ZOOM, imageTransform(48, 48, 1080, 1920, ImageTransform(), zoom = 0.01f).scale, 0.001f)
    }

    @Test fun `large photo still fits the screen and cannot shrink below that`() {
        val metrics = imageViewportMetrics(4000, 3000, 1080, 1920)
        assertEquals(0.27f, metrics.fit, 0.001f)
        assertEquals(metrics.fit, metrics.base, 0.0001f)
        assertEquals(1f, imageTransform(4000, 3000, 1080, 1920, ImageTransform(), zoom = 0.5f).scale, 0.001f)
    }

    @Test fun `double tap fills the screen for a small icon and returns to its own pixels`() {
        val zoomed = imageDoubleTapTransform(48, 48, 1080, 1920, ImageTransform(), focusX = 540f, focusY = 960f)
        assertEquals(22.5f, zoomed.scale, 0.001f)
        assertEquals(ImageTransform(), imageDoubleTapTransform(48, 48, 1080, 1920, zoomed))
    }

    @Test fun `double tap on a large photo uses two and a half times fit`() {
        val zoomed = imageDoubleTapTransform(4000, 3000, 1080, 1920, ImageTransform())
        assertEquals(IMAGE_DOUBLE_TAP_ZOOM, zoomed.scale, 0.001f)
        assertEquals(ImageTransform(), imageDoubleTapTransform(4000, 3000, 1080, 1920, zoomed))
    }

    @Test fun `double tap always changes a picture that already fits the viewport`() {
        // 1080×1920 的图正好等于视口：铺满倍率是 1，双击也必须能放大（2.5 倍）
        val zoomed = imageDoubleTapTransform(1080, 1920, 1080, 1920, ImageTransform())
        assertEquals(IMAGE_DOUBLE_TAP_ZOOM, zoomed.scale, 0.001f)
        assertEquals(ImageTransform(), imageDoubleTapTransform(1080, 1920, 1080, 1920, zoomed))
    }

    @Test fun `paging stays available until the picture actually overflows the viewport`() {
        assertFalse(imageIsPannable(800, 600, 1080, 1920, ImageTransform()))
        assertTrue(imageIsPannable(800, 600, 1080, 1920, ImageTransform(2f)))
        // 小图放到铺满：宽度正好等于视口，没有可拖动余量，不该抢走单指翻页
        val fill = ImageTransform(imageViewportMetrics(800, 600, 1080, 1920).fillScale)
        assertFalse(imageIsPannable(800, 600, 1080, 1920, fill))
        assertTrue(imageIsPannable(4000, 3000, 1080, 1920, ImageTransform(2f)))
        assertFalse(imageIsPannable(0, 0, 1080, 1920, ImageTransform(2f)))
    }

    @Test fun `degenerate viewport keeps a usable identity transform`() {
        assertEquals(ImageTransform(), imageTransform(100, 100, 0, 0, ImageTransform(2f, 5f, 5f)))
        val metrics = imageViewportMetrics(100, 100, 0, 0)
        assertEquals(1f, metrics.renderScale(1f), 0f)
    }

    @Test fun `pdf uses viewport resolution and increases it on zoom`() {
        val fitted = pdfViewportRenderSize(600, 800, 720, 1f)
        val zoomed = pdfViewportRenderSize(600, 800, 720, 2f)
        assertEquals(720 to 960, fitted)
        assertEquals(1440 to 1920, zoomed)
    }

    @Test fun `large and panoramic pdf pages respect the memory budget`() {
        for ((w, h) in listOf(600 to 800, 10000 to 200, 200 to 10000)) {
            val (rw, rh) = pdfViewportRenderSize(w, h, 4096, 4f)
            assertTrue(rw <= 4096 && rh <= 4096)
            assertTrue(rw.toLong() * rh <= 4_000_000L)
        }
    }

    @Test fun `small table fills viewport while long values get bounded wider columns`() {
        assertEquals(listOf(360f), previewColumnWidths(listOf("名称"), listOf(listOf("测试")), 360f))
        val widths = previewColumnWidths(listOf("ID", "内容"), listOf(listOf("1", "长".repeat(100))), 320f)
        assertEquals(96f, widths[0], 0.01f)
        assertEquals(280f, widths[1], 0.01f)
        assertTrue(widths.sum() > 320f)
    }
}
