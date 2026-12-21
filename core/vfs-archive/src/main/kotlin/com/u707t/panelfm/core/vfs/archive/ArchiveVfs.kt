package com.u707t.panelfm.core.vfs.archive

import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.common.copyStreamTo
import com.u707t.panelfm.core.vfs.sortFileItems
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.Resumability
import com.u707t.panelfm.core.vfs.SpaceInfo
import com.u707t.panelfm.core.vfs.VfsCapabilities
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsReader
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsWriter
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import com.github.junrar.Archive
import com.github.junrar.exception.CrcErrorException
import com.github.junrar.exception.InitDeciphererFailedException
import com.github.junrar.exception.MissingNextVolumeException
import com.github.junrar.exception.MissingPreviousVolumeException
import com.github.junrar.exception.NotRarArchiveException
import com.github.junrar.exception.RarException
import com.github.junrar.exception.UnsupportedDictionarySizeException
import com.github.junrar.exception.UnsupportedRarEncryptedException
import com.github.junrar.exception.UnsupportedRarMethodException
import com.github.junrar.exception.UnsupportedRarVersionException
import com.github.junrar.exception.WrongPasswordException
import com.github.junrar.rarfile.FileHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.ar.ArArchiveEntry
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.cpio.CpioArchiveEntry
import org.apache.commons.compress.archivers.cpio.CpioArchiveInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream
import org.apache.commons.compress.compressors.lzma.LZMACompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.z.ZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

/**
 * 压缩包只读挂载：`archive://zip/<encoded host uri>!/inner/path`
 *
 *  - 支持 zip / jar / 7z / tar / tar.gz / tgz / tar.bz2 / tar.xz / **rar**（顺序格式在读取时按需重扫）
 *  - zip 家族（epub / whl / nupkg / vsix / crx / kmz / xapk / apks / apkm）可直接按压缩包浏览
 *  - 裸归档：cpio / ar（.deb 的壳就是 ar，进去后可再打开 data.tar.xz）
 *  - **单文件压缩流**（gz / xz / bz2 / lzma / Z / lz4）：虚拟为「一个条目」，名字 = 去掉压缩后缀的
 *    原名；解出后可直接复制走（大小未知，列表不显示体积）
 *  - 挂载后就是普通 VFS：可以直接「复制到对面窗格」= 解压；可以进压缩包内的目录层层浏览
 *  - 只读（不提供写入/删除/重命名），不含任何 APK / DEX 逆向能力
 *
 * RAR 由 junrar 8.x 提供（RAR4 / RAR5 / RAR7、口令、分卷，全部**只读**）：
 *  - **不能生成 .rar** —— 格式专有，没有任何开源实现能写（UnRAR 许可证也明确禁止拿它做压缩器），
 *    压缩入口保持 zip / 7z / tar 系（见 [ArchiveCompressor]）；
 *  - 头加密的 RAR5 在构造时就会抛口令异常；头加密的 RAR4 会「打开成功但零条目」，
 *    靠 [isPasswordProtected] 识别（见 [buildIndex]）；
 *  - 条目数据用 [RarEntryStream]（管道 + 工作线程）桥接，junrar 的解压异常会**原样上抛**。
 */
class ArchiveVfs(
    val host: VfsUri,
    val kind: ArchiveKind,
    /** 本地可随机访问的副本（ZIP 增量写时需要重写它并回传到 host） */
    val localFile: File,
    private val env: VfsEnv,
    /**
     * 压缩包口令（加密包必需）。
     *
     * 为什么放在构造器而不是 [connect]：`openEntryStream` 每次顺序读都要**重新打开**
     * 7z/tar/rar 容器（见该函数注释），口令必须随时可用。
     *
     * 注意 commons-compress 1.27.1 的能力边界：
     *  - 7z：`SevenZFile` 支持 `setPassword`，**能**读加密内容；
     *  - ZIP：`ZipFile` **没有** password 参数（只有一个 `PasswordRequiredException`），
     *    所以加密 ZIP 由 [ZipCryptoReader] 自行解密（见 [openEntryStream]）；
     *  - RAR：junrar 的 `Archive` 直接接收口令（数据加密 / 头加密都能读）。
     */
    val password: String? = null,
) : VirtualFileSystem {

    enum class ArchiveKind(val id: String, val label: String) {
        ZIP("zip", "ZIP"),
        SEVEN_Z("7z", "7z"),
        TAR("tar", "TAR"),
        TAR_GZ("targz", "tar.gz"),
        TAR_BZ2("tarbz2", "tar.bz2"),
        TAR_XZ("tarxz", "tar.xz"),
        RAR("rar", "RAR"),
        CPIO("cpio", "CPIO"),
        AR("ar", "AR"),
        // 单文件压缩流：内容是一个流，不是条目集合（索引里会合成一个条目）
        GZIP("gzip", "GZIP"),
        XZ("xz", "XZ"),
        BZIP2("bzip2", "bzip2"),
        LZMA("lzma", "LZMA"),
        UNIX_COMPRESS("z", "Z"),
        LZ4("lz4", "LZ4"),
        ;

        /** 单文件压缩流（内容整体压缩，无内部条目结构） */
        val isSingleStream: Boolean
            get() = this == GZIP || this == XZ || this == BZIP2 || this == LZMA ||
                this == UNIX_COMPRESS || this == LZ4

        companion object {
            fun ofFileName(name: String): ArchiveKind? {
                val n = name.lowercase()
                return when {
                    n.endsWith(".zip") || n.endsWith(".jar") || n.endsWith(".apk") || n.endsWith(".xpi") ||
                        n.endsWith(".epub") || n.endsWith(".whl") || n.endsWith(".nupkg") ||
                        n.endsWith(".vsix") || n.endsWith(".crx") || n.endsWith(".kmz") ||
                        n.endsWith(".xapk") || n.endsWith(".apks") || n.endsWith(".apkm") -> ZIP
                    n.endsWith(".7z") -> SEVEN_Z
                    n.endsWith(".rar") -> RAR
                    // tar 系（复合后缀必须排在单流后缀前面）
                    n.endsWith(".tar.gz") || n.endsWith(".tgz") -> TAR_GZ
                    n.endsWith(".tar.bz2") || n.endsWith(".tbz2") -> TAR_BZ2
                    n.endsWith(".tar.xz") || n.endsWith(".txz") -> TAR_XZ
                    n.endsWith(".tar") -> TAR
                    n.endsWith(".cpio") -> CPIO
                    n.endsWith(".ar") || n.endsWith(".deb") -> AR
                    // 单文件压缩流
                    n.endsWith(".gz") -> GZIP
                    n.endsWith(".bz2") -> BZIP2
                    n.endsWith(".xz") -> XZ
                    n.endsWith(".lzma") -> LZMA
                    n.endsWith(".lz4") -> LZ4
                    n.endsWith(".z") -> UNIX_COMPRESS
                    else -> null
                }
            }
        }
    }

    override val id: String = "archive:${host}:${kind.id}"
    override val scheme: String = "archive"
    override val label: String = "${host.name} · ${kind.label}"

    override val capabilities = VfsCapabilities(
        rename = false,
        serverSideCopy = false,
        rangeRead = false,
        rangeWrite = false,
        resumable = Resumability.NONE,
        permissions = false,
        space = false,
        symlinks = false,
        recursiveDelete = false,
        touch = false,
        streamingList = false,
        writable = false,
    )

    private val _state = MutableStateFlow<VfsState>(VfsState.Idle)
    override val state: StateFlow<VfsState> = _state

    private val mutex = Mutex()
    private var zipFile: ZipFile? = null
    private var sevenZ: SevenZFile? = null

    /**
     * 索引已就绪（与「索引为空」区分：0 条目的压缩包也只应构建一次，第 5 批审计 🔵7）。
     *
     * `@Volatile`：写侧在 [connect] 的锁内发布，读侧（[list] / [stat] 的 `if (indexed) return`）
     * 在锁外快速判断 —— 没有内存屏障时可能永远读到旧值，然后反复重建索引（第 8 批 🔵1）。
     */
    @Volatile
    private var indexed = false

    /**
     * 挂载代次：每次 [close] 自增。
     *
     * 用于「建索引期间被 close」的作废：`close()` 是**同步 API**（`VirtualFileSystem.close`
     * 不是 suspend），不能阻塞等锁；它只把这一代标记退役，正在跑的 [buildIndex] 建完发现
     * 代次变了就丢弃结果并关掉自己的句柄（见 [connect]）。这样既不必让 UI 线程等锁，
     * 也不会把已关闭实例的句柄重新写成「活的」。
     */
    @Volatile
    private var generation = 0

    /** 还有 reader 打开的计数（[openRead] 到对应 [ArchiveReader.close]） */
    private val activeReaders = java.util.concurrent.atomic.AtomicInteger(0)

    /** 已请求退役，但因为有 reader 还在读而把真正的句柄释放推迟到最后一位（第 8 批 🔵3） */
    @Volatile
    private var pendingClose = false

    /**
     * 「换掉但还不能关」的旧句柄（R1）。
     *
     * `close()` 之后同一实例再 `connect()`（关掉压缩包面板又立刻重进，后台复制还在读）
     * 会让 [buildIndex] 换新一代句柄；旧的那一代如果直接 close，正在读的 reader 当场断。
     * 有 reader 时先把旧句柄存到这里，等 reader 计数归零再一起释放（见 [releaseIdleLocked]）。
     * 只在持有 [mutex] 的路径上读写。
     */
    private val retiredHandles = ArrayList<RetiredHandles>()

    /** 一代被换下来的句柄（ZIP / 7z 二选一） */
    private class RetiredHandles(val zip: ZipFile?, val sevenZ: SevenZFile?)

    private var uncheckableEntries = false

    /**
     * 这个包**看起来就是安装包容器**（把 `a.apk` 改名成 `a.zip` 也算）。
     *
     * 只在 [buildIndex] 里判一次（写入口不该每次扫全包）：包内同一目录同时有
     * `AndroidManifest.xml` 与 `classes.dex`（= 一棵 APK 目录树，根目录或嵌套都会命中），
     * 或者有清单 + `META-INF 下的 .SF 签名文件`（v1 签名）—— 后者连缺 `classes.dex` 的畸形包也能认出来。
     * [ZipEditor] 据此拒绝整包重写（重写会丢签名块与对齐）。普通 zip 里只放一个 `app.apk`
     * **文件条目**不算：那只是数据，容器本身还是普通 zip。
     */
    @Volatile
    internal var looksLikeApk: Boolean = false
        private set

    /** 按条目集合判定「像不像安装包容器」（见 [looksLikeApk] 的说明）。 */
    private fun detectApkLike(entries: Map<String, Entry>): Boolean {
        val parentsWithManifest = HashSet<String>()
        val parentsWithDex = HashSet<String>()
        var hasManifest = false
        var hasSignatureFile = false
        entries.keys.forEach { path ->
            val lower = path.lowercase()
            val name = lower.substringAfterLast('/')
            val parent = lower.substringBeforeLast('/', "")
            when {
                name == "androidmanifest.xml" -> {
                    hasManifest = true
                    parentsWithManifest.add(parent)
                }
                name == "classes.dex" -> parentsWithDex.add(parent)
                lower.startsWith("meta-inf/") && name.endsWith(".sf") -> hasSignatureFile = true
            }
        }
        if (parentsWithManifest.any { it in parentsWithDex }) return true
        return hasManifest && hasSignatureFile
    }

    /** ZIP：是否存在加密条目（决定是否需要口令、探测能否走中央目录，第 5 批 🔴1） */
    private var zipHasEncryptedEntries = false

    /** ZIP：是否存在 AES 加密条目（本实现只有 ZipCrypto：可浏览不可读，别让口令探测把它挡在门外） */
    private var zipHasAesEntries = false

    /**
     * 条目索引：`/dir/file` → 元数据。
     *
     * **整表替换，不原地改**（第 7 批 🔵3）：[buildIndex] 在局部表里建完才赋给这里，
     * 读侧（[list] / [stat] / [openEntryStream]）永远看到一个完整快照，
     * 不会读到「已清空但还没重建完」的半个索引。
     */
    private var index: LinkedHashMap<String, Entry> = LinkedHashMap()

    /**
     * 所有「目录路径」集合（含合成目录），与 [index] 同一次赋值。
     * 构建索引时一次性算好：旧实现在 list() 里对每个条目做 `items.none { ... }` 线性扫描 → O(n²)，
     * 几万条目的压缩包列目录会卡住。
     */
    private var dirPaths: Set<String> = emptySet()

    private fun dirPathsOf(entries: Map<String, Entry>): Set<String> {
        val dirs = HashSet<String>()
        entries.values.forEach { entry ->
            if (entry.isDirectory) dirs.add(entry.path.trimEnd('/'))
            // 逐级补全中间目录（zip 里可能没有显式目录条目）
            var p = entry.path.trimEnd('/')
            var idx = p.lastIndexOf('/')
            while (idx > 0) {
                p = p.substring(0, idx)
                if (!dirs.add(p)) break // 已存在则上级也已存在，提前退出
                idx = p.lastIndexOf('/')
            }
        }
        return dirs
    }

    /**
     * 丢掉当前索引与相关标志（失败路径专用）。
     *
     * 为什么失败时必须显式清空：`connect()` 失败会置 [VfsState.Error] 挡住 list / stat，
     * 但 [openRead] / [ArchiveReader.size] 是**直接读 `index[path]`** 的。同名包被换成坏包时，
     * 如果留着上一版索引，读侧就会拿着旧元数据去读新文件（尺寸对不上、甚至命中同名的旧条目）。
     * 旧实现靠 buildIndex 开头的 `index.clear()` + 三个标志复位顺带做到了这件事，
     * 改成「局部构造后一次性发布」之后必须在这里补回来。
     */
    private fun clearIndex() {
        index = LinkedHashMap()
        dirPaths = emptySet()
        zipHasEncryptedEntries = false
        zipHasAesEntries = false
        uncheckableEntries = false
    }

    /**
     * 真正释放句柄。**只允许在持有 [mutex] 时调用**（close 的 tryLock 分支、
     * connect 的作废分支、最后一个 reader 收尾）。
     */
    private fun closeHandlesLocked() {
        runCatching { zipFile?.close() }
        runCatching { sevenZ?.close() }
        zipFile = null
        sevenZ = null
        indexed = false
        // 注意：**不要**在这里 drainRetiredLocked()。这条路径也会被
        // 「建索引期间被 close → 丢弃这一代」走到，而被换下来的旧句柄上可能还挂着 reader，
        // 只有确认计数归零的 [releaseIdleLocked] / 无读者的 [close] 才允许释放它们。
    }

    /** 释放所有「被换下来」的旧句柄（调用前必须确认没有 reader 在读）。 */
    private fun drainRetiredLocked() {
        if (retiredHandles.isEmpty()) return
        retiredHandles.forEach {
            runCatching { it.zip?.close() }
            runCatching { it.sevenZ?.close() }
        }
        Logx.d("ArchiveVfs", "释放 ${host.name} 的 ${retiredHandles.size} 代旧句柄")
        retiredHandles.clear()
    }

    /**
     * reader 计数归零时的收尾（持锁，且调用方已确认 `activeReaders == 0`）：
     * 放掉被换下来的旧句柄；如果之前请求过户役，再把当前句柄也放掉。
     */
    private fun releaseIdleLocked() {
        drainRetiredLocked()
        if (pendingClose) {
            closeHandlesLocked()
            pendingClose = false
            Logx.i("ArchiveVfs", "退役实例 ${host.name} 已释放（最后一位 reader 已关闭）")
        }
    }

    /**
     * 当前挂着「等 reader 收尾」的旧句柄代数。
     *
     * 只给单测用（R1 的可见证据）：`close()` + 同实例 `connect()` 换代时，只要还有 reader，
     * 就应当看到 1 代挂着；最后一位 reader 关闭后回到 0。生产代码不读它。
     * 读写都在 [mutex] 保护下，测试在 `connect()` / `reader.close()` 之后读，天然有序。
     */
    internal fun retiredHandleGenerations(): Int = retiredHandles.size

    data class Entry(
        val path: String,
        val name: String,
        val size: Long,
        val modified: Long,
        val isDirectory: Boolean,
        val source: Any,          // ZipArchiveEntry / SevenZArchiveEntry / TarArchiveEntry
        val ordinal: Int = -1,    // 顺序格式中的原始条目序号，包含被安全过滤掉的条目
    )

    override suspend fun connect() {
        if (indexed) return
        _state.value = VfsState.Connecting
        try {
            // 持锁 + 双重检查（第 7 批 🔵3）：旧实现在锁外建索引，close() 之后并发 list()
            // 会和「清空字段 → 重新扫」撞在一起（读到半个索引 / 用已关闭的句柄）。
            // 锁只覆盖建索引本身，list()/stat() 的读仍走各自的既有路径。
            val ready = mutex.withLock {
                if (indexed) {
                    true
                } else {
                    // 记下开工时的代次：close() 只自增代次、不阻塞等锁（第 8 批 🔵1）
                    val gen = generation
                    withContext(env.dispatchers.io) { buildIndex() }
                    if (generation == gen) {
                        indexed = true
                        pendingClose = false
                        true
                    } else {
                        // 建索引期间被 close()：这一代已退役 → 丢弃结果与自己的句柄，
                        // 交给下一次 connect 重新来（绝不把已关闭实例又写成「活的」）
                        closeHandlesLocked()
                        clearIndex()
                        false
                    }
                }
            }
            _state.value = if (ready) VfsState.Ready else VfsState.Idle
        } catch (e: kotlinx.coroutines.CancellationException) {
            close()
            clearIndex()
            _state.value = VfsState.Idle
            throw e
        } catch (e: VfsException) {
            close()
            clearIndex()
            // 口令类错误原样上抛：应用侧据此弹「输入压缩包口令」（第 5 批 🔴1）
            _state.value = VfsState.Error(e.message ?: "无法打开压缩包")
            throw e
        } catch (e: Exception) {
            close()
            clearIndex()
            _state.value = VfsState.Error(e.message ?: "无法打开压缩包")
            throw VfsException.ProtocolError("无法打开压缩包：${e.message}", e)
        }
    }

    private suspend fun buildIndex() {
        // 重开前要换掉旧句柄（空包重建 / close 后重连场景，第 5 批审计 🔵7）：
        // 旧实现直接覆盖 zipFile/sevenZ 字段，旧句柄只能等 finalizer 兜底。
        // ⚠️ 但不能无条件 close（R1）：`close()` 之后同一实例再 connect()（面板关了又立刻重进、
        // 后台复制还在读）时，旧句柄上还挂着 reader —— 直接关会让它当场 ClosedChannel。
        // 有 reader 时就把旧句柄交给「计数归零再释放」的路径（retiredHandles → releaseIdleLocked）。
        val oldZip = zipFile
        val oldSevenZ = sevenZ
        zipFile = null
        sevenZ = null
        if (oldZip != null || oldSevenZ != null) {
            if (activeReaders.get() > 0) {
                retiredHandles += RetiredHandles(oldZip, oldSevenZ)
                Logx.d(
                    "ArchiveVfs",
                    "${host.name} 换代：旧句柄推迟释放（还有 ${activeReaders.get()} 个 reader 在读）",
                )
            } else {
                runCatching { oldZip?.close() }
                runCatching { oldSevenZ?.close() }
            }
        }
        // 索引在**局部**容器里建完、最后一次性赋给字段（第 7 批 🔵3）：
        // 边扫边往共享的 index 里塞时，并发的 list() 会看到「清空了一半」的索引。
        val newIndex = LinkedHashMap<String, Entry>()
        var hasEncrypted = false
        var hasAes = false
        var uncheckable = false
        when (kind) {
            ArchiveKind.ZIP -> {
                // 列目录只需中央目录，加密包也能列出（但内容读不出来 → 由 openEntryStream 解密）
                val zf = ZipFile.builder().setFile(localFile).get()
                zipFile = zf
                zf.entries.asSequence().forEach { e ->
                    // 大包（几万条目）建索引是秒级到分钟级：每个条目给协程一次取消机会
                    currentCoroutineContext().ensureActive()
                    if (e.generalPurposeBit.usesEncryption()) hasEncrypted = true
                    if (e.isAesEncrypted()) hasAes = true
                    val path = normalize(e.name, e.isDirectory)
                    if (path == null || newIndex.containsKey(path)) uncheckable = true
                    if (path != null) {
                        newIndex[path] = Entry(
                            path = path,
                            name = path.trimEnd('/').substringAfterLast('/'),
                            size = if (e.isDirectory) -1L else e.size,
                            modified = e.time,
                            isDirectory = e.isDirectory,
                            source = e,
                        )
                    }
                }
            }
            ArchiveKind.SEVEN_Z -> {
                // 7z 的口令在构造时给出：加密包的头也可能是加密的（MT 的「同时加密文件名」），
                // 不给口令连条目名都读不出来。
                val sz = sevenZFile()
                sevenZ = sz
                var ordinal = 0
                var e = sz.nextEntry
                while (e != null) {
                    currentCoroutineContext().ensureActive()
                    val path = normalize(e.name, e.isDirectory)
                    if (path == null || newIndex.containsKey(path)) uncheckable = true
                    if (path != null) {
                        newIndex[path] = Entry(
                            path = path,
                            name = path.trimEnd('/').substringAfterLast('/'),
                            size = if (e.isDirectory) -1L else e.size,
                            modified = e.lastModifiedDate?.time ?: -1L,
                            isDirectory = e.isDirectory,
                            source = e,
                            ordinal = ordinal,
                        )
                    }
                    ordinal++
                    e = sz.nextEntry
                }
            }
            ArchiveKind.TAR, ArchiveKind.TAR_GZ, ArchiveKind.TAR_BZ2, ArchiveKind.TAR_XZ -> {
                openTar().use { tar ->
                    var ordinal = 0
                    var e = tar.nextEntry
                    while (e != null) {
                        currentCoroutineContext().ensureActive()
                        val path = normalize(e.name, e.isDirectory)
                        if (path == null || newIndex.containsKey(path)) uncheckable = true
                        if (path != null) {
                            newIndex[path] = Entry(
                                path = path,
                                name = path.trimEnd('/').substringAfterLast('/'),
                                size = if (e.isDirectory) -1L else e.size,
                                modified = e.lastModifiedDate?.time ?: -1L,
                                isDirectory = e.isDirectory,
                                source = e,
                                ordinal = ordinal,
                            )
                        }
                        ordinal++
                        e = tar.nextEntry
                    }
                }
            }
            ArchiveKind.CPIO -> {
                BufferedInputStream(localFile.inputStream(), 64 * 1024).use { raw ->
                    CpioArchiveInputStream(raw).use { cpio ->
                        var ordinal = 0
                        var e = cpio.nextEntry
                        while (e != null) {
                            currentCoroutineContext().ensureActive()
                            val path = normalize(e.name, e.isDirectory)
                            if (path == null || newIndex.containsKey(path)) uncheckable = true
                            if (path != null) {
                                newIndex[path] = Entry(
                                    path = path,
                                    name = path.trimEnd('/').substringAfterLast('/'),
                                    size = if (e.isDirectory) -1L else e.size,
                                    modified = e.lastModifiedDate?.time ?: -1L,
                                    isDirectory = e.isDirectory,
                                    source = e,
                                    ordinal = ordinal,
                                )
                            }
                            ordinal++
                            e = cpio.nextEntry
                        }
                    }
                }
            }
            ArchiveKind.AR -> {
                BufferedInputStream(localFile.inputStream(), 64 * 1024).use { raw ->
                    ArArchiveInputStream(raw).use { ar ->
                        var ordinal = 0
                        var e = ar.nextEntry
                        while (e != null) {
                            currentCoroutineContext().ensureActive()
                            val path = normalize(e.name, e.isDirectory)
                            if (path == null || newIndex.containsKey(path)) uncheckable = true
                            if (path != null) {
                                newIndex[path] = Entry(
                                    path = path,
                                    name = path.trimEnd('/').substringAfterLast('/'),
                                    size = if (e.isDirectory) -1L else e.size,
                                    modified = e.lastModifiedDate?.time ?: -1L,
                                    isDirectory = e.isDirectory,
                                    source = e,
                                    ordinal = ordinal,
                                )
                            }
                            ordinal++
                            e = ar.nextEntry
                        }
                    }
                }
            }
            ArchiveKind.RAR -> {
                // 列条目不一定要口令（RAR 通常只加密数据、不加密文件名）；头加密见下方特判。
                rarArchive().use { ra ->
                    var ordinal = 0
                    var e = ra.nextFileHeader()
                    while (e != null) {
                        currentCoroutineContext().ensureActive()
                        val path = normalize(e.fileName, e.isDirectory)
                        if (path == null || newIndex.containsKey(path)) uncheckable = true
                        if (path != null) {
                            newIndex[path] = Entry(
                                path = path,
                                name = path.trimEnd('/').substringAfterLast('/'),
                                size = if (e.isDirectory) -1L else e.fullUnpackSize,
                                modified = e.mTime?.time ?: -1L,
                                isDirectory = e.isDirectory,
                                source = e,
                                ordinal = ordinal,
                            )
                        }
                        ordinal++
                        e = ra.nextFileHeader()
                    }
                    // 头加密的 RAR4：junrar 会「打开成功但一个条目都读不出来」（不抛异常）。
                    // 用 isPasswordProtected 识别这种状态，走与 7z 相同的「输入口令」路径（第 5 批 🔴1 的接线复用）。
                    // 注意：确认不了保护状态（老版本 / 异常）时**不**当加密处理，避免把正常的空包误判成加密。
                    if (newIndex.isEmpty() && runCatching { ra.isPasswordProtected }.getOrDefault(false)) {
                        throw VfsException.Auth(
                            if (password.isNullOrEmpty()) "该压缩包已加密，请输入口令"
                            else "压缩包口令不正确或文件已损坏"
                        )
                    }
                }
            }
            else -> {
                // 单文件压缩流：内容整体就是一个文件，无条目结构 —— 合成一个条目，
                // 名字 = 去掉压缩后缀的原名（file.txt.gz → file.txt），解出即可直接复制走。
                check(kind.isSingleStream) { "未处理的压缩类型：$kind" }
                val name = normalize(singleStreamName(host.name), isDir = false) ?: "data"
                newIndex[name] = Entry(
                    path = name,
                    name = name,
                    size = -1L, // 解压后大小未知（gz 的 ISIZE 只对单成员 < 4 GiB 可靠，宁缺勿错）
                    modified = localFile.lastModified(),
                    isDirectory = false,
                    source = name,
                )
            }
        }
        // 一次性发布：索引 + 目录集合 + 加密标志（读侧只看这三个）
        index = newIndex
        dirPaths = dirPathsOf(newIndex)
        zipHasEncryptedEntries = hasEncrypted
        zipHasAesEntries = hasAes
        uncheckableEntries = uncheckable
        looksLikeApk = detectApkLike(newIndex)
        Logx.i("ArchiveVfs", "index ${host.name}: ${newIndex.size} entries (${Fmt.size(localFile.length())})")
    }

    /** 单文件压缩流的解出名字：file.txt.gz → file.txt（没有可剥后缀则原样返回） */
    private fun singleStreamName(rawName: String): String {
        val suffix = when (kind) {
            ArchiveKind.GZIP -> ".gz"
            ArchiveKind.XZ -> ".xz"
            ArchiveKind.BZIP2 -> ".bz2"
            ArchiveKind.LZMA -> ".lzma"
            ArchiveKind.UNIX_COMPRESS -> ".z"
            ArchiveKind.LZ4 -> ".lz4"
            else -> ""
        }
        if (suffix.isEmpty()) return rawName
        val lower = rawName.lowercase()
        return if (lower.endsWith(suffix) && rawName.length > suffix.length) {
            rawName.dropLast(suffix.length)
        } else {
            rawName
        }
    }

    private fun normalize(raw: String, isDir: Boolean): String? {
        // 压缩包条目名是不可信输入。拒绝绝对路径与 `..` 段，避免解压时
        // 通过 `destDir.child(entry.name)` 穿出用户选择的目标目录。
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith('/')) return null
        val safePath = normalized.trimStart('/')
        if (safePath.isEmpty()) return null
        val parts = safePath.split('/')
        if (parts.any { it == ".." }) return null
        val cleaned = parts.filter { it.isNotEmpty() && it != "." }.joinToString("/")
        if (cleaned.isEmpty()) return null
        // 目录统一以 '/' 结尾
        return if (isDir && !cleaned.endsWith("/")) "$cleaned/" else cleaned
    }

    /** 按是否需要口令打开 7z（口令为空时走无参构造，行为与旧实现一致）。 */
    private fun sevenZFile(): SevenZFile {
        val builder = SevenZFile.builder().setFile(localFile)
        if (!password.isNullOrEmpty()) builder.setPassword(password)
        return try {
            builder.get()
        } catch (e: PasswordRequiredException) {
            // 头加密的 7z（少见）：没口令连条目名都读不出来 → 走「需要口令」路径（第 5 批 🔴1）
            throw VfsException.Auth("该压缩包已加密，请输入口令")
        } catch (e: java.io.FileNotFoundException) {
            throw e
        } catch (e: IOException) {
            // 已给口令仍打不开（头解密失败）→ 口令错误或文件损坏：也走口令重试流程
            if (!password.isNullOrEmpty()) throw VfsException.Auth("压缩包口令不正确或文件已损坏")
            throw e
        }
    }

    private fun openTar(): TarArchiveInputStream {
        val raw = BufferedInputStream(localFile.inputStream(), 64 * 1024)
        return closeOnFailure(raw) { when (kind) {
            ArchiveKind.TAR_GZ -> TarArchiveInputStream(GzipCompressorInputStream(raw))
            ArchiveKind.TAR_BZ2 -> TarArchiveInputStream(BZip2CompressorInputStream(raw))
            ArchiveKind.TAR_XZ -> TarArchiveInputStream(XZCompressorInputStream(raw))
            else -> TarArchiveInputStream(raw)
        } }
    }

    /**
     * 打开 RAR 容器（口令为空时走无参构造）。junrar 的典型异常在这里落成可执行文案：
     *  - [WrongPasswordException]：头加密（RAR5）没口令 / 口令错；
     *  - [NotRarArchiveException]：不是 RAR（扩展名骗人 / 文件损坏）；
     *  - [UnsupportedRarVersionException] / [UnsupportedRarEncryptedException]：暂不支持的特性。
     */
    private fun rarArchive(): Archive {
        return try {
            if (password.isNullOrEmpty()) Archive(localFile) else Archive(localFile, password)
        } catch (e: WrongPasswordException) {
            throw VfsException.Auth(
                if (password.isNullOrEmpty()) "该压缩包已加密，请输入口令"
                else "压缩包口令不正确或文件已损坏"
            )
        } catch (e: NotRarArchiveException) {
            throw VfsException.ProtocolError("不是有效的 RAR 文件（或文件已损坏）", e)
        } catch (e: UnsupportedRarVersionException) {
            throw VfsException.Unsupported("该 RAR 版本暂不支持：${e.message}")
        } catch (e: UnsupportedRarEncryptedException) {
            throw VfsException.Unsupported("该 RAR 的加密方式暂不支持：${e.message}")
        } catch (e: java.io.FileNotFoundException) {
            throw e
        } catch (e: RarException) {
            throw VfsException.ProtocolError("无法打开 RAR：${e.message}", e)
        } catch (e: IOException) {
            throw VfsException.ProtocolError("无法打开 RAR：${e.message}", e)
        }
    }

    /** junrar 解压过程中的异常 → 可读的 [VfsException]（[RarEntryStream] 在读取端上抛）。 */
    private fun mapRarError(t: Throwable): VfsException = when (t) {
        is WrongPasswordException -> VfsException.Auth(
            if (password.isNullOrEmpty()) "该压缩包已加密，请输入口令"
            else "压缩包口令不正确或数据已损坏"
        )
        // RAR4 数据加密：没口令时 junrar 在解密码器初始化处抛这个（不是 WrongPassword）
        is InitDeciphererFailedException -> VfsException.Auth(
            if (password.isNullOrEmpty()) "该压缩包已加密，请输入口令"
            else "压缩包口令不正确或数据已损坏"
        )
        is CrcErrorException -> VfsException.ProtocolError("RAR 数据校验失败（口令错误或数据已损坏）", t)
        is UnsupportedRarMethodException -> VfsException.Unsupported("该 RAR 使用了暂不支持的方法：${t.message}")
        is UnsupportedDictionarySizeException -> VfsException.Unsupported("RAR 字典超出防护上限：${t.message}")
        is MissingNextVolumeException -> VfsException.Unsupported("这是分卷压缩包，缺少下一个分卷")
        is MissingPreviousVolumeException -> VfsException.Unsupported("这是分卷压缩包，缺少前一个分卷")
        is RarException -> VfsException.ProtocolError("RAR 解压失败：${t.message}", t)
        else -> VfsException.ProtocolError("RAR 解压失败：${t.message}", t)
    }

    /**
     * junrar 的提取是「推式」的（[Archive.extractFile] 要一个 OutputStream 一路写），
     * 而 [openEntryStream] 是「拉式」的（一路 read）—— 用管道 + 工作线程桥接。
     *
     * ⚠️ 不能用 junrar 自带的 `Archive.getInputStream()`：它内部把异常整个吞掉
     * （`catch (RarException ignored)`），口令错 / 数据坏会**静默截断成看似正常的 EOF**。
     * 这里把工作线程的异常记下来，在读取端原样上抛（EOF 前也会再查一次）。
     */
    private class RarEntryStream(
        private val archive: Archive,
        private val header: FileHeader,
        private val mapError: (Throwable) -> VfsException,
    ) : InputStream() {

        private val pipedIn = PipedInputStream(256 * 1024)
        private val pipedOut = PipedOutputStream(pipedIn)

        @Volatile
        private var failure: Throwable? = null

        private val worker = Thread({
            try {
                archive.extractFile(header, pipedOut)
            } catch (t: Throwable) {
                failure = t
            } finally {
                runCatching { pipedOut.close() }
                runCatching { archive.close() }
            }
        }, "rar-entry").apply { isDaemon = true; start() }

        private fun failIfAny() {
            failure?.let { throw mapError(it) }
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            failIfAny()
            val n = try {
                pipedIn.read(b, off, len)
            } catch (e: IOException) {
                failIfAny()
                throw e
            }
            if (n < 0) failIfAny() // EOF：可能是正常读完，也可能是工作线程已失败（异常别吞）
            return n
        }

        override fun available(): Int = runCatching { pipedIn.available() }.getOrDefault(0)

        override fun close() {
            // 关闭读取端 → 工作线程的下一次写入抛 "Pipe closed" → 它退出并在 finally 里释放 Archive。
            // （消费端提前取消时，最多多留一个阻塞在写上的守护线程到这次写入返回，不会泄漏文件句柄。）
            runCatching { pipedIn.close() }
        }
    }

    // ------------------------------------------------------------------ 口令探测（第 5 批 🔴1）

    /** 口令探测结果：应用侧据此决定弹不弹「输入压缩包口令」。 */
    enum class PasswordCheck { OK, NEEDED, WRONG }

    /**
     * 探测当前口令状态（挂载后由应用侧调用）：
     *  - ZIP：加密标志来自中央目录；口令已给出时试读一个加密条目 —— ZipCrypto 的校验字节
     *    在流打开时即验证，所以这一步就能判出口令对错；
     *  - ZIP + AES：一律 OK —— 本仓解不了 AES，但条目名是明文，不该因此挡掉挂载；
     *    真正读取时由 [openEntryStream] 抛「不支持」（可浏览不可读）；
     *  - 7z：试读第一个文件条目。未给口令 = [PasswordRequiredException]（内容加密，
     *    commons-compress 不加密文件头，条目名可见）；已给口令仍失败 = 口令错误或数据损坏；
     *  - 其它格式：永远 OK（没有口令概念）。
     */
    suspend fun checkPassword(): PasswordCheck = withContext(env.dispatchers.io) {
        when (kind) {
            ArchiveKind.ZIP -> when {
                // AES 包：口令对不对都读不出来（格式不支持），但也**不该挡住挂载** ——
                // ZIP 中央目录是明文，条目名本来可见（旧行为：取消口令后仍可浏览）。
                // 这里按 OK 放行，真正 openEntryStream 时才抛「不支持」（见该函数）。
                zipHasAesEntries -> PasswordCheck.OK
                !zipHasEncryptedEntries -> PasswordCheck.OK
                password.isNullOrEmpty() -> PasswordCheck.NEEDED
                else -> when (val err = runCatching { readFirstEncryptedZipEntry() }.exceptionOrNull()) {
                    null -> PasswordCheck.OK
                    is VfsException.Auth -> PasswordCheck.WRONG
                    // 「不支持」与「读写失败」都不是口令问题：如实上抛，UI 才能给出可执行文案
                    // （旧实现把一切失败都当 WRONG → 无限重试「口令不正确」，第 6 批 🟡2）。
                    is VfsException.Unsupported -> throw err
                    is VfsException.Io -> throw err
                    is kotlinx.coroutines.CancellationException -> throw err // 取消 ≠ 口令问题（R4 同类）
                    // 数据级失败（ZipCrypto 校验字节 1/256 会放过错口令 → 之后 inflate 才炸、
                    // 或条目数据损坏）：维持「口令不正确 / 数据已损坏」口径，交给用户重试。
                    else -> PasswordCheck.WRONG
                }
            }
            ArchiveKind.SEVEN_Z -> {
                val first = index.values.firstOrNull {
                    !it.isDirectory && it.size > 0 &&
                        it.source is org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
                } ?: return@withContext PasswordCheck.OK
                val err = runCatching { openEntryStream(first.path).use { it.read() } }.exceptionOrNull()
                when {
                    err == null -> PasswordCheck.OK
                    err is kotlinx.coroutines.CancellationException -> throw err // 取消 ≠ 口令问题
                    err is VfsException.Auth -> PasswordCheck.NEEDED
                    password.isNullOrEmpty() -> PasswordCheck.NEEDED
                    else -> PasswordCheck.WRONG
                }
            }
            ArchiveKind.RAR -> {
                // 头加密在挂载时已拦截（见 buildIndex）；这里判「数据加密」。
                // RAR4 的错口令没有早期信号（解密码器初始化永远成功，乱码只在条目读完做 CRC 时才暴露），
                // RAR5 有 pswCheck 早期信号。所以：
                //  - 没口令：读 1 字节即可（缺口令在解密器/KDF 初始化处就抛）；
                //  - 有口令：把**最小的**加密条目整个读完来验签（上限定 64MB，超了就不验，
                //    留给实际读取时报错，避免挂载时为了一个巨型条目去解几个 GB）。
                val encrypted = index.values
                    .filter { !it.isDirectory && it.size > 0 && (it.source as? FileHeader)?.isEncrypted == true }
                    .minByOrNull { it.size }
                    ?: return@withContext PasswordCheck.OK
                if (password.isNullOrEmpty()) {
                    val err = runCatching { openEntryStream(encrypted.path).use { it.read() } }.exceptionOrNull()
                    return@withContext when {
                        err == null -> PasswordCheck.OK
                        err is VfsException.Auth -> PasswordCheck.NEEDED
                        else -> PasswordCheck.NEEDED
                    }
                }
                if (encrypted.size > RAR_VERIFY_MAX_BYTES) {
                    Logx.i("ArchiveVfs", "RAR 口令跳过验签：最小加密条目 ${encrypted.name} 为 ${Fmt.size(encrypted.size)}")
                    return@withContext PasswordCheck.OK
                }
                val err = runCatching { openEntryStream(encrypted.path).use { drainStream(it) } }.exceptionOrNull()
                // runCatching 会连 CancellationException 一起吞（copyStreamTo 每块都 ensureActive），
                // 旧写法把「用户取消」报成「口令错误」（R4）；读取失败（Io）也不是口令问题。
                return@withContext passwordCheckFailure(err)
            }
            else -> PasswordCheck.OK
        }
    }

    /** 试读第一个加密 ZIP 条目（读 1 字节即触发流打开时的校验字节比对）。 */
    private suspend fun readFirstEncryptedZipEntry() {
        val entry = index.values.firstOrNull {
            !it.isDirectory && (it.source as? org.apache.commons.compress.archivers.zip.ZipArchiveEntry)
                ?.generalPurposeBit?.usesEncryption() == true
        } ?: return
        openEntryStream(entry.path).use { it.read() }
    }

    // ------------------------------------------------------------------ 列表

    private fun innerPath(uri: VfsUri): String = parseInner(uri.path)

    override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> {
        connect()
        val base = innerPath(uri)
        val prefix = if (base.isEmpty()) "" else "$base/"
        val items = ArrayList<FileMetadata>()
        mutex.withLock {
            // 当前层的合成目录集合（用 dirPaths 一次性判定，避免逐条线性查重 = O(n²)）
            val childDirs = LinkedHashSet<String>()
            val filter = options.filter
            // 目录同样要过「隐藏 / 过滤」两道语义（与 LocalVfs 对齐，第 5 批审计 🟡3）：
            // 旧实现只过滤「叶子是文件」的条目，隐藏目录与搜索不匹配的目录会被合成出来。
            fun visibleDir(name: String): Boolean =
                (options.showHidden || !name.startsWith(".")) &&
                    (filter.isNullOrBlank() || name.contains(filter, ignoreCase = true))
            index.values.forEach { entry ->
                if (!entry.path.startsWith(prefix) || entry.path == base) return@forEach
                val rest = entry.path.removePrefix(prefix).trimEnd('/')
                if (rest.isEmpty()) return@forEach
                val slash = rest.indexOf('/')
                if (slash >= 0) {
                    // 深层条目：只贡献一个合成目录名
                    val dirName = rest.substring(0, slash)
                    if (visibleDir(dirName)) childDirs.add(dirName)
                    return@forEach
                }
                if (entry.isDirectory && visibleDir(entry.name)) childDirs.add(entry.name)
                if (!options.showHidden && entry.name.startsWith(".")) return@forEach
                if (!filter.isNullOrBlank() && !entry.name.contains(filter, ignoreCase = true)) return@forEach
                items.add(
                    FileMetadata(
                        uri = uri.child(entry.name),
                        name = entry.name,
                        isDirectory = entry.isDirectory,
                        size = entry.size,
                        lastModified = entry.modified,
                        mimeType = if (entry.isDirectory) null else MimeTypes.of(entry.name.substringAfterLast('.', "")),
                    )
                )
            }
            // 合成目录（没有显式目录条目时补齐）：先收集已出现过的名字，避免每个目录都对 items 线性扫一遍
            // （旧注释声称这里已消除 O(n²)，实际只改了 stat 的 dirPaths；本处才是真正的平方级热点）
            val shown = HashSet<String>(items.size * 2)
            val merged = ArrayList<FileMetadata>(items.size + childDirs.size)
            items.forEach { item -> if (shown.add(item.name)) merged.add(item) }
            childDirs.forEach { dirName -> if (shown.add(dirName)) merged.add(FileMetadata.dir(uri.child(dirName), dirName)) }
            items.clear()
            items.addAll(merged)
        }
        return sortFileItems(items, options.sort)
    }

    override suspend fun stat(uri: VfsUri): FileMetadata {
        connect()
        val path = innerPath(uri)
        if (path.isEmpty()) return FileMetadata.dir(uri, host.name)
        val entry = index[path] ?: index["$path/"]
        if (entry != null) {
            return FileMetadata(
                uri = uri,
                name = entry.name,
                isDirectory = entry.isDirectory,
                size = entry.size,
                lastModified = entry.modified,
                mimeType = if (entry.isDirectory) null else MimeTypes.of(entry.name.substringAfterLast('.', "")),
            )
        }
        // 合成目录（压缩包里没有显式的目录条目）：用一次性构建的 dirPaths 判定，O(1)
        if (dirPaths.contains(path.trimEnd('/'))) return FileMetadata.dir(uri, uri.name)
        throw VfsException.NotFound(uri)
    }

    /** Flat index traversal has no UI directory-depth cutoff. Hidden entries make a full check impossible. */
    suspend fun integrityEntries(): List<FileMetadata> {
        connect()
        if (uncheckableEntries) throw VfsException.Unsupported("压缩包包含重复或不安全路径，无法完成全部内容检查")
        return index.values.map { entry ->
            FileMetadata(uriFor(host, kind, entry.path), entry.name, entry.isDirectory, size = entry.size,
                lastModified = entry.modified)
        }
    }

    // ------------------------------------------------------------------ 只读

    override suspend fun mkdir(uri: VfsUri, parents: Boolean) = throw readOnly()
    override suspend fun touch(uri: VfsUri) = throw readOnly()
    override suspend fun delete(uris: List<VfsUri>, onProgress: com.u707t.panelfm.core.vfs.ProgressCallback?) = throw readOnly()
    override suspend fun rename(from: VfsUri, to: VfsUri): Boolean = throw readOnly()
    override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter = throw readOnly()
    override suspend fun space(uri: VfsUri): SpaceInfo? = null

    private fun readOnly() = VfsException.Unsupported("压缩包是只读的；用 ⇄ 复制到对面窗格即为解压")

    override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader {
        // reader 引用计数（第 8 批 🔵3）：只要还有 reader 打开着，close() 就不真正释放句柄，
        // 免得「退役实例宽限期到了 / 超限被立刻回收」把后台正在解压的流切断。
        activeReaders.incrementAndGet()
        return ArchiveReader(innerPath(uri), offset)
    }

    private inner class ArchiveReader(private val path: String, private val start: Long) : VfsReader {

        /** 幂等关闭：重复 close() 不能让引用计数变负 / 提前放句柄 */
        private val released = java.util.concurrent.atomic.AtomicBoolean(false)

        private var stream: InputStream? = null
        private var pos = start

        /**
         * ZIP 条目的 CRC 校验器（普通与加密条目都必须校验）。
         *
         * ZipCrypto 的「口令是否正确」只靠加密头里**一个字节**判定，256 次里有 1 次会放过错误口令，
         * 之后读出的是乱码；数据损坏也一样无声。CRC 是唯一能真正判定内容对错的手段，
         * 所以在读完（EOF）时比对中央目录里的 CRC。
         */
        private var crc: java.util.zip.CRC32? = null
        private var crcExpected: Long = -1L

        override val size: Long? get() = index[path]?.size?.takeIf { it >= 0 }

        override val supportsSeek: Boolean get() = kind == ArchiveKind.ZIP
        override val position: Long get() = pos

        override suspend fun seek(position: Long) {
            if (position == pos) return
            if (kind != ArchiveKind.ZIP) throw VfsException.Unsupported("该压缩格式不支持随机读取")
            pos = position
            runCatching { stream?.close() }
            stream = null
        }

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            ensureOpen()
            val n = stream!!.read(buffer, offset, length)
            if (n > 0) {
                pos += n
                crc?.update(buffer, offset, n)
            } else if (n < 0) {
                verifyCrcOnce()
            }
            return n
        }

        /**
         * 读尽后校验一次（重复调用只校验一次，EOF 会被反复探测）。
         *
         * **尺寸校验与 CRC 分家**：位置与声明大小对不上同样说明内容不完整，即使本次读取没能
         * 建校验器（非零起点，见 [verifiesCrcFrom]）也必须判失败 —— 旧实现把两种校验写在
         * 同一个 `crc ?: return` 后面，续传式读取连尺寸都不查（第 6 批 🔵6 复核）。
         */
        private fun verifyCrcOnce() {
            val c = crc
            val expectedSize = size
            if (c == null && expectedSize == null) return
            crc = null
            val sizeMismatch = expectedSize != null && pos != expectedSize
            val crcMismatch = c != null && crcExpected >= 0 && c.value != crcExpected
            if (sizeMismatch || crcMismatch) {
                throw VfsException.ProtocolError(
                    "条目内容校验失败：${path.substringAfterLast('/')}（口令错误或数据已损坏）",
                )
            }
        }

        override suspend fun readFullyAt(position: Long, length: Int): ByteArray = withContext(env.dispatchers.io) {
            if (kind != ArchiveKind.ZIP) throw VfsException.Unsupported("该压缩格式不支持随机读取")
            val entry = index[path] ?: throw VfsException.NotFound(VfsUri.of("archive", kind.id, "/$path"))
            val zf = zipFile ?: throw VfsException.ProtocolError("压缩包未打开")
            // 统一走 openEntryStream：加密条目在那里被解密（readFullyAt 不能直接用
            // ZipFile.getInputStream，否则加密包在随机读路径上会再次抛 UnsupportedZipFeatureException）
            openEntryStream(path, 0L).use { input ->
                // 必须真的定位到 position（R3）：旧的 `if (s <= 0) break` 在
                // `InflaterInputStream.skip` 返回 0 时会从**偏移 0** 继续读，再 copyOf(read)
                // 返回——位置错了却看起来像正常短读（预览/缩略图会拿到别的帧）。
                skipToOffset(input, position)
                val out = ByteArray(length)
                val read = readFullyOrEof(input, out, length)
                if (read == length) out else out.copyOf(read)
            }
        }

        private suspend fun ensureOpen() {
            // 顺序读：只要流还开着就继续读（之前用 `pos == start` 判断，
            // 导致每读一块都重开流并 skip 到当前位置 → 大文件 O(n²) 灾难）
            if (stream != null) return
            crc = null
            stream = withContext(env.dispatchers.io) { openEntryStream(path, pos) }
            val ze = index[path]?.source as? org.apache.commons.compress.archivers.zip.ZipArchiveEntry
            if (ze == null || ze.isDirectory) return
            if (verifiesCrcFrom(pos)) {
                // 只有「从头顺序读到尾」才可能校验整条内容
                crc = java.util.zip.CRC32()
                crcExpected = ze.crc
            } else {
                // 非零起点：前缀字节拿不到，CRC 覆盖不了整条内容；EOF 处仍要做尺寸校验
                Logx.d(
                    "ArchiveVfs",
                    "非零起点读取 ${path.substringAfterLast('/')}（起点 $pos）：本次读取只做尺寸校验",
                )
            }
        }

        override fun close() {
            runCatching { stream?.close() }
            stream = null
            if (released.compareAndSet(false, true)) {
                if (activeReaders.decrementAndGet() == 0) finishPendingClose()
            }
        }
    }

    /**
     * 从 [start] 起读取能否覆盖到**整条内容**的 CRC（第 6 批 🔵6）。
     *
     * 只有「从 0 顺序读到尾」成立：续传式读取（`start > 0`）拿不到前缀字节，代价最低的做法是
     * 不假装校验过，而不是为了校验去重读一遍前缀（随机读会退化成 O(n²)，见 `ensureOpen` 的注释）。
     * 上层想拒绝续传时问这里；EOF 处的**尺寸**校验与 CRC 无关，任何起点都会执行。
     */
    fun verifiesCrcFrom(start: Long): Boolean = start == 0L

    /** 打开某个条目的输入流；[skip] 用于非 zip 顺序格式的续读。AES 条目由 [isAesEncrypted] 拦下。 */
    fun openEntryStream(path: String, skip: Long = 0L): InputStream {
        val entry = index[path] ?: throw VfsException.NotFound(VfsUri.of("archive", kind.id, "/$path"))
        val raw: InputStream = when (kind) {
            ArchiveKind.ZIP -> {
                val zf = zipFile ?: throw VfsException.ProtocolError("压缩包未打开")
                val ze = entry.source as org.apache.commons.compress.archivers.zip.ZipArchiveEntry
                // AES 包（WinZip AES）是**另一套容器格式**，不是 ZipCrypto：按传统加密去校验字节
                // 只会得到「不匹配」→ 误诊成「口令不正确」（第 6 批 🟡2）。必须在开流前区分并给出口。
                if (ze.isAesEncrypted()) throw VfsException.Unsupported(AES_UNSUPPORTED)
                if (ze.generalPurposeBit.usesEncryption()) {
                    // 加密条目：commons-compress 读不了（1.27.1 无加密读实现），走自研解密。
                    // getRawInputStream 给出的正是「12 字节加密头 + 密文」，与写侧格式对齐。
                    val entryPassword = password ?: throw VfsException.Auth("该压缩包已加密，请输入口令")
                    val rawStream = zf.getRawInputStream(ze)
                    val check = if (ze.generalPurposeBit.usesDataDescriptor()) {
                        // bit3 置位时校验字节是 **DOS 时间的高字节**（APPNOTE 允许的写法，写侧即如此）。
                        // 注意 `ze.time` 是 epoch 毫秒、不是 DOS 时间，必须经 ZipUtil 转换 ——
                        // 直接右移 8 位会得到完全不同的字节，导致「正确口令被判成错误口令」。
                        org.apache.commons.compress.archivers.zip.ZipUtil.toDosTime(ze.time)[1]
                    } else {
                        ZipCrypto.checkByteFor(ze.crc)
                    }
                    ZipCryptoReader.decrypt(
                        raw = rawStream,
                        password = entryPassword,
                        checkByte = check,
                        method = ze.method,
                    )
                } else {
                    zf.getInputStream(ze)
                }
            }
            ArchiveKind.SEVEN_Z -> {
                // 以原始序号定位最后一个索引条目；同名同尺寸也可能是不同内容。
                val sz = sevenZFile()
                closeOnFailure(sz) {
                    val target = entry.source as org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
                    var ordinal = 0
                    var e = sz.nextEntry
                    var found: org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry? = null
                    while (e != null) {
                        if (ordinal++ == entry.ordinal && e.name == target.name && e.size == target.size) {
                            found = e
                            break
                        }
                        e = sz.nextEntry
                }
                if (found == null) {
                    throw VfsException.NotFound(VfsUri.of("archive", kind.id, "/$path"))
                }
                SevenZInputStream(sz, password)
                }
            }
            ArchiveKind.TAR, ArchiveKind.TAR_GZ, ArchiveKind.TAR_BZ2, ArchiveKind.TAR_XZ -> {
                val tar = openTar()
                closeOnFailure(tar) {
                    val target = entry.source as org.apache.commons.compress.archivers.tar.TarArchiveEntry
                    var ordinal = 0
                    var e = tar.nextEntry
                    var found: org.apache.commons.compress.archivers.tar.TarArchiveEntry? = null
                    while (e != null) {
                        if (ordinal++ == entry.ordinal && e.name == target.name && e.size == target.size) {
                            found = e
                            break
                        }
                        e = tar.nextEntry
                }
                // 找不到时旧实现直接返回已到 EOF 的流：上层读到 0 字节，像「文件本来就是空的」
                if (found == null) {
                    throw VfsException.NotFound(VfsUri.of("archive", kind.id, "/$path"))
                }
                tar
                }
            }
            ArchiveKind.CPIO -> {
                val cpio = CpioArchiveInputStream(BufferedInputStream(localFile.inputStream(), 64 * 1024))
                closeOnFailure(cpio) {
                    val target = entry.source as CpioArchiveEntry
                    var match: CpioArchiveEntry? = null
                    var ordinal = 0
                    var e = cpio.nextEntry
                    while (e != null) {
                        if (ordinal++ == entry.ordinal && e.name == target.name && e.size == target.size) {
                            match = e
                            break
                        }
                        e = cpio.nextEntry
                }
                if (match == null) {
                    throw VfsException.ProtocolError("CPIO 条目在重新打开后找不到了：${entry.name}")
                }
                cpio
                }
            }
            ArchiveKind.AR -> {
                val ar = ArArchiveInputStream(BufferedInputStream(localFile.inputStream(), 64 * 1024))
                closeOnFailure(ar) {
                    val target = entry.source as ArArchiveEntry
                    var match: ArArchiveEntry? = null
                    var ordinal = 0
                    var e = ar.nextEntry
                    while (e != null) {
                        if (ordinal++ == entry.ordinal && e.name == target.name && e.size == target.size) {
                            match = e
                            break
                        }
                        e = ar.nextEntry
                }
                if (match == null) {
                    throw VfsException.ProtocolError("AR 条目在重新打开后找不到了：${entry.name}")
                }
                ar
                }
            }
            ArchiveKind.GZIP, ArchiveKind.XZ, ArchiveKind.BZIP2, ArchiveKind.LZMA,
            ArchiveKind.UNIX_COMPRESS, ArchiveKind.LZ4,
            -> {
                check(kind.isSingleStream) { "未处理的压缩类型：$kind" }
                val rawIn = BufferedInputStream(localFile.inputStream(), 64 * 1024)
                closeOnFailure(rawIn) { when (kind) {
                    ArchiveKind.GZIP -> GzipCompressorInputStream(rawIn)
                    ArchiveKind.XZ -> XZCompressorInputStream(rawIn)
                    ArchiveKind.BZIP2 -> BZip2CompressorInputStream(rawIn)
                    ArchiveKind.LZMA -> LZMACompressorInputStream(rawIn)
                    ArchiveKind.UNIX_COMPRESS -> ZCompressorInputStream(rawIn)
                    ArchiveKind.LZ4 -> FramedLZ4CompressorInputStream(rawIn)
                    else -> error("unreachable")
                } }
            }
            ArchiveKind.RAR -> {
                // junrar 的 FileHeader 跨实例用原始序号定位，并校验名称/大小；
                // 顺序扫描到目标条目由 Junrar 的 solid 逻辑负责（solid 包会从头重放）。
                val ra = rarArchive()
                closeOnFailure(ra) {
                    val target = entry.source as FileHeader
                    var match: FileHeader? = null
                    var ordinal = 0
                    var e = ra.nextFileHeader()
                    while (e != null) {
                        if (ordinal++ == entry.ordinal && e.fileName == target.fileName && e.fullUnpackSize == target.fullUnpackSize) {
                            match = e
                            break
                        }
                        e = ra.nextFileHeader()
                }
                if (match == null) {
                    throw VfsException.ProtocolError("RAR 条目在重新打开后找不到了：${entry.name}")
                }
                RarEntryStream(ra, match) { t -> mapRarError(t) }
                }
            }
        }
        return closeOnFailure(raw) {
        if (skip > 0) {
            var skipped = 0L
            val scratch = ByteArray(64 * 1024)
            while (skipped < skip) {
                val s = raw.skip(skip - skipped)
                if (s > 0) {
                    skipped += s
                    continue
                }
                // 部分解压流（gzip / xz / bz2 …）的 skip 不保证推进：退化为读掉
                val want = minOf(scratch.size.toLong(), skip - skipped).toInt()
                val n = raw.read(scratch, 0, want)
                if (n <= 0) break
                skipped += n
            }
        }
        raw
        }
    }

    /**
     * 关闭挂载（同步 API）。
     *
     * `VirtualFileSystem.close` 不是 suspend，**不能**在这里阻塞等 [mutex]（UI 线程调用会被
     * 一次大包建索引卡住几秒）。做法（第 8 批 🔵1 / 🔵3）：
     *  1. 先自增 [generation] 并把 [indexed] 复位 —— 都是 `@Volatile`，读侧与正在跑的
     *     [buildIndex] 立刻能看到；它建完发现代次变了会自己关句柄、丢结果；
     *  2. 锁空闲（[Mutex.tryLock]）就当场释放句柄 —— 绝大多数调用点都是这种情况；
     *  3. 还有 reader 打开着（[activeReaders] > 0）就把释放推迟到最后一位 reader 关闭
     *     （见 [ArchiveReader.close]）—— 否则「回收退役实例」会关掉后台还在解压的句柄。
     */
    override fun close() {
        generation++
        indexed = false // 句柄已关 / 即将关：下次 connect 必须重建索引（第 5 批审计 🔵7）
        _state.value = VfsState.Idle
        if (activeReaders.get() > 0) {
            // 有 reader 还在读：先标退役，句柄等最后一个 reader 关闭再放
            // 这里刻意留一条日志（R2）：真机上「reader 永不 close」会造成句柄一直挂着，
            // 没有这条线索就只能靠猜。
            Logx.w(
                "ArchiveVfs",
                "推迟释放压缩包 ${host.name}：还有 ${activeReaders.get()} 个 reader 在读取，等最后一个关闭",
            )
            pendingClose = true
            return
        }
        pendingClose = false
        if (mutex.tryLock()) {
            try {
                closeHandlesLocked()
                drainRetiredLocked() // 没有 reader，被换下来那几代也一起放掉
            } finally { mutex.unlock() }
        }
        // tryLock 失败说明有人正在锁内建索引：它会在发现代次变化后关闭句柄（见 [connect]）
    }

    /** 最后一个 reader 关掉时收尾：先放掉被换下来的旧句柄，再按退役标记释放当前句柄。 */
    private fun finishPendingClose() {
        if (mutex.tryLock()) {
            try {
                if (activeReaders.get() == 0) releaseIdleLocked()
            } finally {
                mutex.unlock()
            }
        }
        // 锁被建索引占着时不用管：那一代已被 close() 作废，它会自己关句柄
    }

    /** 把 SevenZFile 适配成 InputStream（commons-compress 的 SevenZFile 不是 InputStream） */
    private class SevenZInputStream(private val zf: SevenZFile, private val password: String?) : InputStream() {
        override fun read(): Int {
            val b = ByteArray(1)
            val n = zf.read(b, 0, 1)
            return if (n <= 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int = try {
            zf.read(b, off, len)
        } catch (e: PasswordRequiredException) {
            // 内容加密且未给口令：给出可执行文案（第 5 批 🔴1）
            throw VfsException.Auth("该压缩包已加密，请输入口令")
        } catch (e: org.tukaani.xz.CorruptedInputException) {
            // 错误口令会用错误密钥解出乱码 → LZMA 层报 corrupt；与真实损坏同型，文案覆盖两种可能
            if (password.isNullOrEmpty()) {
                throw VfsException.ProtocolError("压缩包数据已损坏（${e.message}）")
            }
            throw VfsException.ProtocolError("压缩包口令不正确或数据已损坏（${e.message}）")
        }

        override fun close() {
            runCatching { zf.close() }
        }
    }

    companion object {
        /** RAR 口令验签上限：最小的加密条目超过它就跳过挂载期验签（留给实际读取时报错） */
        private const val RAR_VERIFY_MAX_BYTES = 64L * 1024 * 1024

        /** 「连续这么多次 0 字节读 = 源没有进展」：与 VfsCopy / BoundedRead / copyStreamTo 同一口径 */
        private const val MAX_EMPTY_READS = 3

        /**
         * 「什么都不写」的输出端（[drainStream] 用）。
         *
         * 不用 `OutputStream.nullOutputStream()`：那是 **API 33** 才有的静态工厂，
         * 本模块 `minSdk = 26`，API 26–32 上会 `NoSuchMethodError`（lint `NewApi` 拦得住，
         * 纯 JVM 测试拦不住）。自建一个空 sink 只多两行，且与 minSdk 无关。
         */
        private val NULL_OUTPUT: OutputStream = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }

        /**
         * 把 [input] 读进 [out] 的前 [length] 字节（**可短读**：EOF 即停，返回值 < length）。
         *
         * 随机读（[ArchiveReader.readFullyAt]）与预览都走这里：0 字节读 ≠ EOF，
         * 连续 [MAX_EMPTY_READS] 次没有进展就判失败 —— 手写 `while (read < length)` 遇到
         * 恒返回 0 的源会永远转圈（与 VfsCopy / BoundedRead 同口径）。
         * 抽成 internal 是为了能用 fake 流单测（真实 zip 条目流很难造出 0 读）。
         */
        internal fun readFullyOrEof(input: InputStream, out: ByteArray, length: Int): Int {
            var read = 0
            var emptyReads = 0
            while (read < length) {
                val n = input.read(out, read, length - read)
                if (n < 0) break
                if (n == 0) {
                    if (++emptyReads >= MAX_EMPTY_READS) {
                        throw VfsException.Io("读取无进展：源已停止响应（已读 $read/$length 字节）")
                    }
                    continue
                }
                emptyReads = 0
                read += n
            }
            return read
        }

        /**
         * 读完一条流（RAR4 的 CRC 校验发生在流的末尾）。
         *
         * 收给 [copyStreamTo]（第 8 批 🔵2）：手写 `while (read(...) >= 0)` 在源偶发 0 读时
         * 会**永远空转**（0 既不是 EOF 也不推进），而且每块都带 `ensureActive` 才能随时取消。
         *
         * ⚠️ 输出端用 [NULL_OUTPUT]，**不用** `OutputStream.nullOutputStream()`：后者是 **API 33**
         * 才有的方法，而本模块 `minSdk = 26` —— API 26–32 上调用会 `NoSuchMethodError`（真机崩溃）。
         * 纯 JVM 单测验不到这种问题，只有 lint 的 `NewApi` 能拦。
         */
        internal suspend fun drainStream(input: InputStream) {
            input.copyStreamTo(NULL_OUTPUT, bufferSize = 64 * 1024)
        }

        /**
         * 把 [input] 精确推进到 [position]（随机读的「偏移」前置条件，R3）。
         *
         * `InputStream.skip` 不保证推进：`InflaterInputStream.skip` 在缓冲区已耗尽时会返回 0，
         * 旧写法 `if (s <= 0) break` 于是**停在半路**继续读 —— 读到的其实是偏移 0 附近的数据，
         * 再被 `copyOf(read)` 裁成「看起来正常」的短数组。所以这里：
         *  - skip 不推进就退化为「读掉」（语义等价，而且压缩流本来就得解出来才能跳过）；
         *  - 连续 [MAX_EMPTY_READS] 次完全没有进展 → 判失败；
         *  - EOF 提前到来（条目比 position 短）→ 也判失败：**绝不在偏移未到位时返回数据**。
         *
         * 抽成 internal 便于用 fake 流单测（真实 zip 流很难稳定造出「skip 返回 0」）。
         */
        internal fun skipToOffset(input: InputStream, position: Long) {
            if (position <= 0L) return
            var skipped = 0L
            var emptyProgress = 0
            val scratch = ByteArray(64 * 1024)
            while (skipped < position) {
                val s = runCatching { input.skip(position - skipped) }.getOrDefault(0L)
                if (s > 0) {
                    skipped += s
                    emptyProgress = 0
                    continue
                }
                // skip 不推进：退化为读掉（压缩流只能解出来才能跳过）
                val want = minOf(scratch.size.toLong(), position - skipped).toInt()
                val n = input.read(scratch, 0, want)
                if (n < 0) {
                    throw VfsException.Io("无法定位到偏移 $position（条目只有 $skipped 字节）")
                }
                if (n == 0) {
                    if (++emptyProgress >= MAX_EMPTY_READS) {
                        throw VfsException.Io("无法定位到偏移 $position（已跳过 $skipped 字节后无进展）")
                    }
                    continue
                }
                emptyProgress = 0
                skipped += n
            }
        }

        /**
         * 口令探测失败的归类（R4）：取消原样上抛（用户取消不能被当成「口令错误」），
         * 读取失败（[VfsException.Io]，例如 0 读卡死 / 数据读不出来）也不是口令问题，原样上抛。
         */
        internal fun passwordCheckFailure(err: Throwable?): PasswordCheck = when (err) {
            null -> PasswordCheck.OK
            is kotlinx.coroutines.CancellationException -> throw err
            is VfsException.Io -> throw err
            else -> PasswordCheck.WRONG
        }

        /** AES 包的可执行出口文案（读条目时使用；AES 判据见顶层 [isAesEncrypted]） */
        private const val AES_UNSUPPORTED = "AES 加密 ZIP 暂不支持，请用 7z 或传统加密重打包"

        /** `archive://zip/<encoded host>!/inner` → `inner` */
        fun parseInner(path: String): String {
            val idx = path.indexOf("!/")
            if (idx < 0) return ""
            return path.substring(idx + 2).trim('/')
        }

        /** `archive://zip/<encoded host>!/...` → host 的编码串 */
        fun parseEncodedHost(path: String): String? {
            val idx = path.indexOf("!/")
            val raw = if (idx < 0) path.trimStart('/') else path.substring(0, idx).trimStart('/')
            return raw.ifEmpty { null }
        }

        fun uriFor(host: VfsUri, kind: ArchiveKind, inner: String = ""): VfsUri =
            VfsUri("archive", kind.id, "/" + VfsUri.encodeHost(host.toString()) + "!/" + inner.trimStart('/'))
    }
}
