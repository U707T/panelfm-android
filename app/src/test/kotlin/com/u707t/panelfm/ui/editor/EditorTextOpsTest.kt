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
        // 出路只能是「把文档变小」：把「查找替换」当出路会撞进同一类主线程整篇替换
        assertTrue(message.contains("拆分"))
        assertFalse(message.contains("查找替换"))
    }

    // ------------------------------------------------------------------ 全部替换的体积门禁

    @Test fun `replace all is refused instead of running on an oversized document`() {
        // 口径与整篇重写类操作一致：上限以内照常执行
        assertNull(replaceAllRefusal(0))
        assertNull(replaceAllRefusal(WHOLE_TEXT_OP_LIMIT_CHARS))
        // 超限：返回可直接展示的拒绝对话，而不是让 searcher 在主线程整篇替换
        val refused = replaceAllRefusal(WHOLE_TEXT_OP_LIMIT_CHARS + 1)
        assertNotNull(refused)
        assertTrue(refused!!.contains("全部替换"))
        assertTrue(refused.contains((WHOLE_TEXT_OP_LIMIT_CHARS + 1).toString()))
        assertFalse(refused.contains("查找替换"))
        // 压缩包内取更保守的上限，并说明「先解压」
        val archive = replaceAllRefusal(ARCHIVE_WHOLE_TEXT_OP_LIMIT_CHARS + 1, inArchive = true)
        assertNotNull(archive)
        assertTrue(archive!!.contains("解压"))
        assertNull(replaceAllRefusal(ARCHIVE_WHOLE_TEXT_OP_LIMIT_CHARS, inArchive = true))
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

    // ------------------------------------------------------------------ 保存前 .bak 备份的轮换

    @Test fun `save backups rotate instead of piling up on every save`() {
        val name = "notes.txt"
        // 连续保存三次之后：.bak / .bak.2 / .bak.3 都在，再保存一次不能再多一份
        val existing = (1..BACKUP_KEEP_COUNT).map { backupNameAt(name, it) }
        val plan = backupRotationPlan(name, existing)
        assertEquals("notes.txt.bak", plan.target)
        // 只为腾空改命目标位删最老的一代，其余依次后移（倒序执行才不互相覆盖）
        assertEquals(listOf("notes.txt.bak.3"), plan.removeBeforeShift)
        assertEquals(
            listOf("notes.txt.bak.2" to "notes.txt.bak.3", "notes.txt.bak" to "notes.txt.bak.2"),
            plan.shifts,
        )
        // 这一轮没有溢出代 / legacy 备份：新备份写完之后无需再删任何东西
        assertTrue(plan.removeAfterWrite.isEmpty())
        // 落盘后目录里仍只剩 N 份（不含源文件本身）
        val after = (existing.toSet() - plan.removeBeforeShift.toSet() - plan.shifts.map { it.first }.toSet()) +
            plan.shifts.map { it.second } + plan.target
        assertEquals(BACKUP_KEEP_COUNT, after.size)
        // 名字不带空格 / 括号：列表里不会像是用户自己的文件
        assertFalse(plan.target.contains(' '))
        assertTrue(plan.shifts.none { it.second.contains('(') })
    }

    @Test fun `first save writes one backup and removes nothing`() {
        val plan = backupRotationPlan("notes.txt", emptyList())
        assertEquals("notes.txt.bak", plan.target)
        assertTrue(plan.removeBeforeShift.isEmpty())
        assertTrue(plan.removeAfterWrite.isEmpty())
        assertTrue(plan.shifts.isEmpty())
    }

    @Test fun `legacy numbered backups left by uniqueChild are cleaned up after the write`() {
        val name = "notes.txt"
        // 旧实现每保存一次就多一份「notes.txt.bak (1)」「notes.txt.bak (2)」…
        val existing = listOf("notes.txt.bak (1)", "notes.txt.bak (2)", "$name.bak.7")
        val plan = backupRotationPlan(name, existing)
        assertTrue(plan.removeAfterWrite.contains("notes.txt.bak (1)"))
        assertTrue(plan.removeAfterWrite.contains("notes.txt.bak (2)"))
        assertTrue(plan.removeAfterWrite.contains("$name.bak.7"))
        // 与源文件本身同名的无关文件不在清理范围内
        assertFalse(plan.removeAfterWrite.contains("notes.txt"))
        assertFalse(plan.removeAfterWrite.contains("other.txt.bak (1)"))
    }

    @Test fun `failed new backup write keeps the historical backups on disk`() {
        val name = "notes.txt"
        val existing = listOf(
            backupNameAt(name, 1),
            backupNameAt(name, 2),
            backupNameAt(name, 3),
            "$name.bak (1)",
        )
        val plan = backupRotationPlan(name, existing)
        // 「写入前删除」只允许碰改命目标位那一份：legacy 历史备份绝不能进这个集合
        assertFalse(plan.removeBeforeShift.contains("$name.bak (1)"))
        assertFalse(plan.removeBeforeShift.contains(backupNameAt(name, 1)))
        assertFalse(plan.removeBeforeShift.contains(backupNameAt(name, 2)))
        // 模拟「删除 + 改命都做完，但写新备份失败」：历史备份必须还在（只是挪了一代）
        val after = (existing.toSet() - plan.removeBeforeShift.toSet() - plan.shifts.map { it.first }.toSet()) +
            plan.shifts.map { it.second }
        assertTrue(after.contains(backupNameAt(name, 2)))
        assertTrue(after.contains(backupNameAt(name, 3)))
        assertTrue(after.contains("$name.bak (1)"))
        // legacy / 溢出代只在新备份落盘后才清
        assertTrue(plan.removeAfterWrite.contains("$name.bak (1)"))
    }
}
