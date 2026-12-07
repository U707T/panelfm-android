package com.u707t.panelfm.ui.editor

import org.junit.Assert.*
import org.junit.Test

/**
 * 「整篇操作」体积口径与编辑器边界兜底（v2.8.8 起，v2.8.9 补压缩包内更保守的上限与 Error 兜底）。
 *
 * 这里的函数都被 `EditorScreen` 直接调用：口径 / 文案 / OOM 分类错了，用户看到的就是
 * 「点格式化闪退」或「明明超限却说 JSON 无效」。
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

    // ------------------------------------------------------------------ 压缩包内更保守的口径

    @Test fun `archive limits are tighter but still ordered`() {
        assertTrue(wholeTextOpLimitChars(true) < wholeTextOpLimitChars(false))
        assertTrue(formatInputLimitChars(true) < formatInputLimitChars(false))
        assertTrue(formatOutputLimitChars(true) < formatOutputLimitChars(false))
        assertTrue(formatInputLimitChars(true) <= formatOutputLimitChars(true))
        assertTrue(formatOutputLimitChars(true) <= wholeTextOpLimitChars(true))
        assertTrue(formatOutputLimitChars(false) <= WHOLE_TEXT_OP_LIMIT_CHARS)
    }

    @Test fun `archive open refusal only fires above the archive limit`() {
        assertNull(archiveOpenRefusal(-1))
        assertNull(archiveOpenRefusal(ARCHIVE_OPEN_LIMIT_BYTES))
        val refused = archiveOpenRefusal(ARCHIVE_OPEN_LIMIT_BYTES + 1)
        assertNotNull(refused)
        assertTrue(refused!!.contains("解压"))
    }

    @Test fun `open refusal picks the archive limit only inside an archive`() {
        val plainLimit = 64L * 1024 * 1024
        assertNull(editorOpenRefusal(-1, inArchive = true, plainLimit))
        assertNull(editorOpenRefusal(1_000, inArchive = false, plainLimit))
        assertNull(editorOpenRefusal(1_000_000, inArchive = true, plainLimit))
        assertNotNull(editorOpenRefusal(plainLimit + 1, inArchive = false, plainLimit))
        assertNotNull(editorOpenRefusal(ARCHIVE_OPEN_LIMIT_BYTES + 1, inArchive = true, plainLimit))
    }

    @Test fun `archive whole-text refusal explains why and suggests unpacking`() {
        val message = wholeTextOpRefusal(ARCHIVE_WHOLE_TEXT_OP_LIMIT_CHARS + 1, "格式化代码", inArchive = true)
        assertNotNull(message)
        assertTrue(message!!.contains("压缩包内"))
        assertTrue(message.contains("解压"))
    }

    // ------------------------------------------------------------------ 后台计算 / 边界兜底

    @Test fun `whole-text compute keeps CRLF and separates failure from OOM`() {
        val ok = wholeTextOutcome("a\r\nb") { it.replace("a", "x") }
        assertEquals("x\r\nb", (ok as WholeTextOutcome.Computed).text)
        assertTrue(wholeTextOutcome("x") { null } is WholeTextOutcome.Failed)
        assertTrue(wholeTextOutcome("x") { throw OutOfMemoryError("oom") } is WholeTextOutcome.OutOfMemory)
        // 普通异常要保留原因（格式化预算 / 语法错误会走到这里）
        val failed = wholeTextOutcome("x") { throw IllegalArgumentException("JSON 输入超过格式化预算") }
        assertEquals("JSON 输入超过格式化预算", (failed as WholeTextOutcome.Failed).error?.message)
    }

    @Test fun `out of memory reason suggests unpacking inside archives`() {
        val oom = OutOfMemoryError("boom")
        val archive = failureReason(oom, 3_000_000, inArchive = true)
        assertTrue(archive.contains("内存不足"))
        assertTrue(archive.contains("解压"))
        assertFalse(failureReason(oom, 10, inArchive = false).contains("解压"))
        assertEquals("磁盘已满", failureReason(java.io.IOException("磁盘已满"), 1, inArchive = false))
        assertTrue(saveFailureReason(oom, 5).contains("内存不足"))
        assertTrue(editorFailureText("格式化代码", oom, 5, inArchive = true).startsWith("「格式化代码」失败"))
    }

    @Test fun `editor failure extra records operation size and archive flag`() {
        val extra = editorFailureExtra("format", 1234, inArchive = true, fileSize = 99L)
        assertTrue(extra.contains("op=format"))
        assertTrue(extra.contains("chars=1234"))
        assertTrue(extra.contains("archive=true"))
        assertTrue(extra.contains("fileSize=99"))
    }

    @Test fun `editor boundary catches errors but lets cancellation through`() {
        assertTrue(runEditorSafe { throw OutOfMemoryError("boom") }.isFailure)
        assertEquals(1, runEditorSafe { 1 }.getOrThrow())
        var cancelled = false
        try {
            runEditorSafe<Int> { throw java.util.concurrent.CancellationException("stop") }
        } catch (e: java.util.concurrent.CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}
