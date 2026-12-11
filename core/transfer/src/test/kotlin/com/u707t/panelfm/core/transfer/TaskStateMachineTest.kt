package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.model.ConflictDecision
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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

    // ------------------------------------------------------------------ v2.8.10 审计回归

    @Test
    fun `并发入队：放行与被拒的结论不会串线`() = runBlocking {
        // 审计 🟡1：旧实现用引擎上的共享字段 lastRejection 传拒绝原因 ——
        // A（放行）会读到 B（被拒）写下的原因，任务其实已入队却按「被拒」处理
        //（调用方据此提前 releaseMove，同一批源可以被再粘一次）。
        val srcVfs = FakeVfs().dir("/src").file("/src/ok.bin", 10).file("/src/blocked.bin", 10)
        val dstVfs = FakeVfs().dir("/dst")
        // 慢路径 + readGate：被接受的任务一直「进行中」，两个结论才互不干扰地留在同一批里
        srcVfs.readGate = CompletableDeferred()
        val locator = FakeLocator(mapOf("srcv" to srcVfs, "dstv" to dstVfs))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = TransferEngine(
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
            dispatchers = PanelDispatchers(main = Dispatchers.Default),
            scope = scope,
            maxConcurrent = 2,
        )
        engine.enqueueGate = { request ->
            if (request.sources.any { it.name.contains("blocked") }) "已开启「仅 Wi-Fi 传输」" else null
        }

        val accepted = java.util.Collections.synchronizedList(mutableListOf<TransferTask>())
        val rejected = java.util.Collections.synchronizedList(mutableListOf<String>())
        val start = java.util.concurrent.CountDownLatch(1)
        val workers = (0 until 64).map { i ->
            scope.launch(Dispatchers.Default) {
                start.await()
                val request = TransferRequest(
                    sources = listOf(uri("srcv", if (i % 2 == 0) "/src/ok.bin" else "/src/blocked.bin")),
                    destDir = uri("dstv", "/dst"),
                    op = TransferOp.COPY,
                    conflict = ConflictPolicy.OVERWRITE,
                )
                when (val outcome = engine.enqueueOrReject(request)) {
                    is TransferEngine.EnqueueOutcome.Accepted -> accepted += outcome.task
                    is TransferEngine.EnqueueOutcome.Rejected -> rejected += outcome.reason
                }
            }
        }
        start.countDown()
        workers.forEach { it.join() }

        assertEquals("每次调用都必须拿到自己的结论", 64, accepted.size + rejected.size)
        assertEquals("放行的 32 次都要拿到任务", 32, accepted.size)
        assertEquals("被拒的 32 次都要拿到原因", 32, rejected.size)
        assertTrue("拒绝原因不能被别的调用吞掉：${rejected.toSet()}", rejected.all { it.isNotBlank() })
        assertTrue("放行的任务必须在任务列表里", accepted.all { it in engine.tasks.value })
        assertTrue(
            "被拒的请求不能产生任务（旧实现的占位任务会混进来）",
            engine.tasks.value.none { it.state.value is TaskState.Cancelled },
        )
        assertTrue(
            "被拒的源不该出现在任何任务里",
            engine.tasks.value.none { task -> task.request.sources.any { it.name.contains("blocked") } },
        )
        scope.cancel()
    }

    @Test
    fun `相同请求连续入队只产生一个任务`() = runBlocking {
        // 审计 🟡4：复制 / 粘贴入口没有在途去重（移动有 reserveMove 守卫），
        // 连点两次「粘贴」会建两个完全相同的任务，把同一批源传两遍。
        val srcVfs = FakeVfs().dir("/src").file("/src/a.bin", 10)
        srcVfs.readGate = CompletableDeferred() // 让任务停在「进行中」，去重窗口稳定
        val dstVfs = FakeVfs().dir("/dst")
        val locator = FakeLocator(mapOf("srcv" to srcVfs, "dstv" to dstVfs))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = TransferEngine(
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
            dispatchers = PanelDispatchers(main = Dispatchers.Default),
            scope = scope,
            maxConcurrent = 1,
        )
        val request = TransferRequest(
            sources = listOf(uri("srcv", "/src/a.bin")),
            destDir = uri("dstv", "/dst"),
            op = TransferOp.COPY,
            conflict = ConflictPolicy.OVERWRITE,
        )

        val first = engine.enqueueOrReject(request)
        val second = engine.enqueueOrReject(request)
        assertTrue("第一次入队必须新建任务", first is TransferEngine.EnqueueOutcome.Accepted)
        assertTrue("第二次不算新建", !(first as TransferEngine.EnqueueOutcome.Accepted).merged)
        assertTrue("第二次入队必须合并到既有任务", second is TransferEngine.EnqueueOutcome.Accepted)
        assertTrue("合并结论必须标记 merged", (second as TransferEngine.EnqueueOutcome.Accepted).merged)
        assertSame("合并时返回的就是同一个任务实例", first.task, second.task)
        assertEquals("相同请求只能有一个任务", 1, engine.tasks.value.size)

        // 不同操作 / 不同目标目录不是同一个请求，不能被合并
        val otherOp = engine.enqueueOrReject(request.copy(op = TransferOp.MOVE))
        assertTrue(otherOp is TransferEngine.EnqueueOutcome.Accepted)
        assertTrue("不同 op 不能合并", !(otherOp as TransferEngine.EnqueueOutcome.Accepted).merged)
        assertEquals("不同 op 必须新建任务", 2, engine.tasks.value.size)

        // 并发入队（32 线程）：查重 + 建任务必须是原子的，只能留下一个任务
        val start = java.util.concurrent.CountDownLatch(1)
        val burst = (0 until 32).map {
            scope.async(Dispatchers.Default) {
                start.await()
                engine.enqueueOrReject(request)
            }
        }
        start.countDown()
        val outcomes = burst.map { it.await() }
        assertEquals("并发入队不能各建一个任务（tasks=${engine.tasks.value.size}）", 2, engine.tasks.value.size)
        assertTrue(
            "并发入队必须全部并到同一个进行中的任务",
            outcomes.all { it is TransferEngine.EnqueueOutcome.Accepted && it.merged },
        )

        // 复核 N2：暂停 / 取消中的任务不能被合并 —— 否则提示「已合并」却什么都不发生，
        // 或者请求被彻底吞掉（终态 Cancelled，一个文件都不传）。
        val running = first.task
        withTimeout(10_000) { while (running.state.value !is TaskState.Running) delay(5) }
        running.pause()
        assertEquals(TaskState.Paused, running.state.value)
        val whilePaused = engine.enqueueOrReject(request)
        assertTrue(whilePaused is TransferEngine.EnqueueOutcome.Accepted)
        assertTrue(
            "暂停中的任务不能被合并（否则用户粘贴后什么都不发生）",
            !(whilePaused as TransferEngine.EnqueueOutcome.Accepted).merged,
        )
        assertEquals("暂停时的新请求必须新建任务", 3, engine.tasks.value.size)

        whilePaused.task.cancel()
        val whileCancelling = engine.enqueueOrReject(request)
        assertTrue(whileCancelling is TransferEngine.EnqueueOutcome.Accepted)
        assertTrue(
            "取消中 / 已取消的任务不能被合并（否则请求被彻底吞掉）",
            !(whileCancelling as TransferEngine.EnqueueOutcome.Accepted).merged,
        )
        assertEquals("取消中的请求必须新建任务", 4, engine.tasks.value.size)
        scope.cancel()
    }

    @Test
    fun `快路径撞上已存在的目标时降级而不是整批失败`() = runBlocking {
        // 复核 N8：LocalVfs.serverSideCopy 在目标处是悬空链接等情况下抛 Conflict；
        // 旧引擎只 catch SourceCleanupFailed，会让整批任务 Failed —— 应改为降级慢路径。
        val vfs = FakeVfs().dir("/src").file("/src/a.bin", 10).file("/src/b.bin", 10).dir("/dst")
        vfs.conflictOnServerSideCopy = true
        val locator = FakeLocator(mapOf("one" to vfs))
        val task = TransferTask(
            request = TransferRequest(
                sources = listOf(uri("one", "/src")),
                destDir = uri("one", "/dst"),
                op = TransferOp.COPY,
                conflict = ConflictPolicy.ASK,
            ),
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
        withTimeout(10_000) { task.run() }

        val state = task.state.value as? TaskState.Done
        assertTrue("快路径冲突不能让整批任务失败，实际 ${task.state.value}", state != null)
        assertEquals("降级后不该有失败项", 0, state!!.failed)
        assertTrue("两个文件都要经慢路径落盘", vfs.nodes.containsKey("/dst/src/a.bin"))
        assertTrue("两个文件都要经慢路径落盘", vfs.nodes.containsKey("/dst/src/b.bin"))
    }

    @Test
    fun `显式跳过策略不会被快路径降级改成覆盖`() = runBlocking {
        // 复核 N7：retainedOverwriteRoots 早于 appliedPolicy / request.conflict 时，
        // 用户显式选的「全部跳过」会被引擎的「覆盖自己写的一半」盖掉。
        val vfs = FakeVfs().dir("/src").file("/src/a.bin", 10).file("/src/b.bin", 10).dir("/dst")
        vfs.partialServerSideCopy = true
        val locator = FakeLocator(mapOf("one" to vfs))
        val task = TransferTask(
            request = TransferRequest(
                sources = listOf(uri("one", "/src")),
                destDir = uri("one", "/dst"),
                op = TransferOp.COPY,
                conflict = ConflictPolicy.SKIP,
            ),
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
        withTimeout(10_000) { task.run() }

        val state = task.state.value as TaskState.Done
        assertEquals("显式跳过时不该有失败项", 0, state.failed)
        assertEquals(
            "用户选了跳过：已存在（引擎刚写过一半）的 a.bin 必须计入跳过，而不是被覆盖",
            1,
            state.skipped,
        )
        assertTrue("其余新文件照常复制", vfs.nodes.containsKey("/dst/src/b.bin"))
    }

    @Test
    fun `服务端快路径已写一半时降级不再逐个询问冲突`() = runBlocking {
        // 审计 🟡2：serverSideCopy / 跨卷 rename 只能返回 true/false，失败可能是「已写一半」。
        // 旧实现降级慢路径后对已存在目标走 ASK —— 用户要为引擎自己刚写的每个文件点一次「覆盖」。
        val vfs = FakeVfs()
            .dir("/src")
            .file("/src/a.bin", 10)
            .file("/src/b.bin", 10)
            .dir("/dst")
        vfs.partialServerSideCopy = true
        val locator = FakeLocator(mapOf("one" to vfs))
        val request = TransferRequest(
            sources = listOf(uri("one", "/src")),
            destDir = uri("one", "/dst"),
            op = TransferOp.COPY,
            conflict = ConflictPolicy.ASK,
        )
        val task = TransferTask(
            request = request,
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
        val seen = CopyOnWriteArrayList<TaskState>()
        val monitor = launch(Dispatchers.Default) { task.state.collect { seen += it } }

        // 旧行为会在 askConflict 里永久等答复 —— withTimeout 把它变成一次明确的失败。
        withTimeout(10_000) { task.run() }

        val state = task.state.value as? TaskState.Done
        assertTrue("推导：任务应正常完成，实际 ${task.state.value}", state != null)
        assertTrue(
            "快路径已写过的目标不该再弹冲突确认框（实际状态序列：${seen.map { it.javaClass.simpleName }}）",
            seen.none { it is TaskState.WaitingConflict },
        )
        assertEquals("已写过的文件要按覆盖重写，不能算跳过", 0, state!!.skipped)
        assertEquals("降级后不该有失败项", 0, state.failed)
        assertEquals("源文件必须完整落盘", 10L, vfs.nodes["/dst/src/a.bin"]?.size)
        assertEquals("源文件必须完整落盘", 10L, vfs.nodes["/dst/src/b.bin"]?.size)
        monitor.cancel()
    }

    @Test
    fun `超大目录在枚举过程中就抛出上限错误`() = runBlocking {
        // 审计 🔵5：上限检查旧实现放在整轮 for 之后，单个扁平大目录会先把 20 万条
        // 全塞进 items 才抛 —— 峰值内存完全不受约束。
        val inner = FakeVfs().dir("/src")
        val total = FileOperationPlanner.MAX_ITEMS + 5_000
        val vfs = SyntheticChildrenVfs(inner, total)
        val planner = FileOperationPlanner(FakeLocator(mapOf("one" to vfs)))

        var thrown: VfsException? = null
        try {
            planner.plan(
                TransferRequest(
                    sources = listOf(uri("one", "/src")),
                    destDir = uri("one", "/dst"),
                    op = TransferOp.COPY,
                    conflict = ConflictPolicy.OVERWRITE,
                )
            )
        } catch (e: VfsException) {
            thrown = e
        }
        assertTrue("超限必须抛 ProtocolError，实际 $thrown", thrown is VfsException.ProtocolError)
        assertTrue(
            "失败文案保持不变：${thrown!!.userMessage}",
            thrown.userMessage.contains("文件数超过 ${FileOperationPlanner.MAX_ITEMS}"),
        )
        assertTrue(
            "必须在枚举过程中就抛（只枚举了 ${vfs.childReads.get()} / $total 项），不能先把全部子项塞进列表",
            vfs.childReads.get() < total,
        )
    }

    @Test
    fun `恢复已暂停的任务不再伪造上一帧的速度与剩余时间`() = runBlocking {
        // 审计 🔵6：resume() 直接照抄上一帧 Running（含 speedBps / etaSeconds），
        // 目标目录锁还被别的任务持有时，界面显示「进行中 45% · 2 M/s」却一字节没动。
        //
        // 构造：第一个数据块之后暂停 —— 那一帧带着真实速度（首块必然上报进度），
        // 恢复时这帧的速度 / 剩余时间必须归零，而不是原样照抄。
        val srcVfs = FakeVfs().dir("/src").file("/src/big.bin", 1_000_000)
        val dstVfs = FakeVfs().dir("/dst")
        val locator = FakeLocator(mapOf("srcv" to srcVfs, "dstv" to dstVfs))
        val task = TransferTask(
            request = TransferRequest(
                sources = listOf(uri("srcv", "/src/big.bin")),
                destDir = uri("dstv", "/dst"),
                op = TransferOp.COPY,
                conflict = ConflictPolicy.OVERWRITE,
            ),
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
        var paused = false
        srcVfs.onRead = {
            if (!paused) {
                paused = true
                task.pause()
            }
        }

        task.run()
        assertEquals("第一次 run 应在读第一块时暂停让出", TaskState.Paused, task.state.value)

        task.resume()
        val resumed = task.state.value
        assertTrue("恢复后不能停在「已暂停」，实际 $resumed", resumed !is TaskState.Paused)
        assertTrue("恢复后应显示「进行中」（保留进度位置），实际 $resumed", resumed is TaskState.Running)
        assertEquals("恢复的帧不能带上一轮的速度", 0L, (resumed as TaskState.Running).speedBps)
        assertEquals("恢复的帧不能带上一轮的剩余时间", -1L, resumed.etaSeconds)
    }

    @Test
    fun `冲突答复后立刻离开等待冲突状态`() = runBlocking {
        // 审计 🔵7：askConflict 直接写 WaitingConflict，离开该状态只靠下一条字节回调；
        // 0 字节文件 / 纯目录 / 立刻失败的写都不回调 → 模态框滞留，
        // 而 answeredConflictToken == token 会把重复点击静默吞掉。
        val srcVfs = FakeVfs().dir("/src").file("/src/a.bin", 10)
        val dstVfs = FakeVfs().dir("/dst").file("/dst/a.bin", 5)
        val locator = FakeLocator(mapOf("srcv" to srcVfs, "dstv" to dstVfs))
        val task = TransferTask(
            request = TransferRequest(
                sources = listOf(uri("srcv", "/src/a.bin")),
                destDir = uri("dstv", "/dst"),
                op = TransferOp.COPY,
                conflict = ConflictPolicy.ASK,
            ),
            planner = FileOperationPlanner(locator),
            locator = locator,
            resumeStore = InMemoryResumeStore(),
        )
        val job = launch(Dispatchers.Default) { task.run() }
        withTimeout(10_000) { while (task.state.value !is TaskState.WaitingConflict) delay(5) }

        task.resolveConflict(ConflictDecision(ConflictPolicy.OVERWRITE))

        val after = task.state.value
        assertTrue(
            "答复后必须立刻离开「等待冲突处理」（答复后=$after），不能等下一条字节回调",
            after !is TaskState.WaitingConflict,
        )
        withTimeout(10_000) { job.join() }
        assertTrue("任务应正常完成，实际 ${task.state.value}", task.state.value is TaskState.Done)
        assertEquals("覆盖后目标内容来自源", 10L, dstVfs.nodes["/dst/a.bin"]?.size)
    }

    /**
     * 列表只是「看起来」巨大的 VFS：子项按需合成，用来证明上限检查发生在**枚举过程中**
     * （[childReads] < 总数 = 没枚举完就抛了）。
     */
    private class SyntheticChildrenVfs(
        private val inner: FakeVfs,
        private val total: Int,
    ) : VirtualFileSystem by inner {
        val childReads = java.util.concurrent.atomic.AtomicInteger(0)

        override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> {
            val base = inner.list(uri, options)
            return object : AbstractList<FileMetadata>() {
                override val size: Int get() = base.size + total
                override fun get(index: Int): FileMetadata =
                    if (index < base.size) {
                        base[index]
                    } else {
                        childReads.incrementAndGet()
                        FileMetadata(
                            uri = uri.child("bulk-$index"),
                            name = "bulk-$index",
                            isDirectory = false,
                            isSymlink = false,
                            size = 0,
                        )
                    }
            }
        }
    }
}
