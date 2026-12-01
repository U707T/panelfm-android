package com.u707t.panelfm.ui.preview

import com.u707t.panelfm.core.data.PrefsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EPUB 排版注入（v2.7.0）。
 *
 * 为什么值得单测：JS 是关闭的（书本内容不可信），改排版**只能**靠响应 HTML 时插 CSS。
 * 插错位置（例如插进 `<body>` 或漏掉 `<head>`）在真机上表现为「调了字号没反应」，
 * 而这种失败没有任何报错 —— 只能靠纯函数测试钉住。
 */
class EpubStyleCssTest {

    @Test
    fun `CSS 覆盖字号行距与主题且带 important`() {
        val css = epubStyleCss(PrefsStore.EpubStyle(fontScale = 2, lineHeight = 2, theme = "night"))
        assertTrue("字号应被覆盖", css.contains("font-size: 120% !important"))
        assertTrue("行距应被覆盖", css.contains("line-height: 2.0 !important"))
        assertTrue("夜间背景", css.contains("#101010"))
        assertTrue("夜间前景", css.contains("#C8C8C8"))
    }

    @Test
    fun `字号只在 html 上设一次，不在嵌套元素上复利`() {
        // `font-size: 120%` 是相对**父元素**的百分比：若同时作用在 body/p/div/span 上，
        // <div><p><span> 三层嵌套就是 1.2³ ≈ 1.73 倍，表现为「有的章节字大得离谱」。
        // 正确做法：只在根上设一次，其余靠继承（body 用 1rem 锚定）。
        val css = epubStyleCss(PrefsStore.EpubStyle(fontScale = 2))
        // 字号声明只应出现一次（html），另有一处 body 的 1rem 锚定
        val fontDecls = Regex("""font-size:\s*([^;!]+)""").findAll(css).map { it.groupValues[1].trim() }.toList()
        assertEquals("字号声明应只有 html 的 120% 与 body 的 1rem", listOf("120%", "1rem"), fontDecls)
        // 嵌套元素不得再带 font-size
        val nested = Regex("""(?:p|div|span|li|td|th)\s*\{[^}]*font-size""", RegexOption.IGNORE_CASE)
        assertFalse("嵌套元素不应再设 font-size（会复利）", nested.containsMatchIn(css))
    }

    @Test
    fun `纸白与护眼各有自己的配色`() {
        val paper = epubStyleCss(PrefsStore.EpubStyle(theme = "paper"))
        val sepia = epubStyleCss(PrefsStore.EpubStyle(theme = "sepia"))
        assertTrue(paper.contains("#FFFFFF"))
        assertTrue(sepia.contains("#F4ECD8"))
        assertFalse(paper == sepia)
    }

    @Test
    fun `越界档位被夹住不抛异常`() {
        val css = epubStyleCss(PrefsStore.EpubStyle(fontScale = 99, lineHeight = -3, theme = "night"))
        // 夹到最后一档 / 第一档，仍然生成合法 CSS
        assertTrue(css.contains("font-size: 145% !important"))
        assertTrue(css.contains("line-height: 1.35 !important"))
    }

    @Test
    fun `注入到已有 head 的最前面`() {
        val html = "<html><head><title>t</title></head><body>x</body></html>"
        val out = injectStyle(html, "CSS")
        assertTrue(out.contains("<head><style>CSS</style><title>"))
        // 原内容一字不少
        assertTrue(out.contains("<title>t</title>"))
        assertTrue(out.contains("<body>x</body>"))
    }

    @Test
    fun `head 带属性时也能注入`() {
        val html = """<html><head profile="x"><title>t</title></head></html>"""
        val out = injectStyle(html, "CSS")
        assertTrue(out.contains("""<head profile="x"><style>CSS</style>"""))
    }

    @Test
    fun `没有 head 时补一个`() {
        val html = "<html><body>x</body></html>"
        val out = injectStyle(html, "CSS")
        assertTrue(out.contains("<head><style>CSS</style></head>"))
        assertTrue(out.contains("<body>x</body>"))
    }

    @Test
    fun `连 html 标签都没有时插在最前面`() {
        val out = injectStyle("<body>x</body>", "CSS")
        assertTrue(out.startsWith("<head><style>CSS</style></head>"))
        assertTrue(out.contains("<body>x</body>"))
    }

    @Test
    fun `大小写不同的 head 也能识别`() {
        val out = injectStyle("<HTML><HEAD><TITLE>t</TITLE></HEAD></HTML>", "CSS")
        assertTrue(out.contains("<style>CSS</style>"))
        assertEquals(1, Regex("<style>").findAll(out).count())
    }
}
