package com.u707t.panelfm.open

import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** `cache/incoming` 的清理策略：年龄、残片、容量三条规则各自可验证。 */
class IncomingCacheTest {
    @Test fun currentBatchSurvivesCapacityAndAgeCleanup() {
        val d = dir()
        try {
            val now = System.currentTimeMillis()
            val first = file(d, "first", 300, IncomingCache.MAX_AGE_MS + 1, now)
            val second = file(d, "second", 300, 1000, now)
            val stale = file(d, "stale", 300, 2000, now)
            IncomingCache.cleanup(d, now = now, maxBytes = 500, protectedNames = setOf(first.name, second.name))
            assertTrue(first.exists())
            assertTrue(second.exists())
            assertFalse(stale.exists())
        } finally { d.deleteRecursively() }
    }

    private fun dir(): File = Files.createTempDirectory("incoming-cache").toFile()

    private fun file(dir: File, name: String, size: Int, ageMs: Long, now: Long): File =
        File(dir, name).apply {
            writeBytes(ByteArray(size))
            setLastModified(now - ageMs)
        }

    @Test
    fun `超过 7 天的文件被删，近期文件保留`() {
        val d = dir()
        val now = System.currentTimeMillis()
        val old = file(d, "old.txt", 10, 8L * 24 * 3600 * 1000, now)
        val recent = file(d, "recent.txt", 10, 1000, now)

        IncomingCache.cleanup(d, now = now)

        assertFalse(old.exists())
        assertTrue(recent.exists())
    }

    @Test
    fun `超过 1 小时的 part 残片被删，刚写的 part 保留`() {
        val d = dir()
        val now = System.currentTimeMillis()
        val stale = file(d, "a.txt.part", 10, 2L * 3600 * 1000, now)
        val fresh = file(d, "b.txt.part", 10, 1000, now)

        IncomingCache.cleanup(d, now = now)

        assertFalse(stale.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun `容量超限时保留最新的，删最旧的`() {
        val d = dir()
        val now = System.currentTimeMillis()
        val newest = file(d, "newest.bin", 300, 1000, now)
        val middle = file(d, "middle.bin", 300, 2000, now)
        val oldest = file(d, "oldest.bin", 300, 3000, now)

        val deleted = IncomingCache.cleanup(d, now = now, maxBytes = 500)

        assertEquals(2, deleted)
        assertTrue(newest.exists())
        assertFalse(middle.exists())
        assertFalse(oldest.exists())
    }

    @Test
    fun `容量未超限时一个都不删`() {
        val d = dir()
        val now = System.currentTimeMillis()
        val a = file(d, "a.bin", 100, 1000, now)
        val b = file(d, "b.bin", 100, 2000, now)

        assertEquals(0, IncomingCache.cleanup(d, now = now, maxBytes = 500))
        assertTrue(a.exists())
        assertTrue(b.exists())
    }

    @Test
    fun `单个文件超过容量上限时保留最新一份`() {
        val d = dir()
        val now = System.currentTimeMillis()
        val newest = file(d, "newest.bin", 600, 1000, now)
        val older = file(d, "older.bin", 100, 2000, now)

        val deleted = IncomingCache.cleanup(d, now = now, maxBytes = 500)

        // 最新文件即使自身超过 512 MB 也不能删；只删更旧的。
        assertTrue("刚收到的文件必须保留", newest.exists())
        assertFalse(older.exists())
        assertEquals(1, deleted)
    }

    /**
     * 审计 🟡5：「用其他应用打开」同一文件 N 次后，只有当前 Ready 引用的那一份受保护。
     *
     * 旧实现把每个成功接收的名字永久塞进保护集合，`cleanup` 命中就跳过年龄与容量两条规则：
     * 1.5 GB 视频打开三次会常驻 ~4.5 GB，与 `docs/OPEN-WITH.md` 承诺的 512 MB 上限矛盾。
     * 这条用例走的就是 [IncomingCache.protectionNames] 的真实判定（接收器用它算保护集合）。
     */
    @Test
    fun `重复接收同一文件后只有当前引用受保护且总量受容量约束`() {
        val d = dir()
        val now = System.currentTimeMillis()
        // a.pdf → a (1).pdf → a (2).pdf，最后一次仍在 Ready 状态里等着被打开
        val first = file(d, "a.pdf", 300, 3000, now)
        val second = file(d, "a (1).pdf", 300, 2000, now)
        val current = file(d, "a (2).pdf", 300, 1000, now)
        val ready = IncomingState.Ready(
            VfsUri.of("local", "incoming", "/a (2).pdf"),
            current.name,
            "application/pdf",
            300,
        )

        val protect = IncomingCache.protectionNames(ready, emptySet())
        assertEquals(setOf(current.name), protect)
        val deleted = IncomingCache.cleanup(d, now = now, maxBytes = 500, protectedNames = protect)

        assertEquals("超出 500 字节上限的两份旧副本必须被清掉", 2, deleted)
        assertTrue("当前引用的一份必须保留", current.exists())
        assertFalse(first.exists())
        assertFalse(second.exists())
        assertEquals("清理后总量受容量上限约束", 300L, d.listFiles()!!.sumOf { it.length() })

        // consume() 之后状态回到 Idle：连当前引用也解除保护，不会再有任何永久豁免。
        assertTrue(IncomingCache.protectionNames(IncomingState.Idle, emptySet()).isEmpty())
        // 正在写的 .part 仍然受保护（不然并发清理会删掉半截文件）。
        assertEquals(setOf("x.part"), IncomingCache.protectionNames(IncomingState.Idle, setOf("x.part")))
    }

    @Test
    fun `Batch 只保护接收目录里的副本`() {
        val ready = IncomingState.Batch(
            items = listOf(
                IncomingState.BatchItem("a.pdf", VfsUri.of("local", "incoming", "/a.pdf"), isCopy = true, mime = null, size = 1),
                IncomingState.BatchItem("b.pdf", VfsUri.of("local", "emulated", "/b.pdf"), isCopy = false, mime = null, size = 1),
            ),
            failed = emptyList(),
        )
        assertEquals(setOf("a.pdf"), IncomingCache.protectionNames(ready, emptySet()))
    }

    /**
     * 审计 🔵3：预览 / 编辑器打开过的副本必须有租约，否则「正在看的文件」会被后台清理删掉。
     *
     * `AppRoot` 进预览前就 `consume()` 把状态打回 Idle，此后 [IncomingCache.protectionNames]
     * 只看得到写入中的名字。这条用例走的正是接收器真实的保护集合口径：
     * 状态 Idle + 一个租约 → 这一份必须活过「超龄 + 超容量」两条规则。
     */
    @Test
    fun `正在预览的副本即使超龄超容量也不被清理`() {
        val d = dir()
        val now = System.currentTimeMillis()
        val watching = file(d, "watching.mp4", 600, 8L * 24 * 3600 * 1000, now)
        val stale = file(d, "stale.mp4", 600, 8L * 24 * 3600 * 1000, now)

        val protect = IncomingCache.protectionNames(
            IncomingState.Idle,
            writing = emptySet(),
            leased = setOf(watching.name),
        )

        assertEquals(setOf(watching.name), protect)
        IncomingCache.cleanup(d, now = now, maxBytes = 500, protectedNames = protect)

        assertTrue("正在预览的一份必须保留", watching.exists())
        assertFalse("没有租约的超龄副本照常清理", stale.exists())
    }

    /** 租约归还后名字重新受约束：不能变成新的「永久豁免」。 */
    @Test
    fun `租约归还后副本重新受清理规则约束`() {
        val leases = IncomingLeases()
        leases.acquire("a.mp4")
        assertEquals(setOf("a.mp4"), IncomingCache.protectionNames(IncomingState.Idle, emptySet(), leases.names()))

        leases.release("a.mp4")
        assertTrue(
            "归还后不能再受保护（否则等于永久豁免，与 512 MB 上限矛盾）",
            IncomingCache.protectionNames(IncomingState.Idle, emptySet(), leases.names()).isEmpty(),
        )
    }
}
