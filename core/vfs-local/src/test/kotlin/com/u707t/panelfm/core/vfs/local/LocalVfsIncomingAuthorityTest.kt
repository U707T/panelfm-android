package com.u707t.panelfm.core.vfs.local

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * `local://incoming/...` 是「用其他应用打开」的落盘卷（见 app 的 IncomingFileReceiver）。
 * 它必须映射到 `cacheDir/incoming`，而不是整个 cacheDir；否则「接收文件」卷会把缩略图、
 * 日志、临时文件一起暴露出来。
 *
 * 另外钉住 2026-12-22 审计复核 🟡1：这一卷是 **cache**（7 天 / 512 MB / 冷启动 / 系统清缓存都会删），
 * 所以**用户写入**必须显式拒绝并提示保存到内部存储；接收器自己直写文件系统不受影响。
 */
class LocalVfsIncomingAuthorityTest {

    private fun fixture(): Pair<LocalVfs, AppDirs> {
        val dirs = AppDirs(
            Files.createTempDirectory("panelfm-files").toString(),
            Files.createTempDirectory("panelfm-cache").toString(),
        )
        val env = VfsEnv(
            appDirs = dirs,
            dispatchers = PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
        )
        return LocalVfs(env) to dirs
    }

    /**
     * 卷映射用的都是 `/`（Android 上绝对路径本来就只有正斜杠）。
     *
     * 这个套件在 Windows 的隔离 runner 里也会跑，那里 `File.absolutePath` 是反斜杠；
     * 所以**测试侧**统一走「规范化绝对路径 + 只比较正斜杠」，
     * 生产语义（去掉卷前缀后仍是 `/` 开头的卷内路径）不变。Linux/CI 上两种写法等价。
     */
    private fun canonical(path: String): String = File(path).canonicalPath.replace('\\', '/')

    private fun posix(path: String): String = path.replace('\\', '/')

    @Test
    fun `incoming 卷只映射到 cache-incoming 子目录`() {
        val (vfs, dirs) = fixture()
        val uri = VfsUri.of("local", LocalVolumes.AUTHORITY_INCOMING, "/a.txt")

        val path = vfs.absolutePath(uri)
        assertEquals(canonical(File(dirs.incomingDir, "a.txt").absolutePath), canonical(path))
        // 互为反函数：卷内路径 → 绝对路径 → 卷内路径必须回到同一个 uri。
        assertEquals(uri, vfs.uriOf(LocalVolumes.AUTHORITY_INCOMING, path))
    }

    @Test
    fun `incoming 卷根目录等于 incomingDir`() {
        val (vfs, dirs) = fixture()
        val root = VfsUri.of("local", LocalVolumes.AUTHORITY_INCOMING, "/")

        assertEquals(dirs.incomingDir, vfs.absolutePath(root))
        assertEquals(root, vfs.uriOf(LocalVolumes.AUTHORITY_INCOMING, dirs.incomingDir))
    }

    @Test
    fun `incoming 卷不能反解到整个 cacheDir`() {
        val (vfs, dirs) = fixture()
        // 关键回归：旧实现曾用整个 cacheDir 做卷映射；「接收文件」卷必须是 cacheDir/incoming 子目录。
        val uri = VfsUri.of("local", LocalVolumes.AUTHORITY_INCOMING, "/thumbs/x.png")
        val path = vfs.absolutePath(uri)

        assertEquals(uri, vfs.uriOf(LocalVolumes.AUTHORITY_INCOMING, path))
        assertEquals(canonical(File(dirs.incomingDir, "thumbs/x.png").absolutePath), canonical(path))
        // 卷前缀必须是 incomingDir 本身：只有这样 cache/thumbs 才不会被摊进「接收文件」卷。
        assertTrue(
            "映射结果必须落在 incomingDir 之下：$path",
            canonical(path).startsWith(canonical(dirs.incomingDir) + "/"),
        )
    }

    // ------------------------------------------------------------------ 审计 🟡1：接收卷拒绝用户写入

    private fun incoming(path: String): VfsUri = VfsUri.of("local", LocalVolumes.AUTHORITY_INCOMING, path)

    /** 断言抛出的就是「缓存目录」这条用户可见文案，而不是别的失败（权限/IO 之类）。 */
    private fun assertIncomingWriteDenied(block: suspend () -> Unit) = runBlocking {
        try {
            block()
            fail("往「接收文件」卷写入必须被拒绝")
        } catch (e: VfsException.Permission) {
            assertEquals(LocalVolumes.INCOMING_WRITE_DENIED, e.message)
            assertEquals("用户可见文案必须与常量一致", LocalVolumes.INCOMING_WRITE_DENIED, e.userMessage)
            assertTrue("文案必须指路：${e.userMessage}", e.userMessage.contains("保存到内部存储"))
        }
    }

    @Test
    fun `粘贴与新建目录写入接收卷被拒绝`() = runBlocking {
        val (vfs, dirs) = fixture()
        try {
            assertIncomingWriteDenied { vfs.mkdir(incoming("/新建文件夹")) }
            assertIncomingWriteDenied { vfs.touch(incoming("/a.txt")) }
            assertFalse("被拒绝后不能留下目录", File(dirs.incomingDir, "新建文件夹").exists())
            assertFalse("被拒绝后不能留下空文件", File(dirs.incomingDir, "a.txt").exists())
        } finally {
            File(dirs.filesDir).deleteRecursively()
            File(dirs.cacheDir).deleteRecursively()
        }
    }

    @Test
    fun `流式写入接收卷被拒绝（粘贴、编辑器保存、解压落点）`() = runBlocking {
        val (vfs, dirs) = fixture()
        try {
            assertIncomingWriteDenied { vfs.openWrite(incoming("/a.txt"), 3, 0) }
            assertIncomingWriteDenied {
                vfs.openWriteStaged(incoming("/a.txt"), 3, 0, incoming("/.a.txt.panelfm.part"))
            }
            assertFalse("不能留下 .part 半成品", File(dirs.incomingDir, "a.txt.panelfm.part").exists())
        } finally {
            File(dirs.filesDir).deleteRecursively()
            File(dirs.cacheDir).deleteRecursively()
        }
    }

    @Test
    fun `服务端复制与重命名到接收卷被拒绝`() = runBlocking {
        val (vfs, dirs) = fixture()
        try {
            val source = File(dirs.filesDir, "src.txt").apply { writeText("hello") }
            val from = vfs.uriOf(LocalVolumes.AUTHORITY_APP, source.absolutePath)

            assertIncomingWriteDenied { vfs.serverSideCopy(from, incoming("/src.txt")) }
            assertFalse("复制被拒绝后目标不能存在", File(dirs.incomingDir, "src.txt").exists())

            assertIncomingWriteDenied { vfs.rename(from, incoming("/src.txt")) }
            assertTrue("重命名被拒绝时源文件必须还在", source.exists())
        } finally {
            File(dirs.filesDir).deleteRecursively()
            File(dirs.cacheDir).deleteRecursively()
        }
    }

    /** 只挡「往里写」：从接收卷移出去是用户主动保存，删缓存文件也是安全的。 */
    @Test
    fun `从接收卷移出到应用私有目录仍然允许`() = runBlocking {
        val (vfs, dirs) = fixture()
        try {
            File(dirs.incomingDir).mkdirs()
            val received = File(dirs.incomingDir, "a.txt").apply { writeText("payload") }
            val target = File(dirs.filesDir, "a.txt")

            assertTrue(
                vfs.rename(
                    incoming("/a.txt"),
                    vfs.uriOf(LocalVolumes.AUTHORITY_APP, target.absolutePath),
                ),
            )
            assertFalse("移动后接收卷里不再有这一份", received.exists())
            assertEquals("payload", target.readText())

            File(dirs.incomingDir, "cache-me.txt").writeText("x")
            vfs.delete(listOf(incoming("/cache-me.txt")))
            assertFalse("删除接收卷里的缓存文件仍然允许", File(dirs.incomingDir, "cache-me.txt").exists())
        } finally {
            File(dirs.filesDir).deleteRecursively()
            File(dirs.cacheDir).deleteRecursively()
        }
    }

    /**
     * 接收器的落盘路径**不经过 VFS**（`IncomingFileReceiver` 用 `FileOutputStream` + `Files.move`
     * 直接写 `appDirs.incomingDir`），所以上面的拒绝不能影响「用其他应用打开」。
     * 这里用同样的顺序（写 `.part` → 原子 rename）复现，并确认 VFS 只读入口仍能看到结果。
     */
    @Test
    fun `接收器直写文件系统不受写保护影响且能被列出`() = runBlocking {
        val (vfs, dirs) = fixture()
        try {
            File(dirs.incomingDir).mkdirs()
            val part = File(dirs.incomingDir, "photo.jpg.7.part")
            FileOutputStream(part).use { it.write("jpeg-bytes".toByteArray()) }
            val target = File(dirs.incomingDir, "photo.jpg")
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)

            assertEquals("jpeg-bytes", target.readText())
            assertFalse(part.exists())
            val listed = vfs.list(incoming("/"))
            assertNotNull(listed.firstOrNull { it.name == "photo.jpg" })
            val reader = vfs.openRead(incoming("/photo.jpg"))
            try {
                val buffer = ByteArray(32)
                val n = reader.read(buffer, 0, buffer.size)
                assertEquals("jpeg-bytes", String(buffer, 0, n))
            } finally {
                reader.close()
            }
        } finally {
            File(dirs.filesDir).deleteRecursively()
            File(dirs.cacheDir).deleteRecursively()
        }
    }
}
