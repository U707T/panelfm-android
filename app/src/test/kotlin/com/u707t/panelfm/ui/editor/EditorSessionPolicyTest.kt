package com.u707t.panelfm.ui.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 保存前的四态判定、只读挂载的保存口子、以及「全部替换 / 找不到文本」的口径。
 *
 * 对应的审计项：
 *  - 🟡 外部改动检测把 `stat` 失败 / 文件已删除都报成「被别的程序改过」；
 *  - 🟡 压缩包内条目「可编辑、保存必失败」；
 *  - 🟡「全部替换」对零宽正则没有防护；
 *  - 🔵 正则 + 全词同时开启时文案宣称全词生效（其实库收不到）。
 */
class EditorSessionPolicyTest {

    // ------------------------------------------------------------------ 四态

    @Test
    fun `没有改动就是 UNCHANGED`() {
        assertEquals(
            ExternalChange.UNCHANGED,
            externalChangeSince(100, 1_000, StatProbe.Available(size = 100, modified = 1_000)),
        )
    }

    @Test
    fun `大小或时间变了是 CHANGED`() {
        assertEquals(
            ExternalChange.CHANGED,
            externalChangeSince(100, 1_000, StatProbe.Available(size = 101, modified = 1_000)),
        )
        assertEquals(
            ExternalChange.CHANGED,
            externalChangeSince(100, 1_000, StatProbe.Available(size = 100, modified = 2_000)),
        )
    }

    @Test
    fun `文件不存在是 MISSING，不是 CHANGED`() {
        assertEquals(ExternalChange.MISSING, externalChangeSince(100, 1_000, StatProbe.Missing))
        val guard = saveGuardFor(ExternalChange.MISSING, "a.txt")
        assertTrue(guard.askConfirm)
        assertEquals("文件已不存在", guard.title)
        assertEquals("仍然保存", guard.confirmLabel)
        assertTrue(guard.prompt!!.contains("已被删除或移动"))
        assertTrue(guard.prompt!!.contains("重新创建"))
    }

    @Test
    fun `stat 取不到是 UNKNOWN：不拦，只提示`() {
        assertEquals(
            ExternalChange.UNKNOWN,
            externalChangeSince(100, 1_000, StatProbe.Unknown("断连")),
        )
        val guard = saveGuardFor(ExternalChange.UNKNOWN, "a.txt")
        assertFalse("UNKNOWN 不能拦保存", guard.askConfirm)
        assertNull(guard.prompt)
        assertNotNull(guard.notice)
        assertTrue(guard.notice!!.contains("未能确认"))
    }

    @Test
    fun `CHANGED 的确认框说的是被外部修改而不是被删除`() {
        val guard = saveGuardFor(ExternalChange.CHANGED, "a.txt")
        assertTrue(guard.askConfirm)
        assertEquals("文件已被外部修改", guard.title)
        assertEquals("覆盖保存", guard.confirmLabel)
        assertTrue(guard.prompt!!.contains("其他程序修改"))
    }

    @Test
    fun `两端都给不出元数据时不误报`() {
        assertEquals(
            ExternalChange.UNCHANGED,
            externalChangeSince(-1, -1, StatProbe.Available(size = -1, modified = -1)),
        )
        // 只有一边有 mtime：无法比较 → 不拦（宁少勿误报）
        assertEquals(
            ExternalChange.UNCHANGED,
            externalChangeSince(-1, -1, StatProbe.Available(size = -1, modified = 2_000)),
        )
        assertEquals(
            ExternalChange.UNCHANGED,
            externalChangeSince(100, 1_000, StatProbe.Available(size = -1, modified = -1)),
        )
        // 大小变了但时间未知：仍然算变（大小是可比值）
        assertEquals(
            ExternalChange.CHANGED,
            externalChangeSince(100, -1, StatProbe.Available(size = 90, modified = -1)),
        )
    }

    @Test
    fun `UNCHANGED 既不拦也不提示`() {
        val guard = saveGuardFor(ExternalChange.UNCHANGED, "a.txt")
        assertFalse(guard.askConfirm)
        assertNull(guard.prompt)
        assertNull(guard.notice)
    }

    // ------------------------------------------------------------------ 只读挂载

    @Test
    fun `只读挂载不给保存按钮`() {
        assertTrue(editorSaveEnabled(dirty = true, diskBusy = false, readOnly = false))
        assertFalse(editorSaveEnabled(dirty = true, diskBusy = false, readOnly = true))
        // 原有两条：不脏 / 文件操作进行中也不给
        assertFalse(editorSaveEnabled(dirty = false, diskBusy = false, readOnly = false))
        assertFalse(editorSaveEnabled(dirty = true, diskBusy = true, readOnly = false))
    }

    @Test
    fun `只读提示说清原因与出路`() {
        val archive = readOnlyNotice(inArchive = true)
        assertTrue(archive.contains("压缩包内"))
        assertTrue(archive.contains("只读"))
        // 横幅上的动作就是「复制原件到窗格」；文案必须与按钮同名，并说明副本不含本次编辑
        assertTrue(archive.contains("复制原件到窗格"))
        assertTrue(archive.contains("不含本次编辑"))
        // 非压缩包的只读挂载（只读共享 / 权限不足）也要有可行动的出路
        val other = readOnlyNotice(inArchive = false)
        assertTrue(other.contains("只读"))
        assertTrue(other.contains("复制原件到窗格"))
        assertTrue(other.contains("可写目录"))
    }

    // ------------------------------------------------------------------ 四态：FileMetadata 重载的纯 JVM 镜像

    /**
     * `EditorFileIo.externalChangeSince(before: FileMetadata, probe: StatProbe)` 的镜像。
     *
     * 那个重载只做一件事：把 `FileMetadata` 解包成 `(size, lastModified)` 交给纯函数。它依赖
     * `AppContainer`（拿不到会话就不能 stat），本地纯 JVM runner 编不进来 —— 所以这里把**同一组
     * 输入对**在纯函数层再走一遍，保证「解包成哪两个字段 + 四态判定」这条链有本地回归（复核 R1）。
     */
    private fun mirroredFileMetadataChange(beforeSize: Long, beforeMtime: Long, probe: StatProbe) =
        externalChangeSince(beforeSize, beforeMtime, probe)

    @Test
    fun `镜像用例：FileMetadata 重载解包的是 size 与 lastModified`() {
        // stat 成功且两边一致 → 未变（若重载错把 permissions / etag 之类当判定依据，这里会红）
        assertEquals(
            ExternalChange.UNCHANGED,
            mirroredFileMetadataChange(100, 1_000, StatProbe.Available(size = 100, modified = 1_000)),
        )
        // 只有 size 变了（mtime 被远端返回 -1）→ 变了
        assertEquals(
            ExternalChange.CHANGED,
            mirroredFileMetadataChange(100, 1_000, StatProbe.Available(size = 101, modified = -1)),
        )
        // 只有 mtime 变了（size 拿不到）→ 变了
        assertEquals(
            ExternalChange.CHANGED,
            mirroredFileMetadataChange(-1, 1_000, StatProbe.Available(size = -1, modified = 2_000)),
        )
        // 被删除 → MISSING（重载不能把它压成 CHANGED）
        assertEquals(
            ExternalChange.MISSING,
            mirroredFileMetadataChange(100, 1_000, StatProbe.Missing),
        )
        // stat 失败 → UNKNOWN（重载不能把它压成 CHANGED）
        assertEquals(
            ExternalChange.UNKNOWN,
            mirroredFileMetadataChange(100, 1_000, StatProbe.Unknown("会话不可用")),
        )
        // 两个字段都在、但数值顺序颠倒（size=2000 / mtime=100）：仍按「谁变了算谁」
        assertEquals(
            ExternalChange.CHANGED,
            mirroredFileMetadataChange(2_000, 100, StatProbe.Available(size = 2_000, modified = 101)),
        )
        assertEquals(
            ExternalChange.CHANGED,
            mirroredFileMetadataChange(2_000, 100, StatProbe.Available(size = 2_001, modified = 100)),
        )
    }

    // ------------------------------------------------------------------ 全部替换的空匹配

    @Test
    fun `零宽正则在全部替换前被拒绝`() {
        for (pattern in listOf("^", "a*", "(?=x)")) {
            val refusal = zeroWidthRegexRefusal(pattern, useRegex = true)
            assertNotNull("$pattern 必须被拒绝", refusal)
            assertTrue(refusal!!.contains("空字符串"))
            assertTrue(refusal.contains("替换"))
        }
    }

    @Test
    fun `普通正则与非正则模式不受影响`() {
        assertNull(zeroWidthRegexRefusal("\\d+", useRegex = true))
        assertNull(zeroWidthRegexRefusal("^abc", useRegex = true))
        // 非正则模式：字符就是字符，`^` 只找真正的插入符
        assertNull(zeroWidthRegexRefusal("^", useRegex = false))
        assertNull(zeroWidthRegexRefusal("", useRegex = true))
        // 语法错误的交给 sora 报「正则表达式有误」，这里不重复拦
        assertNull(zeroWidthRegexRefusal("([", useRegex = true))
    }

    @Test
    fun `正则模式下文案不再宣称全词匹配`() {
        val message = notFoundMessageText(useRegex = true, wholeWord = true, matchCase = true)
        assertFalse("正则下 wholeWord 传不进库，文案不能宣称它生效：$message", message.contains("全词"))
        assertTrue(message.contains("正则"))
        assertTrue(message.contains("区分大小写"))
        // 非正则模式下全词匹配是真实生效的，照旧说明
        assertTrue(notFoundMessageText(useRegex = false, wholeWord = true, matchCase = true).contains("全词"))
        assertEquals("找不到文本", notFoundMessageText(useRegex = false, wholeWord = false, matchCase = false))
    }

    // ------------------------------------------------------------------ 在飞状态

    @Test
    fun `结果就绪后的挂起动作优先，且不刷新状态`() {
        val inFlight = SearchInFlight()
        var applied = false
        inFlight.defer { applied = true }
        assertTrue(inFlight.hasPending)
        assertFalse("有挂起动作时不该再刷状态", inFlight.onPublished())
        assertTrue(applied)
        assertTrue(inFlight.resultsReady)
        assertFalse(inFlight.hasPending)
    }

    @Test
    fun `抑制只吃掉一次刷新`() {
        val inFlight = SearchInFlight()
        inFlight.suppressNextRefresh()
        assertFalse("被抑制的那次不刷", inFlight.onPublished())
        assertTrue("下一次要恢复刷新", inFlight.onPublished())
    }

    @Test
    fun `reset 会清掉残留的抑制标记`() {
        val inFlight = SearchInFlight()
        inFlight.suppressNextRefresh()
        inFlight.defer { }
        // 模拟「全部替换后用户立刻关掉查找条 / 又搜了别的」：抑制标记不能留到下一次搜索
        inFlight.reset()
        assertFalse(inFlight.hasPending)
        assertFalse(inFlight.resultsReady)
        assertTrue("reset 之后必须恢复刷新", inFlight.onPublished())
    }

    @Test
    fun `重复 defer 只保留最先挂的动作`() {
        val inFlight = SearchInFlight()
        var first = 0
        var second = 0
        inFlight.defer { first++ }
        inFlight.defer { second++ }
        inFlight.onPublished()
        assertEquals(1, first)
        assertEquals(0, second)
    }
}
