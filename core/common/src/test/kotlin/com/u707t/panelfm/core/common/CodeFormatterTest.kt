package com.u707t.panelfm.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「格式化代码」（MT 菜单 0x7f0e001b · 0x7f110411）：JSON / XML 两种安全实现 */
class CodeFormatterTest {

    @Test
    fun `JSON 紧凑转缩进`() {
        val out = CodeFormatter.formatJson("""{"a":1,"b":[1,2]}""")
        assertEquals(
            """
            {
              "a": 1,
              "b": [
                1,
                2
              ]
            }
            """.trimIndent(),
            out,
        )
    }

    @Test
    fun `JSON 字符串里的括号逗号不被破坏`() {
        val out = CodeFormatter.formatJson("""{"k":"a,{b}:[c]"}""")
        assertEquals(
            """
            {
              "k": "a,{b}:[c]"
            }
            """.trimIndent(),
            out,
        )
    }

    @Test
    fun `JSON 空容器不展开`() {
        assertEquals("{}", CodeFormatter.formatJson("{}"))
        // 空容器本身不展开，但外层对象仍按规则缩进
        assertEquals("{\n  \"a\": {}\n}", CodeFormatter.formatJson("""{ "a": {} }"""))
    }

    @Test
    fun `JSON 转义引号不打断字符串状态`() {
        val out = CodeFormatter.formatJson("""{"k":"say \"hi\""}""")
        assertEquals(
            """
            {
              "k": "say \"hi\""
            }
            """.trimIndent(),
            out,
        )
    }

    @Test
    fun `XML 按标签深度缩进`() {
        val out = CodeFormatter.formatXml("<a><b>t</b><c/></a>")
        assertEquals(
            """
            <a>
              <b>t</b>
              <c/>
            </a>
            """.trimIndent(),
            out,
        )
    }

    @Test
    fun `XML 声明与注释原样保留`() {
        val out = CodeFormatter.formatXml("<?xml version=\"1.0\"?><a><!-- x --><b/></a>")
        assertEquals(
            """
            <?xml version="1.0"?>
            <a>
              <!-- x -->
              <b/>
            </a>
            """.trimIndent(),
            out,
        )
    }

    @Test
    fun `XML 属性里的尖括号不会截断标签`() {
        val out = CodeFormatter.formatXml("<a title=\"1>0\"><b/></a>")
        assertEquals("<a title=\"1>0\">\n  <b/>\n</a>", out)
    }

    @Test
    fun `不支持的语言返回 null`() {
        assertNull(CodeFormatter.format("x=1", "kotlin"))
        assertEquals(true, CodeFormatter.supports("json"))
        assertEquals(true, CodeFormatter.supports("XML"))
    }

    @Test
    fun `已缩进的 XML 能被重排`() {
        // 旧实现把标签间的缩进空白也算成「文本节点」，于是 child && text → 原样返回：
        // 已经缩进过的 XML 点「格式化」等于什么也没发生（4 空格宽也不会被收成 2 空格）
        val indented = "<a>\n    <b>t</b>\n    <c/>\n</a>"
        assertEquals("<a>\n  <b>t</b>\n  <c/>\n</a>", CodeFormatter.formatXml(indented))
    }

    @Test
    fun `混合内容仍原样返回`() {
        // 真正的混合内容（文本 + 子元素）不能重排，否则会改变渲染结果
        val mixed = "<p>a <b>c</b> d</p>"
        assertEquals(mixed, CodeFormatter.formatXml(mixed))
    }

    // ------------------------------------------------------------------ 预算（v2.8.8）

    private fun bigJson(elements: Int = 120_000): String =
        "[" + List(elements) { "123456789" }.joinToString(",") + "]"

    @Test
    fun `默认预算拒绝超过 1 MB 的 JSON`() {
        assertNull(CodeFormatter.format(bigJson(), "json"))
    }

    @Test
    fun `放宽输入预算后大 JSON 能在后台格式化`() {
        val out = CodeFormatter.format(
            bigJson(), "json",
            maxInputChars = 4_000_000,
            maxOutputChars = 8_000_000,
        )
        assertNotNull(out)
        assertTrue(out!!.startsWith("[\n  123456789,\n"))
        assertTrue(out.endsWith("\n]"))
    }

    @Test
    fun `输出预算不够时明确失败而不是悄悄返回原文`() {
        assertNull(
            CodeFormatter.format(
                bigJson(), "json",
                maxInputChars = 4_000_000,
                maxOutputChars = 1_200_000,
            ),
        )
    }

    @Test
    fun `XML 输出预算同样可显式放宽并可失败`() {
        // 输入 ~1.2 MB：默认 1 MB 预算先拦输入，放宽后输出 ~1.4 MB，再单独测输出预算
        val xml = "<r>" + List(70_000) { "<i>123456789</i>" }.joinToString("") + "</r>"
        assertNull(CodeFormatter.format(xml, "xml"))
        val out = CodeFormatter.format(
            xml, "xml",
            maxInputChars = 4_000_000,
            maxOutputChars = 8_000_000,
        )
        assertNotNull(out)
        assertTrue(out!!.startsWith("<r>\n  <i>123456789</i>"))
        assertNull(
            CodeFormatter.format(
                xml, "xml",
                maxInputChars = 4_000_000,
                maxOutputChars = 1_000_000,
            ),
        )
    }
}
