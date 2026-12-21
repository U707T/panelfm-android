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
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsWriter
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.archivers.ar.ArArchiveEntry
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream
import org.apache.commons.compress.archivers.cpio.CpioArchiveEntry
import org.apache.commons.compress.archivers.cpio.CpioArchiveOutputStream
import org.apache.commons.compress.archivers.cpio.CpioConstants
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream
import org.apache.commons.compress.compressors.lzma.LZMACompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveVfsTest {

    private fun env(): VfsEnv = VfsEnv(
        appDirs = AppDirs(Files.createTempDirectory("f").toString(), Files.createTempDirectory("c").toString()),
        dispatchers = PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    private fun makeZip(dir: File): File {
        val zip = File(dir, "test.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("a.txt"))
            zos.write("hello zip".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("dir/b.bin"))
            zos.write(ByteArray(2048) { (it % 251).toByte() })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("dir/sub/c.txt"))
            zos.write("nested".toByteArray())
            zos.closeEntry()
        }
        return zip
    }

    private fun makeTarGz(dir: File): File {
        val tar = File(dir, "test.tar.gz")
        TarArchiveOutputStream(GzipCompressorOutputStream(tar.outputStream())).use { tos ->
            val content = "tar gz content".toByteArray()
            val entry = TarArchiveEntry("x.txt").apply { size = content.size.toLong() }
            tos.putArchiveEntry(entry)
            tos.write(content)
            tos.closeArchiveEntry()
        }
        return tar
    }

    /** 512 KB 的条目：reader 的 inflater 缓冲区装不下，句柄被关时一定会暴露成 ClosedChannel */
    private fun makeBigZip(dir: File, size: Int = 512 * 1024): File {
        val zip = File(dir, "big-entry.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("big.bin"))
            zos.write(ByteArray(size) { (it % 251).toByte() })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("a.txt"))
            zos.write("hello zip".toByteArray())
            zos.closeEntry()
        }
        return zip
    }

    @Test
    fun `zip 挂载 列目录 读取`() = runTest {
        val dir = Files.createTempDirectory("arc").toFile()
        val zip = makeZip(dir)
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        vfs.connect()

        val root = vfs.list(VfsUri.of("archive", "zip", "/" + VfsUri.encodeHost(host.toString()) + "!/"))
        assertTrue(root.any { it.name == "a.txt" })
        assertTrue(root.any { it.name == "dir" && it.isDirectory })

        val inner = VfsUri.of("archive", "zip", "/" + VfsUri.encodeHost(host.toString()) + "!/dir")
        val dirList = vfs.list(inner)
        assertEquals(2, dirList.size)
        assertTrue(dirList.any { it.name == "b.bin" && it.size == 2048L })

        val fileUri = VfsUri.of("archive", "zip", "/" + VfsUri.encodeHost(host.toString()) + "!/a.txt")
        val stat = vfs.stat(fileUri)
        assertEquals("a.txt", stat.name)
        assertEquals(9L, stat.size)

        val reader = vfs.openRead(fileUri)
        val buf = ByteArray(64)
        val n = reader.read(buf, 0, buf.size)
        reader.close()
        assertEquals("hello zip", String(buf, 0, n))
    }

    @Test
    fun `zip 支持随机读取`() = runTest {
        val dir = Files.createTempDirectory("arc2").toFile()
        val zip = makeZip(dir)
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        vfs.connect()
        val entry = VfsUri.of("archive", "zip", "/" + VfsUri.encodeHost(host.toString()) + "!/dir/b.bin")
        val reader = vfs.openRead(entry)
        val chunk = reader.readFullyAt(1024, 256)
        reader.close()
        assertEquals(256, chunk.size)
        assertTrue(chunk[0] == ((1024 % 251).toByte()))
    }

    @Test
    fun `tar gz 挂载与读取`() = runTest {
        val dir = Files.createTempDirectory("arc3").toFile()
        val tgz = makeTarGz(dir)
        val host = VfsUri.of("local", "emulated", "/${tgz.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.TAR_GZ, tgz, env())
        vfs.connect()
        val uri = VfsUri.of("archive", "targz", "/" + VfsUri.encodeHost(host.toString()) + "!/x.txt")
        assertEquals(14L, vfs.stat(uri).size)
        val reader = vfs.openRead(uri)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64)
        while (true) {
            val n = reader.read(buf, 0, buf.size)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        reader.close()
        assertEquals("tar gz content", out.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun `压缩目录为 zip 并回读验证`() = runTest {
        // 用内存 VFS 作为压缩源，验证 ArchiveCompressor 的写入路径
        val mem = MemoryVfs()
        mem.put("/src/1.txt", "one".toByteArray())
        mem.put("/src/sub/2.txt", "two".toByteArray())
        val outDir = Files.createTempDirectory("zipout").toFile()
        val target = VfsUri.of("mem", "one", "/out.zip")
        val locator = object : VfsLocator {
            override fun find(uri: VfsUri): VirtualFileSystem? = if (uri.authority == "one") mem else null
        }
        ArchiveCompressor(locator).compress(listOf(VfsUri.of("mem", "one", "/src")), target)
        val bytes = mem.content("/out.zip")
        assertTrue("压缩结果应非空", bytes.isNotEmpty())

        // 把结果落到磁盘再用 ArchiveVfs 校验内容
        val file = File(outDir, "out.zip")
        file.writeBytes(bytes)
        val vfs = ArchiveVfs(target, ArchiveVfs.ArchiveKind.ZIP, file, env())
        vfs.connect()
        val base = "/" + VfsUri.encodeHost(target.toString()) + "!/"
        val root = vfs.list(VfsUri.of("archive", "zip", base))
        // 压缩的是 /src 目录本身 → 根下应有 src/，其下才是文件
        assertTrue("根下应有 src 目录，实际：${root.map { it.name }}", root.any { it.name == "src" && it.isDirectory })
        val inner = vfs.list(VfsUri.of("archive", "zip", base + "src"))
        assertTrue("src 下应有 1.txt，实际：${inner.map { it.name }}", inner.any { it.name == "1.txt" })
        assertTrue(inner.any { it.name == "sub" && it.isDirectory })
    }

    @Test
    fun `创建 tar gz 压缩包并回读`() = runTest {
        val mem = MemoryVfs()
        mem.put("/src/a.txt", "hello".toByteArray())
        val locator = object : VfsLocator {
            override fun find(uri: VfsUri): VirtualFileSystem? = if (uri.authority == "one") mem else null
        }
        val dest = VfsUri.of("mem", "one", "/out.tar.gz")
        ArchiveCompressor(locator).compress(
            listOf(VfsUri.of("mem", "one", "/src")),
            dest,
            ArchiveCompressor.Format.TAR_GZ,
        )
        val file = File.createTempFile("out", ".tar.gz").apply { writeBytes(mem.content("/out.tar.gz")) }
        val vfs = ArchiveVfs(dest, ArchiveVfs.ArchiveKind.TAR_GZ, file, env())
        vfs.connect()
        val base = "/" + VfsUri.encodeHost(dest.toString()) + "!/"
        assertTrue(vfs.list(VfsUri.of("archive", "targz", base)).any { it.name == "src" })
        val inner = vfs.list(VfsUri.of("archive", "targz", base + "src"))
        assertTrue(inner.any { it.name == "a.txt" && it.size == 5L })
    }

    @Test
    fun `ZIP 内部增删改名（整包重写）`() = runTest {
        val dir = Files.createTempDirectory("zipedit").toFile()
        val zip = makeZip(dir)
        val host = VfsUri.of("mem", "one", "/${zip.name}")
        val mem = MemoryVfs()
        mem.put("/new/added.txt", "added".toByteArray())
        val locator = object : VfsLocator {
            override fun find(uri: VfsUri): VirtualFileSystem? =
                if (uri.authority == "one") mem else null
        }
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        vfs.connect()
        // mem 的 openWrite 落到内存，这里把结果写回磁盘验证
        ZipEditor(vfs, locator).rewrite(
            remove = setOf("a.txt"),
            rename = mapOf("dir/b.bin" to "dir/renamed.bin"),
            additions = listOf("added.txt" to VfsUri.of("mem", "one", "/new/added.txt")),
        )
        val rewritten = mem.content("/${zip.name}")
        assertTrue("重写结果非空", rewritten.isNotEmpty())
        val out = File(dir, "rewritten.zip").apply { writeBytes(rewritten) }
        val check = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, out, env())
        check.connect()
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        val root = check.list(VfsUri.of("archive", "zip", base))
        assertTrue("a.txt 应已删除：${root.map { it.name }}", root.none { it.name == "a.txt" })
        assertTrue("added.txt 应存在", root.any { it.name == "added.txt" })
        val dirList = check.list(VfsUri.of("archive", "zip", base + "dir"))
        assertTrue("重命名应生效：${dirList.map { it.name }}", dirList.any { it.name == "renamed.bin" })
    }

    @Test
    fun `ZIP 删除目录与改父目录（子树操作）`() = runTest {
        val dir = Files.createTempDirectory("zipmove").toFile()
        val zip = makeZip(dir)
        val host = VfsUri.of("mem", "one", "/${zip.name}")
        val mem = MemoryVfs()
        val locator = object : VfsLocator {
            override fun find(uri: VfsUri): VirtualFileSystem? = if (uri.authority == "one") mem else null
        }
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        vfs.connect()
        // 1) 删除目录 dir —— 应连同 dir/ 下全部子项一起删除；
        // 2) a.txt → new/a.txt —— 改父目录（压缩包内的「移动」）
        ZipEditor(vfs, locator).rewrite(
            remove = setOf("dir"),
            rename = mapOf("a.txt" to "new/a.txt"),
        )
        val rewritten = mem.content("/${zip.name}")
        assertTrue("重写结果非空", rewritten.isNotEmpty())
        val out = File(dir, "moved.zip").apply { writeBytes(rewritten) }
        val check = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, out, env())
        check.connect()
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        val root = check.list(VfsUri.of("archive", "zip", base))
        assertTrue("dir 及其子项应全部删除：${root.map { it.name }}", root.none { it.name == "dir" })
        assertTrue("new 目录应存在：${root.map { it.name }}", root.any { it.name == "new" && it.isDirectory })
        val newList = check.list(VfsUri.of("archive", "zip", base + "new"))
        assertTrue("a.txt 应移动到 new/：${newList.map { it.name }}", newList.any { it.name == "a.txt" })
    }

    @Test
    fun `压缩包路径穿越条目被拒绝`() = runTest {
        val dir = Files.createTempDirectory("arc-traversal").toFile()
        val zip = File(dir, "unsafe.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            listOf("../escape.txt", "/absolute.txt", "safe/ok.txt").forEach { name ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(name.toByteArray())
                zos.closeEntry()
            }
        }
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        vfs.connect()
        val root = vfs.list(VfsUri.of("archive", "zip", "/" + VfsUri.encodeHost(host.toString()) + "!/"))

        assertTrue("危险条目不能直接出现在根列表", root.none { it.name == ".." || it.name == "escape.txt" || it.name == "absolute.txt" })
        assertTrue("正常条目仍可浏览", root.any { it.name == "safe" && it.isDirectory })
    }

    @Test
    fun `隐藏与搜索过滤对目录生效（与 LocalVfs 同语义）`() = runTest {
        val dir = Files.createTempDirectory("arc-filter").toFile()
        val zip = File(dir, "filter.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            listOf("alpha/x.txt", "beta/y.txt", ".hidden/z.txt", "note.txt").forEach { name ->
                zos.putNextEntry(ZipEntry(name))
                zos.write("x".toByteArray())
                zos.closeEntry()
            }
        }
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        vfs.connect()
        val root = VfsUri.of("archive", "zip", "/" + VfsUri.encodeHost(host.toString()) + "!/")

        val hiddenOff = vfs.list(root, ListOptions(showHidden = false)).map { it.name }
        assertTrue("隐藏目录不应出现：$hiddenOff", hiddenOff.none { it == ".hidden" })
        assertTrue("正常目录应保留：$hiddenOff", hiddenOff.containsAll(listOf("alpha", "beta", "note.txt")))

        val filtered = vfs.list(root, ListOptions(filter = "alph")).map { it.name }
        assertTrue("过滤后只应剩 alpha：$filtered", filtered == listOf("alpha"))

        assertTrue("默认（showHidden=true）应显示隐藏目录", vfs.list(root).any { it.name == ".hidden" })
    }

    @Test
    fun `空压缩包列目录稳定（0 条目不会触发重复重建）`() = runTest {
        val dir = Files.createTempDirectory("arc-empty").toFile()
        val zip = File(dir, "empty.zip")
        ZipOutputStream(zip.outputStream()).use { /* EOCD-only */ }
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        vfs.connect()
        val root = VfsUri.of("archive", "zip", "/" + VfsUri.encodeHost(host.toString()) + "!/")
        repeat(3) {
            assertTrue("空包列表应为空", vfs.list(root).isEmpty())
        }
        assertTrue(vfs.stat(root).isDirectory)
    }

    @Test
    fun `创建 tar bz2 压缩包并回读`() = runTest {
        val mem = MemoryVfs()
        mem.put("/src/a.txt", "hello bz2".toByteArray())
        val locator = object : VfsLocator {
            override fun find(uri: VfsUri): VirtualFileSystem? = if (uri.authority == "one") mem else null
        }
        val dest = VfsUri.of("mem", "one", "/out.tar.bz2")
        ArchiveCompressor(locator).compress(
            listOf(VfsUri.of("mem", "one", "/src")),
            dest,
            ArchiveCompressor.Format.TAR_BZ2,
        )
        assertEquals(ArchiveVfs.ArchiveKind.TAR_BZ2, ArchiveVfs.ArchiveKind.ofFileName("out.tar.bz2"))
        val file = File.createTempFile("out", ".tar.bz2").apply { writeBytes(mem.content("/out.tar.bz2")) }
        val vfs = ArchiveVfs(dest, ArchiveVfs.ArchiveKind.TAR_BZ2, file, env())
        vfs.connect()
        val base = "/" + VfsUri.encodeHost(dest.toString()) + "!/"
        assertTrue(vfs.list(VfsUri.of("archive", "tarbz2", base)).any { it.name == "src" })
        val inner = vfs.list(VfsUri.of("archive", "tarbz2", base + "src"))
        assertTrue(inner.any { it.name == "a.txt" && it.size == 9L })
    }

    @Test
    fun `压缩源会话缺失时明确失败而不是静默跳过`() = runTest {
        val mem = MemoryVfs()
        val locator = object : VfsLocator {
            override fun find(uri: VfsUri): VirtualFileSystem? = if (uri.authority == "one") mem else null
        }
        val dest = VfsUri.of("mem", "one", "/out.zip")
        val err = runCatching {
            ArchiveCompressor(locator).compress(listOf(VfsUri.of("mem", "ghost", "/x.txt")), dest)
        }.exceptionOrNull()
        assertTrue("应抛 VfsException，实际 ${err?.javaClass?.name}", err is VfsException)
        assertTrue("不应写入目标", mem.content("/out.zip").isEmpty())
    }

    /** 极简内存 VFS：只实现压缩测试所需的能力 */
    // ---------------------------------------------------------------- 新增格式（tar.xz / 单文件流 / cpio / ar）

    @Test
    fun `后缀识别覆盖新增格式且复合后缀优先`() {
        val kind = { n: String -> ArchiveVfs.ArchiveKind.ofFileName(n) }
        assertEquals(ArchiveVfs.ArchiveKind.TAR_XZ, kind("a.tar.xz"))
        assertEquals(ArchiveVfs.ArchiveKind.TAR_XZ, kind("a.txz"))
        assertEquals(ArchiveVfs.ArchiveKind.TAR_GZ, kind("a.tar.gz"))
        assertEquals(ArchiveVfs.ArchiveKind.TAR_BZ2, kind("a.tar.bz2"))
        assertEquals(ArchiveVfs.ArchiveKind.GZIP, kind("a.txt.gz"))
        assertEquals(ArchiveVfs.ArchiveKind.XZ, kind("a.txt.xz"))
        assertEquals(ArchiveVfs.ArchiveKind.BZIP2, kind("a.txt.bz2"))
        assertEquals(ArchiveVfs.ArchiveKind.LZMA, kind("a.txt.lzma"))
        assertEquals(ArchiveVfs.ArchiveKind.UNIX_COMPRESS, kind("a.txt.Z"))
        assertEquals(ArchiveVfs.ArchiveKind.LZ4, kind("a.txt.lz4"))
        assertEquals(ArchiveVfs.ArchiveKind.CPIO, kind("boot.cpio"))
        assertEquals(ArchiveVfs.ArchiveKind.AR, kind("pkg.deb"))
        assertEquals(ArchiveVfs.ArchiveKind.ZIP, kind("book.epub"))
        assertEquals(ArchiveVfs.ArchiveKind.ZIP, kind("app.apks"))
        // 文档预览优先：OOXML 不进压缩包浏览
        assertNull(kind("a.docx"))
        assertNull(kind("a.txt"))
    }

    @Test
    fun `tar xz 挂载与读取`() = runTest {
        val dir = Files.createTempDirectory("arc-tarxz").toFile()
        val file = File(dir, "test.tar.xz")
        TarArchiveOutputStream(XZCompressorOutputStream(file.outputStream())).use { tos ->
            val content = "tar xz content".toByteArray()
            tos.putArchiveEntry(TarArchiveEntry("x.txt").apply { size = content.size.toLong() })
            tos.write(content)
            tos.closeArchiveEntry()
        }
        val host = VfsUri.of("local", "emulated", "/${file.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ofFileName(file.name)!!, file, env())
        vfs.connect()
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        assertEquals(14L, vfs.stat(VfsUri.of("archive", "tarxz", base + "x.txt")).size)
        assertEquals("tar xz content", readAll(vfs, VfsUri.of("archive", "tarxz", base + "x.txt")))
    }

    @Test
    fun `创建 tar xz 压缩包并回读`() = runTest {
        val mem = MemoryVfs()
        mem.put("/src/a.txt", "hello xz".toByteArray())
        val locator = object : VfsLocator {
            override fun find(uri: VfsUri): VirtualFileSystem? = if (uri.authority == "one") mem else null
        }
        val dest = VfsUri.of("mem", "one", "/out.tar.xz")
        ArchiveCompressor(locator).compress(
            listOf(VfsUri.of("mem", "one", "/src")),
            dest,
            ArchiveCompressor.Format.TAR_XZ,
        )
        val file = File.createTempFile("out", ".tar.xz").apply { writeBytes(mem.content("/out.tar.xz")) }
        val vfs = ArchiveVfs(dest, ArchiveVfs.ArchiveKind.TAR_XZ, file, env())
        vfs.connect()
        val base = "/" + VfsUri.encodeHost(dest.toString()) + "!/"
        assertTrue(vfs.list(VfsUri.of("archive", "tarxz", base)).any { it.name == "src" })
        val inner = vfs.list(VfsUri.of("archive", "tarxz", base + "src"))
        assertTrue(inner.any { it.name == "a.txt" && it.size == 8L })
    }

    @Test
    fun `单文件 gz 虚拟为一个条目且可读出`() = runTest {
        val dir = Files.createTempDirectory("arc-gz").toFile()
        val file = File(dir, "note.txt.gz")
        GzipCompressorOutputStream(file.outputStream()).use { it.write("hello single gz".toByteArray()) }
        val host = VfsUri.of("local", "emulated", "/${file.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.GZIP, file, env())
        vfs.connect()
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        val root = vfs.list(VfsUri.of("archive", "gzip", base))
        assertEquals("note.txt", root.single().name)
        assertTrue("单流条目不是目录", !root.single().isDirectory)
        assertTrue("大小未知（-1）而不是猜一个错数字", root.single().size < 0)
        val uri = VfsUri.of("archive", "gzip", base + "note.txt")
        assertNull("大小未知时 reader.size 应为 null", vfs.openRead(uri).size)
        assertEquals("hello single gz", readAll(vfs, uri))
    }

    @Test
    fun `单文件压缩流均可读取（xz bz2 lzma lz4）`() = runTest {
        data class Case(
            val fileName: String,
            val kind: ArchiveVfs.ArchiveKind,
            val wrap: (java.io.OutputStream) -> java.io.OutputStream,
        )
        val cases = listOf(
            Case("a.txt.xz", ArchiveVfs.ArchiveKind.XZ) { o -> XZCompressorOutputStream(o) },
            Case("a.txt.bz2", ArchiveVfs.ArchiveKind.BZIP2) { o -> BZip2CompressorOutputStream(o) },
            Case("a.txt.lzma", ArchiveVfs.ArchiveKind.LZMA) { o -> LZMACompressorOutputStream(o) },
            Case("a.txt.lz4", ArchiveVfs.ArchiveKind.LZ4) { o -> FramedLZ4CompressorOutputStream(o) },
        )
        cases.forEach { case ->
            val dir = Files.createTempDirectory("arc-single").toFile()
            val file = File(dir, case.fileName)
            case.wrap(file.outputStream()).use { it.write("payload ${case.fileName}".toByteArray()) }
            val host = VfsUri.of("local", "emulated", "/${file.name}")
            val vfs = ArchiveVfs(host, case.kind, file, env())
            vfs.connect()
            val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
            assertEquals("${case.fileName} 应解出原名", "a.txt", vfs.list(VfsUri.of("archive", case.kind.id, base)).single().name)
            assertEquals(
                "payload ${case.fileName}",
                readAll(vfs, VfsUri.of("archive", case.kind.id, base + "a.txt")),
            )
            vfs.close()
        }
    }

    /**
     * `.Z`（Unix compress）：commons-compress 只有解压侧，没有写侧 —— 用固定样本。
     * 样本按 compress 格式编码（block mode、9 位 LSB 打包），并已用 gzip 的 uncompress
     * 与 commons-compress 双向交叉验证（见提交说明）。
     */
    @Test
    fun `单文件 Z（compress）固定样本读取`() = runTest {
        val hex = "1f9d9068cab061f306c498376de0c82933670e08326fe880d002820e4389010716cc4810"
        val bytes = ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[i * 2], 16) shl 4) + Character.digit(hex[i * 2 + 1], 16)).toByte()
        }
        val dir = Files.createTempDirectory("arc-z").toFile()
        val file = File(dir, "hello.txt.Z").apply { writeBytes(bytes) }
        val host = VfsUri.of("local", "emulated", "/${file.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.UNIX_COMPRESS, file, env())
        vfs.connect()
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        assertEquals("hello.txt", vfs.list(VfsUri.of("archive", "z", base)).single().name)
        assertEquals("hello compress dot Z test hello hello", readAll(vfs, VfsUri.of("archive", "z", base + "hello.txt")))
    }

    @Test
    fun `cpio 挂载与读取`() = runTest {
        val dir = Files.createTempDirectory("arc-cpio").toFile()
        val file = File(dir, "init.cpio")
        CpioArchiveOutputStream(file.outputStream()).use { cos ->
            val content = "cpio content".toByteArray()
            val entry = CpioArchiveEntry(CpioConstants.FORMAT_NEW, "boot/ramdisk.txt").apply {
                size = content.size.toLong()
            }
            cos.putArchiveEntry(entry)
            cos.write(content)
            cos.closeArchiveEntry()
        }
        val host = VfsUri.of("local", "emulated", "/${file.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.CPIO, file, env())
        vfs.connect()
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        assertTrue(vfs.list(VfsUri.of("archive", "cpio", base)).any { it.name == "boot" && it.isDirectory })
        val inner = vfs.list(VfsUri.of("archive", "cpio", base + "boot"))
        assertTrue(inner.any { it.name == "ramdisk.txt" && it.size == 12L })
        assertEquals("cpio content", readAll(vfs, VfsUri.of("archive", "cpio", base + "boot/ramdisk.txt")))
    }

    @Test
    fun `ar 挂载与读取（deb 外壳）`() = runTest {
        val dir = Files.createTempDirectory("arc-ar").toFile()
        val file = File(dir, "pkg.deb")
        ArArchiveOutputStream(file.outputStream()).use { aos ->
            val content = "ar content".toByteArray()
            aos.putArchiveEntry(ArArchiveEntry("data.txt", content.size.toLong()))
            aos.write(content)
            aos.closeArchiveEntry()
        }
        val host = VfsUri.of("local", "emulated", "/${file.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.AR, file, env())
        vfs.connect()
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        val root = vfs.list(VfsUri.of("archive", "ar", base))
        assertTrue(root.any { it.name == "data.txt" && it.size == 10L })
        assertEquals("ar content", readAll(vfs, VfsUri.of("archive", "ar", base + "data.txt")))
    }

    /** 顺序读出条目的全部内容（UTF-8） */
    private suspend fun readAll(vfs: ArchiveVfs, uri: VfsUri): String {
        val reader = vfs.openRead(uri)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(512)
        try {
            while (true) {
                val n = reader.read(buf, 0, buf.size)
                if (n < 0) break
                out.write(buf, 0, n)
            }
        } finally {
            runCatching { reader.close() }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    // ---------------- v2.0.24：重复条目 / 条目消失 / 大量合成目录 ----------------

    private fun makeTar(dir: File, entries: List<Pair<String, String>>): File {
        val tar = File(dir, "dups.tar")
        TarArchiveOutputStream(tar.outputStream()).use { tos ->
            entries.forEach { (name, text) ->
                val bytes = text.toByteArray()
                val entry = TarArchiveEntry(name).apply { size = bytes.size.toLong() }
                tos.putArchiveEntry(entry)
                tos.write(bytes)
                tos.closeArchiveEntry()
            }
        }
        return tar
    }

    @Test
    fun `tar 同名条目读到索引保留的最后一份`() = runTest {
        val dir = Files.createTempDirectory("arc-dup").toFile()
        val file = makeTar(dir, listOf("dup.txt" to "first", "dup.txt" to "second"))
        val host = VfsUri.of("local", "emulated", "/${file.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.TAR, file, env())
        vfs.connect()
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"

        val root = vfs.list(VfsUri.of("archive", "tar", base))
        assertEquals(1, root.count { it.name == "dup.txt" })
        // 索引保留最后一条元数据，重开读取也必须拿到最后一条的内容（旧实现只比名字 → "first"）
        assertEquals("second", readAll(vfs, VfsUri.of("archive", "tar", base + "dup.txt")))
    }

    @Test
    fun `条目在挂载后消失时报 NotFound 而不是空文件`() = runTest {
        val dir = Files.createTempDirectory("arc-gone").toFile()
        val file = makeTar(dir, listOf("gone.txt" to "payload"))
        val host = VfsUri.of("local", "emulated", "/${file.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.TAR, file, env())
        vfs.connect()

        // 挂载后原地重写压缩包：索引里还有 gone.txt，但文件里已经没有它
        makeTar(dir, listOf("other.txt" to "other"))
        val reader = vfs.openRead(VfsUri.of("archive", "tar", "/" + VfsUri.encodeHost(host.toString()) + "!/gone.txt"))
        val failure = runCatching { reader.read(ByteArray(16), 0, 16) }.exceptionOrNull()
        runCatching { reader.close() }
        assertTrue("实际异常：$failure", failure is VfsException.NotFound)
    }

    @Test
    fun `大量合成目录不重复且完整`() = runTest {
        val dir = Files.createTempDirectory("arc-dirs").toFile()
        val zip = File(dir, "many.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            repeat(300) { i ->
                zos.putNextEntry(ZipEntry("d$i/f.txt"))
                zos.write("x".toByteArray())
                zos.closeEntry()
            }
        }
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        vfs.connect()
        val root = vfs.list(VfsUri.of("archive", "zip", "/" + VfsUri.encodeHost(host.toString()) + "!/"))
        assertEquals(300, root.size)
        assertEquals(300, root.map { it.name }.toSet().size)
        assertTrue(root.all { it.isDirectory })
    }

    /**
     * 索引构建的并发语义（第 7 批 🔵3）：`connect()` 持锁 + 双重检查，`buildIndex` 在局部
     * map 里建完再一次性替换。
     *
     * 这条用例必须能抓到「旧实现」的写法：`buildIndex` 先 `index.clear()` 再逐条塞，
     * 于是「A 重建完成把 indexed 置 true 之后，B 还在原地填充」的那段时间里，
     * 并发 `list()` 会直接读到半个索引 → 目录凭空少一批。
     * 上一版用例先 `awaitAll()` 再 `list()`，从不交错，回退旧代码也照样通过（等于没测）。
     */
    @Test
    fun `重建索引期间的并发 list 必须看到完整快照`() = runBlocking {
        val dir = Files.createTempDirectory("arc-race").toFile()
        val zip = File(dir, "big.zip")
        // 500 个目录 × 8 个文件：条目按目录顺序写入，半个索引会直接体现成「目录数不够」
        ZipOutputStream(zip.outputStream()).use { zos ->
            repeat(500) { d ->
                repeat(8) { f ->
                    zos.putNextEntry(ZipEntry("d$d/f$f.txt"))
                    zos.write(ByteArray(8) { f.toByte() })
                    zos.closeEntry()
                }
            }
        }
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        val rootUri = VfsUri.of("archive", "zip", "/" + VfsUri.encodeHost(host.toString()) + "!/")
        val faults = java.util.Collections.synchronizedList(ArrayList<String>())
        try {
            vfs.connect()
            val expected = vfs.list(rootUri).size
            assertEquals("基线：500 个顶层目录", 500, expected)

            // 一边反复 close + connect（每次都会重建索引），一边让 4 个读者不停 list()
            val rebuild = launch(Dispatchers.Default) {
                repeat(10) {
                    vfs.close()
                    vfs.connect()
                }
            }
            val readers = (1..4).map {
                async(Dispatchers.Default) {
                    repeat(60) {
                        runCatching { vfs.list(rootUri) }
                            .onSuccess { got ->
                                if (got.size != expected) faults += "看到 ${got.size} 项（应为 $expected）"
                            }
                            .onFailure { e ->
                                // 重建的竞态不该把异常甩给读者；ConcurrentModificationException 同样是互踩
                                if (e !is kotlinx.coroutines.CancellationException) {
                                    faults += "${e.javaClass.simpleName}: ${e.message}"
                                }
                            }
                    }
                }
            }
            rebuild.join()
            readers.awaitAll()

            assertTrue(
                "并发 list 只能看到「完整的旧快照」或「完整的新快照」，实际出现 ${faults.size} 次异常快照：" +
                    faults.take(5),
                faults.isEmpty(),
            )
        } finally { vfs.close(); dir.deleteRecursively() }
    }

    /**
     * 失败路径必须丢掉旧索引（第 7 批 🔵3 返工）。
     *
     * `connect()` 失败会置 Error 挡住 list / stat，但 `openRead()` / `ArchiveReader.size`
     * 是直接读 `index[path]` 的：同名包被换成坏包时，留着上一版索引就会把**旧元数据**
     * 当成新包的内容（尺寸对不上、或读到同名的旧条目）。
     */
    @Test
    fun `包被换成坏包后 connect 失败必须清空旧索引`() = runTest {
        val dir = Files.createTempDirectory("arc-stale").toFile()
        val zip = makeZip(dir)
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        val oldUri = VfsUri.of("archive", "zip", base + "a.txt")
        try {
            vfs.connect()
            assertEquals("先成功挂载", 9L, vfs.stat(oldUri).size)

            // 同名包被换成坏包（不是 zip）：close 让它必须重建，再 connect 必然失败
            vfs.close()
            zip.writeBytes(ByteArray(96) { 0x7F })
            val failure = runCatching { vfs.connect() }.exceptionOrNull()
            assertTrue("坏包必须打开失败，实际 ${failure?.javaClass?.name}", failure != null)

            // 旧索引必须已经没了：读侧不能再用上一版元数据
            val reader = vfs.openRead(oldUri)
            assertNull("旧条目尺寸不能再返回（旧实现会留下上一版 9 字节）", reader.size)
            val read = runCatching { reader.read(ByteArray(16), 0, 16) }.exceptionOrNull()
            runCatching { reader.close() }
            assertTrue("读旧条目必须 NotFound，实际 ${read?.javaClass?.name}", read is VfsException.NotFound)
            // list 也必须报错（Error 状态挡住），不能返回上一版的 2 项
            assertTrue("失败后 list 不得返回旧快照", runCatching { vfs.list(VfsUri.of("archive", "zip", base)) }.isFailure)
        } finally { vfs.close(); dir.deleteRecursively() }
    }

    /**
     * close 与 buildIndex 并发（第 8 批 🔵1）：`close()` 不在锁内且 `indexed` 没有 `@Volatile` 时，
     * 「关掉实例」和「建索引收尾」会互相踩：建索引那一代把 **已关闭的句柄** 又发布成「就绪」，
     * 于是实例被关了却显示 Ready、后续读取拿到的是 ClosedChannel 而不是「压缩包未打开」。
     *
     * 用可手动驱动的 IO 调度器把「交错」变成确定的：先让 connect 读完代次、把 buildIndex 派发出去，
     * 再在这条缝隙里 close()，最后才真正跑 buildIndex —— 不靠 delay 赌时序。
     */
    @Test
    fun `close 落在建索引期间：这一代结果必须作废`() = runBlocking {
        val dir = Files.createTempDirectory("arc-close-race").toFile()
        val zip = File(dir, "close-big.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            repeat(200) { d ->
                repeat(4) { f ->
                    zos.putNextEntry(ZipEntry("d$d/f$f.txt"))
                    zos.write(ByteArray(8) { f.toByte() })
                    zos.closeEntry()
                }
            }
        }
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        // 手动派发的 io：只有测试调用 drain() 时才真的跑 buildIndex
        val io = ManualDispatcher()
        val vfs = ArchiveVfs(
            host, ArchiveVfs.ArchiveKind.ZIP, zip,
            VfsEnv(
                appDirs = AppDirs(Files.createTempDirectory("f").toString(), Files.createTempDirectory("c").toString()),
                dispatchers = PanelDispatchers(io, io, Dispatchers.Default, Dispatchers.Default),
            ),
        )
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        val rootUri = VfsUri.of("archive", "zip", base)
        val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())
        try {
            val connecting = launch(Dispatchers.Default) {
                runCatching { vfs.connect() }.onFailure { errors += it }
            }
            // 等 connect 把 buildIndex 派发到 io：此刻它已经读过代次、并且持有 mutex
            while (io.pending == 0) yield()
            vfs.close() // 与建索引并发：同步 API 不能阻塞等锁，只能把这一代标记作废
            io.drain() // 现在才真正跑 buildIndex（跑完它会发现代次变了）
            connecting.join()

            assertTrue("close 与 buildIndex 并发不得炸句柄/索引：${errors.map { "${it.javaClass.simpleName}: ${it.message}" }}", errors.isEmpty())
            assertEquals("被 close 的那一代不得把实例写活（状态必须回 Idle）", VfsState.Idle, vfs.state.value)
            val stale = runCatching { vfs.openEntryStream("d0/f0.txt") }.exceptionOrNull()
            assertTrue(
                "被作废的那一代不得留下可用的句柄：再开条目必须是 NotFound（索引已丢）或「压缩包未打开」，" +
                    "而不是成功或 ClosedChannel —— 实际 $stale",
                stale is VfsException.NotFound || stale is VfsException.ProtocolError,
            )

            // 而且必须还能重新挂载（索引可重建）
            val rebuild = launch(Dispatchers.Default) { runCatching { vfs.connect() } }
            while (io.pending == 0) yield()
            io.drain()
            rebuild.join()
            assertEquals("并发 close 之后 list 必须能重建完整索引", 200, vfs.list(rootUri).size)
        } finally { vfs.close(); dir.deleteRecursively() }
    }

    /** 只有测试显式 [drain] 时才跑任务的调度器：把「并发交错」变成确定的先后顺序。 */
    private class ManualDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        private val queue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val pending: Int get() = queue.size

        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            queue.put(block)
        }

        fun drain() {
            while (true) {
                val next = queue.poll() ?: return
                next.run()
            }
        }
    }

    /**
     * reader 引用计数（第 8 批 🔵3）：还有 reader 打开着时 `close()` 只标退役，
     * 真正的句柄释放推迟到最后一位 reader 关闭 —— 否则「退役实例宽限期到了」会把
     * 后台还在解压的流当场切断（ClosedChannel）。
     */
    @Test
    fun `还有 reader 打开时 close 只标退役，最后一个 reader 关闭才释放`() = runBlocking {
        val dir = Files.createTempDirectory("arc-refcount").toFile()
        val zip = makeZip(dir)
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        try {
            vfs.connect()
            val reader = vfs.openRead(VfsUri.of("archive", "zip", base + "a.txt"))
            assertEquals("先读 4 字节，让条目流真正打开", 4, reader.read(ByteArray(4), 0, 4))

            vfs.close() // 有 reader 在用 → 只标退役

            // 句柄仍然活着：新开一条流都还能读（旧实现在这里已经把 ZipFile 关了）
            val fresh = vfs.openEntryStream("a.txt")
            val all = fresh.readBytes().toString(Charsets.UTF_8)
            fresh.close()
            assertEquals("hello zip", all)

            // 原来的 reader 也还能继续读到 EOF（不能炸 ClosedChannel）
            val rest = ByteArray(32)
            val n = reader.read(rest, 0, rest.size)
            assertTrue("退役后旧 reader 必须还能继续读完，实际 n=$n", n >= 0)
            assertEquals("续读必须拿到剩余内容", "o zip", String(rest, 0, n))

            reader.close() // 最后一个 reader 关闭 → 真正释放句柄
            val err = runCatching { vfs.openEntryStream("a.txt") }.exceptionOrNull()
            assertTrue("最后一个 reader 关闭后句柄必须已释放，实际 $err", err is VfsException.ProtocolError)

            // 彻底关掉后仍能重新挂载（connect 重建索引）
            vfs.connect()
            assertEquals(2, vfs.list(VfsUri.of("archive", "zip", base)).size)
        } finally { vfs.close(); dir.deleteRecursively() }
    }

    /**
     * 归档模块里两处手写读循环的 0 读保护（第 8 批 🔵2）。真实 zip 条目流很难造出 0 读，
     * 所以把循环抽成 [ArchiveVfs.readFullyOrEof] / [ArchiveVfs.drainStream] 后用 fake 流钉住。
     *
     * `timeout`（R5）：旧实现是**死循环**，没有超时的话「回退旧代码」在 CI 上会挂住而不是变红。
     */
    @Test(timeout = 15_000)
    fun `随机读循环：连续 0 读判失败，偶发 0 读与短读语义不变`() {
        val stuck = object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        val err = runCatching { ArchiveVfs.readFullyOrEof(stuck, ByteArray(16), 16) }.exceptionOrNull()
        assertTrue("0 读必须判失败，实际 ${err?.javaClass?.name}", err is VfsException.Io)
        assertTrue("文案应说明读取无进展：${err?.message}", err?.message.orEmpty().contains("读取无进展"))

        // 短读：EOF 提前结束，返回值 < length（readFullyAt 靠它 copyOf(read) 保住短数组语义）
        val out = ByteArray(16)
        val n = ArchiveVfs.readFullyOrEof("abcdef".byteInputStream(), out, 10)
        assertEquals(6, n)
        assertEquals("abcdef", String(out, 0, n))

        // 偶发 0 读（一次不推进、下一次推进）不能当成失败
        val data = "abcdef".toByteArray()
        var index = 0
        var zero = true
        val flaky = object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                zero = !zero
                if (zero) return 0
                if (index >= data.size) return -1
                b[off] = data[index++]
                return 1
            }
        }
        val flakyOut = ByteArray(8)
        assertEquals(6, ArchiveVfs.readFullyOrEof(flaky, flakyOut, 8))
        assertEquals("abcdef", String(flakyOut, 0, 6))
    }

    /** [ArchiveVfs.drainStream]（RAR 口令验签的「读到底」）：同样不能对 0 读空转。 */
    @Test(timeout = 15_000) // R5：旧实现空转不返回，超时才会变红
    fun `drainStream：连续 0 读判失败，正常流读完即返回`() = runBlocking {
        val stuck = object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        val err = runCatching { ArchiveVfs.drainStream(stuck) }.exceptionOrNull()
        assertTrue("0 读必须判失败，实际 ${err?.javaClass?.name}", err != null)
        assertTrue("文案应说明读取无进展：${err?.message}", err?.message.orEmpty().contains("读取无进展"))

        // 正常流：读完即返回，不抛
        ArchiveVfs.drainStream(ByteArray(256 * 1024) { 1 }.inputStream())
    }

    /**
     * 退役回收器与 reader 引用计数配合（第 8 批 🔵3 的实际场景）：
     * `maxRetired` 超限会**立刻** `close()` 最旧那一代，而后台复制 / 预览可能还在读它。
     * 有了计数后，回收器这一次 close 只标退役，流不会当场断。
     */
    @Test
    fun `退役回收器超限立刻关也不会切断正在读的 reader`() = runBlocking {
        val dir = Files.createTempDirectory("arc-recycler-reader").toFile()
        val zip = makeZip(dir)
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        try {
            vfs.connect()
            val reader = vfs.openRead(VfsUri.of("archive", "zip", base + "a.txt"))
            assertEquals(4, reader.read(ByteArray(4), 0, 4)) // 让条目流真正打开

            // maxRetired = 0：retire 立刻关（等价于「超限回收」那条路径）
            val recycler = RetiredArchiveRecycler<ArchiveVfs>(maxRetired = 0)
            assertEquals("超限应立刻回收一次", 1, recycler.retire(vfs))

            // 退役只是标记：句柄必须还在（旧实现这里会「压缩包未打开」）
            val fresh = vfs.openEntryStream("a.txt")
            val all = fresh.readBytes().toString(Charsets.UTF_8)
            fresh.close()
            assertEquals("退役回收不得立刻释放句柄", "hello zip", all)

            val rest = ByteArray(32)
            val n = reader.read(rest, 0, rest.size)
            assertEquals("回收退役实例不得切断正在读的流", "o zip", String(rest, 0, n))
            reader.close() // 最后一个 reader：这时才真正释放
            val after = runCatching { vfs.openEntryStream("a.txt") }.exceptionOrNull()
            assertTrue("最后一个 reader 关闭后句柄应已释放，实际 $after", after is VfsException.ProtocolError)
        } finally { vfs.close(); dir.deleteRecursively() }
    }

    /**
     * R1（真回归面）：reader 计数不能只在 `close()` 里生效 —— `buildIndex()` 换代时
     * 如果无条件关旧句柄，「面板关了又立刻重进、后台复制还在读」照样会被切断，
     * 因为那条路径是 `close()` + 同一实例 `connect()` 重建索引。
     */
    @Test
    fun `开着 reader 时 close 再 connect：旧 reader 仍能读完`() = runBlocking {
        val dir = Files.createTempDirectory("arc-regen-reader").toFile()
        val zip = makeBigZip(dir)
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        val total = 512 * 1024
        try {
            vfs.connect()
            val reader = vfs.openRead(VfsUri.of("archive", "zip", base + "big.bin"))
            val head = ByteArray(1024)
            assertEquals(1024, reader.read(head, 0, head.size))

            vfs.close() // 有 reader：只标退役
            vfs.connect() // 同一实例重建索引 → 换代；旧句柄必须交给 reader 收尾，不能直接关
            assertEquals(
                "换代时旧句柄必须挂起等 reader 收尾（直接关 = 「关掉面板又重进」切断后台复制）",
                1,
                vfs.retiredHandleGenerations(),
            )

            // 继续把剩下的读完（旧实现这里会 ClosedChannel / IOException）
            val rest = ByteArray(total - 1024)
            var read = 0
            while (read < rest.size) {
                val n = reader.read(rest, read, rest.size - read)
                if (n < 0) break
                read += n
            }
            assertEquals("换代后旧 reader 必须能读完剩余字节", rest.size, read)
            for (i in 0 until 16) {
                assertEquals("内容必须仍在原偏移上", ((1024 + i) % 251).toByte(), rest[i])
            }

            reader.close() // 最后一位 reader：这时才释放被换下来的旧句柄
            assertEquals("最后一位 reader 关闭后，挂起的旧句柄必须已释放", 0, vfs.retiredHandleGenerations())
            // 新一代句柄照常可用
            vfs.openEntryStream("a.txt").use {
                assertEquals("hello zip", it.readBytes().toString(Charsets.UTF_8))
            }
        } finally { vfs.close(); dir.deleteRecursively() }
    }

    /**
     * R3：skip 不推进时必须退化为读掉并**精确到位**，零进展与 EOF 提前都要判失败 ——
     * 绝不能在偏移未到位时返回（错位置的）数据。
     */
    @Test
    fun `skipToOffset：skip 返回 0 时退化为读掉并精确到位`() {
        val data = ByteArray(50) { it.toByte() }
        var pos = 0
        val noSkip = object : java.io.InputStream() {
            override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= data.size) return -1
                val n = minOf(len, data.size - pos)
                System.arraycopy(data, pos, b, off, n)
                pos += n
                return n
            }
            override fun skip(n: Long): Long = 0 // 压缩流常见形态：skip 不推进
        }
        ArchiveVfs.skipToOffset(noSkip, 20)
        assertEquals("必须精确停在偏移 20", 20, pos)
        val next = ByteArray(1)
        assertEquals(1, noSkip.read(next, 0, 1))
        assertEquals("偏移 20 处的字节", data[20], next[0])
    }

    @Test
    fun `skipToOffset：零进展 3 次与 EOF 提前都判失败`() {
        val stuck = object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
            override fun skip(n: Long): Long = 0
        }
        val noProgress = runCatching { ArchiveVfs.skipToOffset(stuck, 10) }.exceptionOrNull()
        assertTrue("零进展必须判失败，实际 ${noProgress?.javaClass?.name}", noProgress is VfsException.Io)
        assertTrue("文案要说明定位失败：${noProgress?.message}", noProgress?.message.orEmpty().contains("无法定位到偏移"))

        val short = java.io.ByteArrayInputStream(ByteArray(10))
        val eof = runCatching { ArchiveVfs.skipToOffset(short, 20) }.exceptionOrNull()
        assertTrue("EOF 提前也必须判失败而不是返回错位置数据，实际 ${eof?.javaClass?.name}", eof is VfsException.Io)
    }

    /**
     * R1 的第二个面：`close()` 落在建索引期间时，这一代会被作废并关掉**自己**的句柄。
     * 那次收尾很容易顺手把「还在等 reader 的旧句柄」一起关掉（`closeHandlesLocked` 里
     * 如果 drain 了 retiredHandles 就会这样）—— 那就等于 R1 又从另一条路回来了。
     */
    @Test
    fun `建索引期间被 close 也不得顺手释放等 reader 的旧句柄`() = runBlocking {
        val dir = Files.createTempDirectory("arc-discard-retired").toFile()
        val zip = makeBigZip(dir)
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        // 手动派发的 io：既能精确造出「close 落在建索引期间」，也让打开的条目流可控
        val io = ManualDispatcher()
        val vfs = ArchiveVfs(
            host, ArchiveVfs.ArchiveKind.ZIP, zip,
            VfsEnv(
                appDirs = AppDirs(Files.createTempDirectory("f").toString(), Files.createTempDirectory("c").toString()),
                dispatchers = PanelDispatchers(io, io, Dispatchers.Default, Dispatchers.Default),
            ),
        )
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        // env.dispatchers.io 是手动的：任何走 io 的挂起调用都要「派发 → drain → 等结果」
        suspend fun <T> onIo(block: suspend () -> T): T {
            val job = async(Dispatchers.Default) { block() }
            // 注意：流已经打开过时 read 不会再派发 io —— 不能死等 io.pending
            while (!job.isCompleted) {
                if (io.pending > 0) io.drain() else yield()
            }
            return job.await()
        }
        try {
            // 第一代：正常挂载
            val first = launch(Dispatchers.Default) { runCatching { vfs.connect() } }
            while (io.pending == 0) yield()
            io.drain()
            first.join()

            val reader = vfs.openRead(VfsUri.of("archive", "zip", base + "big.bin"))
            assertEquals("先读 1KB，让条目流真正打开", 1024, onIo { reader.read(ByteArray(1024), 0, 1024) })
            vfs.close() // 有 reader：只标退役
            assertEquals("还没换代，不应有挂起的旧句柄", 0, vfs.retiredHandleGenerations())

            // 同一实例 connect() 换代：旧句柄挂起等 reader
            val second = launch(Dispatchers.Default) { runCatching { vfs.connect() } }
            while (io.pending == 0) yield()
            vfs.close() // 建索引期间再关：这一代作废
            io.drain()
            second.join()
            assertEquals(
                "作废那一代收尾时不得顺手释放等 reader 的旧句柄",
                1,
                vfs.retiredHandleGenerations(),
            )

            val n = onIo { reader.read(ByteArray(4096), 0, 4096) }
            assertTrue("旧 reader 必须仍能读，实际 n=$n", n > 0)
            reader.close()
            assertEquals("最后一位 reader 关闭后挂起的旧句柄才释放", 0, vfs.retiredHandleGenerations())
        } finally { vfs.close(); dir.deleteRecursively() }
    }
    /** R3 的真实路径：超出条目末尾的随机读要报错，而不是返回偏移 0 附近的数据。 */
    @Test
    fun `readFullyAt 超出条目末尾必须报错`() = runTest {
        val dir = Files.createTempDirectory("arc-past-eof").toFile()
        val zip = makeZip(dir)
        val host = VfsUri.of("local", "emulated", "/${zip.name}")
        val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, zip, env())
        val base = "/" + VfsUri.encodeHost(host.toString()) + "!/"
        try {
            vfs.connect()
            val reader = vfs.openRead(VfsUri.of("archive", "zip", base + "a.txt")) // 9 字节
            val err = runCatching { reader.readFullyAt(100, 16) }.exceptionOrNull()
            reader.close()
            assertTrue("越界随机读必须报错，实际 ${err?.javaClass?.name}", err is VfsException.Io)
            assertTrue("文案要说明定位失败：${err?.message}", err?.message.orEmpty().contains("无法定位到偏移"))
        } finally { vfs.close(); dir.deleteRecursively() }
    }

    /** R4：口令探测的失败归类 —— 取消与读取失败都不是「口令错误」。 */
    @Test
    fun `口令探测失败归类：取消与读取失败都不算口令错误`() {
        assertEquals(ArchiveVfs.PasswordCheck.OK, ArchiveVfs.passwordCheckFailure(null))
        assertEquals(
            "认证类失败按「口令不对」处理",
            ArchiveVfs.PasswordCheck.WRONG,
            ArchiveVfs.passwordCheckFailure(VfsException.Auth("口令不正确")),
        )
        assertEquals(
            "数据级失败维持「口令不对」口径",
            ArchiveVfs.PasswordCheck.WRONG,
            ArchiveVfs.passwordCheckFailure(java.io.IOException("inflate 失败")),
        )

        val cancel = kotlinx.coroutines.CancellationException("用户取消")
        val thrown = runCatching { ArchiveVfs.passwordCheckFailure(cancel) }.exceptionOrNull()
        assertTrue("取消必须原样上抛，实际 ${thrown?.javaClass?.name}", thrown is kotlinx.coroutines.CancellationException)

        val io = VfsException.Io("读取无进展：源已停止响应（已读 1024 字节）")
        val ioThrown = runCatching { ArchiveVfs.passwordCheckFailure(io) }.exceptionOrNull()
        assertTrue("读取失败不能被报成「口令错误」，实际 ${ioThrown?.javaClass?.name}", ioThrown is VfsException.Io)
    }
    private class MemoryVfs : VirtualFileSystem {
        override val id = "mem"
        override val scheme = "mem"
        override val label = "mem"
        override val capabilities = com.u707t.panelfm.core.vfs.VfsCapabilities(
            rename = true, rangeRead = true, rangeWrite = true, writable = true,
        )
        private val files = linkedMapOf<String, ByteArray>()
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
            if (files.keys.any { it.startsWith(uri.path.trimEnd('/') + "/") }) return FileMetadata.dir(uri, uri.name)
            throw VfsException.NotFound(uri)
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
