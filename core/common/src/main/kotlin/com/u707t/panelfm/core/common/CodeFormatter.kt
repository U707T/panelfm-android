package com.u707t.panelfm.core.common

/**
 * 「格式化代码」（复刻 MT 编辑器菜单 `0x7f0e001b` 的「格式化代码」`0x7f110411`）。
 *
 * 本项目只做**文件管理 + 预览**，不做完整的语言工具链，所以这里只覆盖
 * 两种「结构清晰、格式化无歧义」的格式：
 *  - **JSON**：按缩进重排（字符串字面量内的括号/逗号不参与）
 *  - **XML**：按标签深度重排（`<pre>` / CDATA / 注释 / 自闭合 / 属性原样保留）
 *
 * 其余语言返回 null（UI 侧提示「暂不支持该语言的格式化」，不静默失败）。
 */
object CodeFormatter {

    /** 单次格式化的硬上限（输入 / 输出都按它封顶）：调用方可以放宽预算，但不能无边界。 */
    private const val MAX_BUDGET_CHARS = 16 * 1024 * 1024

    /** 该语言是否支持格式化 */
    fun supports(language: String): Boolean = language.lowercase() in setOf("json", "xml")

    /**
     * 格式化入口；失败（语法不合法 / 超出预算）或语言不支持返回 null。
     *
     * [maxInputChars] / [maxOutputChars] 默认沿用安全的小预算；编辑器在后台线程处理大文件时
     * 会显式放宽（见 `FORMAT_INPUT_LIMIT_CHARS`），但最终仍受 [MAX_BUDGET_CHARS] 封顶。
     */
    fun format(
        text: String,
        language: String,
        maxInputChars: Int = 1024 * 1024,
        maxOutputChars: Int = 1024 * 1024,
    ): String? = when (language.lowercase()) {
        "json" -> runCatching {
            formatJson(text, maxInputChars = maxInputChars, maxOutputChars = maxOutputChars)
        }.getOrNull()
        "xml" -> runCatching {
            formatXml(text, maxInputChars = maxInputChars, maxOutputChars = maxOutputChars)
        }.getOrNull()
        else -> null
    }

    // ------------------------------------------------------------------ JSON

    /**
     * JSON 缩进重排（2 空格）。
     * 只按字符扫描，不解析结构 —— 因此**不会**破坏字符串里的 `{}[],:`。
     */
    fun formatJson(
        text: String,
        indentUnit: String = "  ",
        maxDepth: Int = 128,
        maxOutputChars: Int = 1024 * 1024,
        maxInputChars: Int = 1024 * 1024,
        checkCancelled: () -> Unit = {},
    ): String {
        require(maxDepth in 1..128)
        require(maxOutputChars in 1..MAX_BUDGET_CHARS && maxInputChars in 1..MAX_BUDGET_CHARS)
        require(text.length <= maxInputChars) { "JSON 输入超过格式化预算" }
        val brackets = ArrayDeque<Char>()
        val sb = StringBuilder()
        var depth = 0
        var inString = false
        var escaped = false
        var i = 0
        val n = text.length

        fun newline() {
            require(sb.length.toLong() + 1 + depth.toLong() * indentUnit.length <= maxOutputChars) {
                "JSON 格式化输出超过预算"
            }
            sb.append('\n')
            repeat(depth) { sb.append(indentUnit) }
        }

        while (i < n) {
            if (i % 256 == 0) checkCancelled()
            val c = text[i]
            when {
                inString -> {
                    sb.append(c)
                    when {
                        escaped -> escaped = false
                        c == '\\' -> escaped = true
                        c == '"' -> inString = false
                    }
                }
                c == '"' -> {
                    inString = true
                    sb.append(c)
                }
                c == '{' || c == '[' -> {
                    // 空的 {} / [] 不换行
                    require(brackets.size < maxDepth) { "JSON 嵌套超过 $maxDepth 层上限" }
                    brackets.addLast(c)
                    val next = nextNonSpace(text, i + 1)
                    sb.append(c)
                    depth++
                    if (next < n && (text[next] == '}' || text[next] == ']')) {
                        // 空容器：跳到闭合符由后续分支处理
                    } else {
                        newline()
                    }
                }
                c == '}' || c == ']' -> {
                    val expected = if (c == '}') '{' else '['
                    require(brackets.removeLastOrNull() == expected) { "JSON 括号不匹配" }
                    val prev = prevNonSpace(text, i - 1)
                    depth = (depth - 1).coerceAtLeast(0)
                    if (prev >= 0 && (text[prev] == '{' || text[prev] == '[')) {
                        sb.append(c)
                    } else {
                        newline()
                        sb.append(c)
                    }
                }
                c == ',' -> {
                    sb.append(c)
                    newline()
                }
                c == ':' -> sb.append(": ")
                c == ' ' || c == '\t' || c == '\n' || c == '\r' -> {
                    // 丢弃原有空白（由格式化重新生成）
                }
                else -> sb.append(c)
            }
            require(sb.length <= maxOutputChars) { "JSON 格式化输出超过预算" }
            i++
        }
        require(!inString && brackets.isEmpty()) { "JSON 字符串或括号未闭合" }
        checkCancelled()
        return sb.toString().trimEnd()
    }

    private fun nextNonSpace(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    private fun prevNonSpace(text: String, from: Int): Int {
        var i = from
        while (i >= 0 && text[i].isWhitespace()) i--
        return i
    }

    // ------------------------------------------------------------------ XML

    /**
     * XML 缩进重排（2 空格）。
     * 原样保留：XML 声明、注释、CDATA、DOCTYPE、属性与文本节点内容。
     * 不做属性换行（MT 也不做）。
     *
     * 「开标签 + 文本 + 对应闭标签」会**合并到一行**（`<b>t</b>`），与 MT / 常见格式化器一致；
     * 仅排版没有现存文本节点的元素容器；混合内容 / xml:space / CDATA / DTD 保留原文。
     *
     * 判定「有文本节点」的口径（见下面的 when）：**只含换行**的空白（标签之间的缩进）算排版、
     * 不算内容 —— 否则一个已经缩进过的 XML 会被当成混合内容原样返回（点「格式化」静默无效）；
     * 而**不含换行**的纯空白是 inline 词间空格（`<span>a</span> <span>b</span>`），算内容 ——
     * 把它当排版丢掉，等于把 `<p><span>a</span> <span>b</span></p>` 重排成两行、吞掉词间空格，
     * 那是改字而不是排版。
     */
    fun formatXml(
        text: String,
        indentUnit: String = "  ",
        maxOutputChars: Int = 1024 * 1024,
        maxInputChars: Int = 1024 * 1024,
    ): String {
        require(maxOutputChars in 1..MAX_BUDGET_CHARS && maxInputChars in 1..MAX_BUDGET_CHARS)
        require(text.length <= maxInputChars) { "XML 输入超过格式化预算" }
        // Without a schema, mixed content / xml:space / DTD / CDATA cannot be
        // re-indented safely. Keep the exact original document in these cases.
        if (text.contains("xml:space") || text.contains("<!DOCTYPE", ignoreCase = true) ||
            text.contains("<![CDATA[")) return text
        val rawTokens = tokenizeXml(text)
        data class Content(var child: Boolean = false, var text: Boolean = false)
        val stack = ArrayDeque<Content>()
        for (token in rawTokens) {
            when {
                token.startsWith("</") -> {
                    val content = stack.removeLastOrNull() ?: return text
                    if (content.child && content.text) return text
                }
                token.startsWith("<?") || token.startsWith("<!") -> {
                    // Comments / PI alongside text also belong to mixed content.
                    stack.lastOrNull()?.child = true
                }
                token.startsWith("<") -> {
                    stack.lastOrNull()?.child = true
                    if (!token.endsWith("/>")) stack.addLast(Content())
                    if (stack.size > 128) return text
                }
                // 有实际字符的文本节点：算内容
                token.isNotBlank() -> stack.lastOrNull()?.let { it.text = true }
                // 纯空白文本节点要看「里面有没有换行」：含换行 = 标签之间的缩进排版，可以重排；
                // 不含换行 = inline 词间空格（`<span>a</span> <span>b</span>`），那是内容，
                // 重排时把它丢掉会改变渲染结果（词之间粘在一起），所以按文本节点处理。
                token.contains('\n') -> Unit
                else -> stack.lastOrNull()?.let { it.text = true }
            }
        }
        if (stack.isNotEmpty()) return text
        val tokens = mergeInlineText(rawTokens)
        val sb = StringBuilder()
        var depth = 0
        var first = true
        tokens.forEach { tok ->
            val raw = tok
            if (sb.length.toLong() + raw.length + depth.toLong() * indentUnit.length + 1 > maxOutputChars) {
                throw IllegalArgumentException("XML 格式化输出超过预算")
            }
            if (raw.isBlank()) return@forEach
            val isClose = raw.startsWith("</")
            val isSelfClose = raw.endsWith("/>")
            val isDecl = raw.startsWith("<?") || raw.startsWith("<!")
            // 已合并的 `<b>t</b>` 是自平衡的：不再改变缩进深度
            val balanced = !isClose && raw.contains("</")
            if (isClose) depth = (depth - 1).coerceAtLeast(0)
            if (!first) sb.append('\n')
            first = false
            repeat(depth) { sb.append(indentUnit) }
            sb.append(raw)
            if (!isClose && !isSelfClose && !isDecl && !balanced && raw.startsWith("<")) depth++
        }
        return sb.toString()
    }

    /** 把「开标签 + 纯文本 + 对应闭标签」合成一个 token（`<b>t</b>` 不拆行） */
    private fun mergeInlineText(tokens: List<String>): List<String> {
        val out = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val cur = tokens[i]
            val isOpen = cur.startsWith("<") && !cur.startsWith("</") && !cur.startsWith("<?") &&
                !cur.startsWith("<!") && !cur.endsWith("/>")
            if (isOpen && i + 1 < tokens.size && tokens[i + 1].startsWith("</")) {
                out.add(cur + tokens[i + 1])
                i += 2
            } else if (isOpen && i + 2 < tokens.size &&
                !tokens[i + 1].startsWith("<") &&
                tokens[i + 2].startsWith("</")
            ) {
                out.add(cur + tokens[i + 1] + tokens[i + 2])
                i += 3
            } else {
                out.add(cur)
                i++
            }
        }
        return out
    }

    /** 把 XML 切成「标签 / 文本节点」序列（保留 CDATA / 注释 / 声明整体） */
    private fun tokenizeXml(text: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        val n = text.length
        val buf = StringBuilder()

        fun flushText() {
            if (buf.isNotEmpty()) out.add(buf.toString())
            buf.clear()
        }

        while (i < n) {
            when {
                text.startsWith("<!--", i) -> {
                    flushText()
                    val end = text.indexOf("-->", i)
                    val stop = if (end < 0) n else end + 3
                    out.add(text.substring(i, stop))
                    i = stop
                }
                text.startsWith("<![CDATA[", i) -> {
                    flushText()
                    val end = text.indexOf("]]>", i)
                    val stop = if (end < 0) n else end + 3
                    out.add(text.substring(i, stop))
                    i = stop
                }
                text[i] == '<' -> {
                    flushText()
                    // 找到标签结束的 '>'（跳过引号内的 '>'）
                    var j = i + 1
                    var quote: Char? = null
                    while (j < n) {
                        val c = text[j]
                        when {
                            quote != null -> if (c == quote) quote = null
                            c == '"' || c == '\'' -> quote = c
                            c == '>' -> break
                        }
                        j++
                    }
                    val stop = (j + 1).coerceAtMost(n)
                    out.add(text.substring(i, stop))
                    i = stop
                }
                else -> {
                    buf.append(text[i])
                    i++
                }
            }
        }
        flushText()
        return out
    }
}
