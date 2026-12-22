package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 服务端快路径的批量进度接线（审计 P1 / P2）。
 *
 * - P1：`TransferTask` 在 `SERVER_MOVE` / `SERVER_COPY` 分支注册进度汇，**结束后撤销自己那份**
 *   （会话级共享 VFS 上可能同时有别的任务在跑快路径，不能把别人的汇清掉）；
 * - P2：单根大目录复制时字节进度只在结束跳一次 → 快照里按对象比例插值，总进度条不能全程 0%。
 *
 * 断言用的是 `task.lastRunningSnapshot`：`StateFlow` 会合并中间值（同一调度器上收集不到每一条），
 * 而「最近一次 Running 快照」是确定性的。
 */
class BulkProgressWiringTest {

    private fun uri(authority: String, path: String) = VfsUri.of("fake", authority, path)

    private fun task(
        vfs: FakeVfs,
        op: TransferOp,
        sources: List<VfsUri> = listOf(uri("one", "/src")),
        destinations: Map<VfsUri, VfsUri> = emptyMap(),
    ): TransferTask {
        val locator = FakeLocator(mapOf("one" to vfs))
        val planner = FileOperationPlanner(locator)
        return TransferTask(
            request = TransferRequest(
                sources = sources,
                destDir = uri("one", "/dst"),
                op = op,
                conflict = ConflictPolicy.OVERWRITE,
                destinations = destinations,
            ),
            planner = planner,
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
    }

    @Test
    fun `服务端移动路径接上批量进度并在结束时撤销`() = runBlocking {
        val vfs = FakeVfs().dir("/src").file("/src/a.bin", 100).file("/src/b.bin", 100).apply { bulkSteps = 3 }
        val task = task(vfs, TransferOp.MOVE)
        val snapshots = mutableListOf<TaskState.Running>()
        task.runningObserver = { snapshots += it }
        task.run()

        assertTrue("任务应成功：${task.state.value}", task.state.value is TaskState.Done)
        assertEquals("快路径必须注册过进度汇", 1, vfs.bulkRegisteredTotal.get())
        assertTrue("批量回调必须至少发生一次：${vfs.bulkEvents}", vfs.bulkEvents.isNotEmpty())
        assertEquals("结束后必须撤销自己那份（存活注册数归零）", 0, vfs.bulkRegistrations.get())

        assertTrue("批量回调应产生过 Running 快照：$snapshots", snapshots.isNotEmpty())
        assertTrue(
            "当前文件进度要按对象推进：${snapshots.map { it.itemDoneBytes }}",
            snapshots.any { it.itemDoneBytes > 0 },
        )
        assertTrue(
            "总进度不能全程 0（按对象比例插值）：${snapshots.map { it.doneBytes }}",
            snapshots.any { it.doneBytes > 0 },
        )
        assertTrue("对象总量要透传到进度条：${snapshots.map { it.itemTotalBytes }}", snapshots.any { it.itemTotalBytes == 3L })
    }

    @Test
    fun `服务端复制路径同样接上并撤销`() = runBlocking {
        val vfs = FakeVfs().dir("/src").file("/src/a.bin", 50).apply { bulkSteps = 2 }
        val task = task(vfs, TransferOp.COPY)
        task.run()

        assertTrue("任务应成功：${task.state.value}", task.state.value is TaskState.Done)
        assertEquals("复制快路径也要注册汇", 1, vfs.bulkRegisteredTotal.get())
        assertEquals("复制快路径也要撤销", 0, vfs.bulkRegistrations.get())
        assertTrue("目标应已生成：${vfs.nodes.keys}", vfs.nodes.containsKey("/dst/src"))
    }

    @Test
    fun `非服务端快路径不接批量进度但仍报字节进度`() = runBlocking {
        // destinations 非空 → decideFastPath 直接 NONE（走流式慢路径）
        val vfs = FakeVfs().dir("/src").file("/src/a.bin", 100).apply { bulkSteps = 3 }
        val task = task(
            vfs,
            TransferOp.COPY,
            sources = listOf(uri("one", "/src/a.bin")),
            destinations = mapOf(uri("one", "/src/a.bin") to uri("one", "/dst/a-copy.bin")),
        )
        val snapshots = mutableListOf<TaskState.Running>()
        task.runningObserver = { snapshots += it }
        task.run()

        assertTrue("任务应成功：${task.state.value}", task.state.value is TaskState.Done)
        assertEquals("慢路径不该碰批量进度接口", 0, vfs.bulkRegisteredTotal.get())
        assertTrue("慢路径不该产生批量回调", vfs.bulkEvents.isEmpty())
        assertNull("慢路径结束时不该残留注册", vfs.bulkSinks.takeIf { it.isNotEmpty() })

        assertTrue("慢路径仍要报字节进度：$snapshots", snapshots.isNotEmpty())
        assertTrue(
            "慢路径的字节进度必须 > 0：${snapshots.map { it.doneBytes }}",
            snapshots.any { it.doneBytes > 0 },
        )
    }
}
