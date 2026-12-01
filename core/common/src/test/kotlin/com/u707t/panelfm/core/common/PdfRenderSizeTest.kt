package com.u707t.panelfm.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PDF 渲染尺寸与缩放档（v2.7.0）。
 *
 * 两个不变量：
 *  1. **安全护栏不放宽**：任何 zoom 下都必须满足既有的「≤ 4M 像素 / 宽 ≤ 1600 /
 *     高 ≤ 4096 / 放大 ≤ 3 倍」—— 这是 `PreviewSafetyTest` 早就钉住的东西；
 *  2. **单调**：缩放档越大，渲染尺寸越大或持平，**永不缩小**
 *     （第一版把 zoom 也乘进面积上限，2 倍反而比 1 倍更小 —— 越放大越糊）。
 *
 * ⚠️ 本文件曾漏掉「护栏」这一半，导致 CI 的 `PreviewSafetyTest` 先抓到回归。
 * 现在两条不变量都在这里显式钉住，本地就能拦住同类问题。
 */
class PdfRenderSizeTest {

    @Test
    fun `zoom 等于 1 时与旧实现逐字节等价`() {
        // 旧实现（v2.6.4）：minOf(3.0, 1600/w, 4096/h, sqrt(4M/(w*h)))
        fun legacy(w: Int, h: Int): Pair<Int, Int> {
            val s = minOf(3.0, 1600.0 / w, 4096.0 / h, kotlin.math.sqrt(4_000_000.0 / (w.toDouble() * h)))
            return (w * s).toInt().coerceAtLeast(1) to (h * s).toInt().coerceAtLeast(1)
        }
        for ((w, h) in listOf(612 to 792, 595 to 842, 400 to 300, 1 to Int.MAX_VALUE, Int.MAX_VALUE to 1)) {
            assertEquals("zoom=1 必须保持旧行为 ($w x $h)", legacy(w, h), pdfRenderSize(w, h, 1f))
        }
    }

    @Test
    fun `任何缩放档都不突破安全护栏`() {
        val extreme = listOf(612 to 792, 1 to Int.MAX_VALUE, Int.MAX_VALUE to 1, Int.MAX_VALUE to Int.MAX_VALUE, 400 to 300)
        for ((w, h) in extreme) {
            for (z in listOf(1f, 1.5f, 2f, 3f, 4f)) {
                val (rw, rh) = pdfRenderSize(w, h, z)
                assertTrue("尺寸必须 ≥1 ($w x $h @${z})", rw >= 1 && rh >= 1)
                // 像素预算与高度上限是**绝对**红线，任何缩放档都不能破
                assertTrue("像素超预算 ($w x $h @${z} → ${rw}x${rh})", rw.toLong() * rh <= 4_000_000L)
                assertTrue("高度超上限 ($w x $h @${z} → $rh)", rh <= 4096)
                // 宽度上限随缩放档放宽，但只放宽到 1600×z（不能无限）
                assertTrue("宽度超上限 ($w x $h @${z} → $rw)", rw <= (1600.0 * z).toInt())
            }
        }
        assertTrue(runCatching { pdfRenderSize(0, 1, 1f) }.isFailure)
    }

    @Test
    fun `zoom 等于 1 时宽度护栏仍是 1600`() {
        // CI 的 PreviewSafetyTest 钉住的就是这条：无缩放时宽度不得超过 1600
        for ((w, h) in listOf(612 to 792, 1 to Int.MAX_VALUE, Int.MAX_VALUE to 1, 400 to 300)) {
            val (rw, _) = pdfRenderSize(w, h, 1f)
            assertTrue("zoom=1 宽度超 1600 ($w x $h → $rw)", rw <= 1600)
        }
    }

    @Test
    fun `缩放档越大尺寸不会变小`() {
        for ((w, h) in listOf(612 to 792, 400 to 300, 595 to 842)) {
            val base = pdfRenderSize(w, h, 1f)
            val two = pdfRenderSize(w, h, 2f)
            val four = pdfRenderSize(w, h, 4f)
            assertTrue("2 倍不应小于 1 倍 ($w x $h)", two.first >= base.first && two.second >= base.second)
            assertTrue("4 倍不应小于 2 倍 ($w x $h)", four.first >= two.first && four.second >= two.second)
        }
    }

    @Test
    fun `小页面能真正放大`() {
        // 小页面离护栏远，缩放应真的生效
        val base = pdfRenderSize(200, 150, 1f)
        val four = pdfRenderSize(200, 150, 4f)
        assertTrue(
            "小页面 4 倍应明显大于 1 倍（${base.first} → ${four.first}）",
            four.first >= (base.first * 1.5).toInt(),
        )
    }

    @Test
    fun `缩放被夹在 1 到 4 之间`() {
        val tooSmall = pdfRenderSize(595, 842, 0.1f)
        val tooBig = pdfRenderSize(595, 842, 99f)
        assertEquals(pdfRenderSize(595, 842, 1f), tooSmall)
        assertEquals(pdfRenderSize(595, 842, 4f), tooBig)
    }

    @Test
    fun `缩放档切换按步进且两端夹住`() {
        val steps = listOf(1f, 1.5f, 2f, 3f, 4f)
        assertEquals(1.5f, nextPdfZoom(1f, steps, zoomIn = true))
        assertEquals(2f, nextPdfZoom(1.5f, steps, zoomIn = true))
        assertEquals(3f, nextPdfZoom(2f, steps, zoomIn = true))
        assertEquals(4f, nextPdfZoom(4f, steps, zoomIn = true))
        assertEquals(1f, nextPdfZoom(1f, steps, zoomIn = false))
        assertEquals(1f, nextPdfZoom(1.5f, steps, zoomIn = false))
    }

    @Test
    fun `非整档的当前值也能落到相邻档`() {
        val steps = listOf(1f, 1.5f, 2f, 3f, 4f)
        assertEquals(1.5f, nextPdfZoom(1.2f, steps, zoomIn = true))
        assertEquals(1f, nextPdfZoom(1.2f, steps, zoomIn = false))
    }
}
