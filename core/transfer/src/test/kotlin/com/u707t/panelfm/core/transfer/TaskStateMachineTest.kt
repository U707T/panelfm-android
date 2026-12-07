package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 任务状态机（v1.5.0「传输任务 ui / 逻辑」重构）：
 *  - 暂停排队中的任务 → 已暂停；恢复 → 排队中（而不是伪造一条假进度）；
 *  - 取消立即进入「正在取消…」（MT 同款文案），传输循环收尾后落到「已取消」；
 *  - 「先暂停、再取消」不再挂死 —— checkpoint 里取消优先于暂停等待（旧实现会永远
 *    停在 `while (paused)` 循环里，任务卡死、前台服务退不出去）；
 *  - 目录统计（plan）期间也响应取消（旧实现统计大目录时点取消毫无反应）；
 *  - 第 4 批审计 🟡3：钉住「暂停占用并发位」的已知语义（彻底修法落地时此用例需改断言）。
 */
class TaskStateMachineTest {

    private fun uri(authority: String, path: String) = VfsUri.of("fake", authority, path)

    private fun newTask(): TransferTask {
        val vfs = FakeVfs().dir("/src").file("/src/a.txt", 10)
        val locator = FakeLocator(mapOf("one" to vfs))
        return TransferTask(
            request = TransferRequest(
                sources = listOf(uri("one", "/src/a.txt")),
                destDir = uri("one", "/dst"),
                op = TransferOp.COPY,
                conflict = ConflictPolicy.OVERWRITE,
            ),
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
    }

    @Test
    fun `暂停排队中的任务显示已暂停，恢复回到排队`() {
        val task = newTask()
        assertEquals(TaskState.Queued, task.state.value)

        task.pause()
        assertEquals("排队中的任务暂停后应显示「已暂停」", TaskState.Paused, task.state.value)

        task.resume()
        assertEquals("没开跑过的任务恢复后回到「排队中」，等 worker 轮到时再正常统计", TaskState.Queued, task.state.value)
    }

    @Test
    fun `pause does not block caller while protocol reader close waits`() = runBlocking {
        val srcVfs = FakeVfs().dir("/src").file("/src/a.txt", 10).apply {
            closeDelayMs = 2_000
        }
        val dstVfs = FakeVfs().dir("/dst")
        val locator = FakeLocator(mapOf("src" to srcVfs, "dst" to dstVfs))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = TransferEngine(
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
            dispatchers = PanelDispatchers(main = Dispatchers.Default),
            scope = scope,
            maxConcurrent = 1,
            interruptScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        val task = engine.enqueue(
            TransferRequest(
                sources = listOf(uri("src", "/src/a.txt")),
                destDir = uri("dst", "/dst"),
                op = TransferOp.COPY,
                conflict = ConflictPolicy.OVERWRITE,
            )
        )
        withTimeout(3_000) { while (srcVfs.openedReaders == 0) delay(5) }
        val began = System.nanoTime()
        task.pause()
        val elapsedMs = (System.nanoTime() - began) / 1_000_000
        assertTrue("pause() should not wait for network close (took ${elapsedMs}ms)", elapsedMs < 50)
        assertEquals(TaskState.Paused, task.state.value)
        assertTrue("close should be dispatched asynchronously", srcVfs.closeStarted.await(1, java.util.concurrent.TimeUnit.SECONDS))
        scope.cancel()
    }

    @Test
    fun `cancel immediately enters cancelling while protocol reader close waits`() = runBlocking {
        val readRelease = CompletableDeferred<Unit>()
        val srcVfs = FakeVfs().dir("/src").file("/src/a.txt", 10).apply {
            closeDelayMs = 2_000
            readGate = readRelease
        }
        val dstVfs = FakeVfs().dir("/dst")
        val locator = FakeLocator(mapOf("src" to srcVfs, "dst" to dstVfs))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = TransferEngine(
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
            dispatchers = PanelDispatchers(main = Dispatchers.Default),
            scope = scope,
            maxConcurrent = 1,
            interruptScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        val task = engine.enqueue(
            TransferRequest(
                sources = listOf(uri("src", "/src/a.txt")),
                destDir = uri("dst", "/dst"),
                op = TransferOp.COPY,
                conflict = ConflictPolicy.OVERWRITE,
            )
        )
        try {
            withTimeout(3_000) { while (srcVfs.readsStarted.get() == 0) delay(5) }
            val began = System.nanoTime()
            task.cancel()
            val elapsedMs = (System.nanoTime() - began) / 1_000_000
            assertTrue("cancel() should not wait for network close (took ${elapsedMs}ms)", elapsedMs < 50)
            assertEquals(TaskState.Cancelling, task.state.value)
            assertTrue("close should be dispatched asynchronously", srcVfs.closeStarted.await(1, java.util.concurrent.TimeUnit.SECONDS))
            readRelease.complete(Unit)
            withTimeout(3_000) { while (task.state.value != TaskState.Cancelled) delay(5) }
        } finally {
            readRelease.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `取消立即进入正在取消，随后由循环收尾为已取消`() = runBlocking {
        val task = newTask()
        task.cancel()
        assertEquals("取消应立刻有反馈（MT：正在取消操作…）", TaskState.Cancelling, task.state.value)

        // 入队后立刻取消的任务，worker 调 run() 时会在入口 checkpoint 直接收尾
        task.run()
        assertEquals(TaskState.Cancelled, task.state.value)
    }

    @Test
    fun `暂停中的任务被取消也会进入正在取消`() {
        val task = newTask()
        task.pause()
        task.cancel()
        assertEquals(TaskState.Cancelling, task.state.value)
    }

    @Test
    fun `暂停立即让出（抛 PauseSignal），取消优先于暂停`() = runBlocking {
        // v2.2.5：暂停不再挂在闸门里（那会占着 worker 槽位，并发 2 时两个暂停就把队列锁死）。
        // checkpoint 遇到暂停立即抛 PauseSignal，任务 run() 收尾返回、引擎释放槽位。
        val gate = TransferGate()
        gate.pause()
        val reached = CopyOnWriteArrayList<String>()
        val job = launch(Dispatchers.Default) {
            try {
                gate.checkpoint()
                reached += "continued"
            } catch (_: PauseSignal) {
                reached += "paused"
            } catch (_: VfsException.Cancelled) {
                reached += "cancelled"
            }
        }
        withTimeout(3_000) { job.join() }
        assertEquals("暂停必须立即返回，不能原地挂起", listOf("paused"), reached.toList())

        // 暂停中取消：取消是第一优先级
        gate.cancel()
        val afterCancel = CopyOnWriteArrayList<String>()
        val job2 = launch(Dispatchers.Default) {
            try {
                gate.checkpoint()
                afterCancel += "continued"
            } catch (_: PauseSignal) {
                afterCancel += "paused"
            } catch (_: VfsException.Cancelled) {
                afterCancel += "cancelled"
            }
        }
        withTimeout(3_000) { job2.join() }
        assertEquals("暂停中取消必须报 Cancelled", listOf("cancelled"), afterCancel.toList())
    }

    @Test
    fun `目录统计期间的 checkpoint 会响应取消`() = runBlocking {
        val vfs = FakeVfs().dir("/src").dir("/src/sub").file("/src/a.txt", 10).file("/src/sub/b.txt", 10)
        val locator = FakeLocator(mapOf("one" to vfs))
        val planner = FileOperationPlanner(locator)
        var calls = 0
        try {
            planner.plan(
                TransferRequest(listOf(uri("one", "/src")), uri("one", "/dst"), TransferOp.COPY),
                checkpoint = {
                    calls++
                    if (calls >= 3) throw VfsException.Cancelled()
                },
            )
            fail("checkpoint 抛出取消后 plan 必须中止")
        } catch (_: VfsException.Cancelled) {
            // 预期路径
        }
        assertTrue("扫描期必须真的调用 checkpoint（实际 $calls 次）", calls >= 3)
    }

    @Test
    fun `暂停让出并发位：后续任务能先跑，恢复后原任务接上`() = runBlocking {
        // v2.2.5：暂停 → run() 收到 PauseSignal 返回 → worker 释放槽位；resume() 重新入队
        // 并从断点继续。旧语义是「暂停的任务占着并发位」（并发 2 时暂停两个任务，后续永远排队）。
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val srcVfs = FakeVfs().dir("/src")
            .file("/src/big.bin", 1_000_000)
            .file("/src/other.bin", 10)
        val dstVfs = FakeVfs().dir("/dst")
        val gate = CompletableDeferred<Unit>()
        srcVfs.readGate = gate
        val locator = FakeLocator(mapOf("srcv" to srcVfs, "dstv" to dstVfs))
        val engine = TransferEngine(
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
            dispatchers = PanelDispatchers(main = Dispatchers.Default),
            scope = scope,
            maxConcurrent = 1,
        )

        val t1 = engine.enqueue(
            TransferRequest(listOf(uri("srcv", "/src/big.bin")), uri("dstv", "/dst"), TransferOp.COPY, ConflictPolicy.OVERWRITE)
        )
        withTimeout(15_000) { while (srcVfs.readsStarted.get() == 0) delay(5) }
        t1.pause()
        assertEquals(TaskState.Paused, t1.state.value)

        // 放行被 readGate 卡住的读：任务会在下一个 checkpoint 抛 PauseSignal 并让出槽位
        gate.complete(Unit)

        val t2 = engine.enqueue(
            TransferRequest(listOf(uri("srcv", "/src/other.bin")), uri("dstv", "/dst"), TransferOp.COPY, ConflictPolicy.OVERWRITE)
        )
        withTimeout(15_000) { while (t2.state.value !is TaskState.Done) delay(10) }
        assertTrue("暂停的任务不该占位：后续任务必须能跑完", t2.state.value is TaskState.Done)
        assertEquals("t1 仍是已暂停", TaskState.Paused, t1.state.value)

        t1.resume()
        withTimeout(15_000) { while (t1.state.value !is TaskState.Done) delay(10) }
        scope.cancel()
    }

    @Test
    fun `暂停让出槽位后再取消，必须直接落到已取消（不能停在正在取消）`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val srcVfs = FakeVfs().dir("/src").file("/src/big.bin", 1_000_000)
            val dstVfs = FakeVfs().dir("/dst")
            val gate = CompletableDeferred<Unit>()
            srcVfs.readGate = gate
            val locator = FakeLocator(mapOf("srcv" to srcVfs, "dstv" to dstVfs))
            val engine = TransferEngine(
                planner = FileOperationPlanner(locator),
                locator = locator,
                resumeStore = InMemoryResumeStore(),
                dispatchers = PanelDispatchers(main = Dispatchers.Default),
                scope = scope,
                maxConcurrent = 1,
            )
            val t = engine.enqueue(
                TransferRequest(listOf(uri("srcv", "/src/big.bin")), uri("dstv", "/dst"), TransferOp.COPY, ConflictPolicy.OVERWRITE)
            )
            withTimeout(15_000) { while (srcVfs.readsStarted.get() == 0) delay(5) }
            t.pause()
            gate.complete(Unit)
            // 等它真的让出槽位（run() 返回、状态停在 Paused）
            withTimeout(15_000) { while (t.state.value !is TaskState.Paused) delay(5) }
            delay(120)

            t.cancel()
            assertEquals("让出槽位的任务没有 run() 收尾，取消必须直接落终态", TaskState.Cancelled, t.state.value)
            scope.cancel()
        }

    // ------------------------------------------------------------------ v2.7.6 P1 回归

    @Test
    fun `目录内的符号链接只跳过不失败，任务正常完成`() = runBlocking {
        // 审计 🟡3：旧实现树里任意一项是链接就 throw Unsupported，整个任务 0 项执行。
        val srcVfs = FakeVfs().dir("/src")
            .file("/src/a.txt", 10)
            .symlink("/src/link")
        val dstVfs = FakeVfs().dir("/dst")
        val locator = FakeLocator(mapOf("srcv" to srcVfs, "dstv" to dstVfs))
        val planner = FileOperationPlanner(locator)
        val request = TransferRequest(
            sources = listOf(uri("srcv", "/src")),
            destDir = uri("dstv", "/dst"),
            op = TransferOp.COPY,
            conflict = ConflictPolicy.OVERWRITE,
        )

        val plan = planner.plan(request)
        assertEquals("符号链接应记录为跳过项", 1, plan.skippedSymlinks.size)
        assertTrue("链接本身不该进计划项", plan.items.none { it.source.path == "/src/link" })

        val task = TransferTask(
            request = request,
            planner = planner,
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
        task.run()
        val state = task.state.value as TaskState.Done
        assertEquals("目录项 + 普通文件都应成功复制", 2, state.ok)
        assertEquals("符号链接计入跳过", 1, state.skipped)
        assertEquals("链接不该让任务失败", 0, state.failed)
        assertTrue("跳过原因要可见", state.note?.contains("符号链接") == true)
        assertTrue("其余文件必须已落盘", dstVfs.nodes.containsKey("/dst/src/a.txt"))
    }

    @Test
    fun `顶层源是符号链接仍明确拒绝`() = runBlocking {
        // 保留明确拒绝：避免用户以为复制的是链接目标
        val vfs = FakeVfs().dir("/").symlink("/entry")
        val planner = FileOperationPlanner(FakeLocator(mapOf("one" to vfs)))
        try {
            planner.plan(
                TransferRequest(
                    sources = listOf(uri("one", "/entry")),
                    destDir = uri("one", "/dst"),
                    op = TransferOp.COPY,
                )
            )
            fail("顶层符号链接必须明确拒绝")
        } catch (e: VfsException.Unsupported) {
            assertTrue(e.userMessage.contains("符号链接"))
        }
    }

    @Test
    fun `暂停恢复不重传已完整落盘的文件`() = runBlocking {
        // 审计 🟡2：旧实现恢复后 planner 重新规划，已 commit 的文件断点记录已清除，
        // 于是整批重新读源 → 100 GB 目录在 99% 暂停会再传 99 GB。
        val srcVfs = FakeVfs().dir("/src")
            .file("/src/a.bin", 100_000)
            .file("/src/b.bin", 100_000)
        val dstVfs = FakeVfs().dir("/dst")
        val locator = FakeLocator(mapOf("srcv" to srcVfs, "dstv" to dstVfs))
        val task = TransferTask(
            request = TransferRequest(
                sources = listOf(uri("srcv", "/src")),
                destDir = uri("dstv", "/dst"),
                op = TransferOp.COPY,
                conflict = ConflictPolicy.OVERWRITE,
            ),
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
        // 第一个文件 commit 的瞬间暂停：run() 会在下一个 checkpoint 让出槽位
        var paused = false
        dstVfs.afterCommit = {
            if (!paused) {
                paused = true
                task.pause()
            }
        }
        task.run()
        assertEquals("第一次 run 应在 a.bin commit 后暂停让出", TaskState.Paused, task.state.value)
        assertEquals("暂停时只读过第一个文件", 1, srcVfs.openedReaders)
        assertEquals(
            "暂停快照的「已完成 M 项」只数当时已落盘的文件",
            1,
            task.toSnapshot().completedCount,
        )

        task.resume()
        task.run()   // 模拟引擎重新入队（同一个 TransferTask 实例）
        val state = task.state.value as TaskState.Done
        // QA F1：成功数必须包含暂停前完成的 a.bin（目录 /src 自身 + a.bin + b.bin = 3）；
        // 旧实现每轮都从 ok=0 起算，这里会少算成 2。
        assertEquals("暂停前完成的文件不能从成功数里丢掉", 3, state.ok)
        assertEquals(
            "已完整落盘的 a.bin 不该被重新读源（旧实现这里会是 3）",
            2,
            srcVfs.openedReaders,
        )
        assertTrue(dstVfs.nodes.containsKey("/dst/src/a.bin"))
        assertTrue(dstVfs.nodes.containsKey("/dst/src/b.bin"))
    }

    @Test
    fun `暂停恢复的 MOVE 成功数包含已搬走的顶层文件`() = runBlocking {
        // QA F1（MOVE 分支）：顶层文件搬完会从 planRequest.sources 里剔除（movedSources），
        // 只重置 ok 的话恢复后 Done.ok 只剩后一个文件。
        val srcVfs = FakeVfs().dir("/src")
            .file("/src/a.bin", 100_000)
            .file("/src/b.bin", 100_000)
        val dstVfs = FakeVfs().dir("/dst")
        val locator = FakeLocator(mapOf("srcv" to srcVfs, "dstv" to dstVfs))
        val task = TransferTask(
            request = TransferRequest(
                sources = listOf(uri("srcv", "/src/a.bin"), uri("srcv", "/src/b.bin")),
                destDir = uri("dstv", "/dst"),
                op = TransferOp.MOVE,
                conflict = ConflictPolicy.OVERWRITE,
            ),
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
        // 第一个文件的源删除成功后暂停：此后的 checkpoint 让 run() 让出槽位
        var paused = false
        srcVfs.afterDelete = {
            if (!paused) {
                paused = true
                task.pause()
            }
        }
        task.run()
        assertEquals(TaskState.Paused, task.state.value)

        task.resume()
        task.run()
        val state = task.state.value as TaskState.Done
        assertEquals("两个顶层文件都应计入成功数（a.bin 在暂停前已完成）", 2, state.ok)
        // 两轮各读一个文件：a.bin 没有被重新搬（重新搬会变成 3）。
        assertEquals("a.bin 不该被重新搬一次", 2, srcVfs.openedReaders)
        assertTrue(dstVfs.nodes.containsKey("/dst/a.bin"))
        assertTrue(dstVfs.nodes.containsKey("/dst/b.bin"))
        assertTrue("源已搬走", !srcVfs.nodes.containsKey("/src/a.bin"))
    }

    @Test
    fun `暂停恢复后再取消，已完成项数包含暂停前完成的部分`() = runBlocking {
        // QA F1：取消文案「已完成 N 项」同样要有跨轮累计，否则恢复后立刻取消会显示「已取消」
        // 而看不到暂停前已经完成的文件。
        val srcVfs = FakeVfs().dir("/src")
            .file("/src/a.bin", 100_000)
            .file("/src/b.bin", 100_000)
        val dstVfs = FakeVfs().dir("/dst")
        val locator = FakeLocator(mapOf("srcv" to srcVfs, "dstv" to dstVfs))
        val task = TransferTask(
            request = TransferRequest(
                sources = listOf(uri("srcv", "/src/a.bin"), uri("srcv", "/src/b.bin")),
                destDir = uri("dstv", "/dst"),
                op = TransferOp.COPY,
                conflict = ConflictPolicy.OVERWRITE,
            ),
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
        var paused = false
        dstVfs.afterCommit = {
            if (!paused) {
                paused = true
                task.pause()
            }
        }
        task.run()
        assertEquals(TaskState.Paused, task.state.value)
        task.resume()

        // 恢复后卡在 b.bin 的读上，再取消：走「已完成 N 项」的收尾分支
        val readGate = CompletableDeferred<Unit>()
        srcVfs.readGate = readGate
        val job = launch(Dispatchers.Default) { task.run() }
        withTimeout(15_000) { while (srcVfs.readsStarted.get() == 0) delay(5) }
        task.cancel()
        readGate.complete(Unit)
        withTimeout(15_000) { job.join() }

        assertEquals(TaskState.Cancelled, task.state.value)
        val subtitle = task.toSnapshot().subtitle
        assertTrue(
            "取消文案要包含暂停前已完成的部分：实际「$subtitle」",
            subtitle.contains("已完成 1 项"),
        )
    }

    @Test
    fun `批量删除单项失败继续处理并汇报部分成功`() = runBlocking {
        // 审计 🟡5：旧实现任意一项抛异常就跳出循环，后 17 项不处理；
        // 这里直接验证 6 个 VFS 共用的逐项容错入口。
        val visited = mutableListOf<String>()
        val uris = listOf(uri("one", "/a"), uri("one", "/b"), uri("one", "/c"))
        var failure: VfsException.PartialFailure? = null
        try {
            com.u707t.panelfm.core.vfs.deleteTolerant(uris) { u ->
                visited += u.path
                if (u.path == "/b") throw VfsException.Permission("无权限")
            }
        } catch (e: VfsException.PartialFailure) {
            failure = e
        }
        assertEquals("失败项后面的项必须继续处理", listOf("/a", "/b", "/c"), visited)
        assertEquals("成功计数", 2, failure?.succeeded)
        assertEquals("失败计数", 1, failure?.failed)
        assertTrue("UI 文案要能看出删到哪", failure!!.userMessage.contains("成功 2"))
        assertTrue(failure.userMessage.contains("无权限"))
    }
}
