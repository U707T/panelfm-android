package com.u707t.panelfm.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PDF 渲染尺寸与缩放档（v2.7.0）。
 *
 * 两个不变量：
 *  1. **上限不变**：放大后仍然「≤ 4M 像素 / 单边 ≤ 4096」——否则大页会 OOM；
 *  2. **单调**：缩放档越大，渲染尺寸越大（证明是重新光栅化而不是缩小后再放大）。
 */
class PdfRenderSizeTest {

    @Test
    fun `默认档与旧行为一致`() {
        // A4 @72dpi
        val (w, h) = pdfRenderSize(595, 842)
        assertEquals(pdfRenderSize(595, 842, zoom = 1f), w to h)
        assertTrue(w > 0 && h > 0)
    }

    @Test
    fun `缩放档越大尺寸不会变小`() {
        val base = pdfRenderSize(595, 842, 1f)
        val two = pdfRenderSize(595, 842, 2f)
        val four = pdfRenderSize(595, 842, 4f)
        // 核心不变量：放大只会变大或持平，**永远不会变小**
        // （旧实现把 zoom 也乘进面积上限，2 倍反而比 1 倍更小 —— 越放大越糊）
        assertTrue("2 倍不应小于 1 倍", two.first >= base.first)
        assertTrue("4 倍不应小于 2 倍", four.first >= two.first)
    }

    @Test
    fun `小页面能真正放大`() {
        // 截图 / 单栏文档这类小页面：内存预算够，缩放应真的生效（明显大于 1 倍）
        val base = pdfRenderSize(400, 300, 1f)
        val four = pdfRenderSize(400, 300, 4f)
        assertTrue(
            "小页面 4 倍应明显大于 1 倍（${base.first} → ${four.first}）",
            four.first >= (base.first * 1.5).toInt(),
        )
        assertTrue("仍受 4M 像素预算约束", four.first.toLong() * four.second <= 4_000_000L)
    }

    @Test
    fun `放大后仍受像素上限约束`() {
        // 超大页面：4 倍缩放必须被上限压回来，不能真的渲染 4 倍面积
        repeat(5) { step ->
            val zoom = 1f + step
            val (w, h) = pdfRenderSize(4000, 4000, zoom)
            assertTrue("面积超限：${w}x$h @${zoom}", w.toLong() * h <= 4_000_000L)
            assertTrue("单边超限：$w", w <= 4096)
            assertTrue("单边超限：$h", h <= 4096)
        }
    }

    @Test
    fun `A4 页面受内存预算约束但仍不缩小`() {
        // 如实记录的限制：整页 A4 在 1 倍已占 3.6M 像素，放大空间很小。
        // 这里钉住「不缩水」，而不是钉住一个做不到的高倍。
        val base = pdfRenderSize(595, 842, 1f)
        val four = pdfRenderSize(595, 842, 4f)
        assertTrue(four.first >= base.first)
        assertTrue("A4 整页 4 倍受预算限制（${base.first} → ${four.first}）", four.first <= 4096)
    }

    @Test
    fun `缩放被夹在 1 到 4 之间`() {
        // 传入越界值不应抛异常，也不应算出 0 或负数
        val tooSmall = pdfRenderSize(595, 842, 0.1f)
        val tooBig = pdfRenderSize(595, 842, 99f)
        assertTrue(tooSmall.first > 0 && tooSmall.second > 0)
        assertTrue(tooBig.first > 0 && tooBig.second > 0)
        // 越界值等价于边界值
        assertEquals(pdfRenderSize(595, 842, 1f), tooSmall)
        assertEquals(pdfRenderSize(595, 842, 4f), tooBig)
    }

    @Test
    fun `缩放档切换按步进且两端夹住`() {
        val steps = listOf(1f, 1.5f, 2f, 3f, 4f)
        assertEquals(1.5f, nextPdfZoom(1f, steps, zoomIn = true))
        assertEquals(2f, nextPdfZoom(1.5f, steps, zoomIn = true))
        assertEquals(3f, nextPdfZoom(2f, steps, zoomIn = true))
        // 到顶不再涨
        assertEquals(4f, nextPdfZoom(4f, steps, zoomIn = true))
        // 到底不再降
        assertEquals(1f, nextPdfZoom(1f, steps, zoomIn = false))
        assertEquals(1f, nextPdfZoom(1.5f, steps, zoomIn = false))
    }

    @Test
    fun `非整档的当前值也能落到相邻档`() {
        val steps = listOf(1f, 1.5f, 2f, 3f, 4f)
        // 1.2 向上应落到 1.5，向下应落到 1
        assertEquals(1.5f, nextPdfZoom(1.2f, steps, zoomIn = true))
        assertEquals(1f, nextPdfZoom(1.2f, steps, zoomIn = false))
    }
}
