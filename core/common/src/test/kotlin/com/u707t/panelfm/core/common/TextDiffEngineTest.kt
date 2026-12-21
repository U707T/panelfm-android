package com.u707t.panelfm.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 对比引擎：MT「忽略」四档 + 区分大小写 + 行号语义（复刻 0x7f0e000a） */
class TextDiffEngineTest {

    private fun kinds(r: TextDiffEngine.DiffResult) = r.lines.map { it.kind }

    @Test
    fun `不忽略时按原文比较`() {
        val r = TextDiffEngine.diff("a\n b", "a\nb")
        assertEquals(listOf(DiffLineKind.SAME, DiffLineKind.REMOVE, DiffLineKind.ADD), kinds(r))
        assertEquals(1, r.added)
        assertEquals(1, r.removed)
    }

    @Test
    fun `行尾换行产生的空行两侧都算未变`() {
        val r = TextDiffEngine.diff("a\n", "a\n")
        assertEquals(listOf(DiffLineKind.SAME, DiffLineKind.SAME), kinds(r))
    }

    @Test
    fun `忽略首尾空格后视为相同`() {
        val r = TextDiffEngine.diff("a\n  b  ", "a\nb", ignore = DiffIgnore.TRIM)
        assertEquals(2, r.sameCount)
        assertEquals(0, r.added + r.removed)
    }

    @Test
    fun `忽略全部空格后行内空格差异不算差异`() {
        val r = TextDiffEngine.diff("x = 1", "x=1", ignore = DiffIgnore.ALL_SPACES)
        assertEquals(1, r.sameCount)
    }

    @Test
    fun `忽略空格和空行会丢掉空行但保留原文行号`() {
        val r = TextDiffEngine.diff("a\n\nb", "a\nb", ignore = DiffIgnore.SPACES_AND_BLANK)
        assertEquals(0, r.added + r.removed)
        assertEquals(listOf(1, 3), r.lines.map { it.leftNo })
    }

    @Test
    fun `默认区分大小写`() {
        val r = TextDiffEngine.diff("Abc", "abc")
        assertEquals(1, r.removed)
        assertEquals(1, r.added)
    }

    @Test
    fun `关闭区分大小写后视为相同`() {
        val r = TextDiffEngine.diff("Abc", "abc", caseSensitive = false)
        assertEquals(1, r.sameCount)
    }

    @Test
    fun `展示的始终是原文而不是归一化后的文本`() {
        val r = TextDiffEngine.diff("  keep  ", "  keep  ", ignore = DiffIgnore.ALL_SPACES)
        assertEquals("  keep  ", r.lines.first().text)
    }

    @Test
    fun `差异块数量用于上一个下一个差异`() {
        val r = TextDiffEngine.diff("a\nb\nc\nd", "a\nX\nc\nY")
        // b→X 与 d→Y 是两块（中间 c 相同）
        assertEquals(2, r.hunks.size)
    }

    @Test
    fun `大文件截断会被标记`() {
        val r = TextDiffEngine.diff("a\nb\nc", "a\nb", maxLines = 2)
        assertTrue(r.truncated)
    }

    // ---------------------------------------------------------------- CRLF（行尾 \r）

    @Test
    fun `CRLF 与 LF 的同内容不算差异`() {
        // 旧实现：NONE 档把行尾 '\r' 当内容，CRLF vs LF 每行都是「删一行 + 加一行」
        val r = TextDiffEngine.diff("a\r\nb\r\n", "a\nb\n")
        assertEquals(0, r.added + r.removed)
        assertEquals(3, r.sameCount)
    }

    @Test
    fun `CRLF 文件里的空行也能被忽略空行档丢掉`() {
        // "\r" 归一化后曾经不是空串，于是 CRLF 的空行一条都丢不掉
        val r = TextDiffEngine.diff("a\r\n\r\nb", "a\nb", ignore = DiffIgnore.SPACES_AND_BLANK)
        assertEquals(0, r.added + r.removed)
    }

    @Test
    fun `去掉行尾 CR 只影响比较 展示仍是原文`() {
        val r = TextDiffEngine.diff("a\r\nb", "a\nb")
        assertEquals("a\r", r.lines.first().text)
    }

    // ---------------------------------------------------------------- 差异块跳转

    @Test
    fun `差异块跳转在未选中时落到首块或末块`() {
        // -1 = 还没跳过任何块：下一个 → 首块（旧实现 0 是对的），上一个 → 末块（旧实现是 size-2）
        assertEquals(0, TextDiffEngine.hunkIndexAfter(-1, 1, 3))
        assertEquals(2, TextDiffEngine.hunkIndexAfter(-1, -1, 3))
        assertEquals(1, TextDiffEngine.hunkIndexAfter(-1, -1, 2))
        assertEquals(0, TextDiffEngine.hunkIndexAfter(-1, -1, 1))
    }

    @Test
    fun `差异块跳转环形回绕`() {
        assertEquals(1, TextDiffEngine.hunkIndexAfter(0, 1, 3))
        assertEquals(0, TextDiffEngine.hunkIndexAfter(2, 1, 3))
        assertEquals(2, TextDiffEngine.hunkIndexAfter(0, -1, 3))
        assertEquals(-1, TextDiffEngine.hunkIndexAfter(0, 1, 0))
    }
}
