package com.u707t.panelfm.ui.editor

import com.u707t.panelfm.core.common.CodeFormatter
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「格式化代码」对 XML 的**内容保真**口径（编辑器 →
 * [CodeFormatter.formatXml][com.u707t.panelfm.core.common.CodeFormatter.formatXml] 这条调用链）。
 *
 * 为什么这些用例放在编辑器测试目录：`CodeFormatter` 是 core:common 的纯函数，但真正会把它用在
 * 用户文件上的是编辑器的「格式化」菜单；这里锁的是调用方看得见的契约 ——
 * **重排只能动标签之间的缩进，不能动 inline 空格**。
 *
 * 背景（审计返工）：判定「有文本节点」一度放宽成 `isNotBlank()`，于是标签之间的纯空白一律当排版
 * 丢弃：`<p><span>a</span> <span>b</span></p>` 被重排成多行、词间空格消失，`<r>` 里 `</i> <i>`
 * 之间的空格同理 —— 这是改字，不是排版。现在的判据是「纯空白里有没有换行」：
 * 含换行 = 缩进可重排；不含换行 = inline 内容必须原样保留。
 */
class EditorXmlFormatSpaceTest {

    @Test
    fun `inline 空格是内容，格式化必须原样返回`() {
        // 两个 span 之间的空格决定浏览器里 "a b" 还是 "ab"
        val inline = "<p><span>a</span> <span>b</span></p>"
        assertEquals(inline, CodeFormatter.formatXml(inline))

        // 已经缩进过的文档里，同一行的元素之间仍可能有 inline 空格
        val mixedIndent = "<r>\n  <i>x</i> <i>y</i>\n</r>"
        assertEquals(mixedIndent, CodeFormatter.formatXml(mixedIndent))

        // 单个 inline 空格在最内层也一样（`<a> </a>` 的空格是内容，不是可删的缩进）
        assertEquals("<a> </a>", CodeFormatter.formatXml("<a> </a>"))
    }

    @Test
    fun `只含换行的缩进空白仍然要重排`() {
        // 标签之间只有换行 / 缩进：没有内容，可以安全重排
        assertEquals("<a>\n  <b/>\n</a>", CodeFormatter.formatXml("<a>\n  <b/>\n</a>"))
        // 4 空格宽的老缩进要收成 2 空格（否则「点格式化什么也没发生」）
        assertEquals(
            "<a>\n  <b>t</b>\n  <c/>\n</a>",
            CodeFormatter.formatXml("<a>\n    <b>t</b>\n    <c/>\n</a>"),
        )
        // CRLF 文档：`\r\n` 同样属于「含换行的排版空白」，不能因为多一个 `\r` 就当成内容
        assertEquals("<a>\n  <b/>\n</a>", CodeFormatter.formatXml("<a>\r\n  <b/>\r\n</a>"))
    }

    @Test
    fun `既有保真口径不回归`() {
        // 真正的混合内容（文本 + 子元素）不能重排
        val mixed = "<p>a <b>c</b> d</p>"
        assertEquals(mixed, CodeFormatter.formatXml(mixed))
        // 空元素里的换行不能丢字节（`<b>\n</b>` 与 `<b></b>` 渲染不同）
        assertEquals("<b>\n</b>", CodeFormatter.formatXml("<b>\n</b>"))
        // 声明 / 注释保留，属性内部的多空格属于内容（不能被压成一个空格）
        assertEquals(
            "<?xml version=\"1.0\"?>\n<a b=\"x  y\">\n  <!-- c -->\n  <b/>\n</a>",
            CodeFormatter.formatXml("<?xml version=\"1.0\"?>\n<a b=\"x  y\"><!-- c --><b/></a>"),
        )
    }
}
