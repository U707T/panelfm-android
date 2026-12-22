package com.u707t.panelfm.core.apk

import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 把 base + 分包并成一个 APK。
 *
 * 合并口径（**不做**资源表合并，见 docs/APKS-TO-APK.md）：
 *  - base：全部条目照搬，`AndroidManifest.xml` 换成打过补丁的版本，旧签名文件丢掉；
 *  - 分包：只并 `lib/`（原生库）、`assets/`、`classes*.dex`（改名接续 `classesN.dex`）等**与资源表无关**的条目；
 *    `res/`、`resources.arsc`、`AndroidManifest.xml` 一律不并 —— 密度 / 语言分包的资源在运行时是按
 *    各自的 `resources.arsc` 挂上去的，简单拼文件不会被资源管理器认到，反而白占体积。
 *  - 同名条目以 base 为准（分包里的是重复拷贝）。
 */
internal object ApkMerger {

    /**
     * @param minSdk 合并时从 base 清单里读到的 `minSdkVersion`（读不出来 = null）。
     *               签名阶段必须用这个值，不能用 [ApkBundleReader.inspect] 那条限量扫描的结果 ——
     *               inspect 只扫前 8 MB / 4096 个条目，清单排在打包顺序后面就读不到，
     *               兜底猜 26 会让真实 minSdk < 24 的产物跳过 v1 签名，Android 6 及以下装不上。
     */
    data class Stats(
        val writtenEntries: Int,
        val libEntries: Int,
        val dexEntries: Int,
        val manifestChanges: List<String>,
        val minSdk: Int? = null,
    )

    private val SIGNATURE_FILES =
        Regex("^META-INF/(MANIFEST\\.MF|[^/]+\\.(SF|RSA|DSA|EC))$", RegexOption.IGNORE_CASE)

    private val DEX_NAME = Regex("^classes(\\d*)\\.dex$")

    fun merge(
        baseApk: File,
        splits: List<File>,
        keptAbis: Set<String>?,
        output: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Stats {
        var done = 0L
        var written = 0
        var libs = 0
        var dexes = 0
        val writtenNames = HashSet<String>()

        output.parentFile?.mkdirs()
        ZipFile(baseApk).use { baseZip ->
            val manifestEntry = baseZip.getEntry("AndroidManifest.xml")
                ?: error("基础包缺少 AndroidManifest.xml")
            // 有界读（2026-12-22 复核 🟡2）：旧实现 `readBytes()` 全读，261 KB 的外壳包
            // 只要清单解压出 256 MB 就能把进程 OOM 掉（inspect 那条 4 MB 预算根本没管到这里）
            val manifestBytes = baseZip.getInputStream(manifestEntry).use {
                readManifestBounded(it, manifestEntry.size)
            }
            val patch = ApkManifestPatcher.patchForStandalone(manifestBytes)
            val info = runCatching { ApkManifestReader.parse(manifestBytes) }.getOrNull()
            // extractNativeLibs=false 时 .so 必须不压缩（系统直接 mmap APK 里的库）
            val storeLibs = info?.extractNativeLibs == false
            var dexNext = nextDexIndex(baseZip)
            // 进度分母 = 会被写出的条目的**解压后**大小之和。旧实现用压缩后的文件长度当分母，
            // 而 done 累加的是解压字节，压缩比 2~4 倍时进度很快就饱和到 1.0，UI 停在 85%
            val total = expectedBytes(baseZip, splits, keptAbis, patch.bytes.size.toLong())

            AlignedZipOutputStream(BufferedOutputStream(FileOutputStream(output), 512 * 1024)).use { zos ->
                for (entry in baseZip.entries()) {
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if (SIGNATURE_FILES.matches(name)) continue
                    if (!abiAllowed(name, keptAbis)) continue
                    writtenNames += name
                    written++
                    if (name == "AndroidManifest.xml") {
                        writeBytes(zos, name, entry.time, patch.bytes, store = false) { done += it; onProgress(done, total) }
                    } else {
                        val store = name == "resources.arsc" || (storeLibs && isNativeLib(name))
                        if (storeLibs && isNativeLib(name)) libs++
                        writeFromZip(zos, baseZip, entry, name, store) { done += it; onProgress(done, total) }
                    }
                }

                for (split in splits) {
                    ZipFile(split).use { splitZip ->
                        for (entry in splitZip.entries()) {
                            if (entry.isDirectory) continue
                            val name = entry.name
                            if (name == "AndroidManifest.xml" || name == "resources.arsc") continue
                            if (name.startsWith("res/")) continue
                            if (name.startsWith("META-INF/") && !name.startsWith("META-INF/services/")) continue
                            if (!abiAllowed(name, keptAbis)) continue
                            // 注意 1 号必须是 classes.dex：类加载器只认 classes.dex / classesN.dex（N≥2），
                            // 生成 classes1.dex 等于把这份 dex 丢掉（base 无代码、代码全在功能模块时会出现）
                            val target = if (DEX_NAME.matches(name)) {
                                val index = dexNext++
                                if (index <= 1) "classes.dex" else "classes$index.dex"
                            } else {
                                name
                            }
                            if (target in writtenNames) continue
                            writtenNames += target
                            written++
                            if (DEX_NAME.matches(name)) dexes++
                            val store = storeLibs && isNativeLib(target)
                            if (store) libs++
                            writeFromZip(zos, splitZip, entry, target, store) {
                                done += it
                                onProgress(done, total)
                            }
                        }
                    }
                }
            }
            // 分母是估算（按条目名去重，dex 改名接续都照写出口径算），收尾时对齐一次，避免差几字节停住
            if (total > 0) onProgress(total, total)
            return Stats(written, libs, dexes, patch.changes, info?.minSdk)
        }
    }

    /** 会被写出的条目的解压后字节之和（与写出口径一致：同样的过滤、同样的去重与 dex 改名） */
    private fun expectedBytes(
        baseZip: ZipFile,
        splits: List<File>,
        keptAbis: Set<String>?,
        patchedManifestBytes: Long,
    ): Long {
        var total = 0L
        val names = HashSet<String>()
        for (entry in baseZip.entries()) {
            if (entry.isDirectory) continue
            if (SIGNATURE_FILES.matches(entry.name)) continue
            if (!abiAllowed(entry.name, keptAbis)) continue
            names += entry.name
            total += if (entry.name == "AndroidManifest.xml") patchedManifestBytes else entrySize(entry)
        }
        var dexNext = nextDexIndex(baseZip)
        for (split in splits) {
            ZipFile(split).use { splitZip ->
                for (entry in splitZip.entries()) {
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if (name == "AndroidManifest.xml" || name == "resources.arsc") continue
                    if (name.startsWith("res/")) continue
                    if (name.startsWith("META-INF/") && !name.startsWith("META-INF/services/")) continue
                    if (!abiAllowed(name, keptAbis)) continue
                    val target = if (DEX_NAME.matches(name)) {
                        val index = dexNext++
                        if (index <= 1) "classes.dex" else "classes$index.dex"
                    } else {
                        name
                    }
                    if (target in names) continue
                    names += target
                    total += entrySize(entry)
                }
            }
        }
        return total
    }

    /** 解压后大小未知（-1）时按 0 计：宁可比实际少一点，也不会出现负数分母 */
    private fun entrySize(entry: ZipEntry): Long = if (entry.size > 0) entry.size else 0L

    /** Keep the resource table mmap-ready even before apksig realigns the final APK. */
    private class AlignedZipOutputStream private constructor(private val counter: CountingOutputStream) : ZipOutputStream(counter) {
        constructor(output: java.io.OutputStream) : this(CountingOutputStream(output))
        override fun putNextEntry(entry: ZipEntry) {
            if (entry.name == "resources.arsc" && entry.method == ZipEntry.STORED) {
                // Pre-1980 times generate an implicit UT extra field; normalize before computing the header.
                if (entry.time < 315532800000L) entry.time = 315532800000L
                val existing = entry.extra ?: ByteArray(0)
                val offset = counter.count + 30 + entry.name.toByteArray(Charsets.UTF_8).size + existing.size
                val padding = ((4 - (offset + 4) % 4) % 4).toInt()
                entry.extra = existing + byteArrayOf(0x35, 0xd9.toByte(), padding.toByte(), 0) + ByteArray(padding)
            }
            super.putNextEntry(entry)
        }
    }

    private class CountingOutputStream(private val output: java.io.OutputStream) : java.io.OutputStream() {
        var count = 0L
            private set
        override fun write(value: Int) { output.write(value); count++ }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { output.write(bytes, offset, length); count += length }
        override fun flush() = output.flush()
        override fun close() = output.close()
    }

    private fun isNativeLib(name: String): Boolean = name.startsWith("lib/") && name.endsWith(".so")

    private val ABI_FOLDERS = setOf(
        "armeabi", "armeabi-v7a", "arm64-v8a", "x86", "x86_64", "mips", "mips64", "riscv64",
    )

    private fun abiAllowed(name: String, keptAbis: Set<String>?): Boolean {
        if (keptAbis == null || !name.startsWith("lib/")) return true
        val abi = name.substringAfter("lib/").substringBefore('/')
        if (abi !in ABI_FOLDERS) return true
        return abi in keptAbis
    }

    private fun nextDexIndex(zip: ZipFile): Int {
        var max = 1
        for (entry in zip.entries()) {
            val index = dexIndex(entry.name) ?: continue
            if (index >= max) max = index + 1
        }
        return max
    }

    private fun dexIndex(name: String): Int? {
        val match = DEX_NAME.matchEntire(name) ?: return null
        val digits = match.groupValues[1]
        return if (digits.isEmpty()) 1 else digits.toIntOrNull()
    }

    private fun writeFromZip(
        zos: ZipOutputStream,
        zip: ZipFile,
        entry: ZipEntry,
        targetName: String,
        store: Boolean,
        onBytes: (Long) -> Unit,
    ) {
        val time = if (entry.time > 0) entry.time else 0L
        if (!store) {
            zos.putNextEntry(ZipEntry(targetName).apply { method = ZipEntry.DEFLATED; this.time = time })
            zip.getInputStream(entry).use { input -> pump(input, zos, onBytes) }
            zos.closeEntry()
            return
        }
        // STORED 必须先知道 size / CRC：先扫一遍再写一遍（.so 不会太大，两遍比读进内存稳）
        var size = 0L
        val crc = CRC32()
        zip.getInputStream(entry).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                crc.update(buffer, 0, n)
                size += n
            }
        }
        zos.putNextEntry(
            ZipEntry(targetName).apply {
                method = ZipEntry.STORED
                this.size = size
                compressedSize = size
                this.crc = crc.value
                this.time = time
            },
        )
        zip.getInputStream(entry).use { input -> pump(input, zos, onBytes) }
        zos.closeEntry()
    }

    private fun writeBytes(
        zos: ZipOutputStream,
        name: String,
        time: Long,
        bytes: ByteArray,
        store: Boolean,
        onBytes: (Long) -> Unit,
    ) {
        val entry = ZipEntry(name).apply {
            method = if (store) ZipEntry.STORED else ZipEntry.DEFLATED
            if (store) {
                size = bytes.size.toLong()
                compressedSize = bytes.size.toLong()
                crc = CRC32().also { it.update(bytes) }.value
            }
            if (time > 0) this.time = time
        }
        zos.putNextEntry(entry)
        ByteArrayInputStream(bytes).use { pump(it, zos, onBytes) }
        zos.closeEntry()
    }

    private fun pump(input: InputStream, zos: ZipOutputStream, onBytes: (Long) -> Unit) {
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            zos.write(buffer, 0, n)
            onBytes(n.toLong())
        }
    }

    /**
     * 有界读取 base 清单（与 [ApkBundleReader.MAX_MANIFEST_BYTES] 同一个预算）。
     *
     * 两道闸：声明的解压大小超限 → 立刻拒；声明撒谎（`size = -1` 或偏小）→ 边读边累计，
     * 一旦超过预算立刻抛。超限的包在 inspect 阶段只是「清单读不出来」，到了合并阶段就是 OOM ——
     * 所以错误必须是**可读的 IllegalArgumentException**，而不是 `OutOfMemoryError`（Android 上后者
     * 通常意味着整进程被杀，用户只看到闪退）。
     */
    private fun readManifestBounded(input: InputStream, declaredSize: Long): ByteArray {
        val budget = ApkBundleReader.MAX_MANIFEST_BYTES
        if (declaredSize > budget) throw IllegalArgumentException(MANIFEST_TOO_LARGE)
        val out = java.io.ByteArrayOutputStream(16 * 1024)
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > budget) throw IllegalArgumentException(MANIFEST_TOO_LARGE)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private const val MANIFEST_TOO_LARGE = "清单结构异常：清单超过 4 MB"
}
