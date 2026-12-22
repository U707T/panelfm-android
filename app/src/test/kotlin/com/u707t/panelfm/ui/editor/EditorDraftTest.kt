package com.u707t.panelfm.ui.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 未保存草稿的口径（审计 🔴：Activity 重建 / 进程回收后正文与脏标记一起消失）。
 *
 * 这里锁四件事：
 *  - 草稿文件名由 uri 短哈希决定（同 uri 同草稿、不同 uri 不串）；
 *  - 什么时候提示恢复（新草稿 / 过期草稿 / 同 mtime / 拿不到源文件 mtime）；
 *  - 超限草稿不写也不恢复（与 `wholeTextOpLimitChars` 同一口径）；
 *  - 退到后台只在「有改动 + 没有整篇操作在跑」时落草稿。
 *
 * 文件读写在 `EditorScreen.writeDraft / offerDraft` 里（需要 Android cache 目录），
 * 判定逻辑全在这里，纯 JVM 可回归。
 */
class EditorDraftTest {

    private val limit = wholeTextOpLimitChars(inArchive = false)

    @Test
    fun `草稿名是 uri 的短哈希：同 uri 同名、不同 uri 不同名`() {
        val a1 = editorDraftFileName("local://emulated/0/Download/a.txt")
        val a2 = editorDraftFileName("local://emulated/0/Download/a.txt")
        val b = editorDraftFileName("local://emulated/0/Download/b.txt")
        val archive = editorDraftFileName("archive://zip/local%3A%2F%2Femulated%2F0%2Fx.zip!/a.txt")
        assertEquals(a1, a2)
        assertNotEquals(a1, b)
        assertNotEquals(a1, archive)
        // 短：16 位十六进制 + .txt，目录里一眼能看出是草稿，也不会超长
        assertEquals(20, a1.length)
        assertTrue(a1.endsWith(".txt"))
        assertTrue(a1.dropLast(4).all { it in "0123456789abcdef" })
    }

    @Test
    fun `草稿目录在 cache 下`() {
        // 用「路径后缀」断言而不是绝对路径语义：Windows 上跑单测时 `/data/...` 不是绝对路径
        val dir = editorDraftDir("/data/user/0/com.u707t.panelfm/cache")
        assertEquals("editor-draft", dir.name)
        assertTrue(dir.path.replace('\\', '/').endsWith("cache/editor-draft"))
    }

    @Test
    fun `比源文件新的草稿才提示恢复`() {
        // 草稿晚于源文件 → 问（源文件的 mtime 在保存后会前移，草稿更新说明内容还没落盘）
        assertEquals(
            DraftRestore.PROMPT,
            draftRestoreDecision(draftModified = 2_000, draftChars = 10, sourceModified = 1_000, limitChars = limit),
        )
    }

    @Test
    fun `过期草稿（源文件更新）与同 mtime 都不提示`() {
        // 源文件在草稿之后被保存过 → 草稿内容已经在文件里了
        assertEquals(
            DraftRestore.STALE,
            draftRestoreDecision(draftModified = 1_000, draftChars = 10, sourceModified = 2_000, limitChars = limit),
        )
        // 同 mtime：源文件至少一样新，不打扰用户（也顺手清掉）
        assertEquals(
            DraftRestore.STALE,
            draftRestoreDecision(draftModified = 1_000, draftChars = 10, sourceModified = 1_000, limitChars = limit),
        )
    }

    @Test
    fun `没有草稿或空草稿什么都不做`() {
        assertEquals(
            DraftRestore.NOTHING,
            draftRestoreDecision(draftModified = 0, draftChars = 10, sourceModified = 1_000, limitChars = limit),
        )
        assertEquals(
            DraftRestore.NOTHING,
            draftRestoreDecision(draftModified = 5_000, draftChars = 0, sourceModified = 1_000, limitChars = limit),
        )
    }

    @Test
    fun `源文件 mtime 拿不到时照样提示：宁可多问一句也不静默丢内容`() {
        assertEquals(
            DraftRestore.PROMPT,
            draftRestoreDecision(draftModified = 5_000, draftChars = 10, sourceModified = -1, limitChars = limit),
        )
    }

    @Test
    fun `超过整篇操作上限的草稿不恢复`() {
        assertEquals(
            DraftRestore.STALE,
            draftRestoreDecision(
                draftModified = 5_000,
                draftChars = limit + 1,
                sourceModified = 1_000,
                limitChars = limit,
            ),
        )
        // 正好等于上限仍然可以恢复（与 wholeTextOpRefusal 的「含上限」口径一致）
        assertEquals(
            DraftRestore.PROMPT,
            draftRestoreDecision(draftModified = 5_000, draftChars = limit, sourceModified = 1_000, limitChars = limit),
        )
    }

    @Test
    fun `超限不写：ON_STOP 上不做整篇快照`() {
        assertTrue(draftShouldWrite(dirty = true, textOpBusy = false, chars = 100, limitChars = limit))
        assertFalse(draftShouldWrite(dirty = true, textOpBusy = false, chars = limit + 1, limitChars = limit))
        // 没改动 / 整篇操作在跑 / 空文档都不写
        assertFalse(draftShouldWrite(dirty = false, textOpBusy = false, chars = 100, limitChars = limit))
        assertFalse(draftShouldWrite(dirty = true, textOpBusy = true, chars = 100, limitChars = limit))
        assertFalse(draftShouldWrite(dirty = true, textOpBusy = false, chars = 0, limitChars = limit))
    }

    @Test
    fun `压缩包内草稿的上限更保守`() {
        val archiveLimit = wholeTextOpLimitChars(inArchive = true)
        assertTrue(archiveLimit < limit)
        assertFalse(draftShouldWrite(dirty = true, textOpBusy = false, chars = archiveLimit + 1, limitChars = archiveLimit))
    }

    @Test
    fun `草稿时间可展示`() {
        // 只要求「能格式化出非空、不含异常文本」的结果（具体时区 / 语言由系统决定）
        val text = draftTimestampText(1_700_000_000_000L)
        assertTrue(text.isNotEmpty())
        assertFalse(text.contains("Exception"))
    }
}
