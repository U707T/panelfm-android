package com.u707t.panelfm.core.vfs.smb

import com.hierynomus.msfscc.FileAttributes
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 5 批 🔴1：递归删除不能穿过重解析点。
 *
 * 旧实现：`toMeta` 从不设 `isSymlink`；`deleteRecursive` 对每个子项无条件递归。
 * SMBJ 默认**由服务端解析**重解析点（junction / 符号链接），于是「删一个目录」会连
 * 链接目标里的真实数据一起删掉 —— 本地后端为此专门有 `deleteTreeNoFollow`。
 *
 * 用例全部跑在假 share（[SmbTreeDeleter]）上：纯 JVM，不需要真服务器。
 */
class SmbReparseDeleteTest {

    private val dirBit = FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value
    private val linkBit = FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value
    private val fileBit = FileAttributes.FILE_ATTRIBUTE_ARCHIVE.value

    private fun uri(path: String) = VfsUri.of("smb", "nas", path)

    private class FakeDeleter(
        private val tree: Map<String, List<SmbDirChild>>,
        private val refuseLinkOpen: Boolean = false,
    ) : SmbTreeDeleter {
        val listed = mutableListOf<String>()
        val plainDeletes = mutableListOf<String>()
        val linkDeletes = mutableListOf<String>()

        override fun children(rel: String): List<SmbDirChild> {
            listed += rel
            return tree[rel] ?: emptyList()
        }

        override fun deletePlain(rel: String, isDirectory: Boolean) {
            plainDeletes += rel
        }

        override fun deleteLinkItself(rel: String, isDirectory: Boolean): Boolean {
            if (refuseLinkOpen) return false
            linkDeletes += rel
            return true
        }
    }

    // ------------------------------------------------------------------ isSymlink 判定

    @Test
    fun `重解析点的列表项必须标成 isSymlink`() {
        val plainDir = smbFileMetadata(uri("/s/d"), "d", SmbDirChild("d", dirBit, size = -1L))
        assertFalse("普通目录不是链接", plainDir.isSymlink)
        assertTrue(plainDir.isDirectory)

        val plainFile = smbFileMetadata(uri("/s/a.txt"), "a.txt", SmbDirChild("a.txt", fileBit, size = 12L))
        assertFalse("普通文件不是链接", plainFile.isSymlink)
        assertEquals(12L, plainFile.size)
        assertEquals("text/plain", plainFile.mimeType)

        // junction：目录 + 重解析点 —— 两个标记都要在（计划器只跳过 isSymlink，UI 仍按目录显示）
        val junction = smbFileMetadata(uri("/s/j"), "j", SmbDirChild("j", dirBit or linkBit, size = -1L))
        assertTrue("带重解析点的目录必须标成链接：$junction", junction.isSymlink)
        assertTrue(junction.isDirectory)

        val symlinkFile = smbFileMetadata(uri("/s/l.txt"), "l.txt", SmbDirChild("l.txt", fileBit or linkBit, size = 5L))
        assertTrue("带重解析点的文件必须标成链接：$symlinkFile", symlinkFile.isSymlink)
        assertEquals("链接自身不算目录大小", 5L, symlinkFile.size)
    }

    @Test
    fun `属性位判定只看重解析点那一位`() {
        assertTrue(smbIsReparsePoint(linkBit))
        assertTrue(smbIsReparsePoint(dirBit or linkBit))
        assertFalse(smbIsReparsePoint(dirBit))
        assertFalse(smbIsReparsePoint(fileBit))
        assertFalse(smbIsReparsePoint(0L))
        assertTrue(smbIsDirAttributes(dirBit or linkBit))
    }

    // ------------------------------------------------------------------ 递归删除

    private fun treeWithJunction() = linkedMapOf(
        "父" to listOf(
            SmbDirChild("普通目录", dirBit),
            SmbDirChild("junction", dirBit or linkBit),
            SmbDirChild("链接文件.txt", fileBit or linkBit),
            SmbDirChild("a.txt", fileBit, size = 3L),
        ),
        "父\\普通目录" to listOf(SmbDirChild("inner.txt", fileBit, size = 1L)),
    )

    @Test
    fun `删除父目录时链接只删链接本身，绝不递归进去`() = runBlocking {
        val deleter = FakeDeleter(treeWithJunction())
        val outcome = SmbDeleteOutcome()

        smbDeleteTreeNoFollow(deleter, "父", isDirectory = true, isReparsePoint = false, outcome = outcome)

        assertTrue("链接本身要删掉：${deleter.linkDeletes}", "父\\junction" in deleter.linkDeletes)
        assertTrue("文件链接也只删链接本身：${deleter.linkDeletes}", "父\\链接文件.txt" in deleter.linkDeletes)
        assertFalse(
            "绝不能把链接当目录去列子项（服务端会解析重解析点，等于读链接目标）：${deleter.listed}",
            "父\\junction" in deleter.listed,
        )
        assertFalse("链接不能被当成普通目录/文件删除：${deleter.plainDeletes}", "父\\junction" in deleter.plainDeletes)
        assertFalse(
            "文件链接不能走 rm（会删到链接目标）：${deleter.plainDeletes}",
            "父\\链接文件.txt" in deleter.plainDeletes,
        )
        assertTrue(outcome.skippedLinks.isEmpty())
        // 普通子项照常删；父目录最后删
        assertEquals("父", deleter.plainDeletes.last())
        assertEquals("父\\普通目录\\inner.txt", deleter.plainDeletes.first())
    }

    @Test
    fun `服务端拒绝不跟随打开时跳过并计数，不静默`() = runBlocking {
        val deleter = FakeDeleter(treeWithJunction(), refuseLinkOpen = true)
        val outcome = SmbDeleteOutcome()

        smbDeleteTreeNoFollow(deleter, "父", isDirectory = true, isReparsePoint = false, outcome = outcome)

        assertEquals(listOf("父\\junction", "父\\链接文件.txt"), outcome.skippedLinks)
        assertTrue("跳过的链接不能出现在删除列表里：${deleter.plainDeletes}", deleter.plainDeletes.none { it.contains("junction") })
        val message = smbSkippedReparseMessage(outcome.skippedLinks)
        assertTrue("文案必须带数量：$message", message.contains("2 个"))
        assertTrue("文案必须点名是哪几个：$message", message.contains("父\\junction"))
    }

    @Test
    fun `顶层目标本身是链接时只删链接，不列子项`() = runBlocking {
        val deleter = FakeDeleter(treeWithJunction())
        val outcome = SmbDeleteOutcome()

        smbDeleteTreeNoFollow(deleter, "父\\junction", isDirectory = true, isReparsePoint = true, outcome = outcome)

        assertEquals(listOf("父\\junction"), deleter.linkDeletes)
        assertTrue("顶层链接也不能被递归：${deleter.listed}", deleter.listed.isEmpty())
        assertTrue("顶层目录本身不能被 rmdir（会落到链接目标）：${deleter.plainDeletes}", deleter.plainDeletes.isEmpty())
        assertEquals(1, outcome.deleted)
    }

    @Test
    fun `顶层链接被服务端拒绝时也只计数，不退化成跟随删除`() = runBlocking {
        val deleter = FakeDeleter(treeWithJunction(), refuseLinkOpen = true)
        val outcome = SmbDeleteOutcome()

        smbDeleteTreeNoFollow(deleter, "父\\junction", isDirectory = true, isReparsePoint = true, outcome = outcome)

        assertEquals(listOf("父\\junction"), outcome.skippedLinks)
        assertTrue(deleter.plainDeletes.isEmpty())
        assertTrue(deleter.listed.isEmpty())
    }

    @Test
    fun `普通目录仍是先子后父的深删`() = runBlocking {
        val deleter = FakeDeleter(treeWithJunction())
        val outcome = SmbDeleteOutcome()

        smbDeleteTreeNoFollow(deleter, "父\\普通目录", isDirectory = true, isReparsePoint = false, outcome = outcome)

        assertEquals(listOf("父\\普通目录\\inner.txt", "父\\普通目录"), deleter.plainDeletes)
        assertEquals(2, outcome.deleted)
    }

    @Test
    fun `非法子项名被跳过（不越出当前目录）`() = runBlocking {
        val deleter = FakeDeleter(
            mapOf("d" to listOf(SmbDirChild("..", dirBit), SmbDirChild("a/b", fileBit), SmbDirChild("ok.txt", fileBit))),
        )
        val outcome = SmbDeleteOutcome()

        smbDeleteTreeNoFollow(deleter, "d", isDirectory = true, isReparsePoint = false, outcome = outcome)

        assertEquals(listOf("d\\ok.txt", "d"), deleter.plainDeletes)
    }

    @Test
    fun `整批取消后立即停止，文件与链接都不再处理`() = runBlocking {
        val deleter = FakeDeleter(
            mapOf(
                "d" to listOf(
                    SmbDirChild("a.txt", fileBit, size = 1L),
                    SmbDirChild("junction", dirBit or linkBit),
                    SmbDirChild("junction2", dirBit or linkBit),
                    SmbDirChild("z.txt", fileBit, size = 1L),
                ),
            ),
        )
        val outcome = SmbDeleteOutcome()
        val job = Job()
        val scope = CoroutineScope(coroutineContext + job)
        var cancelled = false

        val work = scope.async {
            smbDeleteTreeNoFollow(deleter, "d", isDirectory = true, isReparsePoint = false, outcome = outcome) {
                if (!cancelled) {
                    cancelled = true
                    job.cancel()
                }
            }
        }
        try {
            work.await()
        } catch (_: CancellationException) {
            // 预期：取消原样透传
        }

        assertEquals("取消后不能再删第二个子项：${deleter.plainDeletes}", listOf("d\\a.txt"), deleter.plainDeletes)
        assertTrue("取消后不能再删链接（链接是原地删除，不经过递归入口）：${deleter.linkDeletes}", deleter.linkDeletes.isEmpty())
        assertFalse("取消后目录本身也不能删：${deleter.plainDeletes}", "d" in deleter.plainDeletes)
        assertEquals(1, outcome.deleted)
    }

    @Test
    fun `已经取消的调用不会开始删除`() = runBlocking {
        val deleter = FakeDeleter(mapOf("d" to listOf(SmbDirChild("a.txt", fileBit, size = 1L))))
        val outcome = SmbDeleteOutcome()
        val job = Job()
        job.cancel()
        val scope = CoroutineScope(coroutineContext + job)

        // UNDISPATCHED：协程体在遇到挂起点之前立即执行 —— 只有入口的取消点能在这里拦住它
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            smbDeleteTreeNoFollow(deleter, "d", isDirectory = true, isReparsePoint = false, outcome = outcome)
        }

        assertTrue("已取消的调用不能删任何东西：${deleter.plainDeletes}", deleter.plainDeletes.isEmpty())
        assertTrue("已取消的调用不能列目录：${deleter.listed}", deleter.listed.isEmpty())
        assertEquals(0, outcome.deleted)
    }
}
