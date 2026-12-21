package com.u707t.panelfm.core.vfs.archive

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.copyStreamTo
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsLocator
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import com.u707t.panelfm.core.vfs.copyTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.archivers.zip.ZipMethod
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * 压缩包内部改写的两个阶段（Wave B · A4）。
 *
 *  - [LOCAL_REWRITE]：读原包、写本地临时副本。原包**未动**，进度总量未知（转圈 + 已处理字节）；
 *  - [UPLOAD]：把临时副本回传并 commit。这一步失败 / 取消时原包保持不变。
 */
enum class ZipEditStage { LOCAL_REWRITE, UPLOAD }

/**
 * ZIP 内部写操作（对齐 MT 的「压缩文件相关」）：
 *  - 添加新文件到 ZIP（和复制文件一样：从另一窗格选文件 → 加进当前 ZIP）
 *  - 删除 ZIP 内文件
 *  - 重命名（完整路径，可改父目录 = 移动）
 *
 * 实现方式：整包重写到临时文件 → 回传到压缩包本体（本地走 commit 原子替换，网络走流式写 + commit）。
 * 大 ZIP 会 O(size) 重写；[rewrite] 的 `onProgress` 供 UI 接入「修改压缩包」长操作（进度 + 取消；
 * 取消只回滚临时区，原包不动 —— 第 5 批 🟡5）。重写保留条目的压缩方法（STORED 原样搬运）、
 * 外部属性（权限位）与注释（第 5 批 🔵6）。
 *
 * v2.8.0（Wave B · A4）：[rewrite] 增加 `onStage` 回调，把操作拆成
 * [ZipEditStage.LOCAL_REWRITE]（本地临时副本）与 [ZipEditStage.UPLOAD]（回传 + commit）两段，
 * UI 可以如实显示「本地完成 ≠ 整体完成」。**语义没变**：原包在 commit 之前一个字都没动。
 */
class ZipEditor(
    private val archive: ArchiveVfs,
    private val locator: VfsLocator,
) {

    suspend fun rewrite(
        remove: Set<String> = emptySet(),
        additions: List<Pair<String, VfsUri>> = emptyList(),
        rename: Map<String, String> = emptyMap(),
        /**
         * 阶段切换回调（A4 两段进度）。放在 `onProgress` **之前**：既有调用点用
         * 尾随 lambda 传 `onProgress`，参数顺序不能变。
         */
        onStage: ((ZipEditStage) -> Unit)? = null,
        onProgress: com.u707t.panelfm.core.vfs.ProgressCallback? = null,
    ) {
        // 安装包（.apk / .apks / .xapk / .apkm）本身也是 ZIP，但**不能**按普通 ZIP 整包重写：
        // 重写会丢掉 v1/v2/v3 签名块与 zip 对齐（Android 直接拒绝安装），而回传是「原子替换」，
        // 原包一旦被覆盖就不可恢复 —— 且界面上没有任何提示。所以必须在**写入口**拒绝。
        //
        // 两层判据：
        //  1. 宿主文件名后缀（大小写不敏感）—— 便宜，但**改个名就绕过去了**（a.apk → a.zip）；
        //  2. 内容嗅探 [ArchiveVfs.looksLikeApk]（建索引时算好）：包内同一目录同时有
        //     AndroidManifest.xml 与 classes.dex，或有清单 + META-INF 下的 .SF 签名文件（v1 签名）。
        // 与包内**条目名**无关：outer.zip 里放一个 app.apk 仍然照常可写 —— 那只是数据。
        if (isInstallerPackage(archive.host.name) || archive.looksLikeApk) {
            throw VfsException.Unsupported(INSTALLER_PACKAGE_READONLY)
        }

        val host = archive.host
        val hostVfs = locator.find(host) ?: throw VfsException.Unsupported("压缩包所在位置不可写")
        if (!hostVfs.capabilities.writable) throw VfsException.Unsupported("该位置不可写，无法修改压缩包")

        // 加密 ZIP：整包重写必须**逐条重新加密**才能保住加密，而本类拿不到口令、
        // 也不该把「改一个文件名」变成一次全包重加密。直接拒绝并给出可执行文案，
        // 而不是让 commons-compress 抛 UnsupportedZipFeatureException（英文技术串）。
        // 注意：旧行为不是「静默去掉加密」——`zf.getInputStream(加密条目)` 会抛
        // UnsupportedZipFeatureException 让整包重写失败，即数据是安全的、只是不可用。
        if (hasEncryptedEntries()) {
            throw VfsException.Unsupported(
                "该 ZIP 已加密，暂不支持在应用内增删改名；请先解压后用「压缩」重新打包。",
            )
        }

        // Validate the complete final namespace before opening any output or changing the host.
        // 条目身份是 `(name, ordinal)`：同名重复条目在 ZIP 里是合法内容（见 ArchiveDuplicateEntryTest），
        // 未变动的条目必须按原样保留、不参与查重 —— 旧实现连既有条目也 reserve，于是
        // 「删掉一个文件」会被无关的重复条目挡成「压缩包内目标已存在」（第 6 批 🟡4）。
        val targets = linkedMapOf<String, Boolean>()
        /** 未变动的既有条目：只登记名字（重名照常放行），供改名结果 / 新增文件查重 */
        fun keepExisting(raw: String, directory: Boolean) {
            targets.putIfAbsent(safeEntryName(raw).trimEnd('/'), directory)
        }
        /** 只有新命名空间（additions + rename 结果）才查重 */
        fun reserveNew(raw: String, directory: Boolean) {
            val name = safeEntryName(raw).trimEnd('/')
            if (targets.putIfAbsent(name, directory) != null) {
                throw VfsException.IllegalArgument("压缩包内目标已存在：$name")
            }
        }
        withContext(Dispatchers.IO) {
            ZipFile.builder().setFile(archive.localFile).get().use { zip ->
                // 两遍走完：先把既有名字全部登记，再让改名结果与之查重（与条目在包内的先后无关）
                val entries = zip.entries.toList()
                entries.forEach { entry ->
                    if (!matchesPrefix(entry.name, remove) && applyRename(entry.name, rename) == entry.name) {
                        keepExisting(entry.name, entry.isDirectory)
                    }
                }
                entries.forEach { entry ->
                    if (matchesPrefix(entry.name, remove)) return@forEach
                    val renamed = applyRename(entry.name, rename)
                    if (renamed != entry.name) reserveNew(renamed, entry.isDirectory)
                }
            }
            val traversal = ArchiveTraversal()
            suspend fun inspectAddition(name: String, uri: VfsUri, depth: Int) {
                val vfs = locator.find(uri) ?: throw VfsException.Unsupported("源位置不可用")
                val meta = vfs.stat(uri)
                traversal.check(meta, depth)
                reserveNew(name, meta.isDirectory)
                if (meta.isDirectory) vfs.list(uri).forEach { inspectAddition("$name/${it.name}", it.uri, depth + 1) }
            }
            additions.forEach { (name, source) -> inspectAddition(name, source, 0) }
            targets.forEach { (name, _) ->
                var parent = name.substringBeforeLast('/', "")
                while (parent.isNotEmpty()) {
                    if (targets[parent] == false) throw VfsException.IllegalArgument("文件与目录路径冲突：$parent")
                    parent = parent.substringBeforeLast('/', "")
                }
            }
        }

        // 临时副本落在 cache/tmp/zipwork（进程被杀时的残留由 AppContainer 按龄回收）
        val tmp = ArchiveTempFiles.createFile("panelfm-zip-", ".zip")
        try {
            onStage?.invoke(ZipEditStage.LOCAL_REWRITE)
            withContext(Dispatchers.IO) {
                var done = 0L
                ZipArchiveOutputStream(tmp).use { out ->
                    out.setEncoding("UTF-8")
                    val src = ZipFile.builder().setFile(archive.localFile).get()
                    src.use { zf ->
                        zf.entries.asSequence().forEach { entry ->
                            currentCoroutineContext().ensureActive()
                            val name = entry.name
                            if (matchesPrefix(name, remove)) return@forEach
                            val target = safeEntryName(applyRename(name, rename))
                            if (entry.isDirectory) {
                                out.putArchiveEntry(
                                    ZipArchiveEntry("${target.trimEnd('/')}/").apply {
                                        time = entry.time
                                        externalAttributes = entry.externalAttributes // 权限位等（🔵6）
                                        comment = entry.comment
                                    }
                                )
                                out.closeArchiveEntry()
                            } else {
                                val newEntry = ZipArchiveEntry(target).apply {
                                    time = entry.time
                                    externalAttributes = entry.externalAttributes
                                    comment = entry.comment
                                }
                                if (entry.method == ZipMethod.STORED.code) {
                                    // 「仅存储」条目原样搬运（不重压缩）：必须带 size / crc 才能写入
                                    newEntry.method = ZipMethod.STORED.code
                                    newEntry.size = entry.size
                                    newEntry.compressedSize = entry.compressedSize
                                    newEntry.crc = entry.crc
                                    out.putArchiveEntry(newEntry)
                                    zf.getRawInputStream(entry).use { input ->
                                        copyStream(input, out) { n ->
                                            done += n
                                            onProgress?.onProgress(done, -1)
                                        }
                                    }
                                } else {
                                    out.putArchiveEntry(newEntry)
                                    zf.getInputStream(entry).use { input ->
                                        copyStream(input, out) { n ->
                                            done += n
                                            onProgress?.onProgress(done, -1)
                                        }
                                    }
                                }
                                out.closeArchiveEntry()
                            }
                        }
                    }
                    // 追加新文件（源会话缺失不再静默跳过——与压缩器同口径，第 5 批 🔵9 同类）
                    val traversal = ArchiveTraversal()
                    additions.forEach { (entryName, sourceUri) ->
                        val vfs = locator.find(sourceUri)
                            ?: throw VfsException.Unsupported("源位置不可用（会话可能已断开）：${sourceUri.name}")
                        addEntry(out, vfs, sourceUri, safeEntryName(entryName), traversal, 0) { n ->
                            done += n
                            onProgress?.onProgress(done, -1)
                        }
                    }
                    out.finish()
                }
            }
            // 回传：先写临时副本再原子替换（本地直接改名，网络走 VFS 写）
            onStage?.invoke(ZipEditStage.UPLOAD)
            withContext(Dispatchers.IO) {
                val writer = hostVfs.openWrite(host, size = tmp.length(), offset = 0L)
                try {
                    var uploaded = 0L
                    tmp.inputStream().use { input ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            writer.write(buf, 0, n)
                            uploaded += n
                            onProgress?.onProgress(uploaded, tmp.length())
                        }
                    }
                    // 上传循环每块都检查取消，但「读完最后一块 → commit」之间还剩一道窄缝：
                    // 取消正好落在那里会变成「已报取消，原包却已被替换」（第 6 批 🔵5）。
                    currentCoroutineContext().ensureActive()
                    writer.commit()
                } catch (e: Exception) {
                    runCatching { writer.abort() }
                    throw e
                }
            }
            Logx.i("ZipEditor", "rewrote ${archive.host.name}: -${remove.size} +${additions.size} ~${rename.size}")
        } finally {
            ArchiveTempFiles.release(tmp)
            runCatching { tmp.delete() }
        }
    }

    /** 复制流并逐块回调（进度上报与协作式取消都经 [onChunk] 检查）。 */
    private suspend fun copyStream(
        input: InputStream,
        out: OutputStream,
        onChunk: (Long) -> Unit,
    ) {
        // 不再手写 read 循环：0 字节读 ≠ EOF，源偶发卡住时手写循环会无限空转。
        // 取消（每块 ensureActive）与「连续 3 次无进展判失败」都在 [copyStreamTo] 里，与本仓同口径。
        var reported = 0L
        input.copyStreamTo(out, bufferSize = 128 * 1024) { total ->
            onChunk(total - reported)
            reported = total
        }
    }

    /**
     * 包内是否有加密条目（有则整包重写会失败，必须提前拦下）。
     *
     * 判据与读侧共用 [isAesEncrypted]：只看 bit0 会漏掉「只有 bit6 / method 99」的 AES 包，
     * 预检放行后由 commons-compress 抛英文技术异常（第 6 批 🟡2 复核）。
     */
    private fun hasEncryptedEntries(): Boolean = runCatching {
        org.apache.commons.compress.archivers.zip.ZipFile.builder()
            .setFile(archive.localFile).get().use { zf ->
                zf.entries.asSequence().any { it.generalPurposeBit.usesEncryption() || it.isAesEncrypted() }
            }
    }.getOrDefault(false)

    /** 删除要能作用到「目录及其所有子项」：条目名 == 键 或 以 键+"/" 开头 */
    private fun matchesPrefix(name: String, keys: Set<String>): Boolean {
        if (name in keys) return true
        val normalized = name.trimEnd('/')
        return keys.any { key ->
            val k = key.trimEnd('/')
            k.isNotEmpty() && (normalized == k || normalized.startsWith("$k/"))
        }
    }

    /**
     * 重命名同样作用于整个子树（压缩包内改父目录 = 移动目录）：
     * `rename["olddir"] = "newdir"` 会把 `olddir/` 及其下所有条目一起改名。
     */
    private fun applyRename(name: String, rename: Map<String, String>): String {
        val normalized = name.trimEnd('/')
        val trailingSlash = name.endsWith("/")
        for ((from, to) in rename) {
            val f = from.trimEnd('/')
            if (f.isEmpty()) continue
            val t = to.trimEnd('/')
            val renamed = when {
                normalized == f -> t
                normalized.startsWith("$f/") -> t + "/" + normalized.removePrefix("$f/")
                else -> null
            } ?: continue
            return if (trailingSlash) "$renamed/" else renamed
        }
        return name
    }

    /** 任何写入 ZIP 的条目名都必须是相对安全路径，不能携带 `..` 或绝对根。 */
    private fun safeEntryName(raw: String): String {
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith('/') || normalized.contains('\u0000')) {
            throw VfsException.IllegalArgument("压缩包条目路径非法：$raw")
        }
        val parts = normalized.split('/')
        if (parts.any { it == ".." }) {
            throw VfsException.IllegalArgument("压缩包条目不能包含上级路径：$raw")
        }
        val clean = parts.filter { it.isNotEmpty() && it != "." }.joinToString("/")
        if (clean.isEmpty()) throw VfsException.IllegalArgument("压缩包条目路径为空")
        return if (normalized.endsWith('/')) "$clean/" else clean
    }

    private suspend fun addEntry(
        out: ZipArchiveOutputStream,
        vfs: VirtualFileSystem,
        source: VfsUri,
        entryName: String,
        traversal: ArchiveTraversal,
        depth: Int,
        onChunk: (Long) -> Unit,
    ) {
        val safeName = safeEntryName(entryName)
        val meta = vfs.stat(source)
        traversal.check(meta, depth)
        if (meta.isDirectory) {
            out.putArchiveEntry(ZipArchiveEntry("${safeName.trimEnd('/')}/").apply { time = System.currentTimeMillis() })
            out.closeArchiveEntry()
            vfs.list(source).forEach { child ->
                if (child.isSymlink) throw VfsException.Unsupported("暂不支持压缩符号链接：${child.name}")
                addEntry(out, vfs, child.uri, "$safeName/${child.name}", traversal, depth + 1, onChunk)
            }
            return
        }
        val entry = ZipArchiveEntry(safeName).apply { if (meta.size > 0) size = meta.size }
        out.putArchiveEntry(entry)
        val reader = vfs.openRead(source)
        try {
            // 同样收给 [copyTo]：远端偶发 0 读时手写循环会永远转圈（压缩包里的条目也就永远写不完）。
            var reported = 0L
            reader.copyTo(out, bufferSize = 128 * 1024) { total ->
                onChunk(total - reported)
                reported = total
            }
        } finally {
            runCatching { reader.close() }
            out.closeArchiveEntry()
        }
    }

    companion object {
        /**
         * 安装包内写的拒绝文案：既要说明**为什么**（签名会失效），也要给出可执行动作
         * （复制出来在本地处理）。UI 直接展示 [VfsException.Unsupported.userMessage]。
         */
        internal const val INSTALLER_PACKAGE_READONLY =
            "安装包内不支持修改：签名会失效，请复制出来后在本地处理"

        /**
         * 宿主是不是安卓安装包容器（大小写不敏感）。
         *
         * 只判**宿主文件名**：`outer.zip` 里的 `app.apk` 是可写的普通条目，
         * 把判据从条目名上挪到这里是本条修复的关键（否则普通 zip 的内嵌 APK 也改不了）。
         */
        internal fun isInstallerPackage(name: String): Boolean {
            val n = name.lowercase()
            return n.endsWith(".apk") || n.endsWith(".apks") ||
                n.endsWith(".xapk") || n.endsWith(".apkm")
        }
    }
}
