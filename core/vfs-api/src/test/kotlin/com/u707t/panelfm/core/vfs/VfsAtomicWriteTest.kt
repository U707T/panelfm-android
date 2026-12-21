package com.u707t.panelfm.core.vfs

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 原子写入（提取安装包 / 转换 APK 的落盘路径）。
 *
 * 锁住三条用户可见的保证：失败不留下正式名文件、临时文件一定被清掉、大小不符宁可报错。
 */
class VfsAtomicWriteTest {

    private class FakeWriter(
        private val vfs: FakeVfs,
        private val path: String,
        private val failAfter: Int?,
    ) : VfsWriter {
        private var bytes = 0L
        override val writtenBytes: Long get() = bytes

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            if (failAfter != null && bytes + length > failAfter) {
                throw java.io.IOException("模拟写入失败")
            }
            val old = vfs.files[path] ?: ByteArray(0)
            val merged = ByteArray(old.size + length)
            old.copyInto(merged)
            buffer.copyInto(merged, old.size, offset, offset + length)
            vfs.files[path] = merged
            bytes += length
        }

        override suspend fun flush() = Unit
        override suspend fun commit() = Unit
        override suspend fun abort() {
            vfs.files.remove(path)
        }

        override fun close() = Unit
    }

    private class FakeVfs(
        private val failWriteAfter: Int? = null,
        private val renameResult: Boolean = true,
        private val copyResult: Boolean = false,
        /** serverSideCopy 直接抛出的异常（模拟 401 / 507 / 断网）。 */
        private val copyFailure: Exception? = null,
    ) : VirtualFileSystem {
        val files = linkedMapOf<String, ByteArray>()
        var deleted = mutableListOf<String>()

        override val id: String = "test"
        override val scheme: String = "test"
        override val label: String = "test"
        override val capabilities = VfsCapabilities()
        override val state = MutableStateFlow<VfsState>(VfsState.Ready)

        override suspend fun connect() = Unit

        override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> =
            files.map { (path, data) ->
                FileMetadata(uri = uri.withPath(path), name = path.substringAfterLast('/'), isDirectory = false, size = data.size.toLong())
            }

        override suspend fun stat(uri: VfsUri): FileMetadata {
            val data = files[uri.path] ?: throw VfsException.NotFound(uri)
            return FileMetadata(uri = uri, name = uri.name, isDirectory = false, size = data.size.toLong())
        }

        override suspend fun mkdir(uri: VfsUri, parents: Boolean) = Unit

        override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) {
            uris.forEach {
                deleted += it.path
                files.remove(it.path)
            }
        }

        override suspend fun rename(from: VfsUri, to: VfsUri): Boolean {
            if (!renameResult) return false
            val data = files.remove(from.path) ?: return false
            files[to.path] = data
            return true
        }

        override suspend fun serverSideCopy(from: VfsUri, to: VfsUri): Boolean {
            copyFailure?.let { throw it }
            if (!copyResult) return false
            val data = files[from.path] ?: return false
            files[to.path] = data
            return true
        }

        override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader =
            ByteArrayReader(files[uri.path] ?: ByteArray(0))

        override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter =
            FakeWriter(this, uri.path, failWriteAfter)
    }

    private fun target(name: String = "app.apk") = VfsUri.of("test", "host", "/dir/$name")

    @Test
    fun `成功后只留正式名，临时名被改名掉`() = runTest {
        val vfs = FakeVfs()
        vfs.writeFileAtomically(target(), size = 6) { w ->
            w.write(byteArrayOf(1, 2, 3), 0, 3)
            w.write(byteArrayOf(4, 5, 6), 0, 3)
        }
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), vfs.files["/dir/app.apk"])
        assertEquals(1, vfs.files.size)
        assertFalse(vfs.files.keys.any { it.endsWith(".part") })
    }

    @Test
    fun `写入失败不留下正式名，并清掉临时文件`() = runTest {
        val vfs = FakeVfs(failWriteAfter = 4)
        val error = runCatching {
            vfs.writeFileAtomically(target(), size = 8) { w ->
                w.write(ByteArray(8), 0, 8)
            }
        }.exceptionOrNull()
        assertTrue("应抛 IOException，实际 $error", error is java.io.IOException)
        assertTrue("失败时不能留下正式名", !vfs.files.containsKey("/dir/app.apk"))
        assertTrue("临时文件必须清理：${vfs.files.keys}", vfs.files.isEmpty())
        assertTrue("清理要真的调用 delete：${vfs.deleted}", vfs.deleted.any { it.endsWith(".part") })
    }

    @Test
    fun `大小不符时按失败处理，不发布残缺文件`() = runTest {
        val vfs = FakeVfs()
        val error = runCatching {
            vfs.writeFileAtomically(target(), size = 10) { w ->
                w.write(ByteArray(4), 0, 4)
            }
        }.exceptionOrNull()
        assertTrue("应抛写入失败，实际 $error", error is VfsException.Io)
        assertFalse(vfs.files.containsKey("/dir/app.apk"))
    }

    @Test
    fun `改名冲突时不覆盖已有文件`() = runTest {
        val vfs = FakeVfs(renameResult = false)
        vfs.files["/dir/app.apk"] = byteArrayOf(9, 9)
        val error = runCatching {
            vfs.writeFileAtomically(target(), size = 2) { w ->
                w.write(byteArrayOf(1, 2), 0, 2)
            }
        }.exceptionOrNull()
        assertTrue("应抛冲突，实际 $error", error is VfsException.Conflict)
        assertArrayEquals("已有文件必须保持原样", byteArrayOf(9, 9), vfs.files["/dir/app.apk"])
    }

    @Test
    fun `服务器不支持 MOVE 时用 COPY 兜底完成导出`() = runTest {
        // 少数 WebDAV 服务器 / 网关只支持 COPY：不能因为 rename 失败就把能写的目录判死。
        val vfs = FakeVfs(renameResult = false, copyResult = true)
        vfs.writeFileAtomically(target(), size = 4) { w ->
            w.write(byteArrayOf(7, 8, 9, 10), 0, 4)
        }
        assertArrayEquals(byteArrayOf(7, 8, 9, 10), vfs.files["/dir/app.apk"])
        assertTrue("COPY 完成后临时文件必须删除：${vfs.files.keys}", vfs.files.keys.none { it.endsWith(".part") })
    }

    @Test
    fun `COPY 兜底前必须确认目标不存在`() = runTest {
        val vfs = FakeVfs(renameResult = false, copyResult = true)
        vfs.files["/dir/app.apk"] = byteArrayOf(1, 1)
        val error = runCatching {
            vfs.writeFileAtomically(target(), size = 2) { w ->
                w.write(byteArrayOf(2, 2), 0, 2)
            }
        }.exceptionOrNull()
        assertTrue("目标已存在时必须报冲突，实际 $error", error is VfsException.Conflict)
        assertArrayEquals("绝不能覆盖已有文件", byteArrayOf(1, 1), vfs.files["/dir/app.apk"])
    }

    @Test
    fun `MOVE 与 COPY 都不支持时明确报错并清理`() = runTest {
        val vfs = FakeVfs(renameResult = false, copyResult = false)
        val error = runCatching {
            vfs.writeFileAtomically(target(), size = 2) { w ->
                w.write(byteArrayOf(3, 3), 0, 2)
            }
        }.exceptionOrNull()
        assertTrue("应抛写入失败，实际 $error", error is VfsException.Io)
        assertTrue("临时文件必须清理：${vfs.files.keys}", vfs.files.isEmpty())
    }

    /**
     * 审计 R1：COPY 兜底抛出的真实原因不能被吞成「服务器不支持 MOVE/COPY」。
     *
     * 旧实现 `catch (e) { false }` 让 401 / 507 / 断网和「不支持」变成同一句话 ——
     * 用户看着「服务器不支持」，实际是空间满了 / 没权限 / 网络断了，改服务器也没用。
     */
    @Test
    fun `COPY 兜底的真实失败原因要带进文案而不是说不支持`() = runTest {
        val quota = VfsException.Quota("服务器空间不足（507）")
        val vfs = FakeVfs(renameResult = false, copyFailure = quota)
        val error = runCatching {
            vfs.writeFileAtomically(target(), size = 2) { w ->
                w.write(byteArrayOf(3, 3), 0, 2)
            }
        }.exceptionOrNull()
        assertTrue("应抛写入失败，实际 $error", error is VfsException.Io)
        val message = error?.message.orEmpty()
        assertTrue("文案要带出真实原因（空间 / 配额）：$message", message.contains("空间") || message.contains("配额"))
        assertTrue("文案要说明是 COPY 也失败，而不是只说不支持：$message", message.contains("COPY 也失败"))
        assertFalse("不能再说「服务器不支持 MOVE/COPY」：$message", message.contains("（服务器不支持 MOVE/COPY）"))
        assertTrue("必须保留原始异常（UI/日志要能看出是配额）：${error?.cause}", error?.cause === quota)
        assertTrue("临时文件仍要清理：${vfs.files.keys}", vfs.files.isEmpty())
    }

    @Test
    fun `COPY 抛认证失败时同样带出原因`() = runTest {
        val vfs = FakeVfs(renameResult = false, copyFailure = VfsException.Auth("认证失败（401）", 401))
        val error = runCatching {
            vfs.writeFileAtomically(target(), size = 2) { w ->
                w.write(byteArrayOf(4, 4), 0, 2)
            }
        }.exceptionOrNull()
        val message = error?.message.orEmpty()
        assertTrue("文案要带出 401 / 认证：$message", message.contains("401") || message.contains("认证"))
        assertFalse("不能笼统说不支持：$message", message.contains("（服务器不支持 MOVE/COPY）"))
    }
}
