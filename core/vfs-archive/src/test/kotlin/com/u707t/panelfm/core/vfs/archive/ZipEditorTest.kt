package com.u707t.panelfm.core.vfs.archive

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.ProgressCallback
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsLocator
import com.u707t.panelfm.core.vfs.VfsReader
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsWriter
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.archivers.zip.ZipMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * ZipEditor 整包重写的两个回归（第 5 批修复配套）：
 *  - 🔵6：重写保留 STORED 压缩方法、外部属性（权限位）与注释；
 *  - 🟡5：`onProgress` 可取消 —— 取消原样上抛、原包不动（不 commit 半成品）。
 */
class ZipEditorTest {
    @Test fun renameAndAdditionCollisionsLeaveHostUntouched() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-collision").toFile()
        val zip = File(dir, "source.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            listOf("a", "b").forEach { name ->
                out.putNextEntry(ZipEntry(name)); out.write(name.toByteArray()); out.closeEntry()
            }
        }
        val host = VfsUri.of("mem", "one", "/source.zip")
        val mem = MemoryVfs()
        mem.put("/addition", byteArrayOf(1))
        val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        try {
            archive.connect()
            val editor = ZipEditor(archive, memoryLocator(mem))
            assertTrue(runCatching { editor.rewrite(rename = mapOf("a" to "b")) }.isFailure)
            assertTrue(runCatching { editor.rewrite(additions = listOf("a" to host.withPath("/addition"))) }.isFailure)
            assertTrue(mem.files["/source.zip"] == null)
            assertEquals(2, java.util.zip.ZipFile(zip).use { it.size() })
        } finally { archive.close(); dir.deleteRecursively() }
    }

    private fun env(): VfsEnv = VfsEnv(
        appDirs = AppDirs(Files.createTempDirectory("f").toString(), Files.createTempDirectory("c").toString()),
        dispatchers = PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    private fun memoryLocator(mem: MemoryVfs): VfsLocator = object : VfsLocator {
        override fun find(uri: VfsUri): VirtualFileSystem? = if (uri.authority == "one") mem else null
    }

    @Test
    fun `重写保留 STORED 方法、外部属性与注释`() = runTest {
        val dir = Files.createTempDirectory("zipedit-meta").toFile()
        val zip = File(dir, "meta.zip")
        val data = "#!/bin/sh\necho hi\n".toByteArray()
        val crcValue = CRC32().apply { update(data) }.value
        org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(zip).use { out ->
            val e = org.apache.commons.compress.archivers.zip.ZipArchiveEntry("run.sh").apply {
                method = ZipMethod.STORED.code
                size = data.size.toLong()
                compressedSize = data.size.toLong()
                crc = crcValue
                externalAttributes = 0b111101101 shl 16 // 0755 权限位
                comment = "keep-me"
                time = 1234567890000L
            }
            out.putArchiveEntry(e)
            out.write(data)
            out.closeArchiveEntry()
        }
        val host = VfsUri.of("mem", "one", "/meta.zip")
        val mem = MemoryVfs()
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        vfs.connect()
        ZipEditor(vfs, memoryLocator(mem)).rewrite(rename = mapOf("run.sh" to "run2.sh"))

        val rewritten = File(dir, "rewritten.zip").apply { writeBytes(mem.content("/meta.zip")) }
        org.apache.commons.compress.archivers.zip.ZipFile.builder().setFile(rewritten).get().use { zf ->
            val e = zf.getEntry("run2.sh")!!
            assertEquals("STORED 应原样保留", ZipMethod.STORED.code, e.method)
            assertEquals("外部属性（权限位）应保留", 0b111101101 shl 16, e.externalAttributes)
            assertEquals("注释应保留", "keep-me", e.comment)
            assertEquals("内容应逐字节一致", "#!/bin/sh\necho hi\n", zf.getInputStream(e).readBytes().toString(Charsets.UTF_8))
        }
    }

    @Test
    fun `重写中途取消：原样上抛、不 commit 半成品`() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-cancel").toFile()
        val zip = File(dir, "cancel.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("a.txt"))
            zos.write("hello".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("big.bin"))
            zos.write(ByteArray(300 * 1024) { (it % 251).toByte() })
            zos.closeEntry()
        }
        val host = VfsUri.of("mem", "one", "/cancel.zip")
        val mem = MemoryVfs()
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        vfs.connect()
        var calls = 0
        val err = runCatching {
            ZipEditor(vfs, memoryLocator(mem)).rewrite(
                rename = mapOf("a.txt" to "a2.txt"),
                onProgress = { _, _ ->
                    calls++
                    throw CancellationException("用户取消")
                },
            )
        }.exceptionOrNull()
        assertTrue("取消必须原样上抛，实际 ${err?.javaClass?.name}", err is CancellationException)
        assertTrue("取消前应收到至少一次进度回调（逐块上报）", calls >= 1)
        assertTrue("取消不得写回压缩包（没有 commit）", mem.files["/cancel.zip"] == null)
    }

    /**
     * 安装包（.apk / .apks / .xapk / .apkm）是 ZIP 容器，但整包重写会丢掉签名块与对齐：
     * 修复前它会照常重写并原子覆盖原包（签名失效、原包不可恢复，且没有任何提示）。
     */
    @Test
    fun `宿主是 apk 时 rewrite 抛 Unsupported 且原文件字节不变`() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-apk").toFile()
        val apk = File(dir, "a.apk")
        ZipOutputStream(apk.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("AndroidManifest.xml"))
            out.write(ByteArray(64) { it.toByte() })
            out.closeEntry()
            out.putNextEntry(ZipEntry("classes.dex"))
            out.write(ByteArray(32) { 7 })
            out.closeEntry()
        }
        val before = apk.readBytes()
        val host = VfsUri.of("mem", "one", "/a.apk")
        val mem = MemoryVfs()
        val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, apk, env())
        try {
            archive.connect()
            val editor = ZipEditor(archive, memoryLocator(mem))
            // 三条写路径都要拦住：改名、删除、加文件
            val calls: List<suspend () -> Unit> = listOf(
                { editor.rewrite(rename = mapOf("classes.dex" to "classes2.dex")) },
                { editor.rewrite(remove = setOf("classes.dex")) },
                { editor.rewrite(additions = listOf("x" to host.withPath("/new.txt"))) },
            )
            calls.forEach { call ->
                val error = runCatching { call() }.exceptionOrNull()
                assertTrue("必须是 VfsException.Unsupported，实际 ${error?.javaClass?.name}", error is VfsException.Unsupported)
                val message = error?.message.orEmpty()
                assertTrue("文案要说明签名会失效：$message", message.contains("签名会失效"))
                assertTrue("文案要给出可执行动作：$message", message.contains("复制出来"))
            }
            assertTrue("拒绝时不得回传（原包一个字都没动）", mem.files["/a.apk"] == null)
            assertTrue("拒绝时磁盘上的原包字节必须完全一致", before.contentEquals(apk.readBytes()))
            assertEquals("被拒后原包条目仍在", 2, java.util.zip.ZipFile(apk).use { it.size() })
        } finally { archive.close(); dir.deleteRecursively() }
    }

    /**
     * 第 1 条修复的**边界**：判据只能是「打开的那个压缩包自身的名字」。
     * 普通 zip 里的 `a.apk` 只是一个条目（数据），改名/删除都必须照常可写 ——
     * 否则「外挂 APK 的普通压缩包」会整体变成只读。
     */
    @Test
    fun `普通 zip 里的内嵌 apk 条目仍然可写`() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-inner-apk").toFile()
        val zip = File(dir, "outer.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("app.apk"))
            out.write(ByteArray(128) { 3 })
            out.closeEntry()
            out.putNextEntry(ZipEntry("readme.txt"))
            out.write("hi".toByteArray())
            out.closeEntry()
        }
        val host = VfsUri.of("mem", "one", "/outer.zip")
        val mem = MemoryVfs()
        val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        try {
            archive.connect()
            assertTrue("普通 zip（内嵌 APK 只是数据）不该被判定成安装包容器", !archive.looksLikeApk)
            ZipEditor(archive, memoryLocator(mem)).rewrite(rename = mapOf("app.apk" to "app2.apk"))
            val rewritten = File(dir, "rewritten.zip").apply { writeBytes(mem.content("/outer.zip")) }
            java.util.zip.ZipFile(rewritten).use { zf ->
                assertTrue("内嵌 APK 条目应改名为 app2.apk", zf.getEntry("app2.apk") != null)
                assertTrue("改名后旧名不应留下", zf.getEntry("app.apk") == null)
                assertEquals(2, zf.size())
            }
        } finally { archive.close(); dir.deleteRecursively() }
    }

    /**
     * 内容嗅探（2026-12-22 复核 🔵2）：`a.apk` 改名成 `a.zip` 后扩展名判据失效，
     * 但包内容还是安装包 —— 建索引时就要认出来，同样拒写。
     */
    @Test
    fun `apk 改名成 zip 后仍按安装包拒写`() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-renamed").toFile()
        val apk = File(dir, "a.apk")
        ZipOutputStream(apk.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("AndroidManifest.xml"))
            out.write(ByteArray(64) { 1 })
            out.closeEntry()
            out.putNextEntry(ZipEntry("classes.dex"))
            out.write(ByteArray(32) { 2 })
            out.closeEntry()
        }
        // 只改名字，字节完全一致
        val zip = File(dir, "a.zip").apply { writeBytes(apk.readBytes()) }
        val before = zip.readBytes()
        val host = VfsUri.of("mem", "one", "/a.zip")
        val mem = MemoryVfs()
        val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        try {
            archive.connect()
            assertTrue("清单 + dex 必须被认成安装包容器", archive.looksLikeApk)
            val error = runCatching {
                ZipEditor(archive, memoryLocator(mem)).rewrite(rename = mapOf("classes.dex" to "c2.dex"))
            }.exceptionOrNull()
            assertTrue("改名绕过必须被内容嗅探拦住，实际 ${error?.javaClass?.name}", error is VfsException.Unsupported)
            assertTrue("文案复用安装包那条：${error?.message}", error?.message.orEmpty().contains("签名会失效"))
            assertTrue("拒绝时不得回传", mem.files["/a.zip"] == null)
            assertTrue("拒绝时原包字节不变", before.contentEquals(zip.readBytes()))
        } finally { archive.close(); dir.deleteRecursively() }
    }

    /** 嵌套目录里的整棵 APK 目录树同样算「容器是安装包」（不然 rename 一层就绕过去了）。 */
    @Test
    fun `嵌套目录里的 APK 目录树也算安装包容器`() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-nested-apk").toFile()
        val zip = File(dir, "bundle.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("payload/AndroidManifest.xml"))
            out.write(ByteArray(48) { 3 })
            out.closeEntry()
            out.putNextEntry(ZipEntry("payload/classes.dex"))
            out.write(ByteArray(24) { 4 })
            out.closeEntry()
            out.putNextEntry(ZipEntry("readme.txt"))
            out.write("hi".toByteArray())
            out.closeEntry()
        }
        val host = VfsUri.of("mem", "one", "/bundle.zip")
        val mem = MemoryVfs()
        val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        try {
            archive.connect()
            assertTrue("同一目录下清单 + dex 必须被认出来", archive.looksLikeApk)
            val error = runCatching {
                ZipEditor(archive, memoryLocator(mem)).rewrite(remove = setOf("readme.txt"))
            }.exceptionOrNull()
            assertTrue("嵌套 APK 目录树必须拒写，实际 ${error?.javaClass?.name}", error is VfsException.Unsupported)
        } finally { archive.close(); dir.deleteRecursively() }
    }

    /** v1 签名（`META-INF 下的 .SF 签名文件`）是第二条判据：清单在但 dex 缺失的畸形包也要认出来。 */
    @Test
    fun `只有签名文件的安装包也能认出来`() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-sf").toFile()
        val zip = File(dir, "signed.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("AndroidManifest.xml"))
            out.write(ByteArray(40) { 5 })
            out.closeEntry()
            out.putNextEntry(ZipEntry("META-INF/CERT.SF"))
            out.write(ByteArray(16) { 6 })
            out.closeEntry()
        }
        val host = VfsUri.of("mem", "one", "/signed.zip")
        val mem = MemoryVfs()
        val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        try {
            archive.connect()
            assertTrue("清单 + META-INF 下的 .SF 签名文件 必须被认出来", archive.looksLikeApk)
            val error = runCatching {
                ZipEditor(archive, memoryLocator(mem)).rewrite(rename = mapOf("AndroidManifest.xml" to "M.xml"))
            }.exceptionOrNull()
            assertTrue("v1 签名包必须拒写，实际 ${error?.javaClass?.name}", error is VfsException.Unsupported)
        } finally { archive.close(); dir.deleteRecursively() }
    }

    /**
     * 宿主名判定必须**大小写不敏感**：安卓侧文件名常来自外部（`A.APK` / `X.Xapk`），
     * 只判小写后缀等于把「改成大写就能绕过去」留给用户。
     *
     * 全部走真实写入口（不依赖新增的判定函数），这样回退旧代码时这条用例照样能编译、
     * 而且要红就红在「旧实现根本没拒绝」上。
     */
    @Test
    fun `大写 APK 宿主同样被拒绝`() = runBlocking {
        // 各种大小写组合 + 四种安装包后缀，都要在写入口被拦下
        listOf("A.APK", "b.Apk", "X.XAPK", "y.ApKs", "z.APKM", "安装包.APK").forEach { name ->
            val dir = Files.createTempDirectory("zipedit-case").toFile()
            val file = File(dir, name)
            ZipOutputStream(file.outputStream()).use { out ->
                out.putNextEntry(ZipEntry("classes.dex"))
                out.write(ByteArray(16) { 5 })
                out.closeEntry()
            }
            val before = file.readBytes()
            val host = VfsUri.of("mem", "one", "/$name")
            val mem = MemoryVfs()
            val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, file, env())
            try {
                archive.connect()
                val error = runCatching {
                    ZipEditor(archive, memoryLocator(mem))
                        .rewrite(rename = mapOf("classes.dex" to "c2.dex"))
                }.exceptionOrNull()
                assertTrue("$name 也必须拒写，实际 ${error?.javaClass?.name}", error is VfsException.Unsupported)
                assertTrue("$name 拒绝时不得回传", mem.files["/$name"] == null)
                assertTrue("$name 拒绝时原包字节不变", before.contentEquals(file.readBytes()))
            } finally { archive.close(); dir.deleteRecursively() }
        }

        // 反向边界：后缀不是安装包容器时，普通 zip 的整包重写照常可用（不能一律当 APK 锁死）
        val dir = Files.createTempDirectory("zipedit-not-apk").toFile()
        val zip = File(dir, "a.apk.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("notes.txt"))
            out.write("hi".toByteArray())
            out.closeEntry()
        }
        val host = VfsUri.of("mem", "one", "/a.apk.zip")
        val mem = MemoryVfs()
        val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        try {
            archive.connect()
            val error = runCatching {
                ZipEditor(archive, memoryLocator(mem)).rewrite(rename = mapOf("notes.txt" to "n2.txt"))
            }.exceptionOrNull()
            assertTrue("a.apk.zip 只是普通 zip，必须可写（实际 $error）", error == null)
            assertTrue("普通 zip 必须真正写回", mem.files["/a.apk.zip"] != null)
        } finally { archive.close(); dir.deleteRecursively() }
    }

    /**
     * 加包到归档时的源读循环必须有 0 读保护：远端偶发 0 读是正常的，
     * 但「连续多次没有进展」必须判失败，否则整包改写会永远卡在本地重写阶段。
     */
    @Test(timeout = 15_000) // R5：旧实现的手写读循环空转不返回，靠超时变红
    fun `源读恒返回 0：加包失败而不是空转`() = runBlocking {
        val dir = Files.createTempDirectory("zipedit-stuck").toFile()
        val zip = File(dir, "stuck.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("a.txt")); out.write("a".toByteArray()); out.closeEntry()
        }
        val host = VfsUri.of("mem", "one", "/stuck.zip")
        val mem = MemoryVfs()
        val stuck = StuckVfs()
        val archive = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        try {
            archive.connect()
            val locator = object : VfsLocator {
                // 按 scheme 选：VfsUri.of(scheme, authority, path)，authority 都是 "one"
                override fun find(uri: VfsUri): VirtualFileSystem? = when {
                    uri.scheme == "stuck" -> stuck
                    uri.authority == "one" -> mem
                    else -> null
                }
            }
            val error = runCatching {
                ZipEditor(archive, locator).rewrite(additions = listOf("x.bin" to VfsUri.of("stuck", "one", "/x.bin")))
            }.exceptionOrNull()
            assertTrue("0 读必须判失败（实际 ${error?.javaClass?.name}：${error?.message}）", error != null)
            assertTrue("失败文案应说明读取无进展", error?.message.orEmpty().contains("读取无进展"))
            assertTrue("失败时不得写回压缩包", mem.files["/stuck.zip"] == null)
        } finally { archive.close(); dir.deleteRecursively() }
    }

    /** 读指针永远不动的源（模拟远端偶发 0 读卡死） */
    private class StuckVfs : VirtualFileSystem {
        override val id = "stuck"
        override val scheme = "stuck"
        override val label = "stuck"
        override val capabilities = com.u707t.panelfm.core.vfs.VfsCapabilities(rangeRead = true, writable = true)
        private val _state = MutableStateFlow(com.u707t.panelfm.core.vfs.VfsState.Ready)
        override val state: StateFlow<com.u707t.panelfm.core.vfs.VfsState> = _state

        override suspend fun connect() = Unit
        override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> = emptyList()
        override suspend fun stat(uri: VfsUri): FileMetadata =
            FileMetadata(uri = uri, name = uri.name, isDirectory = false, size = 1024)
        override suspend fun mkdir(uri: VfsUri, parents: Boolean) = Unit
        override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) = Unit
        override suspend fun rename(from: VfsUri, to: VfsUri) = true

        override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader = object : VfsReader {
            override val size: Long? get() = 1024
            override val supportsSeek: Boolean get() = false
            override val position: Long get() = 0L
            override suspend fun seek(position: Long) = Unit
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = 0
            override suspend fun readFullyAt(position: Long, length: Int): ByteArray = ByteArray(0)
            override fun close() = Unit
        }

        override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter =
            error("stuck vfs 不写")
    }

    /** 极简内存 VFS：只实现压缩测试所需的能力 */
    private class MemoryVfs : VirtualFileSystem {
        override val id = "mem"
        override val scheme = "mem"
        override val label = "mem"
        override val capabilities = com.u707t.panelfm.core.vfs.VfsCapabilities(
            rename = true, rangeRead = true, rangeWrite = true, writable = true,
        )
        val files = linkedMapOf<String, ByteArray>()
        private val _state = MutableStateFlow(com.u707t.panelfm.core.vfs.VfsState.Ready)
        override val state: StateFlow<com.u707t.panelfm.core.vfs.VfsState> = _state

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
                        )
                    )
                }
            }
            return out
        }

        override suspend fun stat(uri: VfsUri): FileMetadata {
            files[uri.path]?.let { return FileMetadata(uri = uri, name = uri.name, isDirectory = false, size = it.size.toLong()) }
            return FileMetadata.dir(uri, uri.name)
        }

        override suspend fun mkdir(uri: VfsUri, parents: Boolean) = Unit
        override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) = Unit
        override suspend fun rename(from: VfsUri, to: VfsUri) = true

        override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader =
            com.u707t.panelfm.core.vfs.ByteArrayReader(files[uri.path] ?: ByteArray(0))

        override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter {
            val buffer = ByteArrayOutputStream()
            return object : VfsWriter {
                override val writtenBytes: Long get() = buffer.size().toLong()
                override suspend fun write(buffer2: ByteArray, offset2: Int, length2: Int) { buffer.write(buffer2, offset2, length2) }
                override suspend fun flush() = Unit
                override suspend fun commit() { files[uri.path] = buffer.toByteArray() }
                override suspend fun abort() = Unit
            }
        }
    }
}
