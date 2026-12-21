package com.u707t.panelfm.ui.editor

import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/*
 * 「校验语法」（NP `edit_menu.xml` 的 `menu_xml_valid_check`）。
 *
 * panelfm 不做完整语言工具链（见 `CodeFormatter` 的口径）：只校验两种**有确定语法**的格式：
 *  - JSON：**自写的严格递归下降扫描器**（`JsonScanner`，不建对象树）。刻意不用 org.json ——
 *    它宽容到把 `{a:1}`（键没引号）、`[1,]`（尾逗号）都当合法，作为「校验」会给出与 JSON 规范
 *    相反的回答（见 validateJson 的说明）；
 *  - XML：平台自带的 `DocumentBuilderFactory`（Android 上是 Expat 系实现）。只做「格式良好」
 *    校验：DTD / Schema 不验证，实体一律不展开、不联网（见 validateXml / XML_FEATURES）。
 *
 * 其余语言返回 null → 菜单里的「校验语法」置灰（不静默失败）。
 */
internal object EditorValidate {

    /** 当前语法能否校验；不能则返回 null。 */
    fun kindOf(scope: String?): String? = when (scope) {
        "source.json" -> "json"
        "text.xml" -> "xml"
        else -> null
    }

    /** 菜单里显示的名字（如「校验 JSON 语法」）。 */
    fun labelOf(kind: String): String = when (kind) {
        "json" -> "JSON"
        "xml" -> "XML"
        else -> kind.uppercase()
    }

    /** 校验通过返回 null；失败返回可读原因（含行 / 列或偏移）。 */
    fun validate(text: String, kind: String): String? = when (kind) {
        "json" -> validateJson(text)
        "xml" -> validateXml(text)
        else -> "暂不支持该语言的校验"
    }

    // ------------------------------------------------------------------ JSON

    /**
     * JSON 校验：**严格模式**（自己扫，不用 org.json）。
     *
     * 为什么不用 org.json：它宽容到会把 `{a:1}`（键没引号）、`[1,]`（尾逗号）都接受——
     * 作为「校验」会给出与 JSON 规范相反的回答。这里逐字符扫，并按规范报
     * 「第 N 行，第 M 列」，用户能直接跳到问题处。
     */
    private fun validateJson(text: String): String? {
        val scanner = JsonScanner(text)
        return try {
            scanner.parseValue()
            scanner.skipWhitespace()
            if (!scanner.atEnd()) throw scanner.error("多余的字符")
            null
        } catch (e: JsonError) {
            "${e.message}（第 ${e.line} 行，第 ${e.column} 列）"
        }
    }

    private class JsonError(message: String, val index: Int, val line: Int, val column: Int) :
        Exception(message)

    /** JSON 递归深度上限（`[[[[…` 这种病态输入不能把「校验」变成 StackOverflow 崩溃）。 */
    private const val MAX_JSON_DEPTH = 256

    /** 严格 JSON 递归下降扫描器（只做校验，不建对象树）。 */
    private class JsonScanner(private val text: String) {
        private var pos = 0

        /** 递归深度上限：病态输入（几万个 `[`）不能把「校验」变成 StackOverflow 崩溃。 */
        private var depth = 0

        fun atEnd(): Boolean = pos >= text.length

        private fun peek(): Char = text[pos]

        fun error(message: String, at: Int = pos): JsonError {
            var line = 1
            var col = 1
            for (i in 0 until at.coerceAtMost(text.length)) {
                if (text[i] == '\n') {
                    line++
                    col = 1
                } else {
                    col++
                }
            }
            return JsonError(message, at, line, col)
        }

        fun skipWhitespace() {
            while (!atEnd() && text[pos] in " \t\r\n") pos++
        }

        fun parseValue() {
            if (++depth > MAX_JSON_DEPTH) throw error("嵌套层级过深（超过 $MAX_JSON_DEPTH 层）")
            try {
                skipWhitespace()
                if (atEnd()) throw error("内容不完整：缺少值")
                when (val c = peek()) {
                    '{' -> parseObject()
                    '[' -> parseArray()
                    '"' -> parseString()
                    't' -> expect("true")
                    'f' -> expect("false")
                    'n' -> expect("null")
                    else -> if (c == '-' || c in '0'..'9') parseNumber() else throw error("意外的字符 '$c'")
                }
            } finally {
                depth--
            }
        }

        private fun expect(literal: String) {
            if (!text.startsWith(literal, pos)) throw error("无效的字面量（应为 $literal）")
            pos += literal.length
        }

        private fun parseObject() {
            pos++ // {
            skipWhitespace()
            if (!atEnd() && peek() == '}') {
                pos++
                return
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || peek() != '"') throw error("对象的键必须是双引号字符串")
                parseString()
                skipWhitespace()
                if (atEnd() || peek() != ':') throw error("键后面缺少 ':'")
                pos++
                parseValue()
                skipWhitespace()
                if (atEnd()) throw error("对象没有闭合（缺少 '}'）")
                when (peek()) {
                    ',' -> {
                        pos++
                        skipWhitespace()
                        if (!atEnd() && peek() == '}') throw error("尾逗号后多了一个 '}'")
                    }
                    '}' -> {
                        pos++
                        return
                    }
                    else -> throw error("对象里缺少 ',' 或 '}'")
                }
            }
        }

        private fun parseArray() {
            pos++ // [
            skipWhitespace()
            if (!atEnd() && peek() == ']') {
                pos++
                return
            }
            while (true) {
                parseValue()
                skipWhitespace()
                if (atEnd()) throw error("数组没有闭合（缺少 ']'）")
                when (peek()) {
                    ',' -> {
                        pos++
                        skipWhitespace()
                        if (!atEnd() && peek() == ']') throw error("尾逗号后多了一个 ']'")
                    }
                    ']' -> {
                        pos++
                        return
                    }
                    else -> throw error("数组里缺少 ',' 或 ']'")
                }
            }
        }

        private fun parseString() {
            pos++ // 开引号
            while (true) {
                if (atEnd()) throw error("字符串没有闭合")
                when (val c = text[pos]) {
                    '"' -> {
                        pos++
                        return
                    }
                    '\\' -> {
                        pos++
                        if (atEnd()) throw error("转义符后面没有字符")
                        when (val esc = text[pos]) {
                            '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> pos++
                            'u' -> {
                                if (pos + 4 >= text.length) throw error("\\u 转义不完整")
                                repeat(4) { i ->
                                    if (text[pos + 1 + i] !in '0'..'9' && text[pos + 1 + i] !in 'a'..'f' &&
                                        text[pos + 1 + i] !in 'A'..'F'
                                    ) {
                                        throw error("\\u 转义不是 4 位十六进制")
                                    }
                                }
                                pos += 5
                            }
                            else -> throw error("无效的转义 '\\$esc'")
                        }
                    }
                    else -> {
                        if (c.code < 0x20) throw error("字符串里不允许控制字符")
                        pos++
                    }
                }
            }
        }

        private fun parseNumber() {
            val start = pos
            if (peek() == '-') pos++
            if (atEnd()) throw error("数字不完整")
            when {
                peek() == '0' -> pos++
                peek() in '1'..'9' -> while (!atEnd() && peek() in '0'..'9') pos++
                else -> throw error("数字格式错误")
            }
            if (!atEnd() && peek() == '.') {
                pos++
                if (atEnd() || peek() !in '0'..'9') throw error("小数点后缺少数字")
                while (!atEnd() && peek() in '0'..'9') pos++
            }
            if (!atEnd() && (peek() == 'e' || peek() == 'E')) {
                pos++
                if (!atEnd() && (peek() == '+' || peek() == '-')) pos++
                if (atEnd() || peek() !in '0'..'9') throw error("指数部分缺少数字")
                while (!atEnd() && peek() in '0'..'9') pos++
            }
            if (pos == start) throw error("数字格式错误")
        }
    }

    // ------------------------------------------------------------------ XML

    /**
     * XML 校验用「格式良好」判定（不验证 DTD / Schema），但**任何实体都不展开、不联网、不读本地文件**。
     *
     * 为什么不能只设 `entityResolver`（旧实现）：它只挡**外部**实体（`SYSTEM` / `PUBLIC`），
     * `<!DOCTYPE r [<!ENTITY a "…">]><r>&a;</r>` 这种**内部**实体仍由解析器展开；递归引用
     * （十亿笑气）就是一次可控的内存放大 —— 校验一个不可信的 XML 文件足以把编辑器 OOM。
     * 所以：不展开实体引用 + 不加载外部 DTD + 安全处理模式，三样一起开。
     */
    private fun validateXml(text: String): String? {
        if (text.isBlank()) return "内容是空的"
        return try {
            val factory = secureXmlFactory()
            val builder = factory.newDocumentBuilder()
            // 外部实体 / DTD 再兜一层：解析器不认 feature 时也不能发出网络请求或读本地文件。
            // 同样包 runCatching：加固项出错不能变成「所有 XML 都校验失败」（见 secureXmlFactory 的 KDoc）。
            runCatching { builder.setEntityResolver { _, _ -> InputSource(StringReader("")) } }
            var problem: String? = null
            builder.setErrorHandler(object : DefaultHandler() {
                override fun error(e: SAXParseException) {
                    if (problem == null) problem = describe(e)
                }

                override fun fatalError(e: SAXParseException) {
                    if (problem == null) problem = describe(e)
                }
            })
            builder.parse(InputSource(StringReader(text)))
            problem
        } catch (e: SAXParseException) {
            describe(e)
        } catch (e: Exception) {
            e.message ?: "XML 解析失败"
        }
    }

    /**
     * 校验用的 DOM 工厂：只做「格式良好」判断，实体一律不展开。
     *
     * 逐个 `setFeature` / 逐个属性 setter 都包 `runCatching`：Android 的 `DocumentBuilderFactory`
     * （Expat 系）与桌面 JDK（Xerces）支持的开关集合不一样，`DocumentBuilderFactory` 的默认实现
     * 对不认识的属性**直接抛 `UnsupportedOperationException`**。这些异常不能冒到 [validateXml] 的
     * `catch (e: Exception)` 里 —— 那会把「加固项不支持」误报成「解析失败」，该平台所有 XML 校验
     * 全部假红。不支持的开关跳过，剩下的照样生效。
     *
     * 刻意**不**开 `disallow-doctype-decl`：带 `<!DOCTYPE …>` 的 XML（SVG / XHTML / 各种导出文件）
     * 是合法且格式良好的，直接拒绝会让「校验语法」对这些文件给出错误结论。真正要防的是
     * **实体展开**，而这一点由 [XML_FEATURES] + `isExpandEntityReferences = false` 覆盖。
     */
    internal fun secureXmlFactory(): DocumentBuilderFactory =
        hardenXmlFactory(DocumentBuilderFactory.newInstance())

    /**
     * 把加固开关应用到任意 factory 上（**不抛**）：平台不认识的项跳过。
     *
     * 单独抽出来是为了能被单测用一个「所有 setter 都抛 UnsupportedOperationException」的
     * factory 替身验证（见 `EditorValidateTest`）—— 否则这段代码在桌面 JDK 上永远走不到 catch 分支。
     */
    internal fun hardenXmlFactory(factory: DocumentBuilderFactory): DocumentBuilderFactory {
        // 命名空间解析不影响「格式良好」判定，只影响层级；不支持就沿用默认值
        runCatching { factory.isNamespaceAware = false }
        // 实体引用保留为节点、不展开内容：内部实体就是内存放大的入口。
        // 这个 setter 在部分平台实现里会抛 UnsupportedOperationException（见上方 KDoc）。
        runCatching { factory.isExpandEntityReferences = false }
        XML_FEATURES.forEach { (name, value) ->
            runCatching { factory.setFeature(name, value) }
        }
        return factory
    }

    private fun describe(e: SAXParseException): String =
        (e.message ?: "XML 解析失败") + "（第 ${e.lineNumber} 行，第 ${e.columnNumber} 列）"
}

/**
 * XML 校验的加固开关清单（feature 名 → 开关值）。
 *
 * 单独列成常量：`setFeature` 的失败被 `runCatching` 吞掉，所以「到底试图开过哪些」必须能被
 * 单测核对，否则注释说「已加固」而实际一个都没生效时没人发现（见 `EditorValidateTest`）。
 */
internal val XML_FEATURES: List<Pair<String, Boolean>> = listOf(
    javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING to true,
    "http://xml.org/sax/features/external-general-entities" to false,
    "http://xml.org/sax/features/external-parameter-entities" to false,
    "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
)
