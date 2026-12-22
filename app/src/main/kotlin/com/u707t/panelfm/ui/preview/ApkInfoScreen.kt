package com.u707t.panelfm.ui.preview

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.toHex
import com.u707t.panelfm.core.ui.ErrorState
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.core.ui.HSeparator
import com.u707t.panelfm.core.ui.LoadingState
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.core.vfs.FileMetadata
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.u707t.panelfm.ui.browser.checksumNow
import com.u707t.panelfm.core.apk.ApkSignatures
import com.u707t.panelfm.core.apk.SignatureSchemes
import com.u707t.panelfm.core.ui.ThinProgressBar

/**
 * APK 信息查看（**只读，非逆向**；复刻 MT 的「APK 信息」入口）：
 *  - 通过系统 PackageManager 解析 APK 归档（getPackageArchiveInfo），不自己解 dex/arsc；
 *  - 展示：图标 / 应用名 / 包名 / 版本 / SDK 要求 / 权限 / 大小 / 签名摘要 / MD5·SHA-256；
 *  - 远程 APK 先缓存到本地再解析（PackageManager 只接受文件路径）。
 */
@Composable
fun ApkInfoScreen(container: AppContainer, item: FileMetadata, onBack: () -> Unit) {
    val context = LocalContext.current
    var info by remember(item.uri) { mutableStateOf<ApkSummary?>(null) }
    var error by remember(item.uri) { mutableStateOf<String?>(null) }
    var checksums by remember(item.uri) { mutableStateOf<Pair<String?, String?>?>(null) }
    /**
     * 当前阶段文案（远端包要先把整包下到本地，几十 MB 时不给文案就是「卡住了」）。
     *
     * 由 [com.u707t.panelfm.ui.browser.materializeApk] 的 `onStage` 在 IO 线程回调：
     * Compose 的 snapshot 写入是线程安全的，读只发生在组合线程。
     */
    var stage by remember(item.uri) { mutableStateOf<String?>(null) }
    /** 校验值进度（0..1）；null = 还没开始 / 已结束 */
    var digestProgress by remember(item.uri) { mutableStateOf<Float?>(null) }

    LaunchedEffect(item.uri) {
        var materialized: File? = null
        try {
            info = withContext(Dispatchers.IO) {
                stage = if (item.uri.scheme == "local") "正在解析安装包…" else "正在缓存远端安装包…"
                val file = com.u707t.panelfm.ui.browser.materializeApk(
                    container = container,
                    item = item,
                    onStage = { stage = it },
                )
                materialized = file
                // .apks / .xapk / .apkm：整页详情同样要解析 base.apk，
                // 否则 PackageManager 拿到一个 zip 会直接「不是有效的 APK」
                val apk = if (com.u707t.panelfm.ui.browser.isApkBundleName(item.name)) {
                    com.u707t.panelfm.ui.browser.extractBundleBaseApk(container, file) { stage = it }
                } else {
                    file
                }
                val pm = context.packageManager
                // ⚠️ `GET_SIGNATURES` 必须**无条件**带上：API 26/27 上 `PackageInfo.signatures`
                // 只有请求了它才会填充（minSdk=26，这条路径真的会走到）。漏了它，已签名的包
                // 会被报成「未签名」，还和对话框版的「签名状态 V1 + V2 + V3」自相矛盾。
                // 对 ≥28 无害（那边的正主是 GET_SIGNING_CERTIFICATES）。
                @Suppress("DEPRECATION")
                val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNATURES or
                    (if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0)
                @Suppress("DEPRECATION")
                val pkg = pm.getPackageArchiveInfo(apk.absolutePath, flags)
                    ?: throw IllegalStateException("不是有效的 APK 文件（解析失败）")
                pkg.applicationInfo?.let { ai ->
                    ai.sourceDir = apk.absolutePath
                    ai.publicSourceDir = apk.absolutePath
                }
                // 签名方案：与对话框版同一套结构判定（ApkSignatures.detect），两处结论必须一致
                val schemes = runCatching { ApkSignatures.detect(apk) }.getOrDefault(SignatureSchemes.NONE)
                ApkSummary(
                    label = pkg.applicationInfo?.let { pm.getApplicationLabel(it).toString() } ?: "（未知）",
                    icon = runCatching { pkg.applicationInfo?.let { pm.getApplicationIcon(it).toBitmap(96, 96).asImageBitmap() } }.getOrNull(),
                    packageName = pkg.packageName.ifBlank { "—" },
                    versionName = pkg.versionName ?: "—",
                    versionCode = if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else @Suppress("DEPRECATION") pkg.versionCode.toLong(),
                    minSdk = pkg.applicationInfo?.minSdkVersion ?: 0,
                    targetSdk = pkg.applicationInfo?.targetSdkVersion ?: 0,
                    compileSdk = if (Build.VERSION.SDK_INT >= 31) pkg.applicationInfo?.compileSdkVersion ?: 0 else 0,
                    permissions = pkg.requestedPermissions?.toList() ?: emptyList(),
                    size = file.length(),
                    signer = apkCertSummaryLabel(certDigestSummary(pkg), schemes),
                    signerSchemes = schemes.label(),
                    abis = runCatching {
                        java.util.zip.ZipFile(apk).use { z ->
                            z.entries().asSequence().mapNotNull { e ->
                                val parts = e.name.split('/')
                                if (parts.size >= 3 && parts[0] == "lib") parts[1] else null
                            }.distinct().sorted().toList()
                        }
                    }.getOrDefault(emptyList()),
                    installLocation = pkg.installLocation,
                    debuggable = (pkg.applicationInfo?.flags ?: 0) and
                        android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0,
                )
            }
        } catch (e: CancellationException) {
            // 退出页面 / 换文件时不该把取消吞成「读取 APK 失败」
            throw e
        } catch (e: Exception) {
            error = e.message ?: "读取 APK 失败"
        }
        // 校验值：直接对**已落地的文件**算一次（一次读取同时求出 MD5 / SHA-256）。
        // 旧的 checksumNow(item.uri) 会从源头再读两遍 —— 远程 APK 等于下载 3 次
        // （2026-10-08 重审 §2）；算法与输出格式与「工具 → 校验值」保持一致。
        val local = materialized
        try {
            checksums = if (local != null) {
                digestForFile(container, local) { done, total ->
                    // 大包要读几百 MB，没进度就是「卡住了」；同时这里也是取消检查点
                    digestProgress = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
                }
            } else {
                container.browser.checksumNow(item.uri, "MD5") to
                    container.browser.checksumNow(item.uri, "SHA-256")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            checksums = null
        } finally {
            digestProgress = null
        }
    }

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(
            title = item.name,
            subtitle = if (com.u707t.panelfm.ui.browser.isApkBundleName(item.name)) {
                "APK 详细信息（取自 base.apk）"
            } else {
                "APK 详细信息"
            },
            onBack = onBack,
        )

        when {
            error != null -> ErrorState("APK 信息读取失败：$error")
            // 远端整包下载期间显示真实阶段（旧实现只显示「正在解析 APK…」，几十 MB 的包看起来就是卡死）
            info == null -> LoadingState(stage ?: "正在解析 APK…")
            else -> {
                val s = info!!
                LazyColumn(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    item { Header(s) }
                    item { ApkDetailRow("包名", s.packageName) }
                    item { ApkDetailRow("版本", "${s.versionName}（versionCode ${s.versionCode}）") }
                    item { ApkDetailRow("SDK", "最低 ${s.minSdk} · 目标 ${s.targetSdk}" + if (s.compileSdk > 0) " · 编译 ${s.compileSdk}" else "") }
                    item { ApkDetailRow("大小", Fmt.size(s.size)) }
                    item {
                        ApkDetailRow(
                            "ABI",
                            if (s.abis.isEmpty()) "无 native 库" else s.abis.joinToString(" / "),
                        )
                    }
                    item {
                        ApkDetailRow(
                            "安装位置",
                            when (s.installLocation) {
                                1 -> "内部存储"
                                2 -> "外部存储"
                                else -> "自动"
                            } + if (s.debuggable) " · 可调试" else "",
                        )
                    }
                    item { ApkDetailRow("签名", s.signer) }
                    item { ApkDetailRow("签名方案", s.signerSchemes) }
                    val progress = digestProgress
                    when {
                        checksums != null -> {
                            val (md5, sha) = checksums!!
                            md5?.let { item { ApkDetailRow("MD5", it) } }
                            sha?.let { item { ApkDetailRow("SHA-256", it) } }
                        }
                        progress != null -> item {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                                Text(
                                    "正在计算校验值… ${(progress * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                ThinProgressBar(progress, modifier = Modifier.padding(top = 5.dp))
                            }
                        }
                    }
                    item {
                        Text(
                            "权限（${s.permissionLines.size}）",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(start = 14.dp, top = 12.dp, bottom = 4.dp),
                        )
                    }
                    if (s.permissionLines.isEmpty()) {
                        item {
                            Text(
                                "该 APK 未申请任何权限",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                            )
                        }
                    } else {
                        items(s.permissionLines.size) { index ->
                            PermissionLine(s.permissionLines[index])
                        }
                    }
                    item { Box(Modifier.padding(bottom = 20.dp)) }
                }
            }
        }
    }
}

private data class ApkSummary(
    val label: String,
    val icon: androidx.compose.ui.graphics.ImageBitmap?,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val minSdk: Int,
    val targetSdk: Int,
    val compileSdk: Int,
    val permissions: List<String>,
    val size: Long,
    /** 证书摘要（SHA-256 前 16 位）；读不到证书时是解释文案，而不是「未签名」 */
    val signer: String,
    /** 签名方案（`V1 + V2 + V3` / `未签名`）：与对话框版 `ApkInfoRows` 同一套 `ApkSignatures.detect` */
    val signerSchemes: String,
    /** APK 内含的 ABI（`lib/<abi>/` 目录）；空 = 纯 Java / 未打包 native */
    val abis: List<String>,
    /** 0 自动 / 1 内部存储 / 2 外部存储（PackageInfo.installLocation） */
    val installLocation: Int,
    val debuggable: Boolean,
) {
    /** 权限清单的展示行（去重 + 排序 + 短名/系统标记；纯函数见 [permissionRows]） */
    val permissionLines: List<PermissionRow> get() = permissionRows(permissions)
}

/**
 * 一行权限：短名打头（单行省略）+ 灰色全名（可分辩同名权限）+ 系统权限标「系统」。
 *
 * 旧实现只显示 `substringAfterLast('.')`：一个屏幕上可能出现好几个 `RECEIVE`，
 * `com.google.android.c2dm.permission.RECEIVE` 与 `android.permission.RECEIVE_BOOT_COMPLETED`
 * 在用户眼里完全一样。
 */
@Composable
private fun PermissionLine(row: PermissionRow) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "· ${row.short}",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            row.full,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(start = 8.dp),
        )
        if (row.system) {
            Text(
                "系统",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

@Composable
private fun Header(s: ApkSummary) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (s.icon != null) {
            Image(
                bitmap = s.icon,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(14.dp)),
            )
        } else {
            Box(
                Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) { Text(s.label.take(1), style = MaterialTheme.typography.titleLarge) }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(s.label, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                s.packageName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    HSeparator()
}

/**
 * 详情页的一行：只是给共享的 [com.u707t.panelfm.ui.browser.InfoRow] 绑上「整页档」参数
 * （等宽值、3 行上限）—— 实现只有一份，见 DialogsInput.kt。
 */
@Composable
private fun ApkDetailRow(label: String, value: String) = com.u707t.panelfm.ui.browser.InfoRow(
    label = label,
    value = value,
    labelWidth = 76.dp,
    labelStyle = MaterialTheme.typography.labelMedium,
    valueStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
    maxLines = 3,
    verticalPadding = 6.dp,
)

/**
 * 证书摘要（SHA-256 前 16 位）；读不到返回 null。非逆向：直接读 PackageManager 的签名信息。
 *
 * `<28` 读 `signatures`（**需要 `GET_SIGNATURES` flag**，见 [ApkInfoScreen] 里的 flags 注释），
 * `>=28` 读 `signingInfo`。这里**不**判断「未签名」—— 那要结合结构判定，
 * 见 [apkCertSummaryLabel]：系统读不到证书 ≠ 包没签名。
 */
private fun certDigestSummary(pkg: PackageInfo): String? = runCatching {
    // 括号不能省：`if (...) a else b ?: return null` 的 elvis 只会绑定到 else 分支
    val infos = (if (Build.VERSION.SDK_INT >= 28) {
        pkg.signingInfo?.apkContentsSigners
    } else {
        @Suppress("DEPRECATION") pkg.signatures
    }) ?: return null
    infos.firstOrNull()?.let { sig ->
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val digest = md.digest(sig.toByteArray())
        "SHA-256: " + digest.toHex().take(16) + "…"
    }
}.getOrNull()

/**
 * 校验值：**先看缓存**，没有再算一遍并写回（`cache/apk-digest/digest-<长度>-<mtime>-<路径指纹>.txt`）。
 *
 * 为什么值得缓存：APK 动辄几十上百 MB，每次点开都从头读一遍既费电又拖慢首屏。
 * 键必须带上路径指纹，只用「长度 + 修改时间」会让两个不同的包共用一份校验值
 * （见 [digestCacheKey]）。
 */
private suspend fun digestForFile(
    container: AppContainer,
    file: File,
    onProgress: (Long, Long) -> Unit,
): Pair<String, String> = withContext(Dispatchers.IO) {
    // 缓存的读 / 写也在 IO 上：主线程只负责把进度画出来
    val dir = File(container.appDirs.cacheDir, DIGEST_CACHE_SUBDIR).apply { runCatching { mkdirs() } }
    val cache = File(dir, digestCacheKey(file.length(), file.lastModified(), file.absolutePath) + ".txt")
    readDigestCache(cache)?.let { return@withContext it }
    val digests = fileDigests(file, onProgress)
    writeDigestCache(cache, digests)
    // 顺手清一次（每份约 100 字节，但拷来拷去会堆出成百上千个小文件）
    sweepDigestCache(dir, keep = cache)
    digests
}

/** 读缓存；文件不在 / 内容不合格式 → null（当作未命中，绝不显示半个值） */
private fun readDigestCache(file: File): Pair<String, String>? =
    runCatching { if (file.isFile) parseDigestCache(file.readText()) else null }.getOrNull()

/** 写缓存：先写 `.part` 再改名（中途被杀不会留下一个「看着像命中」的半截文件） */
private fun writeDigestCache(file: File, digests: Pair<String, String>) {
    runCatching {
        val tmp = File(file.parentFile, file.name + ".part")
        tmp.writeText("${digests.first}\n${digests.second}\n")
        if (!tmp.renameTo(file)) tmp.delete()
    }
}

/**
 * digest 缓存的轻量清理：**IO 只在这里**，判定逻辑是纯函数 [digestCacheEvictions]（有单测）。
 *
 * 只在写缓存之后跑（写 = 缓存正在变多），失败一律忽略 —— 清不掉几个缓存文件不值得影响读包。
 * `keep` 是刚写好的那份：设备时钟回拨时它的 mtime 可能显得很旧，纯函数里由 `keepNames` 兜住。
 */
private fun sweepDigestCache(dir: File, keep: File) {
    val files = runCatching { dir.listFiles() }.getOrNull() ?: return
    if (files.isEmpty()) return
    val entries = files.map { f -> DigestCacheEntry(f.name, runCatching { f.lastModified() }.getOrDefault(0L)) }
    val doomed = digestCacheEvictions(
        entries = entries,
        now = System.currentTimeMillis(),
        keepNames = setOf(keep.name),
    )
    doomed.forEach { name -> runCatching { File(dir, name).delete() } }
}

/** 校验值计算的读块大小（256 KB：一次读满，内存可控） */
private const val DIGEST_BUFFER_BYTES = 256 * 1024

/**
 * 校验值缓存目录：**不能**与物化 APK 共用 `cache/apk`。
 *
 * 那里每次物化都会 `sweepStaleFiles(dir, keep = target)` 清掉超龄文件 —— digest 文本会被顺手
 * 删掉（命中率归零）；而且 `file_paths.xml` 把 `cache/apk` 纳入了可分享路径，
 * 校验值文本没有理由被外部应用看到。单独一个子目录，两个问题一起消失。
 */
private const val DIGEST_CACHE_SUBDIR = "apk-digest"

/**
 * 对本地文件一次性读完，同时计算 MD5 与 SHA-256（小写十六进制）。
 *
 * 与「工具 → 校验值」（BrowserController.checksumNow）的算法与输出格式一致；
 * 区别只是数据源是**已落地的本地文件**，避免远程包被重复下载（2026-10-08 重审 §2）。
 *
 * @param onProgress 已读 / 总字节；**字节与时间双阈值**（见 [shouldReportDigestProgress]），
 *   结束时必报一次（小于 1 MB 的文件也不会一次都不报）
 */
private suspend fun fileDigests(
    file: File,
    onProgress: (read: Long, total: Long) -> Unit = { _, _ -> },
): Pair<String, String> = withContext(Dispatchers.IO) {
    val context = currentCoroutineContext()
    val md5 = java.security.MessageDigest.getInstance("MD5")
    val sha = java.security.MessageDigest.getInstance("SHA-256")
    val total = file.length()
    var read = 0L
    var sinceReport = 0L
    var lastReportNanos = System.nanoTime()
    file.inputStream().use { ins ->
        val buf = ByteArray(DIGEST_BUFFER_BYTES)
        while (true) {
            // 每块先看是否已被取消：退出页面后不该继续把远端大包（或几百 MB 的包）读完
            context.ensureActive()
            val n = ins.read(buf)
            if (n < 0) break
            md5.update(buf, 0, n)
            sha.update(buf, 0, n)
            read += n
            sinceReport += n
            // 字节 + 时间双阈值：本地 SSD 上「每 1 MB 报一次」等于每秒上千次 Compose 状态写
            val now = System.nanoTime()
            if (shouldReportDigestProgress(sinceReport, now - lastReportNanos)) {
                sinceReport = 0
                lastReportNanos = now
                onProgress(read, total)
            }
        }
    }
    // 收尾必报一次：小于 1 MB 的文件中途不会报，最后这拍把进度补满再清空
    onProgress(read, total)
    md5.digest().toHex() to sha.digest().toHex()
}
