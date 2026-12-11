package com.u707t.panelfm.core.vfs.archive

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.ByteArrayReader
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.ProgressCallback
import com.u707t.panelfm.core.vfs.VfsCapabilities
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsLocator
import com.u707t.panelfm.core.vfs.VfsReader
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsWriter
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/**
 * 第 6 批 🟡4：含同名重复条目的 ZIP 无法做任何包内编辑。
 *
 * 旧实现校验「最终命名空间」时连**既有条目**也查重，于是重复条目本身就让整个包变成
 * 「压缩包内目标已存在：dup.txt」—— 用户只是想删掉另一个文件。修复后：
 * 未变动的条目按 `(name, ordinal)` 原样保留（重名照旧），只有新命名空间
 * （additions + rename 结果）才查重。
 */
class ZipEditorDuplicateEntryTest {

    @Test
    fun `含重复条目的包可以删掉其中另一个文件`() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-dup").toFile()
        try {
            val zip = File(dir, "dup.zip").apply {
                writeBytes(
                    HandmadeZip.build(
                        listOf(
                            HandmadeZip.Entry("first.txt", "one".toByteArray()),
                            HandmadeZip.Entry("dup.txt", "OLD".toByteArray()),
                            HandmadeZip.Entry("dup.txt", "NEW".toByteArray()),
                        ),
                    ),
                )
            }
            val host = VfsUri.of("mem", "one", "/dup.zip")
            val mem = MemoryVfs()
            val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env(dir))
            try {
                archive.connect()
                ZipEditor(archive, memoryLocator(mem)).rewrite(remove = setOf("first.txt"))
            } finally {
                archive.close()
            }

            val rewritten = File(dir, "rewritten.zip").apply { writeBytes(mem.content("/dup.zip")) }
            org.apache.commons.compress.archivers.zip.ZipFile.builder().setFile(rewritten).get().use { zf ->
                val entries = zf.entries.toList()
                assertEquals("两条重复条目必须原样保留：${entries.map { it.name }}", 2, entries.size)
                assertEquals("dup.txt", entries[0].name)
                assertEquals("dup.txt", entries[1].name)
                assertEquals("OLD", zf.getInputStream(entries[0]).readBytes().toString(Charsets.UTF_8))
                assertEquals("NEW", zf.getInputStream(entries[1]).readBytes().toString(Charsets.UTF_8))
                assertNull("被删条目不该还在", zf.getEntry("first.txt"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `重复条目存在时，新增同名文件仍然要被拦下`() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-dup-add").toFile()
        try {
            val zip = File(dir, "dup.zip").apply {
                writeBytes(
                    HandmadeZip.build(
                        listOf(
                            HandmadeZip.Entry("dup.txt", "OLD".toByteArray()),
                            HandmadeZip.Entry("dup.txt", "NEW".toByteArray()),
                        ),
                    ),
                )
            }
            val host = VfsUri.of("mem", "one", "/dup.zip")
            val mem = MemoryVfs().apply { put("/addition", byteArrayOf(1)) }
            val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env(dir))
            try {
                archive.connect()
                val err = runCatching {
                    ZipEditor(archive, memoryLocator(mem)).rewrite(additions = listOf("dup.txt" to host.withPath("/addition")))
                }.exceptionOrNull()
                // 新的命名空间与既有名字冲突：必须拒绝，且原包一个字都不能动
                assertTrue("新增同名文件必须被拒，实际 ${err?.javaClass?.name}", err is VfsException.IllegalArgument)
                assertNull("校验失败不得写回压缩包", mem.files["/dup.zip"])
            } finally {
                archive.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `重复条目存在时，改名撞已存在的名字必须被拦且原包不动`() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-dup-rename").toFile()
        try {
            val zip = File(dir, "dup.zip").apply {
                writeBytes(
                    HandmadeZip.build(
                        listOf(
                            HandmadeZip.Entry("a.txt", "A".toByteArray()),
                            HandmadeZip.Entry("b.txt", "B".toByteArray()),
                            HandmadeZip.Entry("dup.txt", "OLD".toByteArray()),
                            HandmadeZip.Entry("dup.txt", "NEW".toByteArray()),
                        ),
                    ),
                )
            }
            val before = zip.readBytes()
            val host = VfsUri.of("mem", "one", "/dup.zip")
            val mem = MemoryVfs()
            val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env(dir))
            try {
                archive.connect()
                val err = runCatching {
                    ZipEditor(archive, memoryLocator(mem)).rewrite(rename = mapOf("a.txt" to "b.txt"))
                }.exceptionOrNull()
                assertTrue("改名撞已存在的条目必须被拒，实际 ${err?.javaClass?.name}", err is VfsException.IllegalArgument)
                assertTrue(
                    "文案应指出冲突的名字，实际：${(err as VfsException).userMessage}",
                    err.userMessage.contains("b.txt"),
                )
                assertNull("校验失败不得写回压缩包", mem.files["/dup.zip"])
                assertTrue("原包一个字节都不能动", before.contentEquals(zip.readBytes()))
            } finally {
                archive.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun env(dir: File) = VfsEnv(
        AppDirs(dir.path, dir.path),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    private fun memoryLocator(mem: MemoryVfs): VfsLocator = object : VfsLocator {
        override fun find(uri: VfsUri): VirtualFileSystem? = if (uri.authority == "one") mem else null
    }

    /** 极简内存 VFS：只实现编辑器重写所需的能力 */
    private class MemoryVfs : VirtualFileSystem {
        override val id = "mem"
        override val scheme = "mem"
        override val label = "mem"
        override val capabilities = VfsCapabilities(rename = true, rangeRead = true, rangeWrite = true, writable = true)
        val files = linkedMapOf<String, ByteArray>()
        private val _state = MutableStateFlow(VfsState.Ready)
        override val state: StateFlow<VfsState> = _state

        fun put(path: String, data: ByteArray) { files[path] = data }
        fun content(path: String) = files[path] ?: ByteArray(0)

        override suspend fun connect() = Unit

        override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> {
            val prefix = uri.path.trimEnd('/') + "/"
            val out = ArrayList<FileMetadata>()
            files.keys.filter { it.startsWith(prefix) }.forEach { key ->
                val rest = key.removePrefix(prefix)
                val name = rest.substringBefore('/')
                if (out.none { it.name == name }) {
                    out.add(
                        FileMetadata(
                            uri = uri.child(name),
                            name = name,
                            isDirectory = rest.contains('/'),
                            size = files[key]?.size?.toLong() ?: 0,
                        ),
                    )
                }
            }
            return out
        }

        override suspend fun stat(uri: VfsUri): FileMetadata {
            files[uri.path]?.let {
                return FileMetadata(uri = uri, name = uri.name, isDirectory = false, size = it.size.toLong())
            }
            return FileMetadata.dir(uri, uri.name)
        }

        override suspend fun mkdir(uri: VfsUri, parents: Boolean) = Unit
        override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) = Unit
        override suspend fun rename(from: VfsUri, to: VfsUri) = true

        override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader =
            ByteArrayReader(files[uri.path] ?: ByteArray(0))

        override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter {
            val buffer = ByteArrayOutputStream()
            return object : VfsWriter {
                override val writtenBytes: Long get() = buffer.size().toLong()
                override suspend fun write(b: ByteArray, o: Int, l: Int) { buffer.write(b, o, l) }
                override suspend fun flush() = Unit
                override suspend fun commit() { files[uri.path] = buffer.toByteArray() }
                override suspend fun abort() = Unit
            }
        }
    }
}
