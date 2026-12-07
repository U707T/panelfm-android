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
