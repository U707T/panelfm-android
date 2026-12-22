package com.u707t.panelfm.ui.editor

import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.TextEncodings
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/*
 * 编辑器文件层的读写基础设施（与 Compose 无关，可单测）。
 *
 * v2.0.16 起**不再有只读分段浏览**：文本文件一律整篇读进编辑器（可编辑，NP / MT 同款），
 * 大文件靠两层兜底——
 *  1. 超过 [AUTO_FLUENT_BYTES] 自动开「流畅模式」（关语法高亮 / 当前行 / 括号高亮）；
 *  2. 超过 [OPEN_CONFIRM_BYTES] 先确认；超过 [OPEN_LIMIT_BYTES] 直接拒绝（保护内存）。
 * 判定收敛在纯函数 [editorOpenPlan] 里（回归测试 `EditorOpenPlanTest`）。
 */

/** 超过这个大小自动开启流畅模式（MT 的「自动开启流畅模式阀值」同款语义） */
internal const val AUTO_FLUENT_BYTES = 2L * 1024 * 1024

/** 超过这个大小，打开前先确认（大文件可能占内存 / 卡一下） */
internal const val OPEN_CONFIRM_BYTES = 16L * 1024 * 1024

/** 打开上限：超过直接拒绝（整篇进内存 + sora 的文档模型，再大就有 OOM 风险） */
internal const val OPEN_LIMIT_BYTES = 64L * 1024 * 1024

/** 语法高亮字符上限（超过则退化为纯文本，保证输入流畅） */
internal const val HL_MAX_CHARS = 640_000

/** 打开大文件时的处理档位。 */
internal enum class EditorOpenDecision { OPEN, CONFIRM, REFUSE }

/** [editorOpenPlan] 的结论：[autoFluent] = 这次打开要不要自动开流畅模式。 */
internal data class EditorOpenPlan(val decision: EditorOpenDecision, val autoFluent: Boolean)

/**
 * 按文件大小决定「怎么打开」（纯函数，可单测；阈值见上面三个常量）。
 *
 * 为什么不再只读分段：分段浏览对用户来说等于「大文件打不开 / 改不了」，
 * NP 与 MT 都是直接进编辑器（大文件关高亮 + 手动「流畅模式」），这里对齐它们；
 * 内存保护只留一条很粗的线（[OPEN_LIMIT_BYTES]），而不是 2 MB 就锁死。
 */
internal fun editorOpenPlan(size: Long): EditorOpenPlan = when {
    size > OPEN_LIMIT_BYTES -> EditorOpenPlan(EditorOpenDecision.REFUSE, autoFluent = false)
    size > OPEN_CONFIRM_BYTES -> EditorOpenPlan(EditorOpenDecision.CONFIRM, autoFluent = true)
    size > AUTO_FLUENT_BYTES -> EditorOpenPlan(EditorOpenDecision.OPEN, autoFluent = true)
    else -> EditorOpenPlan(EditorOpenDecision.OPEN, autoFluent = false)
}

/**
 * 读至多 [max] 字节；**流里还有更多数据时返回 null**（不能把截断文本当全文）。
 *
 * 为什么返回值必须是可空：调用方（[readWholeText]）会把它当「整篇文本」灌进编辑器，
 * 用户改完一保存就把大文件写成了前 64 MB —— 静默数据丢失。多读 1 个字节即可区分
 * 「正好 max」与「超过 max」，比事后比较文件大小可靠（远端 VFS 的 size 可能是 -1 / 会变动）。
 */
internal suspend fun readAtMost(
    vfs: VirtualFileSystem,
    uri: VfsUri,
    max: Long,
): ByteArray? = withContext(Dispatchers.IO) {
    val reader = vfs.openRead(uri)
    try {
        readUpTo(max) { buf, off, len -> reader.read(buf, off, len) }
    } finally {
        runCatching { reader.close() }
    }
}

/**
 * [readAtMost] 的纯读取逻辑（用 lambda 代替流，便于单测）：
 * 循环直到读完 / 超过 [max]；超过返回 null。
 *
 * 实现已收敛到 `core.common.readBounded`（预览 / EPUB 也用它，三处不再各写一份）。
 */
internal suspend fun readUpTo(max: Long, read: suspend (ByteArray, Int, Int) -> Int): ByteArray? =
    com.u707t.panelfm.core.common.readBounded(max, read)

/** 保存结果（v2.0.15：保存路径从「回调里拼文案」改为「返回结构 + 纯函数出文案」，便于单测）。 */
internal data class SaveOutcome(
    val ok: Boolean,
    /** 实际写入的编码（无法表示时可能已回退 UTF-8） */
    val charset: String = "",
    val bytes: Int = 0,
    /** 「保存时自动 .bak 备份」的备份文件名；未开启 / 失败为 null */
    val backupName: String? = null,
    val backupFailed: Boolean = false,
    val error: String? = null,
)

/**
 * 保存：[text] 按 [charset] 编码写回（BOM 重建 / 无法表示字符回退见 `TextEncodings.encode`），
 * 备份先做且成败都进返回结果；会话断开时自动重连一次（与其余入口一致）。
 *
 * 只回结果、不碰 UI：状态栏文案由 [saveStatusText] 出（纯函数，可单测）。
 */
internal suspend fun saveText(
    container: AppContainer,
    uri: VfsUri,
    text: String,
    charset: String,
    originalMode: Int?,
): SaveOutcome {
    return try {
        val vfs = container.resolveSession(uri) ?: throw IllegalStateException("会话不可用")
        // MT「保存文件时自动将原文件重命名为 .bak 备份文件」：备份先做，且必须能看见成败
        val backupEnabled = container.settings.value.backupOnSave
        var encodedCharset = charset
        var encodedBytes = 0
        var backupName: String? = null
        withContext(Dispatchers.IO) {
            // 编码要把整篇重新拼成字节（UTF-16/32 还要加 BOM）：大文本在主线程做会把输入卡住，
            // 所以和写盘一起放进 IO（v2.8.8，审计「保存路径同类问题」）。
            val encoded = TextEncodings.encode(text, charset)
            encodedCharset = encoded.charset
            encodedBytes = encoded.bytes.size
            val bytes = encoded.bytes
            backupName = if (backupEnabled) backupBeforeSave(vfs, uri) else null
            val writer = vfs.openWrite(uri, size = bytes.size.toLong(), offset = 0L)
            try {
                writer.write(bytes, 0, bytes.size)
                writer.commit()
            } catch (e: Exception) {
                // 失败必须收尾：FTP 不清理会连控制锁一起泄漏（会话死锁）；WebDAV / S3 会遗留
                // .part / 未完成分片；SFTP / SMB 会泄漏句柄。abort 只清临时物、不动目标文件。
                runCatching { writer.abort() }
                throw e
            } finally {
                runCatching { writer.close() }
            }
            // 保留原有权限（本地/SFTP/FTP 支持 chmod 时）
            if (originalMode != null && vfs.capabilities.permissions) {
                runCatching { vfs.setPermissions(uri, originalMode) }
            }
        }
        SaveOutcome(
            ok = true,
            charset = encodedCharset,
            bytes = encodedBytes,
            backupName = backupName,
            backupFailed = backupEnabled && backupName == null,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        // 整篇编码 / 写盘也可能 OOM（Error）：保存失败要变成状态栏提示，而不是闪退
        SaveOutcome(ok = false, error = saveFailureReason(t, text.length))
    }
}

/** 保存结果 → 状态栏文案（纯函数；「转存自 …」「备份失败」都由这里说清楚）。 */
internal fun saveStatusText(outcome: SaveOutcome, requestedCharset: String): String {
    if (!outcome.ok) return "保存失败：${outcome.error}"
    val transcoded = if (outcome.charset != requestedCharset) "·转存自 $requestedCharset" else ""
    val backupNote = when {
        outcome.backupName != null -> "，原文件已备份为 ${outcome.backupName}"
        outcome.backupFailed -> "；⚠️ 备份失败（本次未生成备份）"
        else -> ""
    }
    return "已保存（${outcome.charset}$transcoded，${outcome.bytes} 字节$backupNote）"
}

/**
 * 整篇读取（首次装载 / 重新加载）。
 *
 * [charset] == null → 走 `TextEncodings.decode` 的自动识别；
 * 指定编码（NP 的「指定编码重新加载」）时**不猜**，直接按该编码解（BOM 存在则剥离）。
 *
 * **超过 [max] 返回 null**（打开时会再报「文件过大」，见 [editorOpenPlan]）——
 * 宁可明确拒绝，也不能把截断的前 N MB 当全文交给用户编辑。
 */
internal suspend fun readWholeText(
    vfs: VirtualFileSystem,
    uri: VfsUri,
    charset: String?,
    max: Long = OPEN_LIMIT_BYTES,
): TextEncodings.Decoded? = withContext(Dispatchers.IO) {
    val bytes = readAtMost(vfs, uri, max) ?: return@withContext null
    if (charset == null) TextEncodings.decode(bytes)
    else TextEncodings.Decoded(charset, TextEncodings.decodeWith(charset, bytes))
}

/**
 * 保存前判定「文件是否已被外部改动」（四态，纯函数见 [externalChangeSince]）。
 *
 * 旧实现叫 `fileChangedSince(before, now): Boolean`，把 `now == null`（**stat 失败或文件没了**）
 * 一律当成「变过」：断网 / 权限不足时每次保存都多弹一次「被其他程序修改过」，
 * 真正被删除时又不说「文件没了、保存会重建它」。现在分成
 * 未变 / 变了 / 已不存在 / 无法确认 四态，调用方按 [saveGuardFor] 出文案。
 */
internal fun externalChangeSince(before: FileMetadata, probe: StatProbe): ExternalChange =
    externalChangeSince(before.size, before.lastModified, probe)

/**
 * 保存前重新取一次元数据，并区分「取不到」与「确实不存在」。
 *
 * 为什么不再用 `runCatching{...}.getOrNull()`：那样会把「断连 / 权限 / 超时」和
 * 「文件被删」压成同一个 null，保存前的提示只能靠猜（见 [StatProbe]）。
 */
internal suspend fun probeStat(container: AppContainer, uri: VfsUri): StatProbe = try {
    withContext(Dispatchers.IO) {
        val vfs = container.resolveSession(uri) ?: return@withContext StatProbe.Unknown("会话不可用")
        val meta = vfs.stat(uri)
        StatProbe.Available(meta.size, meta.lastModified)
    }
} catch (e: CancellationException) {
    throw e
} catch (e: com.u707t.panelfm.core.vfs.VfsException.NotFound) {
    // 协议明确回答「不存在」：文件被删除 / 移动
    StatProbe.Missing
} catch (t: Throwable) {
    StatProbe.Unknown(t.message)
}

/** 保存前重新取一次元数据；取不到（已删除 / 断连）返回 null。 */
internal suspend fun statQuietly(container: AppContainer, uri: VfsUri): FileMetadata? = runCatching {
    withContext(Dispatchers.IO) {
        val vfs = container.resolveSession(uri) ?: return@withContext null
        vfs.stat(uri)
    }
}.getOrNull()

/**
 * 「保存前自动 .bak 备份」的实际实现。
 *
 * **轮换而不是无限堆积**（审计 🟡）：旧实现用 [AppContainer.uniqueChild] 每次取一个不冲突的
 * `name.bak` / `name.bak (1)` / …，每保存一次就在源目录多一份**完整副本**，永不清理，
 * 而且保存后 `refreshAll` 立刻把它们摆进双窗格列表。
 *
 * 现在固定复用 `<name>.bak` / `<name>.bak.2` / `<name>.bak.3` 三代，按
 * [backupRotationPlan]（纯函数，`EditorTextOps.kt`）给出的计划执行：
 * ① 只腾空改命目标位 → ② 老备份倒序后移一代 → ③ 写出新备份 → ④ 最后才删溢出代与 legacy 遗留。
 * 「旧备份只能在新备份落盘之后删」（复核阻塞 2）：先删后写时，一次复制失败就等于
 * 「旧备份没了 + 新备份没生成 + 源文件已被覆盖」。协议不支持 rename 时退化为只留最新一份。
 *
 * 返回备份名；失败返回 null，由调用方在状态里明确提示。
 */
internal suspend fun backupBeforeSave(
    vfs: VirtualFileSystem,
    uri: VfsUri,
): String? {
    val parent = uri.parent ?: return null
    return runCatching {
        val rotation = backupRotationPlan(
            uri.name,
            runCatching { vfs.list(parent).map { it.name } }.getOrDefault(emptyList()),
        )
        // ① 只为腾空改命目标位而删（本轮本就要淘汰的最老一代）；rename 不覆盖已存在目标。
        if (rotation.removeBeforeShift.isNotEmpty()) {
            runCatching { vfs.delete(rotation.removeBeforeShift.map { parent.child(it) }) }
        }
        // ② 老备份依次后移一代（不支持 rename 的协议退化为只保留最新一份）
        if (vfs.capabilities.rename) {
            for ((from, to) in rotation.shifts) {
                runCatching { vfs.rename(parent.child(from), parent.child(to)) }
            }
        }
        val dest = parent.child(rotation.target)
        // ③ 先把新备份写出来（服务端复制优先；失败 / 抛异常都退化为「读流 → 写流」）
        val copied = vfs.capabilities.serverSideCopy &&
            runCatching { vfs.serverSideCopy(uri, dest) }.getOrDefault(false)
        if (!copied) {
            val reader = vfs.openRead(uri)
            try {
                val writer = vfs.openWrite(dest, size = reader.size, offset = 0L)
                try {
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = reader.read(buf, 0, buf.size)
                        if (n < 0) break
                        writer.write(buf, 0, n)
                    }
                    writer.commit()
                } catch (e: Exception) {
                    runCatching { writer.abort() }
                    throw e
                }
            } finally {
                runCatching { reader.close() }
            }
        }
        // ④ 新备份确实落盘之后才清理溢出的与 legacy 的旧备份：写失败时历史备份必须还在
        //    （先删后写会出现「旧备份没了 + 新备份没生成 + 源文件已被覆盖」）。
        if (rotation.removeAfterWrite.isNotEmpty()) {
            runCatching { vfs.delete(rotation.removeAfterWrite.map { parent.child(it) }) }
        }
        dest.name
    }.getOrNull()
}
