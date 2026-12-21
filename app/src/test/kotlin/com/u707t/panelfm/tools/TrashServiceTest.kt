package com.u707t.panelfm.tools

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.local.LocalVfs
import com.u707t.panelfm.core.vfs.local.LocalVolumes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 回收站首套回归（第 8 批）。
 *
 * 覆盖：移入（含索引写入）/ 索引写失败回滚（第 8 批 🟡1 的跨卷回滚缺口对应语义）/
 * 还原重名不覆盖（(1) 后缀）/ 彻底删除。
 */
class TrashServiceTest {
    @Test fun failedRestoreKeepsRecoverablePayloadAndIndex() = runTest {
        val svc = newService()
        val src = sourceFile(content = "only copy")
        assertEquals(1, svc.moveToTrash(listOf(localUri(src))))
        val entry = svc.list().single()
        val parent = src.parentFile!!
        assertTrue(parent.delete())
        parent.writeText("parent path is now a file")
        assertFalse(svc.restore(entry))
        assertEquals("only copy", File(dirs.trashDir, entry.trashName).readText())
        assertEquals(entry.id, svc.list().single().id)
    }
    @Test fun purgeDirectoryPreservesExternalSymlinkTarget() = runTest {
        val svc = newService()
        val external = tmp.newFolder("external")
        File(external, "keep").writeText("keep")
        val source = tmp.newFolder("linked-source")
        val link = File(source, "link").toPath()
        org.junit.Assume.assumeTrue(runCatching {
            java.nio.file.Files.createSymbolicLink(link, external.toPath()); true
        }.getOrDefault(false))
        assertEquals(1, svc.moveToTrash(listOf(localUri(source))))
        assertTrue(svc.purge(svc.list().single()))
        assertEquals("keep", File(external, "keep").readText())
    }

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dirs: AppDirs
    private lateinit var service: TrashService

    private fun newService(): TrashService {
        dirs = AppDirs(
            tmp.newFolder("files").absolutePath,
            tmp.newFolder("cache").absolutePath,
        ).also { it.ensure() }
        val env = VfsEnv(
            appDirs = dirs,
            // 显式给全四个调度器：默认 main = Dispatchers.Main.immediate 在 JVM 测试里不可用
            dispatchers = PanelDispatchers(
                io = Dispatchers.IO,
                vfs = Dispatchers.IO,
                decode = Dispatchers.Default,
                main = Dispatchers.Unconfined,
            ),
        )
        // TrashService 只依赖「URI → 绝对路径」这一步（纯 JVM 可测），这里注入真实 LocalVfs 的实现
        val vfs = LocalVfs(env)
        service = TrashService(dirs) { uri -> vfs.absolutePath(uri) }
        return service
    }

    private fun localUri(file: File): VfsUri =
        VfsUri.of("local", LocalVolumes.AUTHORITY_ROOT, file.absolutePath)

    /** 工作目录里的一个真实文件（模拟用户要删除的文件） */
    private fun sourceFile(name: String = "a.txt", content: String = "hello", folder: String = "workspace"): File {
        val f = File(tmp.newFolder(folder), name)
        f.writeText(content)
        return f
    }

    /**
     * 审计 🔴1：删「回收站目录本身」。
     *
     * 旧实现直接往下走：`renameTo` 把目录搬进自己的子树失败 → 退化成 copyTreeNoFollow
     * （没有包含性护栏）→ 逐层把副本拷进副本。这里锁住「拒绝 + 不产生副本 + 不动原有条目」。
     */
    @Test
    fun moveToTrashRefusesTheTrashDirectoryItself() = runTest {
        val svc = newService()
        val existing = sourceFile(content = "keep me")
        assertEquals(1, svc.moveToTrash(listOf(localUri(existing))))
        val before = svc.list().single()
        val trashDir = File(dirs.trashDir)
        assertTrue(trashDir.isDirectory)

        val result = svc.moveToTrashDetailed(listOf(localUri(trashDir)))

        assertEquals("回收站目录自己不能被搬进回收站", 0, result.recoverable)
        assertEquals("必须给出可见的拒绝计数", 1, result.rejected)
        assertTrue("回收站目录必须还在", trashDir.isDirectory)
        assertEquals("原有条目不能被删", listOf(before), svc.list())
        // 自包含副本的特征：trash 内部出现名为 trash 的目录
        org.junit.Assert.assertNull(
            "不能产生自包含副本",
            trashDir.listFiles()?.firstOrNull { it.name == "trash" },
        )
    }

    /** 审计 🔴1：删回收站目录的祖先（典型「腾空间」：删掉整个应用私有目录）。 */
    @Test
    fun moveToTrashRefusesAncestorOfTheTrashDirectory() = runTest {
        val svc = newService()
        val existing = sourceFile(content = "keep me too")
        assertEquals(1, svc.moveToTrash(listOf(localUri(existing))))
        val before = svc.list().single()
        val filesDir = File(dirs.filesDir)

        val result = svc.moveToTrashDetailed(listOf(localUri(filesDir)))

        assertEquals(0, result.recoverable)
        assertEquals(1, result.rejected)
        assertTrue("祖先目录必须还在", filesDir.isDirectory)
        assertEquals(listOf(before), svc.list())
        // AppDirs.ensure() 只会建 trash / keys 两个子目录；出现别的目录就是自包含副本的残留。
        val stray = filesDir.listFiles()?.filter { it.isDirectory && it.name !in setOf("trash", "keys") } ?: emptyList()
        assertTrue("不能产生自包含副本：$stray", stray.isEmpty())
    }

    /**
     * 审计 🟡2：删除「断链符号链接」。
     *
     * 旧实现用 `exists()`（跟随链接）判断 payload，断链条目移入回收站后**列表里看不到**，
     * 之后任何一次 `save()` 都会把它的 sidecar 删掉 → payload 变成不显示、不计费、不清理的孤儿。
     *
     * 注意平台差异：Windows 上 `File.exists()` 对断链返回 **true**（stat 命中的是 reparse point 本身），
     * 只有 Android/ext4 语义（exists() 跟随链接 → false）才会走到旧实现的错误分支。
     * 因此本用例在 Windows 本机是「形态 + 可见性 + 还原」的固定断言，
     * 在 CI（Android 单测）上才是真正的回归断言。
     */
    @Test
    fun danglingSymlinkStaysListedAndRestores() = runTest {
        val svc = newService()
        val workspace = tmp.newFolder("links")
        val goneTarget = File(workspace, "gone.txt")
        val link = File(workspace, "dangling")
        org.junit.Assume.assumeTrue(
            "该平台不允许创建符号链接",
            runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), goneTarget.toPath()); true }
                .getOrDefault(false),
        )
        assertFalse("断链本身不能存在（这正是本用例的前提）", goneTarget.exists())

        assertEquals(1, svc.moveToTrash(listOf(localUri(link))))
        val entry = svc.list().single() // 关键：断链条目必须可见
        assertEquals("dangling", entry.name)
        assertFalse("链接本身按文件处理", entry.isDirectory)
        assertTrue(
            "payload 必须仍然是一条符号链接（不是被跟随后的空文件）",
            java.nio.file.Files.isSymbolicLink(File(dirs.trashDir, entry.trashName).toPath()),
        )

        // 再触发一次「读索引 → 写索引」：旧实现会在这里删掉断链条目的 sidecar。
        val other = sourceFile(name = "other.txt", content = "x", folder = "workspace2")
        assertEquals(1, svc.moveToTrash(listOf(localUri(other))))
        assertEquals("断链条目不能被 save() 摘掉", 2, svc.list().size)

        assertTrue(svc.restore(entry))
        assertTrue("必须还原回原位", java.nio.file.Files.isSymbolicLink(link.toPath()))
        assertEquals(listOf(other.name), svc.list().map { it.name })
    }

    /**
     * 审计 🟡4：索引里的死条目不过滤会让「还原」永远失败且文案误导。
     *
     * 现在 [TrashService.list] 跳过死条目，[TrashService.restoreResult] 明确区分
     * 「副本已经不存在」和「原位置不可写」，下一次 save() 顺手把死条目从索引摘掉。
     */
    @Test
    fun deadIndexEntryIsHiddenAndReportsMissingPayload() = runTest {
        val svc = newService()
        val src = sourceFile(content = "gone")
        assertEquals(1, svc.moveToTrash(listOf(localUri(src))))
        val entry = svc.list().single()
        assertTrue(File(dirs.trashDir, entry.trashName).delete())

        assertTrue("死条目不能出现在列表里", svc.list().isEmpty())
        assertEquals(
            "副本不存在要能和「原位置不可写」区分开",
            TrashRestoreOutcome.PAYLOAD_MISSING,
            svc.restoreResult(entry),
        )
        assertEquals(0, svc.purgeAll())
        assertFalse(
            "下一次 save() 应把死条目从索引里摘掉",
            File(dirs.trashDir, "index.json").readText().contains(entry.trashName),
        )
    }

    @Test
    fun moveToTrash_movesFileAndWritesIndex() = runTest {
        val svc = newService()
        val src = sourceFile(content = "v1")

        assertEquals(1, svc.moveToTrash(listOf(localUri(src))))

        assertFalse("源文件应已移走", src.exists())
        val entry = svc.list().single()
        assertEquals("a.txt", entry.name)
        assertEquals(src.absolutePath, entry.originalPath)
        assertTrue("回收站里应有文件实体", File(dirs.trashDir, entry.trashName).exists())
        assertTrue("索引文件应已落盘", File(dirs.trashDir, "index.json").exists())
    }

    @Test
    fun moveToTrash_rollsBackWhenIndexSaveFails() = runTest {
        val svc = newService()
        val src = sourceFile(content = "v1")
        // 构造索引写失败：index.json.tmp 位置被占为目录 → writeText 必失败
        File(dirs.trashDir, "index.json.tmp").mkdirs()

        assertEquals("索引写失败应返回 0 并回滚", 0, svc.moveToTrash(listOf(localUri(src))))

        assertTrue("回滚后源文件必须还在原处", src.exists())
        assertEquals("v1", src.readText())
        assertTrue("不应留下索引条目", svc.list().isEmpty())
    }

    @Test
    fun restore_keepsBothWhenOriginalNameTaken() = runTest {
        val svc = newService()
        val src = sourceFile(content = "old")
        assertEquals(1, svc.moveToTrash(listOf(localUri(src))))
        val entry = svc.list().single()

        // 原位置又出现同名文件（用户重新创建 / 其它来源）
        src.writeText("new")
        assertTrue(svc.restore(entry))

        assertEquals("还原不得覆盖新文件", "new", src.readText())
        val sibling = File(src.parentFile, "a (1).txt")
        assertTrue("被还原的内容应落在「a (1).txt」", sibling.exists())
        assertEquals("old", sibling.readText())
        assertTrue("还原后索引应清空该条目", svc.list().isEmpty())
    }

    @Test
    fun purge_removesFileAndIndexEntry() = runTest {
        val svc = newService()
        val src = sourceFile()
        assertEquals(1, svc.moveToTrash(listOf(localUri(src))))
        val entry = svc.list().single()

        svc.purge(entry)

        assertFalse(File(dirs.trashDir, entry.trashName).exists())
        assertTrue(svc.list().isEmpty())
    }

    @Test
    fun directoryCapacityUsesAllLeafBytesAndQuotaRemovesDirectory() = runTest {
        val svc = newService()
        val src = tmp.newFolder("tree")
        File(src, "a").writeBytes(ByteArray(2048))
        File(src, "sub").mkdir()
        File(src, "sub/b").writeBytes(ByteArray(4096))
        assertEquals(1, svc.moveToTrash(listOf(localUri(src))))
        assertEquals(6144L, svc.list().single().size)
        val result = svc.autoPurge(0, 5000)
        assertEquals(1, result.first)
        assertEquals(6144L, result.second)
        assertTrue(svc.list().isEmpty())
    }

    @Test
    fun sidecarRecoversCompletedMoveWhenMainIndexIsMissingOrCorrupt() = runTest {
        val svc = newService()
        val src = sourceFile(content = "recover me")
        assertEquals(1, svc.moveToTrash(listOf(localUri(src))))
        val before = svc.list().single()
        val index = File(dirs.trashDir, "index.json")
        assertTrue(index.delete())
        val reopenedVfs = LocalVfs(VfsEnv(dirs,
            PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined)))
        val reopened = TrashService(dirs) { uri -> reopenedVfs.absolutePath(uri) }
        assertEquals(before, reopened.list().single())
        index.writeText("broken-json")
        assertEquals(before, reopened.list().single())
        assertTrue(reopened.restore(before))
        assertEquals("recover me", src.readText())
        assertTrue(reopened.list().isEmpty())
    }

    @Test
    fun pendingMoveMetadataDoesNotPublishAnIncompleteCopyWhileSourceExists() = runTest {
        val svc = newService()
        val src = sourceFile(content = "complete original")
        val metadata = File(dirs.trashDir, ".entries").apply { mkdirs() }
        File(dirs.trashDir, "incomplete").writeText("part")
        File(metadata, "incomplete.json").writeText(org.json.JSONObject().apply {
            put("id", "incomplete"); put("trashName", "incomplete"); put("name", src.name)
            put("originalPath", src.absolutePath); put("size", 17); put("deletedAt", 1L)
            put("isDirectory", false); put("pending", true)
        }.toString())
        assertTrue(svc.list().isEmpty())
        assertEquals("complete original", src.readText())
    }

    @Test
    fun pendingMetadataRecoversMoveCompletedBeforeCommitMarker() = runTest {
        val svc = newService()
        val src = sourceFile(content = "recover pending")
        assertEquals(1, svc.moveToTrash(listOf(localUri(src))))
        val before = svc.list().single()
        val metadata = File(File(dirs.trashDir, ".entries"), before.trashName + ".json")
        metadata.writeText(org.json.JSONObject(metadata.readText()).put("pending", true).toString())
        assertTrue(File(dirs.trashDir, "index.json").delete())
        assertEquals(before, svc.list().single())
        assertTrue(svc.restore(before))
        assertEquals("recover pending", src.readText())
    }
}
