package com.u707t.panelfm.core.vfs.local

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.partNameOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * vfs-local 事故路径回归（第 4 批审计 🔵5）：
 *
 * 本地删除 / 写入是**用户数据第一现场**，此前零自动化覆盖。四条历史事故路径：
 *  1. 符号链接删除不跟随（`deleteRecursively`）；
 *  2. commit 原子替换已有文件（`ATOMIC_MOVE`）；
 *  3. 续传打开时截断偏移之后的残留尾巴（`LocalWriter` init）；
 *  4. 跨卷 rename 退化（`copyAndDelete`，从 `rename` 中抽出以便直接命中）。
 *
 * 说明：JVM 单测只走「不碰 `android.system.Os` / `StatFs`」的路径（delete / rename /
 * openWrite / commit）；`stat` / `list` 的权限字段覆盖仍需真机或后续注入 `LocalOs` 脸面。
 */
class LocalVfsSafetyTest {

    private fun env(): VfsEnv = VfsEnv(
        appDirs = AppDirs(Files.createTempDirectory("f").toString(), Files.createTempDirectory("c").toString()),
        dispatchers = PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    private fun uri(path: String): VfsUri = VfsUri.of("local", LocalVolumes.AUTHORITY_ROOT, path)

    private fun vfs(): LocalVfs = LocalVfs(env())

    private fun tempDir(): File = Files.createTempDirectory("lf").toFile()

    @Test
    fun `删除符号链接只删链接本身，不进入链接目标`() = runBlocking {
        val base = tempDir()
        val target = File(base, "target").apply { mkdirs() }
        File(target, "keep.txt").writeText("keep")
        val link = File(base, "link").toPath()
        Files.createSymbolicLink(link, target.toPath())

        vfs().delete(listOf(uri(link.toAbsolutePath().toString())))

        assertTrue("链接目标里的文件必须还在（旧实现会递归删光）", File(target, "keep.txt").exists())
        assertTrue("链接本身必须被删除", !Files.exists(link, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `删除悬空符号链接不抛异常且只删链接`() = runBlocking {
        val base = tempDir()
        val dangling = File(base, "dangling").toPath()
        Files.createSymbolicLink(dangling, File(base, "missing-target").toPath())

        vfs().delete(listOf(uri(dangling.toAbsolutePath().toString())))

        assertTrue("悬空链接也应被删除", !Files.exists(dangling, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `commit 原子替换已有文件且不残留 part`() = runBlocking {
        val base = tempDir()
        val target = File(base, "a.bin").apply { writeBytes(ByteArray(3) { 1 }) }
        val v = vfs()

        val writer = v.openWrite(uri(target.absolutePath), size = 5, offset = 0)
        writer.write("hello".toByteArray(), 0, 5)
        writer.commit()

        assertEquals(5L, target.length())
        assertArrayEquals("旧内容必须被整体替换", "hello".toByteArray(), target.readBytes())
        assertTrue("part 文件必须已被移走", !File(base, partNameOf("a.bin")).exists())
    }

    @Test
    fun `续传打开时截断偏移之后的残留尾巴`() = runBlocking {
        val base = tempDir()
        val target = File(base, "b.bin")
        // 模拟上次中断：.part 里多留了 10 字节
        File(base, partNameOf("b.bin")).writeBytes(ByteArray(10) { 9 })
        val v = vfs()

        val writer = v.openWrite(uri(target.absolutePath), size = 12, offset = 4)
        writer.write(byteArrayOf(7, 7, 7), 0, 3)
        writer.commit()

        assertArrayEquals(
            "前 4 字节保留、偏移后的残留尾巴必须被截掉",
            byteArrayOf(9, 9, 9, 9, 7, 7, 7),
            target.readBytes(),
        )
    }

    @Test
    fun `rename 同卷成功且拒绝覆盖已有目标`() = runBlocking {
        val base = tempDir()
        val src = File(base, "x.txt").apply { writeText("x") }
        val dst = File(base, "y.txt")
        val v = vfs()

        assertTrue(v.rename(uri(src.absolutePath), uri(dst.absolutePath)))
        assertTrue("源必须已被移走", !src.exists())
        assertEquals("x", dst.readText())

        val src2 = File(base, "z.txt").apply { writeText("z") }
        var conflicted = false
        try {
            v.rename(uri(src2.absolutePath), uri(dst.absolutePath))
        } catch (_: VfsException.Conflict) {
            conflicted = true
        }
        assertTrue("目标已存在时必须抛 Conflict（由引擎先删再改名）", conflicted)
    }

    @Test
    fun `跨卷退化 copyAndDelete：复制目录后删除源`() = runBlocking {
        val base = tempDir()
        val src = File(base, "tree").apply { mkdirs() }
        File(src, "a.txt").writeText("a")
        File(src, "sub").mkdirs()
        File(src, "sub/b.txt").writeText("b")
        val dst = File(base, "tree-copy")

        assertTrue(vfs().copyAndDelete(src, dst))

        assertTrue("目标目录必须递归复制", File(dst, "sub/b.txt").readText() == "b")
        assertTrue("源目录必须已删除", !src.exists())
    }

    @Test
    fun `serverSideCopy 目录分支不跟随符号链接`() = runBlocking {
        // v2.8.10（审计 🟡3）：目录分支旧实现用 Files.walk + Files.isDirectory / Files.copy，
        // 两者默认跟随链接 —— 指向目录的链接在目标处变成**空目录且复制报告成功**，
        // 指向文件的链接被整份复制（体积翻倍，还可能把链接指向的私有文件搬进目标）。
        val base = tempDir()
        val src = File(base, "tree").apply { mkdirs() }
        File(src, "a.txt").writeText("a")
        val innerDir = File(base, "inner").apply { mkdirs() }
        File(innerDir, "private.txt").writeText("secret")
        val innerFile = File(base, "inner-file.txt").apply { writeText("payload") }
        Files.createSymbolicLink(File(src, "dir-link").toPath(), innerDir.toPath())
        Files.createSymbolicLink(File(src, "file-link").toPath(), innerFile.toPath())
        val dst = File(base, "tree-copy")

        assertTrue(
            "服务端复制目录应成功",
            vfs().serverSideCopy(uri(src.absolutePath), uri(dst.absolutePath)),
        )

        assertEquals("普通文件照常复制", "a", File(dst, "a.txt").readText())
        val dirLink = File(dst, "dir-link")
        assertTrue(
            "指向目录的链接必须仍是链接（旧实现会变成空目录还报成功）",
            Files.isSymbolicLink(dirLink.toPath()),
        )
        assertTrue(
            "不能是实体目录：旧实现把链接解引用成了空目录",
            !Files.isDirectory(dirLink.toPath(), LinkOption.NOFOLLOW_LINKS),
        )
        assertEquals(
            "目录链接的目标要保持原样（不再是原来的绝对路径 = 被解引用过）",
            innerDir.toPath(),
            Files.readSymbolicLink(dirLink.toPath()),
        )
        val fileLink = File(dst, "file-link")
        assertTrue(
            "指向文件的链接必须仍是链接（旧实现会整份复制一份内容）",
            Files.isSymbolicLink(fileLink.toPath()),
        )
        assertEquals(
            "链接目标要保持原样，不能被改写成复制出来的普通文件",
            innerFile.toPath(),
            Files.readSymbolicLink(fileLink.toPath()),
        )
    }

    @Test
    fun `canonical identity unifies app incoming root aliases and symlinks`() {
        val filesDir = Files.createTempDirectory("identity-files").toFile()
        val cacheDir = Files.createTempDirectory("identity-cache").toFile()
        val env = VfsEnv(
            appDirs = AppDirs(filesDir.absolutePath, cacheDir.absolutePath),
            dispatchers = PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
        )
        val v = LocalVfs(env)
        val appFile = File(filesDir, "identity.txt").apply { writeText("app") }
        val incomingFile = File(File(cacheDir, AppDirs.INCOMING_SUBDIR), "received.txt").apply {
            parentFile?.mkdirs()
            writeText("incoming")
        }
        val appUri = VfsUri.of("local", LocalVolumes.AUTHORITY_APP, "/identity.txt")
        val appRootAlias = uri(appFile.absolutePath)
        val incomingUri = VfsUri.of("local", LocalVolumes.AUTHORITY_INCOMING, "/received.txt")
        val incomingRootAlias = uri(incomingFile.absolutePath)

        assertEquals(true, v.sameFileIdentity(appUri, appRootAlias))
        assertEquals(appFile.canonicalPath, v.fileIdentityPath(appUri))
        assertEquals(true, v.sameFileIdentity(incomingUri, incomingRootAlias))
        assertEquals(incomingFile.canonicalPath, v.fileIdentityPath(incomingUri))

        val symlink = File(filesDir, "identity-link.txt").toPath()
        Files.createSymbolicLink(symlink, appFile.toPath())
        assertEquals(true, v.sameFileIdentity(appUri, uri(symlink.toString())))
        assertEquals(appFile.canonicalPath, v.fileIdentityPath(uri(symlink.toString())))
    }

    @Test
    fun `missing destinations still share canonical identity paths`() {
        val environment = env()
        val v = LocalVfs(environment)
        val appUri = VfsUri.of("local", LocalVolumes.AUTHORITY_APP, "/new/sub/file.bin")
        val rootUri = uri(File(File(environment.appDirs.filesDir), "new/sub/file.bin").absolutePath)
        assertEquals(v.fileIdentityPath(appUri), v.fileIdentityPath(rootUri))
        assertEquals(true, v.sameFileIdentity(appUri, rootUri))
    }

    @Test
    fun `part 丢失时提交失败不得删除已有目标`() = runBlocking {
        val base = tempDir()
        val target = File(base, "keep.txt").apply { writeText("original") }
        val writer = vfs().openWrite(uri(target.absolutePath), 3, 0)
        writer.write("new".toByteArray(), 0, 3)
        writer.close()
        assertTrue(File(base, partNameOf(target.name)).delete())
        assertTrue(runCatching { writer.commit() }.isFailure)
        assertEquals("original", target.readText())
        writer.abort()
        assertEquals("original", target.readText())
    }

    @Test
    fun `目标变成空目录时不得删除目录后再声称保存成功`() = runBlocking {
        val base = tempDir()
        val target = File(base, "keep-directory").apply { mkdir() }
        val writer = vfs().openWrite(uri(target.absolutePath), 3, 0)
        writer.write("new".toByteArray(), 0, 3)
        assertTrue(runCatching { writer.commit() }.isFailure)
        assertTrue(target.isDirectory)
        writer.abort()
        assertTrue(target.isDirectory)
    }
}
