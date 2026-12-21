package com.u707t.panelfm.tools

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 回收站搬运的**进度 / 取消 / 空间预检**（审计 🟡，audit-browser#2）。
 *
 * 这一套刻意不构造 Android 版 `LocalVfs`（它 import `android.os.StatFs`，纯 JVM 里构造不出来）：
 * [TrashService] 只依赖「URI → 绝对路径」这一步，测试注入 `uri.path` 即可，文件系统仍是真实的
 * 临时目录（`TemporaryFolder`），所以断言的是真实的 rename / copy / 删除行为。
 */
class TrashProgressTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dirs: AppDirs

    private fun newService(): TrashService {
        dirs = AppDirs(
            tmp.newFolder("files").absolutePath,
            tmp.newFolder("cache").absolutePath,
        ).also { it.ensure() }
        // 与生产同一条路径映射规则（`authority=root` → 直接用 path）；只是不经 Android 的 LocalVfs
        return TrashService(dirs) { uri -> uri.path.trimEnd('/').ifEmpty { "/" } }
    }

    private fun localUri(file: File): VfsUri = VfsUri.of("local", "root", file.absolutePath)

    // ---------------------------------------------------------------- 进度

    @Test
    fun `进度按预枚举的条目数上报并收尾在 total`() = runBlocking {
        val svc = newService()
        val tree = tmp.newFolder("tree")
        File(tree, "a.txt").writeText("a")
        File(tree, "sub").mkdirs()
        File(tree, "sub/b.txt").writeText("b")

        val events = mutableListOf<Triple<Int, Int, String>>()
        val result = svc.moveToTrashDetailed(listOf(localUri(tree))) { done, total, name ->
            events += Triple(done, total, name)
        }

        assertEquals(1, result.recoverable)
        // 目录自身 + a.txt + sub + b.txt = 4；枚举与搬运用同一口径，进度条才能走满
        assertEquals("总量必须是枚举到的条目数", setOf(4), events.map { it.second }.toSet())
        assertEquals("最后一次上报必须到达 total", 4, events.last().first)
        // 单调不减（UI 的进度条不允许回退）
        assertEquals(events.map { it.first }.sorted(), events.map { it.first })
        // 首帧就报一次（done=0），否则进度条在慢速枚举期间空白
        assertEquals(0, events.first().first)
    }

    @Test
    fun `枚举失败时 total 用 -1 表示未知`() = runBlocking {
        val svc = newService()
        val real = File(tmp.newFolder("ws"), "real.txt").apply { writeText("x") }
        val missing = File(tmp.root, "not-there.txt")

        val totals = mutableListOf<Int>()
        svc.moveToTrashDetailed(listOf(localUri(real), localUri(missing))) { _, total, _ -> totals += total }

        assertEquals("任一枚举失败都不能假装知道总量", setOf(-1), totals.toSet())
        // 真实文件仍然照常搬走（一条坏输入不能拖垮整批）
        assertEquals(1, svc.list().size)
        assertFalse(real.exists())
    }

    // ---------------------------------------------------------------- 混合远端项（2026-12-22 审计 🔵）

    @Test
    fun `进度总量只统计 local 项 远端项不参与`() = runBlocking {
        val svc = newService()
        val tree = tmp.newFolder("mixed")
        File(tree, "a.txt").writeText("a")
        File(tree, "sub").mkdirs()
        File(tree, "sub/b.txt").writeText("b")
        // 远端项：没有本地路径。旧实现对它也调 absolutePathOf → 异常被吞成 null
        // → 整批 total 被打成 -1，明明本地这 4 个条目完全可枚举。
        val remote = VfsUri.of("sftp", "host:22", "/remote/file.txt")

        val totals = linkedSetOf<Int>()
        val names = mutableListOf<String>()
        svc.moveToTrashDetailed(listOf(localUri(tree), remote)) { _, total, name ->
            totals += total
            names += name
        }

        assertEquals("远端项不能把总量打成 -1", setOf(4), totals)
        assertTrue("远端项要在进度文案里区分出来：$names", names.any { it.contains("远端项") && it.contains("不参与") })
        assertEquals("本地项仍然照常搬走", 1, svc.list().size)
        assertFalse("源目录已被搬走", tree.exists())
    }

    @Test
    fun `进度总量的三条口径（纯函数）`() {
        // ① 只累加 local 项的条目数，远端项不参与
        assertEquals(
            5,
            trashProgressTotal(
                listOf(TrashItemCount.Local(3), TrashItemCount.Remote, TrashItemCount.Local(2)),
            ),
        )
        // ② local 项枚举失败 → -1（既有语义：不假装知道总量）
        assertEquals(-1, trashProgressTotal(listOf(TrashItemCount.Local(3), TrashItemCount.LocalUnknown)))
        // ③ 全远端 / 空批 → 0（UI 的 busyFraction 对 total<=0 走不定进度，等价于未知）
        assertEquals(0, trashProgressTotal(listOf(TrashItemCount.Remote, TrashItemCount.Remote)))
        assertEquals(0, trashProgressTotal(emptyList()))
    }

    @Test
    fun `远端项名字带标注且不污染 local 项`() {
        val remote = VfsUri.of("sftp", "host:22", "/r/a.txt")
        assertTrue(progressNameOf(remote, 1).contains("远端项，不参与条目统计"))
        assertTrue(progressNameOf(remote, 3).contains("本批共 3 项"))
        // local 项保持原名：调用方自己会加「移入回收站：」前缀
        assertEquals("a.txt", progressNameOf(VfsUri.of("local", "root", "/tmp/a.txt"), 3))
    }

    @Test
    fun `远端项不推进已处理数 保证 done 不超过 total`() = runBlocking {
        val svc = newService()
        val tree = tmp.newFolder("r7")
        File(tree, "a.txt").writeText("a") // 目录 + 1 个文件 = 2 个条目
        val remote = VfsUri.of("sftp", "host:22", "/r/f.txt")

        val events = mutableListOf<Pair<Int, Int>>()
        // 远端项排在最前面：旧实现 advanceAll 会 done += 1 → done > total（total 只算 local），
        // 于是进度条先到 100% 再继续搬（复核 R7 的现象）。
        svc.moveToTrashDetailed(listOf(remote, localUri(tree))) { done, total, _ ->
            events += done to total
        }

        assertTrue("done 不能超过 total：$events", events.all { (done, total) -> total <= 0 || done <= total })
        assertEquals("总量只算 local 条目", setOf(2), events.map { it.second }.toSet())
        assertEquals("收尾必须正好走满，不许多出一格", 2, events.last().first)
        assertEquals("本地项照常搬走", 1, svc.list().size)
    }

    @Test
    fun `被拒绝的条目也推进进度`() = runBlocking {
        val svc = newService()
        val trashDir = File(dirs.trashDir)
        val done = mutableListOf<Int>()
        // 删回收站目录自己 → 归属守卫拒绝，但仍属于「已处理」
        svc.moveToTrashDetailed(listOf(localUri(trashDir))) { d, _, _ -> done += d }
        assertEquals("拒绝也要推进，否则进度条永远差一截", done.last(), done.max())
        assertTrue("回收站目录必须还在", trashDir.isDirectory)
    }

    // ---------------------------------------------------------------- 取消

    @Test
    fun `取消在下一个条目生效且已完成项先落索引`() = runBlocking {
        val svc = newService()
        val first = File(tmp.newFolder("ws1"), "first.txt").apply { writeText("1") }
        val batch = tmp.newFolder("batch")
        File(batch, "x.txt").writeText("x")
        File(batch, "y.txt").writeText("y")

        val job = Job()
        val scope = CoroutineScope(Dispatchers.IO + job)
        var cancelled = false
        val deferred = scope.async {
            svc.moveToTrashDetailed(listOf(localUri(first), localUri(batch))) { doneCount, _, _ ->
                // 取消点用「已处理条目数」判定，而不是名字：首帧上报的 done=0，
                // 第一条搬完后的收尾上报 done=1（同卷 rename 路径只在收尾报一次），
                // 于是取消必然落在第一条已完成、第二条尚未开始的边界上 —— 不再与
                // 「移动是否已经落盘」赛跑（v2.10.1 CI 曾因按名字判定而偶发失败）。
                if (!cancelled && doneCount >= 1) {
                    cancelled = true
                    job.cancel()
                }
            }
        }

        val error = runCatching { deferred.await() }.exceptionOrNull()
        assertTrue("取消必须原样上抛 CancellationException：$error", error is CancellationException)

        // 已完成的条目必须在索引里 —— 否则文件「既不在原处、也不在回收站列表」
        assertEquals("已完成项必须先落索引", listOf(first.name), svc.list().map { it.name })
        assertFalse("第一条的源文件确实搬走了", first.exists())
        // 第二条完全没动（取消点在条目边界，不留半截）
        assertTrue("未开始的条目不能被删", File(batch, "x.txt").exists() && File(batch, "y.txt").exists())
        // 半截副本不能留在回收站里（`.entries` 是 sidecar 目录，不算 payload）
        val strayPayloads = File(dirs.trashDir).listFiles().orEmpty()
            .filter { it.isDirectory && it.name != ".entries" }
        assertTrue("半截副本不能留在回收站里：$strayPayloads", strayPayloads.isEmpty())
    }

    // ---------------------------------------------------------------- 空间预检（纯判定）

    @Test
    fun `空间不足的判定`() {
        val reserve = TrashMinFreeReserveBytes
        // 需要 + 预留 > 可用 → 跳过
        assertTrue(trashCopyLacksSpace(needBytes = 100L, freeBytes = 100L + reserve - 1))
        // 恰好够（含预留）→ 放行
        assertFalse(trashCopyLacksSpace(needBytes = 100L, freeBytes = 100L + reserve))
        // 未知大小（目录量不到 / 0 字节文件）→ 不拦
        assertFalse(trashCopyLacksSpace(needBytes = 0L, freeBytes = 0L))
        // 拿不到可信可用空间（usableSpace 出错返回 0）→ 不拦，宁可试一次
        assertFalse(trashCopyLacksSpace(needBytes = Long.MAX_VALUE, freeBytes = 0L))
        // 自定义预留量（测试/后续调整口径用）
        assertTrue(trashCopyLacksSpace(needBytes = 10L, freeBytes = 9L, reserveBytes = 0L))
        assertFalse(trashCopyLacksSpace(needBytes = 9L, freeBytes = 10L, reserveBytes = 0L))
    }

    // ---------------------------------------------------------------- 还原失败不留半截

    @Test
    fun `还原失败时原位置不留下不完整的同名文件`() = runBlocking {
        val svc = newService()
        val src = File(tmp.newFolder("ws2"), "data.bin").apply { writeText("payload") }
        assertEquals(1, svc.moveToTrash(listOf(localUri(src))))
        val entry = svc.list().single()

        // 原位置的父目录被换成一个普通文件 → 还原必然失败（与 TrashServiceTest 的用例同一手法）
        assertTrue(src.parentFile!!.delete())
        src.parentFile!!.writeText("parent is now a file")

        assertEquals(
            "失败要报「原位置不可写」而不是别的结局",
            TrashRestoreOutcome.TARGET_UNWRITABLE,
            svc.restoreResult(entry),
        )
        // 关键：原位置不能出现同名残片（否则用户重试只会得到「名称 (1)」）
        assertFalse("不能留下半截目标", src.exists())
        assertNotNull("payload 必须仍在回收站里", File(dirs.trashDir, entry.trashName).let { if (it.exists()) it else null })
        assertEquals("索引条目不能被摘掉", listOf(entry.id), svc.list().map { it.id })
    }
}
