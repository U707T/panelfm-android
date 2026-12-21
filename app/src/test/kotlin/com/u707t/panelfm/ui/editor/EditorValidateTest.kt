package com.u707t.panelfm.ui.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「校验语法」（NP `menu_xml_valid_check`）：JSON / XML 两种格式的通过 / 失败用例。
 *
 * 实现用的是平台解析器（org.json / javax.xml），所以这里锁的是「谁归谁管」
 * （[EditorValidate.kindOf]）与「失败必须给出可读原因」（不能吞掉错误）。
 */
class EditorValidateTest {

    @Test
    fun `语法映射：只有 JSON 与 XML 可校验`() {
        assertEquals("json", EditorValidate.kindOf("source.json"))
        assertEquals("xml", EditorValidate.kindOf("text.xml"))
        assertNull(EditorValidate.kindOf("source.kotlin"))
        assertNull(EditorValidate.kindOf(null))
    }

    @Test
    fun `合法 JSON 通过（对象与数组）`() {
        assertNull(EditorValidate.validate("""{"a":1,"b":[true,null,"x"]}""", "json"))
        assertNull(EditorValidate.validate("""[1,2,3]""", "json"))
        assertNull(EditorValidate.validate("  {\"a\": {}}  ", "json"))
        assertNull(EditorValidate.validate("""{"n":-1.5e+3,"s":"a\"b\u00e9\/c"}""", "json"))
        assertNull(EditorValidate.validate("{}", "json"))
        assertNull(EditorValidate.validate("[]", "json"))
    }

    @Test
    fun `严格模式：宽松解析器会放过的写法必须报错`() {
        // 键没引号 / 单引号字符串 / 尾逗号 / 注释 / 未定义字面量
        assertNotNull(EditorValidate.validate("{a:1}", "json"))
        assertNotNull(EditorValidate.validate("{'a':1}", "json"))
        assertNotNull(EditorValidate.validate("[1,]", "json"))
        assertNotNull(EditorValidate.validate("{\"a\":1,}", "json"))
        assertNotNull(EditorValidate.validate("[1] // 注释", "json"))
        assertNotNull(EditorValidate.validate("NaN", "json"))
        assertNotNull(EditorValidate.validate("01", "json"))
    }

    @Test
    fun `非法 JSON 报错（缺逗号·缺引号·空内容）并给出行列`() {
        val problem = EditorValidate.validate("{\n  \"a\": 1\n  \"b\": 2\n}", "json")
        assertNotNull(problem)
        assertTrue("错误信息应带行列号：$problem", problem!!.contains("第 3 行"))

        assertNotNull(EditorValidate.validate("", "json"))
        assertNotNull(EditorValidate.validate("{", "json"))
        assertNotNull(EditorValidate.validate("{\"a\":}", "json"))
    }

    @Test
    fun `合法 XML 通过（含声明·注释·属性·自闭合）`() {
        assertNull(
            EditorValidate.validate(
                """<?xml version="1.0" encoding="UTF-8"?>
                   |<!-- 注释 -->
                   |<root a="1"><child/><child>text</child></root>
                """.trimMargin(),
                "xml",
            ),
        )
    }

    @Test
    fun `非法 XML 报错并给出行号`() {
        val bad = "<root>\n  <child>\n</root>"
        val problem = EditorValidate.validate(bad, "xml")
        assertNotNull(problem)
        assertTrue("错误信息应带行列号：$problem", problem!!.contains("行"))

        assertNotNull(EditorValidate.validate("", "xml"))
        assertNotNull(EditorValidate.validate("<a><b></a>", "xml"))
    }

    // ------------------------------------------------------------------ XML 解析加固（不展开实体）

    /**
     * 校验用的工厂必须真的关掉实体展开：只设 `entityResolver` 时**内部**实体照样展开，
     * 校验一个不可信的 XML 就能用递归实体（十亿笑气）把编辑器撑到 OOM。
     */
    @Test
    fun `XML 校验不展开内部实体`() {
        val factory = EditorValidate.secureXmlFactory()
        // 桌面 JDK（Xerces）支持这个开关；这里直接对解析结果断言，而不是只信 feature 列表
        assertFalse("必须关掉实体展开", factory.isExpandEntityReferences)

        val doc = factory.newDocumentBuilder().parse(
            org.xml.sax.InputSource(
                java.io.StringReader("""<!DOCTYPE r [<!ENTITY big "EXPANDED-ENTITY">]><r>&big;</r>"""),
            ),
        )
        val body = doc.documentElement.textContent.orEmpty()
        assertFalse("内部实体被展开了：$body", body.contains("EXPANDED-ENTITY"))
    }

    /** 外部实体 / 外部 DTD 一律不联网、不读本地文件（离线校验）。 */
    @Test
    fun `XML 校验不解析外部实体`() {
        val factory = EditorValidate.secureXmlFactory()
        // feature 生效时解析器甚至会拒绝外部实体声明；不生效时也必须有 entityResolver 兜底。
        val parsed = runCatching {
            factory.newDocumentBuilder().parse(
                org.xml.sax.InputSource(
                    java.io.StringReader(
                        """<!DOCTYPE r [<!ENTITY leak SYSTEM "file:///etc/passwd">]><r>&leak;</r>""",
                    ),
                ),
            )
        }
        assertTrue("外部实体不能被读进结果", parsed.getOrNull()?.documentElement?.textContent.orEmpty().isEmpty())
        // 带 DOCTYPE 的普通 XML（SVG / XHTML 导出）仍应判为「格式良好」，不能因为加固就被拒绝
        assertNull(
            EditorValidate.validate(
                """<!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd">
                   |<svg xmlns="http://www.w3.org/2000/svg"><rect width="1" height="1"/></svg>
                """.trimMargin(),
                "xml",
            ),
        )
    }

    /** 加固开关清单本身要被核对：`setFeature` 的失败会被静默忽略，清单错了等于没加固。 */
    @Test
    fun `XML 加固开关清单覆盖实体与 DTD`() {
        val names = XML_FEATURES.map { it.first }.toSet()
        assertTrue(names.contains(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING))
        assertTrue(names.contains("http://xml.org/sax/features/external-general-entities"))
        assertTrue(names.contains("http://xml.org/sax/features/external-parameter-entities"))
        assertTrue(names.contains("http://apache.org/xml/features/nonvalidating/load-external-dtd"))
        // 值为 true 的只有安全处理模式；实体 / DTD 相关全部关掉
        assertEquals(setOf(true), XML_FEATURES.filterNot { it.first.contains("external") }.map { it.second }.toSet())
        assertTrue(XML_FEATURES.filter { it.first.contains("external") }.all { !it.second })
    }

    /**
     * 加固项不被平台支持时，校验必须照常按「语法对不对」判定，而不是全体误报「解析失败」。
     *
     * `DocumentBuilderFactory` 的默认实现对不认识的属性直接抛 `UnsupportedOperationException`；
     * 这个 setter 一旦漏出 `secureXmlFactory()`，就会被 `validateXml` 的 `catch (e: Exception)`
     * 收成「XML 解析失败」—— 于是该平台上**所有** XML 校验都是红的。
     */
    @Test
    fun `加固项不支持时校验仍按语法结果判定`() {
        val hostile = HostileXmlFactory()
        // 基线：这个替身确实会让每个加固调用抛错，否则下一条断言证明不了任何东西
        assertTrue(runCatching { hostile.isExpandEntityReferences = false }.isFailure)
        assertTrue(
            runCatching { hostile.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true) }.isFailure,
        )
        // 应用加固不能抛（抛了就是上面那种全体误报）
        EditorValidate.hardenXmlFactory(hostile)
        // 桌面 JDK 上加固仍要真的生效
        assertFalse(EditorValidate.secureXmlFactory().isExpandEntityReferences)
    }

    /**
     * 测试替身：模拟 Expat 系等「不认这些加固开关」的平台 factory。
     *
     * `DocumentBuilderFactory` 是抽象类，基类对属性 / feature 的默认实现本来就抛
     * `UnsupportedOperationException`；这里显式覆写，让「替身会抛」成为断言过的前提。
     */
    private class HostileXmlFactory : javax.xml.parsers.DocumentBuilderFactory() {
        override fun newDocumentBuilder(): javax.xml.parsers.DocumentBuilder =
            throw UnsupportedOperationException("test double: no builder")

        override fun setNamespaceAware(awareness: Boolean) =
            throw UnsupportedOperationException("test double: namespaceAware unsupported")

        override fun setExpandEntityReferences(value: Boolean) =
            throw UnsupportedOperationException("test double: expandEntityReferences unsupported")

        override fun setFeature(name: String, value: Boolean) =
            throw UnsupportedOperationException("test double: feature $name unsupported")

        override fun getFeature(name: String): Boolean =
            throw UnsupportedOperationException("test double: feature $name unsupported")

        override fun setAttribute(name: String, value: Any) =
            throw UnsupportedOperationException("test double: attribute $name unsupported")

        override fun getAttribute(name: String): Any =
            throw UnsupportedOperationException("test double: attribute $name unsupported")
    }

    @Test
    fun `不支持的格式给出明确提示而非静默通过`() {
        val problem = EditorValidate.validate("whatever", "kotlin")
        assertNotNull(problem)
        assertTrue(problem!!.contains("暂不支持"))
    }

    @Test
    fun `病态嵌套不会把校验变成崩溃`() {
        // 深递归扫描器必须自带深度上限（否则 10 万个 '[' 会 StackOverflow 崩掉界面）
        val deep = "[".repeat(10_000) + "]".repeat(10_000)
        val problem = EditorValidate.validate(deep, "json")
        assertNotNull("过深嵌套应报错而不是崩溃", problem)
        assertTrue("错误信息应说明嵌套过深：$problem", problem!!.contains("嵌套"))

        // 合理深度仍然通过（256 层以内）
        val ok = "[".repeat(200) + "]".repeat(200)
        assertNull(EditorValidate.validate(ok, "json"))
    }
}
