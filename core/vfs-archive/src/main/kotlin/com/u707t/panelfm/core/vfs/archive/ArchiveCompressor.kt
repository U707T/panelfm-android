package com.u707t.panelfm.core.vfs.archive

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.vfs.ProgressCallback
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsFileIdentityResolver
import com.u707t.panelfm.core.vfs.sameFileIdentity
import com.u707t.panelfm.core.vfs.VfsLocator
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.copyTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.ArchiveEntry
import org.apache.commons.compress.archivers.ArchiveOutputStream
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import java.io.File
import java.io.OutputStream

/**
 * 压缩：把选中的文件/目录打成 zip 写到目标位置（目标可以是本地，也可以是网络 VFS）。
 * 因为写侧是统一的 [com.u707t.panelfm.core.vfs.VfsWriter]，所以「压缩到网络」天然可用。
 */
class ArchiveCompressor(private val locator: VfsLocator) {

    /** MT 支持的创建格式：zip / 7z / tar / tar.gz / tar.bz2 / tar.xz */
    enum class Format(val id: String, val label: String, val ext: String) {
        ZIP("zip", "ZIP", "zip"),
        SEVEN_Z("7z", "7z", "7z"),
        TAR("tar", "TAR", "tar"),
        TAR_GZ("targz", "tar.gz", "tar.gz"),
        TAR_BZ2("tarbz2", "tar.bz2", "tar.bz2"),
        TAR_XZ("tarxz", "tar.xz", "tar.xz"),
        ;

        /** 是否支持加密（zip 传统加密 / 7z AES-256） */
        val supportsPassword: Boolean get() = this == ZIP || this == SEVEN_Z
    }

    /**
     * 压缩级别（MT 的「压缩级别」下拉，取自 `0x7f030020` 数组：仅存储→极限压缩）。
     * [deflateLevel] 直接喂给 Deflater；7z 用 [sevenZMethod] 区分「仅存储 / 压缩」。
     */
    enum class Level(val label: String, val deflateLevel: Int, val store: Boolean = false) {
        STORE("仅存储", 0, store = true),
        FASTEST("极速压缩", 1),
        FAST("快速压缩", 3),
        NORMAL("标准压缩", 6),
        MAXIMUM("最大压缩", 9),
        ULTRA("极限压缩", 9),
        ;
    }

    /**
     * 压缩。
     *
     * @param level    压缩级别（仅存储 / 极速…极限）；tar 系忽略
     * @param password 口令；空 = 不加密。zip 走传统加密（[ZipCrypto]），7z 走 AES-256。
     *        注意（第 5 批实测修正）：commons-compress 1.27.1 的 7z 写侧**不加密文件头**，
     *        条目名始终可见 —— 本实现无法提供 MT 的「同时加密文件名」。
     */
    suspend fun compress(
        sources: List<VfsUri>,
        destFile: VfsUri,
        format: Format = Format.ZIP,
        onProgress: ProgressCallback? = null,
        level: Level = Level.NORMAL,
        password: String? = null,
    ) {
        validateDestination(sources, destFile)
        val traversal = ArchiveTraversal()
        val pwd = password?.takeIf { it.isNotEmpty() }
        if (pwd != null && !format.supportsPassword) {
            throw VfsException.Unsupported("${format.label} 不支持加密（仅 ZIP / 7z 支持）")
        }
        if (format == Format.SEVEN_Z) {
            // 7z 需要随机访问（先写本地临时文件，再整包回传到目标）
            compressSevenZ(sources, destFile, onProgress, level, pwd, traversal)
            return
        }
        if (format == Format.ZIP && pwd != null) {
            // 加密 ZIP 走 [EncryptedZipWriter]：commons-compress 的 addRawArchiveEntry
            // 见到 encryption 标志就抛 UnsupportedZipFeatureException，根本写不出来。
            compressEncryptedZip(sources, destFile, onProgress, level, pwd, traversal)
            return
        }
        if (format == Format.ZIP && level.store) {
            compressStoredZip(sources, destFile, onProgress, traversal)
            return
        }
        val destVfs = locator.find(destFile) ?: throw VfsException.Unsupported("目标不可用")
        val writer = destVfs.openWrite(destFile, size = null, offset = 0L)
        var doneBytes = 0L
        var entries = 0
        try {
            withContext(Dispatchers.IO) {
                val raw = SuspendOutputStream(writer)
                val archive: ArchiveOutputStream<out ArchiveEntry> = when (format) {
                    Format.ZIP -> ZipArchiveOutputStream(raw).apply {
                        setUseZip64(Zip64Mode.AsNeeded)
                        setEncoding("UTF-8")
                        if (level.store) setMethod(ZipArchiveOutputStream.STORED) else setLevel(level.deflateLevel)
                    }
                    Format.TAR -> TarArchiveOutputStream(raw).apply { setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX) }
                    Format.TAR_GZ -> TarArchiveOutputStream(GzipCompressorOutputStream(raw))
                        .apply { setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX) }
                    Format.TAR_BZ2 -> TarArchiveOutputStream(BZip2CompressorOutputStream(raw))
                        .apply { setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX) }
                    Format.TAR_XZ -> TarArchiveOutputStream(XZCompressorOutputStream(raw))
                        .apply { setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX) }
                    Format.SEVEN_Z -> error("unreachable")
                }
                archive.use { out ->
                    sources.forEach { source ->
                        val vfs = locator.find(source)
                            ?: throw VfsException.Unsupported("源位置不可用（会话可能已断开）：${source.name}")
                        val meta = vfs.stat(source)
                        traversal.check(meta, 0)
                        if (meta.isDirectory) {
                            entries += addDirectory(out, format, vfs, source, meta.name, traversal, 0) { bytes ->
                                doneBytes += bytes
                                onProgress?.onProgress(doneBytes, -1)
                            }
                        } else {
                            // 逐块上报：单个大文件也能看见进度、中途取消
                            addFile(out, format, vfs, source, meta.name, meta.size) { n ->
                                doneBytes += n
                                onProgress?.onProgress(doneBytes, -1)
                            }
                            entries++
                        }
                    }
                    out.finish()
                }
            }
            writer.commit()
            Logx.i(
                "ArchiveCompressor",
                "compressed $entries entries → $destFile (level=${level.label}, encrypted=${pwd != null})",
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 用户取消（长操作状态条的「取消」）：半成品交给 abort() 清掉，CancellationException 原样上抛。
            // 旧实现会把它包成「压缩失败：Job was cancelled」——与审计 U5 的教训一致，取消不是失败。
            runCatching { writer.abort() }
            throw e
        } catch (e: Exception) {
            runCatching { writer.abort() }
            throw if (e is VfsException) e else VfsException.Io("压缩失败：${e.message}", e)
        }
    }

    /** A seekable ZIP can fill CRC and sizes after each STORED entry, including empty directories. */
    private suspend fun compressStoredZip(
        sources: List<VfsUri>,
        dest: VfsUri,
        progress: ProgressCallback?,
        traversal: ArchiveTraversal,
    ) = withContext(Dispatchers.IO) {
        // 临时产物落 cache/tmp/zipwork（进程被杀时的残留由 AppContainer 按龄回收）
        val temp = ArchiveTempFiles.createFile("panelfm-store-", ".zip")
        try {
            var done = 0L
            ZipArchiveOutputStream(temp).use { out ->
                out.setEncoding("UTF-8")
                out.setUseZip64(Zip64Mode.AsNeeded)
                out.setMethod(ZipArchiveOutputStream.STORED)
                val report: (Long) -> Unit = { count -> done += count; progress?.onProgress(done, -1) }
                sources.forEach { source ->
                    val vfs = locator.find(source) ?: throw VfsException.Unsupported("源位置不可用")
                    val meta = vfs.stat(source)
                    traversal.check(meta, 0)
                    if (meta.isDirectory) addDirectory(out, Format.ZIP, vfs, source, meta.name, traversal, 0, report)
                    else addFile(out, Format.ZIP, vfs, source, meta.name, meta.size, report)
                }
                out.finish()
            }
            val vfs = locator.find(dest) ?: throw VfsException.Unsupported("目标不可用")
            val writer = vfs.openWrite(dest, temp.length())
            try {
                temp.inputStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        writer.write(buffer, 0, count)
                    }
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                writer.commit()
            } catch (e: Exception) {
                withContext(kotlinx.coroutines.NonCancellable) { runCatching { writer.abort() } }
                throw e
            } finally { writer.close() }
        } finally {
            ArchiveTempFiles.release(temp)
            temp.delete()
        }
    }

    /** Refuse implicit replacement and self-containing output before any writer is opened. */
    private suspend fun validateDestination(sources: List<VfsUri>, dest: VfsUri) {
        val destVfs = locator.find(dest) ?: throw VfsException.Unsupported("目标不可用")
        for (source in sources) {
            val sourceVfs = locator.find(source) ?: throw VfsException.Unsupported("源位置不可用：${source.name}")
            val meta = sourceVfs.stat(source)
            val sourcePath = (sourceVfs as? VfsFileIdentityResolver)?.fileIdentityPath(source)
            val destPath = (destVfs as? VfsFileIdentityResolver)?.fileIdentityPath(dest)
            if (meta.isDirectory && sourcePath != null && destPath != null &&
                (destPath == sourcePath || destPath.startsWith(sourcePath.trimEnd('/') + "/"))) {
                throw VfsException.IllegalArgument("压缩目标不能位于源目录内（含路径别名）")
            }
            var candidate: VfsUri? = dest
            while (candidate != null) {
                val same = (sourceVfs as? VfsFileIdentityResolver)?.sameFileIdentity(source, candidate)
                    ?: (destVfs as? VfsFileIdentityResolver)?.sameFileIdentity(source, candidate)
                    ?: sameFileIdentity(source, candidate)
                if (same) {
                    if (candidate == dest || meta.isDirectory) {
                        throw VfsException.IllegalArgument("压缩目标不能是源文件或位于源目录内")
                    }
                }
                candidate = candidate.parent
            }
        }
        val existing = try { destVfs.stat(dest) } catch (_: VfsException.NotFound) { null }
        if (existing != null) throw VfsException.IllegalArgument("目标已存在，请使用其他压缩文件名：${dest.name}")
    }

    private suspend fun compressSevenZ(
        sources: List<VfsUri>,
        destFile: VfsUri,
        onProgress: ProgressCallback?,
        level: Level,
        password: String?,
        traversal: ArchiveTraversal,
    ) {
        val destVfs = locator.find(destFile) ?: throw VfsException.Unsupported("目标不可用")
        val tmp = ArchiveTempFiles.createFile("panelfm-7z-", ".7z")
        try {
            withContext(Dispatchers.IO) {
                val out = if (password != null) {
                    SevenZOutputFile(tmp, password.toCharArray())
                } else {
                    SevenZOutputFile(tmp)
                }
                out.use { sevenZ ->
                    // 级别：仅存储 → COPY；其余用 7z 默认（LZMA2）
                    if (level.store) sevenZ.setContentCompression(SevenZMethod.COPY)
                    // 口令已在构造器给出：commons-compress 用 AES-256 加密**内容**。
                    // （第 5 批实测修正：1.27.1 的 SevenZOutputFile 不加密文件头 —— 无口令也能
                    //   列出条目名；「同时加密文件名」在本库无法实现，旧注释「默认加密文件头」不成立。）
                    sources.forEach { source ->
                        val vfs = locator.find(source)
                            ?: throw VfsException.Unsupported("源位置不可用（会话可能已断开）：${source.name}")
                        val meta = vfs.stat(source)
                        traversal.check(meta, 0)
                        if (meta.isDirectory) addSevenZDirectory(sevenZ, vfs, source, meta.name, onProgress, traversal, 0)
                        else addSevenZFile(sevenZ, vfs, source, meta.name)
                    }
                }
            }
            val writer = destVfs.openWrite(destFile, size = tmp.length(), offset = 0L)
            try {
                withContext(Dispatchers.IO) {
                    val buf = ByteArray(256 * 1024)
                    tmp.inputStream().use { input ->
                        while (true) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            writer.write(buf, 0, n)
                        }
                    }
                }
                writer.commit()
            } catch (e: Exception) {
                runCatching { writer.abort() }
                throw e
            }
        } finally {
            ArchiveTempFiles.release(tmp)
            runCatching { tmp.delete() }
        }
    }

    private suspend fun addSevenZFile(
        out: SevenZOutputFile,
        vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
        file: VfsUri,
        entryName: String,
    ) {
        val entry = SevenZArchiveEntry().apply {
            name = entryName
            size = vfs.stat(file).size.coerceAtLeast(0)
            lastModifiedDate = java.util.Date()
        }
        out.putArchiveEntry(entry)
        val reader = vfs.openRead(file)
        try {
            // 7z 的写对象不是 OutputStream，包一层才能复用带 0 读保护的 [copyTo]：
            // 远端偶发 0 读时手写循环会无限空转（条目永远写不完，整包卡在「压缩中」）。
            reader.copyTo(SevenZSink(out), bufferSize = 64 * 1024)
        } finally {
            runCatching { reader.close() }
            out.closeArchiveEntry()
        }
    }

    /** [SevenZOutputFile] → [OutputStream] 的最小适配（[copyTo] 只按块写，不会逐字节调用）。 */
    private class SevenZSink(private val out: SevenZOutputFile) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
    }

    private suspend fun addSevenZDirectory(
        out: SevenZOutputFile,
        vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
        dir: VfsUri,
        prefix: String,
        onProgress: ProgressCallback?,
        traversal: ArchiveTraversal,
        depth: Int,
    ) {
        out.putArchiveEntry(SevenZArchiveEntry().apply {
            name = "$prefix/"
            isDirectory = true
            lastModifiedDate = java.util.Date()
        })
        out.closeArchiveEntry()
        var bytes = 0L
        vfs.list(dir).forEach { child ->
            traversal.check(child, depth + 1)
            val name = "$prefix/${child.name}"
            if (child.isDirectory) addSevenZDirectory(out, vfs, child.uri, name, onProgress, traversal, depth + 1)
            else {
                addSevenZFile(out, vfs, child.uri, name)
                bytes += child.size.coerceAtLeast(0)
                onProgress?.onProgress(bytes, -1)
            }
        }
    }

    private suspend fun addDirectory(
        zip: ArchiveOutputStream<out ArchiveEntry>,
        format: Format,
        vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
        dir: VfsUri,
        prefix: String,
        traversal: ArchiveTraversal,
        depth: Int,
        onBytes: (Long) -> Unit,
    ): Int {
        var count = 0
        @Suppress("UNCHECKED_CAST")
        (zip as ArchiveOutputStream<ArchiveEntry>).putArchiveEntry(directoryEntry(format, "$prefix/"))
        zip.closeArchiveEntry()
        vfs.list(dir).forEach { child ->
            traversal.check(child, depth + 1)
            val name = "$prefix/${child.name}"
            if (child.isDirectory) {
                count += addDirectory(zip, format, vfs, child.uri, name, traversal, depth + 1, onBytes)
            } else {
                // 逐块上报（累计由 onBytes 的调用方维护）；单文件也能在中途取消
                addFile(zip, format, vfs, child.uri, name, child.size) { n -> onBytes(n) }
                count++
            }
        }
        return count
    }

    private fun directoryEntry(format: Format, name: String): ArchiveEntry = when (format) {
        Format.ZIP -> ZipArchiveEntry(name).apply { time = System.currentTimeMillis() }
        else -> TarArchiveEntry(name).apply { modTime = java.util.Date() }
    }

    /** 写一个文件条目（非加密路径；加密 ZIP 见 [compressEncryptedZip]）。[onChunk] = 每写入 n 字节回调一次（累计由调用方维护）。 */
    private suspend fun addFile(
        zip: ArchiveOutputStream<out ArchiveEntry>,
        format: Format,
        vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
        file: VfsUri,
        entryName: String,
        size: Long,
        onChunk: ((Long) -> Unit)? = null,
    ) {
        val entry: ArchiveEntry = if (format == Format.ZIP) {
            ZipArchiveEntry(entryName).apply { if (size >= 0) setSize(size) }
        } else {
            TarArchiveEntry(entryName).apply { setSize(if (size > 0) size else 0L) }
        }
        @Suppress("UNCHECKED_CAST")
        (zip as ArchiveOutputStream<ArchiveEntry>).putArchiveEntry(entry)
        val reader = vfs.openRead(file)
        var copied = false
        try {
            // 收给 [copyTo]（第 7 批 🟡2）：0 字节读 ≠ EOF，远端偶发 0 读时手写循环会永远转圈；
            // 取消（每块 ensureActive）与「连续 3 次无进展判失败」也都在那里。
            var reported = 0L
            reader.copyTo(zip, bufferSize = 64 * 1024) { total ->
                onChunk?.invoke(total - reported)
                reported = total
            }
            copied = true
        } finally {
            runCatching { reader.close() }
            if (copied) {
                // 正常结束：收尾失败必须照样上抛 —— TAR 声明大小与实际字节不符是真问题
                zip.closeArchiveEntry()
            } else {
                // 读取已失败（0 读 / 取消）：收尾异常只是**附带的**，不能顶掉真正原因。
                // TAR 在这种情况下会抛 `closed at 0 before 1024 bytes specified`，
                // 把「读取无进展」整个盖掉，用户只会看到一句莫名其妙的「closed at…」。
                runCatching { zip.closeArchiveEntry() }
            }
        }
    }

    /**
     * 加密 ZIP（ZipCrypto）：整包交给 [EncryptedZipWriter] 手写容器格式。
     *
     * 为什么不能复用 [compress] 的 ZipArchiveOutputStream：commons-compress 的
     * `addRawArchiveEntry` 内部会做 `checkRequestedFeatures`，只要 entry 带 encryption 标志就抛
     * `UnsupportedZipFeatureException`；而 `putArchiveEntry` 又不知道 ZipCrypto 会多出 12 字节加密头，
     * 会把 compressedSize 算错。所以加密 ZIP 必须整包走自研写侧。
     *
     * 目录条目不加密（与主流实现一致）；文件按 [Level] 决定 STORED / DEFLATE。
     */
    private suspend fun compressEncryptedZip(
        sources: List<VfsUri>,
        destFile: VfsUri,
        onProgress: ProgressCallback?,
        level: Level,
        password: String,
        traversal: ArchiveTraversal,
    ) {
        val destVfs = locator.find(destFile) ?: throw VfsException.Unsupported("目标不可用")
        val writer = destVfs.openWrite(destFile, size = null, offset = 0L)
        var doneBytes = 0L
        var entries = 0
        try {
            withContext(Dispatchers.IO) {
                val zip = EncryptedZipWriter(
                    out = SuspendOutputStream(writer),
                    password = password,
                    deflateLevel = level.deflateLevel,
                    store = level.store,
                )
                suspend fun addOne(vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem, uri: VfsUri, name: String, depth: Int) {
                    val meta = vfs.stat(uri)
                    traversal.check(meta, depth)
                    if (meta.isDirectory) {
                        zip.putDirectory(name, System.currentTimeMillis())
                        entries++
                        vfs.list(uri).forEach { child ->
                            if (child.isSymlink) throw VfsException.Unsupported("暂不支持压缩符号链接：${child.name}")
                            addOne(vfs, child.uri, "$name/${child.name}", depth + 1)
                        }
                    } else {
                        val reader = vfs.openRead(uri)
                        try {
                            zip.putFileStreaming(
                                name = name,
                                epochMillis = meta.lastModified.takeIf { it > 0 } ?: System.currentTimeMillis(),
                                // 「大小未知」原样传 -1（WebDAV 缺 getcontentlength、FTP 未声明时都是 -1）：
                                // 折成 0 会被写侧的「实际 vs 声明」硬校验判成截断，本来能压的源 100% 失败。
                                // -1 = 未声明 → 写侧跳过校验（与 BoundedRead / 非加密路径同口径）。
                                uncompressedSize = meta.size,
                            ) { buf ->
                                // 阻塞式读取（已在本模块的 IO 上下文里）
                                val n = kotlinx.coroutines.runBlocking { reader.read(buf, 0, buf.size) }
                                if (n > 0) {
                                    // 逐块上报：大文件中途也能取消 / 看见进度
                                    doneBytes += n
                                    onProgress?.onProgress(doneBytes, -1)
                                }
                                // 0 读 ≠ EOF（第 6 批 🟡1）：一次 0 读就当 EOF 会让 CRC 只覆盖已写部分，
                                // 包结构自洽、回读也不报错 = 静默截断。与 VfsCopy / TransferTask 同口径，
                                // 「连续多次 0 读」由写侧 [EncryptedZipWriter] 计数判定。
                                when {
                                    n < 0 -> -1
                                    n == 0 -> 0
                                    else -> n
                                }
                            }
                        } finally {
                            runCatching { reader.close() }
                        }
                        entries++
                    }
                }
                sources.forEach { source ->
                    val vfs = locator.find(source)
                        ?: throw VfsException.Unsupported("源位置不可用（会话可能已断开）：${source.name}")
                    addOne(vfs, source, source.name, 0)
                }
                zip.finish()
            }
            // 与 compressStoredZip / ZipEditor 同口径：finish 完到 commit 之间还有一道窄缝，
            // 取消落在这里会变成「已报取消、目标却被替换」。
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            writer.commit()
            Logx.i(
                "ArchiveCompressor",
                "compressed $entries entries → $destFile (level=${level.label}, encrypted=true, zipcrypto)",
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 已取消的 job 里直接 abort 会立刻再抛 CancellationException，远端半成品（S3 分片 /
            // WebDAV .part）就留在那了：清理必须脱离取消状态执行（与 compressStoredZip 对齐）。
            withContext(kotlinx.coroutines.NonCancellable) { runCatching { writer.abort() } }
            throw e
        } catch (e: Exception) {
            runCatching { writer.abort() }
            throw if (e is VfsException) e else VfsException.Io("压缩失败：${e.message}", e)
        }
    }

    /** 把 suspend 的 VfsWriter 适配成 java.io.OutputStream（阻塞写，运行在 IO 线程） */
    private class SuspendOutputStream(
        private val writer: com.u707t.panelfm.core.vfs.VfsWriter,
    ) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            kotlinx.coroutines.runBlocking { writer.write(b, off, len) }
        }

        override fun flush() {
            kotlinx.coroutines.runBlocking { writer.flush() }
        }
    }

    companion object {
        fun zipNameFor(sources: List<VfsUri>): String {
            val base = when {
                sources.size == 1 -> sources.first().name.substringBeforeLast('.', sources.first().name)
                else -> "archive"
            }
            return "$base.zip"
        }
    }
}
