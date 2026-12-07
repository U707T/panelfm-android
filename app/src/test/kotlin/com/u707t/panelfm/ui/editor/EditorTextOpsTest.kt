package com.u707t.panelfm.ui.editor

import org.junit.Assert.*
import org.junit.Test

/**
 * 「整篇操作」体积口径（v2.8.8）：计算搬后台后，主线程那次整篇替换仍要按字符数设上限。
 */
class EditorTextOpsTest {

    @Test fun `limit is inclusive and rejects nothing below it`() {
        assertNull(wholeTextOpRefusal(0, "格式化代码"))
        assertNull(wholeTextOpRefusal(WHOLE_TEXT_OP_LIMIT_CHARS, "格式化代码"))
    }

    @Test fun `one character over the limit is refused with an actionable message`() {
        val chars = WHOLE_TEXT_OP_LIMIT_CHARS + 1
        val message = wholeTextOpRefusal(chars, "格式化代码")
        assertNotNull(message)
        assertTrue(message!!.contains("格式化代码"))
        assertTrue(message.contains(chars.toString()))
        assertTrue(message.contains("查找替换"))
    }

    @Test fun `format budgets stay inside the whole-document limit`() {
        assertTrue(FORMAT_INPUT_LIMIT_CHARS < WHOLE_TEXT_OP_LIMIT_CHARS)
        // 缩进展开后输出比输入大，输出预算必须更宽，但仍受整篇上限约束
        assertTrue(FORMAT_OUTPUT_LIMIT_CHARS > FORMAT_INPUT_LIMIT_CHARS)
        assertTrue(FORMAT_OUTPUT_LIMIT_CHARS <= WHOLE_TEXT_OP_LIMIT_CHARS)
    }

    @Test fun `loading notice starts well before the operation limits`() {
        assertTrue(LOADING_NOTICE_CHARS > 0)
        assertTrue(LOADING_NOTICE_CHARS < FORMAT_INPUT_LIMIT_CHARS)
    }
}
