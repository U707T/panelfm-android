package com.u707t.panelfm.core.apk

import java.io.File
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile

enum class ConvertStage { EXTRACT, MERGE, SIGN }

/** work 目录里同一批字节最多会出现 3 份（解压产物 / merged / 签名产物，见 [requiredSpaceBytes]） */
private const val PEAK_SPACE_FACTOR = 3L

/** 单个条目解压上限的**地板**：正常 APK 远小于此值，只挡「声明 1 KB、实际写满磁盘」的构造包 */
private const val MIN_EXTRACT_BUDGET = 4L * 1024 * 1024 * 1024

/** 声明大小不可信时按压缩比给的宽松上限（正常 APK 的 dex/so 压缩比都远低于 200） */
private const val MAX_COMPRESSION_RATIO = 200L

/**
 * 转换期间 [ApksToApk] 的 work 目录所在卷的峰值占用估算。
 *
 * 同一批字节在 work 里依次落三份，任何时刻最多同时存在 3 份：
 *  1. 解压：base + 全部分包（1×）；
 *  2. 合并：`merged.apk`，而解压产物还没删（2×）；
 *  3. 签名：`sign()` 写产物，此时 merged 还在；生产里产物也落在同一个 tmpDir（3×）。
 *
 * 例：base 100 MB + 分包 30 MB → 峰值约 390 MB。按这个值预检；偏低只会让
 * `FileOutputStream` 的 ENOSPC 变成用户眼里的「包坏了」，所以宁可略高。
 *
 * @param baseBytes 基础包大小（解压后）
 * @param splitBytes 要合并的分包大小之和（解压后）
 */
internal fun requiredSpaceBytes(baseBytes: Long, splitBytes: Long): Long {
    val base = baseBytes.coerceAtLeast(0L)
    val splits = splitBytes.coerceAtLeast(0L)
    val peak = saturatingAdd(base, splits)
    return saturatingMul(peak, PEAK_SPACE_FACTOR)
}

/** 「可用空间不足，需要约 X MB，当前 Y MB」——单位 MB，四舍五入到整兆，避免 0.4 MB 这种噪音 */
internal fun insufficientSpaceMessage(neededBytes: Long, availableBytes: Long): String =
    "可用空间不足：需要约 ${megabytes(neededBytes)} MB，当前 ${megabytes(availableBytes)} MB"

/**
 * 单个条目的解压上限（宽松地板，只拦**畸形构造包**）。
 *
 * 一句话定位：**这不是体积上限**。4 GiB 地板意味着对绝大多数真实包恒不生效；
 * 真正的屏障是 [requiredSpaceBytes] 的磁盘预检 + 写入时的 ENOSPC 报错，
 * 这里只挡「声明 1 KB、实际能吐出几百 GB」的那种包。
 *
 * 压缩包里声明的解压后大小可以是任意值：`entry.size` 报 1 KB，解压流却能上千 GB。
 * 上限取 `max(4 GiB, 2 × 声明大小, 200 × 压缩后大小)`。
 *
 * `internal` → 公开：`:app` 的「APK 详情」页也要把 base.apk 取到 cache（见 `extractBundleBaseApk`），
 * 那边过去用 `copyStreamTo` 不限量，声明大小撒谎的外壳包能把 `cache/apk` 写满（报 ENOSPC
 * 而不是「包结构异常」）。两处必须用**同一个**口径，否则只是把洞挪了个位置。
 */
fun extractBudget(declaredSize: Long, compressedSize: Long): Long {
    val declared = if (declaredSize > 0) declaredSize else 0L
    val compressed = if (compressedSize > 0) compressedSize else 0L
    val fromDeclared = saturatingMul(declared, 2L)
    val fromRatio = saturatingMul(compressed, MAX_COMPRESSION_RATIO)
    return maxOf(MIN_EXTRACT_BUDGET, fromDeclared, fromRatio)
}

private fun saturatingAdd(a: Long, b: Long): Long =
    if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

private fun saturatingMul(value: Long, factor: Long): Long =
    if (value > Long.MAX_VALUE / factor) Long.MAX_VALUE else value * factor

private fun megabytes(bytes: Long): Long =
    if (bytes <= 0L) 0L else (bytes + 1024L * 1024L - 1L) / (1024L * 1024L)

data class ConvertProgress(val stage: ConvertStage, val done: Long, val total: Long) {
    val fraction: Float
        get() = if (total <= 0L) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
}

data class ConvertResult(
    val output: File,
    val outputBytes: Long,
    val packageName: String?,
    val versionName: String?,
    val versionCode: Long?,
    /** true = 压缩包里本来就有完整单 APK，直接取出（签名仍是官方的） */
    val direct: Boolean,
    val mergedSplits: Int,
    val skippedResSplits: Int,
    val skippedFeatureSplits: Int,
    val skippedAbiSplits: Int,
    val manifestChanges: List<String>,
    /** 非致命告警（签名材料读取 / 落盘失败等），需要原样展示给用户 */
    val warnings: List<String> = emptyList(),
)

/**
 * 「APKS / XAPK / APKM → APK」的总入口（纯 JVM，可直接单测）。
 *
 * 两条路径：
 *  1. **直接取出**：压缩包里已有 `universal.apk`，或 `standalones/` 里有跟本机 ABI 匹配的完整包
 *     → 原样拷出来。签名是官方的，能直接覆盖安装，也不用合并；
 *  2. **合并 + 重签**：base + 选中的分包 → [ApkMerger] → [ApkSignerService]（内置测试证书）。
 *
 * 中间产物全部落在 [workRoot] 下的临时目录，结束即删。
 */
class ApksToApk(private val workRoot: File, signingKeyDir: File) {

    private val keys = ApkSigningKeyStore(signingKeyDir)

    fun inspect(file: File): ApkBundle = ApkBundleReader.inspect(file)

    fun plan(bundle: ApkBundle, options: ConvertOptions): ConvertPlan = ApkPlanner.plan(bundle, options)

    /**
     * @param isActive 取消检查点：签名是 apksig 的一次阻塞调用，中途没法打断，
     *                 所以进入签名前先问一次（UI 在签名阶段把「取消」置灰并改文案）
     */
    fun convert(
        plan: ConvertPlan,
        output: File,
        isActive: () -> Boolean = { true },
        onProgress: (ConvertProgress) -> Unit = {},
    ): ConvertResult {
        // 先拒绝，不要「存在就先删」：这是 core 的公共入口，调用方传错路径就是静默删用户文件
        require(!output.exists()) { "输出文件已存在：${output.name}" }
        // 工作目录登记到 ApkTempFiles：清理方按 keep 跳过「本进程正在用」的目录
        val work = ApkTempFiles.newWorkDir(workRoot, "convert-${System.currentTimeMillis()}")
        try {
            output.parentFile?.mkdirs()
            plan.direct?.let { direct ->
                extract(plan.source, direct.path, output, 0L, direct.size.coerceAtLeast(0L)) { done, total ->
                    onProgress(ConvertProgress(ConvertStage.EXTRACT, done, total))
                }
                val info = direct.manifest
                return ConvertResult(
                    output = output,
                    outputBytes = output.length(),
                    packageName = info?.packageName,
                    versionName = info?.versionName,
                    versionCode = info?.versionCode,
                    direct = true,
                    mergedSplits = 0,
                    skippedResSplits = 0,
                    skippedFeatureSplits = 0,
                    skippedAbiSplits = 0,
                    manifestChanges = emptyList(),
                )
            }

            val base = plan.base ?: error("找不到基础包（base.apk）")
            // 磁盘预检：work 里会同时存在 base + 全部分包 + merged，签名再写一份产物 ——
            // 空间不足时只会在 FileOutputStream 上炸出 ENOSPC，用户看着像「包坏了」
            requireFreeSpace(requiredSpaceBytes(base.size, plan.merging.sumOf { it.size.coerceAtLeast(0L) }))

            // EXTRACT 的分母是外层累计大小：旧实现每个分包都从 (0, entry.size) 重新上报，
            // 5 个分包时进度条要回落 5 次
            val extractTotal = base.size.coerceAtLeast(0L) +
                plan.merging.sumOf { it.size.coerceAtLeast(0L) }
            val baseFile = File(work, "base.apk")
            var extracted = extract(plan.source, base.path, baseFile, 0L, extractTotal) { done, total ->
                onProgress(ConvertProgress(ConvertStage.EXTRACT, done, total))
            }
            val splitFiles = plan.merging.mapIndexed { index, apk ->
                File(work, "split-$index.apk").also { dest ->
                    extracted = extract(plan.source, apk.path, dest, extracted, extractTotal) { done, total ->
                        onProgress(ConvertProgress(ConvertStage.EXTRACT, done, total))
                    }
                }
            }

            val merged = File(work, "merged.apk")
            val stats = ApkMerger.merge(baseFile, splitFiles, plan.keptAbis, merged) { done, total ->
                onProgress(ConvertProgress(ConvertStage.MERGE, done, total))
            }

            onProgress(ConvertProgress(ConvertStage.SIGN, 0, 1))
            if (!isActive()) throw CancellationException("已取消转换")
            val key = keys.loadOrCreate()
            // minSdk 用合并时从 base 清单读到的值：inspect 是限量扫描（8 MB / 4096 条目），
            // 清单排在打包顺序后面就读不到，兜底猜 26 会让 minSdk < 24 的产物跳过 v1、Android 6 装不上
            val minSdk = stats.minSdk ?: ApkSignerService.CONSERVATIVE_MIN_SDK
            ApkSignerService.sign(merged, output, key, minSdk)
            onProgress(ConvertProgress(ConvertStage.SIGN, 1, 1))

            return ConvertResult(
                output = output,
                outputBytes = output.length(),
                packageName = base.manifest?.packageName,
                versionName = base.manifest?.versionName,
                versionCode = base.manifest?.versionCode,
                direct = false,
                mergedSplits = plan.merging.size,
                skippedResSplits = plan.skippedRes.size,
                skippedFeatureSplits = plan.skippedFeature.size,
                skippedAbiSplits = plan.skippedAbi.size,
                manifestChanges = stats.manifestChanges,
                // 动态功能模块并进来时，模块的资源 / 清单组件不会生效（见 ApkPlanner 里那条常量）：
                // 产物「能装」，但模块功能缺块 —— 必须在结果里如实告诉调用方（UI 只显示第一条，
                // 签名身份的告警更致命，所以排在前面）。
                warnings = listOfNotNull(
                    keys.lastWarning,
                    ApkPlanner.FEATURE_SPLIT_MERGE_WARNING
                        .takeIf { plan.merging.any { apk -> apk.kind == SplitKind.FEATURE } },
                ),
            )
        } catch (t: Throwable) {
            // 失败时不要留半个 APK（会出现在列表里，看着像成功）
            runCatching { if (output.isFile) output.delete() }
            throw t
        } finally {
            ApkTempFiles.release(work)
            runCatching { work.deleteRecursively() }
        }
    }

    /**
     * 预检 work 目录所在卷的可用空间。
     *
     * 用 [File.usableSpace] 而不是 `android.os.StatFs`：core:apk 保持纯 JVM（本地单测里
     * StatFs 全是默认值 0，会把每次转换都判成空间不足）。取不到（返回 0，例如某些网络卷）就不拦。
     */
    private fun requireFreeSpace(neededBytes: Long) {
        val available = runCatching { workRoot.usableSpace }.getOrDefault(0L)
        if (available <= 0L) return
        if (neededBytes > available) {
            throw IllegalStateException(insufficientSpaceMessage(neededBytes, available))
        }
    }

    /**
     * 从压缩包里取出一个 APK 写到 [dest]。
     *
     * @param doneStart 外层累计已完成字节（多个分包共用同一个分母，进度才不会回落）
     * @param total     外层累计总字节（<= 0 时退回单条目的声明大小）
     * @return 累计已完成字节
     */
    private fun extract(
        bundleFile: File,
        path: String,
        dest: File,
        doneStart: Long,
        total: Long,
        onProgress: (Long, Long) -> Unit,
    ): Long {
        ZipFile(bundleFile).use { zip ->
            val entry = zip.getEntry(path) ?: error("压缩包里找不到 $path")
            // 条目声明的大小也可能撒谎：给一个上限，超了按「声明大小异常」报，别把共用 cache 塞满
            val budget = extractBudget(entry.size, entry.compressedSize)
            val denominator = if (total > 0L) total else entry.size.coerceAtLeast(1L)
            var done = doneStart
            var written = 0L
            try {
                zip.getInputStream(entry).use { input ->
                    dest.outputStream().buffered(512 * 1024).use { out ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            written += n
                            if (written > budget) {
                                throw IllegalArgumentException(
                                    "条目声明大小异常：$path 解压超过 ${megabytes(budget)} MB 上限",
                                )
                            }
                            done += n
                            onProgress(done, denominator)
                        }
                    }
                }
            } catch (t: Throwable) {
                // 超限 / 中断都会留下半个文件，先删掉再抛（外层还会整目录删一次）
                runCatching { if (dest.isFile) dest.delete() }
                throw t
            }
            return done
        }
    }
}
