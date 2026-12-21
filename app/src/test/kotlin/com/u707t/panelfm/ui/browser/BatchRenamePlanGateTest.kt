package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 fix-browser2 🔵3：批量重命名的「执行窗口」与非法项阻断。
 *
 *  - a) 计划只在与当前输入键相等时才可用（否则视为「还在检查」）—— 旧实现用 plan + checking
 *    两个独立状态，会有一帧「新输入 + 旧计划」；这里把这条规则钉成纯函数 [RenamePlanState]。
 *  - b) 一项非法不再封锁整批：[BatchRename.Plan.acceptInvalid] 把非法项从计划里剔除，
 *    执行侧（见到非空 invalid 就整批拒绝）因此能正常跑到写操作。
 */
class BatchRenamePlanGateTest {

    private fun item(name: String) = FileMetadata(
        uri = VfsUri.of("local", "emulated", "/tmp/$name"),
        name = name,
        isDirectory = false,
        size = 10,
        lastModified = 1_700_000_000_000L,
    )

    // ---- a) 计划与输入键绑定 ------------------------------------------------

    @Test
    fun `计划只在输入键相等时可用`() {
        val keyA = RenamePlanKey(
            expression = "{P}",
            find = "",
            replace = "",
            useRegex = false,
            itemCount = 2,
            firstUri = "local://emulated/tmp/a.txt",
        )
        val keyB = keyA.copy(expression = "{P}{S}")
        val plan = BatchRename.Plan(unchanged = 2)

        val state = RenamePlanState(key = keyA, plan = plan)
        assertSame("键相等时必须交出这份计划", plan, state.usableFor(keyA))
        assertNull("输入改了 → 旧计划不可用（渲染/提交都按 checking 处理）", state.usableFor(keyB))
        // 其它维度单独变化也要失效：否则改了查找内容还能按旧结果执行
        assertNull(state.usableFor(keyA.copy(find = "a")))
        assertNull(state.usableFor(keyA.copy(replace = "b")))
        assertNull(state.usableFor(keyA.copy(useRegex = true)))
        assertNull(state.usableFor(keyA.copy(itemCount = 3)))
        assertNull(state.usableFor(keyA.copy(firstUri = "local://emulated/tmp/b.txt")))
    }

    @Test
    fun `还没算完的计划不可用（初值必须是 checking）`() {
        val key = RenamePlanKey("{P}", "", "", false, 1, "local://emulated/tmp/a.txt")
        assertNull(RenamePlanState().usableFor(key))
        // 有键没计划 / 有计划没键都不算「可用」
        assertNull(RenamePlanState(key = key, plan = null).usableFor(key))
        assertNull(RenamePlanState(key = null, plan = BatchRename.Plan()).usableFor(key))
    }

    // ---- b) 一项非法不封锁整批 ----------------------------------------------

    @Test
    fun `跳过非法项后计划可执行且条数留痕`() {
        // 254 字的名字 + "_x" + ".txt" = 256 > 255 → 这一项非法；另一项正常
        val tooLong = item("b".repeat(250) + ".txt")
        val plan = BatchRename.plan(listOf(item("ok.txt"), tooLong), "{P}_x{S}", "", "", false)
        assertEquals(listOf("ok_x.txt"), plan.entries.map { it.newName })
        assertEquals(1, plan.invalid.size)
        assertEquals("名字超过 255 个字符", plan.invalid.single().reason)
        // skipped 保持原语义：只数「这一批没被执行」的项（未改变 + 非法）
        assertEquals(1, plan.skipped)
        assertEquals(1, plan.skippedTotal)

        val executable = plan.acceptInvalid()
        assertTrue("非法项必须从提交集合里剔除", executable.invalid.isEmpty())
        // 要执行的那一项不受影响
        assertEquals(plan.entries, executable.entries)
        // skipped 不把「用户主动跳过的非法项」折进来（否则「另有 N 项未改变」会把它算成未改变），
        // 条数单独记在 skippedInvalid，合计走 skippedTotal
        assertEquals(0, executable.skipped)
        assertEquals(1, executable.skippedInvalid)
        assertEquals(1, executable.skippedTotal)
        assertEquals(0, executable.unchanged)
        // 幂等：重复点「跳过」不会把条数越加越多
        assertEquals(executable, executable.acceptInvalid())
    }

    @Test
    fun `skipped 不吞掉未改变与非法项的原语义`() {
        // 直接构造「一项未改变 + 一项非法」的计划（plan() 里这两类不会被同一条表达式同时产出）
        val tooLong = item("b".repeat(250) + ".txt")
        val plan = BatchRename.Plan(
            unchanged = 1,
            invalid = listOf(BatchRename.Invalid(tooLong, tooLong.name, "名字超过 255 个字符")),
        )
        // skipped = 未改变 1 + 非法 1；skippedInvalid 在用户没点「跳过」时仍是 0
        assertEquals(1, plan.unchanged)
        assertEquals(1, plan.invalid.size)
        assertEquals(2, plan.skipped)
        assertEquals(0, plan.skippedInvalid)
        assertEquals(2, plan.skippedTotal)
        // 跳过非法项之后：未改变仍是 1，skipped 只含它自己，非法条数挪到 skippedInvalid
        val executable = plan.acceptInvalid()
        assertEquals(1, executable.unchanged)
        assertEquals(1, executable.skipped)
        assertEquals(1, executable.skippedInvalid)
        assertEquals(2, executable.skippedTotal)
    }

    @Test
    fun `没有非法项时计划原样交回`() {
        val plan = BatchRename.plan(listOf(item("a.txt")), "{P}_x{S}", "", "", false)
        assertTrue(plan.invalid.isEmpty())
        assertSame(plan, plan.acceptInvalid())
        assertEquals(0, plan.skippedInvalid)
    }

    @Test
    fun `全部非法时跳过入口没有可执行项`() {
        val plan = BatchRename.plan(listOf(item("a.txt")), "a/b{P}{S}", "", "", false)
        assertEquals(1, plan.invalid.size)
        assertTrue(plan.entries.isEmpty())
        // 对话框据此不显示「跳过并执行」（其余 0 项时点了也没有意义）
        assertTrue(plan.acceptInvalid().entries.isEmpty())
    }
}
