package com.u707t.panelfm.core.vfs.archive

import com.u707t.panelfm.core.vfs.ByteArrayReader
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.ProgressCallback
import com.u707t.panelfm.core.vfs.VfsCapabilities
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsLocator
import com.u707t.panelfm.core.vfs.VfsReader
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsWriter
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * 「压缩到归档」的源读循环必须有 0 读保护（与 VfsCopy / BoundedRead / TransferTask 同口径）。
 *
 * 远端协议偶发 0 字节读是正常的，但**连续**没有进展就是源卡死：手写循环
 * `if (n < 0) break` 会把 0 当成「有数据但长度为 0」继续下一轮，卡在 `while (true)` 里永远转圈 ——
 * 用户看到的是「压缩中」进度条不动，取消之前不会返回。
 */
class ArchiveCompressorEmptyReadTest {

    /** 指定路径的读永远返回 0（读指针不动）；其余文件走真实字节。 */
    private class StuckSource : VirtualFileSystem {
        override val id = "mem"
        override val scheme = "mem"
        override val label = "mem"
        override val capabilities = VfsCapabilities(rangeRead = true, writable = true)
        val files = linkedMapOf<String, ByteArray>()
        val stuck = HashSet<String>()
        private val _state = MutableStateFlow(VfsState.Ready)
        override val state: StateFlow<VfsState> = _state

        override suspend fun connect() = Unit

        override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> = emptyList()

        override suspend fun stat(uri: VfsUri): FileMetadata {
            files[uri.path]?.let {
                return FileMetadata(uri = uri, name = uri.name, isDirectory = false, size = it.size.toLong())
            }
            throw VfsException.NotFound(uri)
        }

        override suspend fun mkdir(uri: VfsUri, parents: Boolean) = Unit
        override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) = Unit
        override suspend fun rename(from: VfsUri, to: VfsUri) = true

        override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader =
            if (uri.path in stuck) {
                object : VfsReader {
                    override val size: Long? get() = 1024
                    override val supportsSeek: Boolean get() = false
                    override val position: Long get() = 0L
                    override suspend fun seek(position: Long) = Unit
                    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = 0
                    override suspend fun readFullyAt(position: Long, length: Int): ByteArray = ByteArray(0)
                    override fun close() = Unit
                }
            } else {
                ByteArrayReader(files[uri.path] ?: ByteArray(0))
            }

        override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter {
            val buffer = ByteArrayOutputStream()
            return object : VfsWriter {
                override val writtenBytes: Long get() = buffer.size().toLong()
                override suspend fun write(b: ByteArray, off: Int, len: Int) { buffer.write(b, off, len) }
                override suspend fun flush() = Unit
                override suspend fun commit() { files[uri.path] = buffer.toByteArray() }
                override suspend fun abort() = Unit
            }
        }
    }

    private fun fixture(): Pair<StuckSource, VfsLocator> {
        val mem = StuckSource()
        mem.files["/stuck.bin"] = ByteArray(1024) { 1 }
        mem.stuck += "/stuck.bin"
        mem.files["/ok.txt"] = "hello".toByteArray()
        val locator = object : VfsLocator {
            override fun find(uri: VfsUri): VirtualFileSystem? = if (uri.authority == "one") mem else null
        }
        return mem to locator
    }

    @Test(timeout = 15_000) // R5：旧实现空转不返回，靠超时变红而不是挂住 CI
    fun `ZIP：源读恒为 0 时压缩失败而不是空转`() = runBlocking {
        val (mem, locator) = fixture()
        val error = runCatching {
            ArchiveCompressor(locator).compress(
                listOf(VfsUri.of("mem", "one", "/stuck.bin")),
                VfsUri.of("mem", "one", "/out.zip"),
                ArchiveCompressor.Format.ZIP,
            )
        }.exceptionOrNull()
        assertTrue("压缩失败必须是 VfsException.Io，实际 ${error?.javaClass?.name}", error is VfsException.Io)
        assertTrue("文案应说明读取无进展：${error?.message}", error?.message.orEmpty().contains("读取无进展"))
        assertNull("失败时不得写目标", mem.files["/out.zip"])
    }

    @Test(timeout = 15_000)
    fun `7z：源读恒为 0 时压缩失败而不是空转`() = runBlocking {
        val (mem, locator) = fixture()
        val error = runCatching {
            ArchiveCompressor(locator).compress(
                listOf(VfsUri.of("mem", "one", "/stuck.bin")),
                VfsUri.of("mem", "one", "/out.7z"),
                ArchiveCompressor.Format.SEVEN_Z,
            )
        }.exceptionOrNull()
        // 7z 先在本地临时文件上写条目（还没 openWrite），copyTo 的 IOException 原样上抛
        assertTrue("必须抛出异常，实际 ${error?.javaClass?.name}", error != null)
        assertTrue("文案应说明读取无进展：${error?.message}", error?.message.orEmpty().contains("读取无进展"))
        assertNull("失败时不得写目标", mem.files["/out.7z"])
    }

    @Test
    fun `正常源仍然压缩成功`() = runBlocking {
        val (mem, locator) = fixture()
        ArchiveCompressor(locator).compress(
            listOf(VfsUri.of("mem", "one", "/ok.txt")),
            VfsUri.of("mem", "one", "/ok.zip"),
            ArchiveCompressor.Format.ZIP,
        )
        assertTrue("正常源必须写出目标", (mem.files["/ok.zip"]?.size ?: 0) > 0)
    }

    /**
     * TAR 的收尾异常会顶掉真正的原因：条目声明了大小、实际写了 0 字节时
     * `closeArchiveEntry()` 抛 `closed at 0 before 1024 bytes specified`。
     * 如果它盖在「读取无进展」上面，用户看到的是一句完全不知道该怎么办的英文。
     */
    @Test(timeout = 15_000)
    fun `TAR：0 读失败时保留「读取无进展」这个原因`() = runBlocking {
        val (mem, locator) = fixture()
        val error = runCatching {
            ArchiveCompressor(locator).compress(
                listOf(VfsUri.of("mem", "one", "/stuck.bin")),
                VfsUri.of("mem", "one", "/out.tar"),
                ArchiveCompressor.Format.TAR,
            )
        }.exceptionOrNull()
        val message = error?.message.orEmpty()
        assertTrue("必须失败，实际 ${error?.javaClass?.name}", error != null)
        assertTrue("文案必须说明读取无进展：$message", message.contains("读取无进展"))
        assertTrue("不能被 TAR 收尾异常顶掉：$message", !message.contains("closed at"))
        assertNull("失败时不得写目标", mem.files["/out.tar"])
    }
}
