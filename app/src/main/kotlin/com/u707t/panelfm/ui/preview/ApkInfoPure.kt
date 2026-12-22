package com.u707t.panelfm.ui.preview

import com.u707t.panelfm.core.apk.SignatureSchemes
import com.u707t.panelfm.core.common.sha256Hex

// ================================================================================================
// 「APK 详细信息」整页的**纯逻辑**（无 Android / Compose 依赖，`ApkInfoPureTest` 直接锁）：
//  - apkCertSummaryLabel：签名摘要与结构判定互相兜底（API 26/27 上系统读不到证书时不再谎报「未签名」）
//  - digestCacheKey / parseDigestCache：校验值的缓存键与解析（打开同一个包不再重算）
//  - permissionRows：权限清单去重 + 排序 + 短名/全名/系统标记
// 界面与 PackageManager 那一半在 ApkInfoScreen.kt。
// ================================================================================================

/**
 * 「签名」一行的证书摘要。
 *
 * ⚠️ 系统给的摘要为空时**不能直接说「未签名」**：API 26/27 上 `PackageInfo.signatures`
 * 只有请求了 `PackageManager.GET_SIGNATURES` 才会填充，漏掉这个 flag 就会把已签名的包
 * 报成「未签名」（而且与对话框版 `ApkInfoRows` 的「签名状态 V1 + V2 + V3」自相矛盾）。
 *
 * 现在两条信息互为兜底：结构判定（[SignatureSchemes]，与对话框同一套 `ApkSignatures.detect`）
 * 说「有签名」而系统摘要缺失时，说明是**系统读不到证书**，不是没签名。
 */
internal fun apkCertSummaryLabel(certDigest: String?, schemes: SignatureSchemes): String = when {
    !certDigest.isNullOrBlank() -> certDigest
    !schemes.any -> SignatureSchemes.UNSIGNED
    else -> "证书读取失败（方案 ${schemes.label()}）"
}

/**
 * 校验值缓存的键：**长度 + 修改时间 + 路径指纹**。
 *
 * ⚠️ 路径指纹不能省。只用「长度 + 修改时间」时，同批解压 / 同一秒拷贝出来的两个**不同** APK
 * 会得到同一个键 —— 用户点开 A 却看到 B 的 MD5/SHA-256，这是「显示错数据」，比慢得多严重。
 * 三个字段一起看，误命中要求「不同路径 + 同长度 + 同 mtime」，实际不可达。
 *
 * 用十六进制拼修改时间：负数（老文件 / 时钟回拨）也不会带出 `-` 之外的字符（`-` 文件名安全）。
 */
internal fun digestCacheKey(length: Long, lastModified: Long, path: String): String =
    "digest-$length-${lastModified.toString(16)}-${pathHash(path)}"

/** 路径指纹（SHA-256 前 4 字节 = 8 个十六进制字符）：只用来区分「同长度同 mtime 的不同文件」 */
private fun pathHash(path: String): String = sha256Hex(path.toByteArray(Charsets.UTF_8), takeBytes = 4)

/** 校验值进度回调的字节粒度 */
internal const val DIGEST_REPORT_STEP_BYTES = 1L * 1024 * 1024

/**
 * 校验值进度回调的**时间**粒度（50ms ≈ 最多 20 次/秒）。
 *
 * 只按字节节流不够：本地 / SSD 上一次 1 MB 读只要几毫秒，几百 MB 的包会每秒写上千次
 * Compose 状态（每次都要重组那一行）—— 用户看不出差别，只是白烧电。
 */
internal const val DIGEST_REPORT_MIN_NANOS = 50L * 1000 * 1000

/**
 * 这一拍该不该回调进度（纯函数）：**字节与时间都满足**才报，收尾那一次由调用方无条件报。
 *
 * @param bytesSinceReport 距上次回调已读字节
 * @param nanosSinceReport 距上次回调经过的纳秒（`System.nanoTime()` 差值）
 */
internal fun shouldReportDigestProgress(
    bytesSinceReport: Long,
    nanosSinceReport: Long,
    minBytes: Long = DIGEST_REPORT_STEP_BYTES,
    minNanos: Long = DIGEST_REPORT_MIN_NANOS,
): Boolean = bytesSinceReport >= minBytes && nanosSinceReport >= minNanos

/**
 * 解析缓存的校验值文件（两行：MD5 32 位、SHA-256 64 位，十六进制）。
 *
 * 任何不合格（行数不对 / 长度不对 / 有非十六进制字符）都返回 null = 当作缓存未命中，
 * 绝不把半个值显示出去 —— 校验值这种东西宁可重算。
 */
internal fun parseDigestCache(text: String): Pair<String, String>? {
    val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    if (lines.size != 2) return null
    val md5 = lines[0]
    val sha = lines[1]
    if (!isHexOfLength(md5, 32) || !isHexOfLength(sha, 64)) return null
    return md5.lowercase() to sha.lowercase()
}

/** digest 缓存目录里的一条记录（清理判定的输入：只有名字与 mtime，不碰文件内容） */
internal data class DigestCacheEntry(val name: String, val lastModified: Long)

/** 缓存文件数上限：一台机器上同时存在 200 个不同版本的 APK 已经很极端了 */
internal const val DIGEST_CACHE_MAX_FILES = 200

/** 缓存最长保留 30 天：更早的校验值基本不会再被用到 */
internal const val DIGEST_CACHE_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000

/**
 * digest 缓存该删哪些文件（**纯函数**，`ApkInfoPureTest` 直接锁）。
 *
 * 校验值缓存每份约 100 字节，但永不回收也是债：拷来拷去的 APK 会在 `cache/apk-digest` 里
 * 堆出成百上千个小文件。这里只回答「删哪几个」，IO 在 `ApkInfoScreen.sweepDigestCache`。
 *
 * 两条规则（任一命中即删）：
 *  1. **超龄**：`now - mtime > maxAgeMs`；
 *  2. **超量**：剩下的文件数超过 `maxFiles` 时，按 mtime **从旧到新**删，只留最新的那些。
 *
 * `keepNames` 里的文件**永不删**（本进程刚写进去的那份，哪怕它看起来超龄 ——
 * 设备时钟回拨时 mtime 可能比 now 还大，也可能是一份旧文件刚被重写）。
 */
internal fun digestCacheEvictions(
    entries: List<DigestCacheEntry>,
    now: Long,
    keepNames: Set<String> = emptySet(),
    maxFiles: Int = DIGEST_CACHE_MAX_FILES,
    maxAgeMs: Long = DIGEST_CACHE_MAX_AGE_MS,
): List<String> {
    val kept = entries.filter { it.name in keepNames }.map { it.name }.toSet()
    val candidates = entries.filter { it.name !in kept }
    val expired = candidates.filter { now - it.lastModified > maxAgeMs }
    val fresh = candidates.filter { now - it.lastModified <= maxAgeMs }
    // keepNames 也占名额：本进程刚写的 + 保留的新文件 一起不超过 maxFiles
    val room = (maxFiles - kept.size).coerceAtLeast(0)
    val excess = fresh.sortedByDescending { it.lastModified }.drop(room)
    return (expired + excess).map { it.name }.distinct().sorted()
}

private fun isHexOfLength(value: String, length: Int): Boolean =
    value.length == length && value.all { it.isHexDigit() }

private fun Char.isHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/** 权限清单的一行：短名给眼睛、全名给辨识、`system` 给「系统」标记。 */
internal data class PermissionRow(
    /** 完整权限名（`android.permission.INTERNET`） */
    val full: String,
    /** 最后一段（`INTERNET`） */
    val short: String,
    /** 系统权限（`android.permission.` 前缀）→ 界面上标「系统」 */
    val system: Boolean,
)

/**
 * 权限清单的展示行（纯函数）。
 *
 * 旧实现按包内声明顺序直接 `substringAfterLast('.')`：既没有排序，又把
 * `com.google.android.c2dm.permission.RECEIVE` 显示成 `RECEIVE` ——
 * 和别的包里的同名权限完全分不开（用户看到的"权限只显示最后一段"）。
 * 现在只用短名打头，全名跟在后面（灰色、单行省略），系统权限另有标记。
 */
internal fun permissionRows(
    permissions: List<String>,
    systemPrefix: String = "android.permission.",
): List<PermissionRow> = permissions
    .asSequence()
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .distinct()
    .map {
        PermissionRow(
            full = it,
            short = it.substringAfterLast('.'),
            system = it.startsWith(systemPrefix),
        )
    }
    // 系统权限在前（用户先关心"它能动系统的什么"），同组内按全名排序 → 每次打开顺序都一致
    .sortedWith(compareByDescending<PermissionRow> { it.system }.thenBy { it.full.lowercase() })
    .toList()
