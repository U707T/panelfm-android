package com.u707t.panelfm.ui.preview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EPUB 条目上限的回归（`EpubEntry.kt`）。
 *
 * 要守住的行为：**「超限」不是「不存在」**。旧实现两者都返回 null → 一律 404，
 * 一张 9 MB 的扫描图在 WebView 里静默消失（正文还在，图没了，用户以为书坏了）。
 * 现在图片有单独更大的上限，超限另有状态，界面能提示。
 */
class EpubEntryTest {

    @Test
    fun `图片走单独上限，正文与样式仍用默认上限`() {
        assertEquals("扫描页大图放宽", EPUB_MAX_IMAGE_BYTES, entryReadLimit("OEBPS/images/page-01.jpg"))
        assertEquals("png 同理", EPUB_MAX_IMAGE_BYTES, entryReadLimit("OEBPS/img/cover.png"))
        assertEquals("webp 同理", EPUB_MAX_IMAGE_BYTES, entryReadLimit("OEBPS/img/a.webp"))
        assertEquals("svg 也是图片（image/svg+xml）", EPUB_MAX_IMAGE_BYTES, entryReadLimit("OEBPS/img/logo.svg"))
        assertEquals("正文不变", EPUB_MAX_ENTRY_BYTES, entryReadLimit("OEBPS/text/ch1.xhtml"))
        assertEquals("样式不变", EPUB_MAX_ENTRY_BYTES, entryReadLimit("OEBPS/style/main.css"))
        assertEquals("未知类型按默认", EPUB_MAX_ENTRY_BYTES, entryReadLimit("OEBPS/mystery.bin"))
    }

    @Test
    fun `上限可以用参数覆盖（便于其它上限场景复用）`() {
        assertEquals(1_000L, entryReadLimit("a.html", defaultMax = 1_000L, imageMax = 5_000L))
        assertEquals(5_000L, entryReadLimit("a.png", defaultMax = 1_000L, imageMax = 5_000L))
    }

    @Test
    fun `刚好等于上限不算超，超过才算`() {
        assertFalse("等于上限要放行", entryTooLarge("OEBPS/ch1.xhtml", EPUB_MAX_ENTRY_BYTES))
        assertTrue("超过一字节就是超限", entryTooLarge("OEBPS/ch1.xhtml", EPUB_MAX_ENTRY_BYTES + 1))
    }

    @Test
    fun `9MB 的图不再被当成超限（旧实现 8MB 一刀切会 404）`() {
        val nineMb = 9L * 1024 * 1024
        assertFalse("9MB 图片必须能读（旧行为：404 静默消失）", entryTooLarge("OEBPS/img/scan.jpg", nineMb))
        assertTrue("9MB 的正文仍然超限（正文不需要这么大）", entryTooLarge("OEBPS/text/huge.xhtml", nineMb))
        assertTrue("超过图片上限也要拦", entryTooLarge("OEBPS/img/huge.png", EPUB_MAX_IMAGE_BYTES + 1))
    }

    /** 图片上限压到 12 MB（内存取舍，见 [EPUB_MAX_IMAGE_BYTES] 的注释）。 */
    @Test
    fun `图片上限是 12 MB`() {
        assertEquals(12, entryLimitMb(EPUB_MAX_IMAGE_BYTES))
        assertEquals("正文上限 8 MB", 8, entryLimitMb(EPUB_MAX_ENTRY_BYTES))
        assertTrue("超过 12 MB 的图要拦", entryTooLarge("OEBPS/img/scan.jpg", 12L * 1024 * 1024 + 1))
        assertFalse("12 MB 整还能看", entryTooLarge("OEBPS/img/scan.jpg", 12L * 1024 * 1024))
    }

    @Test
    fun `超限文案按资源类型换措辞与数字`() {
        assertEquals("图片超过 12 MB，已省略", entryOverLimitMessage("OEBPS/img/scan.jpg"))
        assertEquals("内容超过 8 MB，无法显示", entryOverLimitMessage("OEBPS/text/ch1.xhtml"))
        // 自定义上限时数字要跟着变（旧实现写死 24 MB）
        assertEquals(
            "图片超过 2 MB，已省略",
            entryOverLimitMessage("a.png", defaultMax = 1_000_000L, imageMax = 2L * 1024 * 1024),
        )
    }

    @Test
    fun `超限计数只在第 2 个起追加，且不会重复报第一个`() {
        assertNull("第一个超限由主文案说明", entryOverLimitSuffix(0))
        assertNull("同上", entryOverLimitSuffix(1))
        assertEquals("另有 1 个资源超过上限未加载", entryOverLimitSuffix(2))
        assertEquals("另有 9 个资源超过上限未加载", entryOverLimitSuffix(10))
    }

    @Test
    fun `大小未知的条目不做预判（交给运行时 readBounded 兜底）`() {
        // gz 压缩条目 / 目录：stat 给的 size 是 -1，预判成超限会把正常条目误杀
        assertFalse(entryTooLarge("OEBPS/img/unknown.png", -1))
        assertFalse(entryTooLarge("OEBPS/text/unknown.xhtml", -1))
    }

    @Test
    fun `三态是分开的类型（超限不能与不存在混为一谈）`() {
        // 穷尽 when 本身就是编译期保证：三态缺一个就编不过（旧实现只有一个 null）
        val states: List<EntryRead> = listOf(EntryRead.Read(ByteArray(1)), EntryRead.Missing, EntryRead.TooLarge)
        val kinds = states.map { entry ->
            when (entry) {
                is EntryRead.Read -> "read:${entry.bytes.size}"
                EntryRead.Missing -> "missing"
                EntryRead.TooLarge -> "too-large"
            }
        }
        assertEquals(listOf("read:1", "missing", "too-large"), kinds)
    }
}
