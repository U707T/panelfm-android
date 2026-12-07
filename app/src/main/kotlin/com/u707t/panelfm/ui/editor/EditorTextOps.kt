package com.u707t.panelfm.ui.editor

/*
 * 编辑器「整篇操作」的体积口径（纯常量 + 纯函数，不依赖 Android / Compose，可单测）。
 *
 * 背景（v2.8.8）：格式化 / 行操作 / 大小写 / 换行符转换都是「读全文 → 算 → 整篇替换」。
 * 计算已经挪到后台，但 sora 的 `text.replace(...)` 只能在主线程做 —— 文档越大，这一次
 * 替换 + 撤销栈重建越久，几 MB 的 JSON 足以让系统判 ANR（用户口径的「卡住 / 闪退」）。
 * 所以在上限之外直接拒绝并说清楚，而不是硬着头皮卡住。
 */

/** 整篇重写类操作的文档上限（字符）。8M 字符 ≈ 8 MB ASCII / 24 MB 中文。 */
internal const val WHOLE_TEXT_OP_LIMIT_CHARS = 8_000_000

/** 格式化输入上限（字符）；输出预算另算（缩进展开后通常比输入大） */
internal const val FORMAT_INPUT_LIMIT_CHARS = 4_000_000

/** 格式化输出上限（字符） */
internal const val FORMAT_OUTPUT_LIMIT_CHARS = 8_000_000

/** 打开较大的文本时先画出「正在装载」的阈值（字符）：`setText` 会占住主线程，先让提示上屏 */
internal const val LOADING_NOTICE_CHARS = 500_000

/**
 * 超过整篇操作上限时的提示；未超限返回 null。
 *
 * 文案带上动作名与实际字符数，用户能判断是自己文件太大还是功能不支持；
 * 同时给出可行动的替代方案（查找替换分片处理）。
 *
 * [inArchive]：压缩包内（`archive://`）的文档另有更保守的上限，文案要说明原因与出路。
 */
internal fun wholeTextOpRefusal(chars: Int, label: String, inArchive: Boolean = false): String? {
    val limit = wholeTextOpLimitChars(inArchive)
    return if (chars <= limit) null else tooLargeText(label, chars, limit, inArchive)
}

// ---------------------------------------------------------------------------------------------
// 2026-12-08：压缩包内编辑（archive://）闪退修复的口径与边界
// ---------------------------------------------------------------------------------------------

/*
 * 为什么压缩包内要单独收紧上限：
 * 打开 `archive://` 文本时，堆里同时驻留着「压缩包本地副本 + 解压出的整篇字节 + 解码字符串 +
 * sora 文档行副本」；再点格式化，`before` 快照、CRLF 归一、格式化输出、还原 CRLF、
 * 整篇替换时的文档/撤销栈副本会再乘上好几份。普通本地文件没有「包副本 + 解压缓冲」这一层，
 * 所以同一个字符数在压缩包内的内存峰值更高。
 *
 * 注意：这些是**纯常量 + 纯函数**（不依赖 Android / Compose / 协程），
 * 回归测试见 `EditorTextOpsTest`（`.panelfm-tools/run-text-zoom-tests.ps1`）。
 */

/** 压缩包内文本的打开上限（字节）：超过时直接提示「先解压」，不再往编辑器里硬塞。 */
internal const val ARCHIVE_OPEN_LIMIT_BYTES = 16L * 1024 * 1024

/** 压缩包内文本的整篇重写上限（字符；普通文档是 [WHOLE_TEXT_OP_LIMIT_CHARS]）。 */
internal const val ARCHIVE_WHOLE_TEXT_OP_LIMIT_CHARS = 4_000_000

/** 格式化输入上限（字符；普通文档是 [FORMAT_INPUT_LIMIT_CHARS]）。 */
internal const val ARCHIVE_FORMAT_INPUT_LIMIT_CHARS = 2_000_000

/** 格式化输出上限（字符；普通文档是 [FORMAT_OUTPUT_LIMIT_CHARS]，压缩包内同样收紧）。 */
internal const val ARCHIVE_FORMAT_OUTPUT_LIMIT_CHARS = 4_000_000

/** 整篇重写类操作的文档上限：压缩包内取更保守的值。 */
internal fun wholeTextOpLimitChars(inArchive: Boolean): Int =
    if (inArchive) ARCHIVE_WHOLE_TEXT_OP_LIMIT_CHARS else WHOLE_TEXT_OP_LIMIT_CHARS

/** 格式化输入上限：压缩包内取更保守的值。 */
internal fun formatInputLimitChars(inArchive: Boolean): Int =
    if (inArchive) ARCHIVE_FORMAT_INPUT_LIMIT_CHARS else FORMAT_INPUT_LIMIT_CHARS

/** 格式化输出上限：压缩包内取更保守的值（缩进展开后的输出仍要留在内存里）。 */
internal fun formatOutputLimitChars(inArchive: Boolean): Int =
    if (inArchive) ARCHIVE_FORMAT_OUTPUT_LIMIT_CHARS else FORMAT_OUTPUT_LIMIT_CHARS

/**
 * 读取整篇时的实际上限：压缩包内按更保守的上限（[ARCHIVE_OPEN_LIMIT_BYTES]）判定。
 *
 * [plainLimit] 由调用方传普通文件的打开上限（`OPEN_LIMIT_BYTES`），
 * 这样本函数保持纯 JVM 可测、不依赖 `EditorFileIo.kt`（它依赖 AppContainer）。
 */
internal fun editorReadLimitBytes(plainLimit: Long, inArchive: Boolean): Long =
    if (inArchive) minOf(plainLimit, ARCHIVE_OPEN_LIMIT_BYTES) else plainLimit

/**
 * 超过体积上限时的提示（纯函数）：动作名 + 实际字符数 + 上限 + 可行动替代方案。
 *
 * 压缩包内额外说明原因（解压副本占内存）并建议先解压 —— 这是用户反馈里唯一直观的出路。
 */
internal fun tooLargeText(label: String, chars: Int, limit: Int, inArchive: Boolean): String {
    val subject = if (inArchive) "压缩包内的文档" else "文档"
    val advice = if (inArchive) {
        "压缩包内编辑还要同时保留解压副本，建议先把文件解压到本地再编辑，或改用查找替换分片处理"
    } else {
        "可改用查找替换分片处理"
    }
    return "${subject}有 $chars 字符，超过「$label」的处理上限（$limit）；$advice"
}

/**
 * 压缩包内文本「打开」超限的提示；大小未知（-1，远端 / 单文件压缩流常见）或未超限返回 null。
 *
 * 不在压缩包内的文件仍走 `editorOpenPlan` 的 2 MB / 16 MB / 64 MB 三档，这里只管包内上限。
 */
internal fun archiveOpenRefusal(size: Long): String? =
    if (size < 0 || size <= ARCHIVE_OPEN_LIMIT_BYTES) null else openTooLargeText(inArchive = true, ARCHIVE_OPEN_LIMIT_BYTES)

/**
 * 打开 / 重新加载前的体积检查（纯函数）：null = 可以继续走 `editorOpenPlan` 的三档判定。
 *
 * - 压缩包内：超过 [ARCHIVE_OPEN_LIMIT_BYTES] 直接拒绝（解压副本 + 文档同时占内存）；
 * - 普通文件：超过 [plainLimitBytes]（调用方传 `OPEN_LIMIT_BYTES`）拒绝；
 * - 大小未知（-1）：不能提前拒绝，交给读取时的实际上限兜底。
 */
internal fun editorOpenRefusal(size: Long, inArchive: Boolean, plainLimitBytes: Long): String? = when {
    size < 0 -> null
    inArchive -> archiveOpenRefusal(size)
    size > plainLimitBytes -> openTooLargeText(inArchive = false, plainLimitBytes)
    else -> null
}

/**
 * 「文件过大」的打开提示（纯函数）：压缩包内说明解压副本会一起占内存，并给出「先解压」的出路。
 *
 * [limitBytes] 是本次读取的实际上限（压缩包内是 [ARCHIVE_OPEN_LIMIT_BYTES]，普通文件是打开上限）。
 */
internal fun openTooLargeText(inArchive: Boolean, limitBytes: Long): String {
    val mb = (limitBytes / (1024 * 1024)).coerceAtLeast(1)
    return if (inArchive) {
        "压缩包内文件过大（超过 $mb MB）：解压副本会和编辑器文档同时占内存；建议先解压到本地再打开"
    } else {
        "文件过大（超过 $mb MB），无法整篇装入编辑器"
    }
}

/**
 * 边界上没接住的异常 → 用户可读原因（纯函数）。
 *
 * `OutOfMemoryError` 是 `Error` 不是 `Exception`：`catch (e: Exception)` 接不住它，
 * 它会从 `rememberCoroutineScope().launch` / 点击回调冒到主线程默认处理器 → 进程闪退
 * （实测见 `docs/FIX-2026-12-08-ARCHIVE-EDIT-CRASH.md`）。这里把「内存不足」单独说清楚，
 * 压缩包场景直接给出「先解压」的出路。
 */
internal fun failureReason(throwable: Throwable, chars: Int, inArchive: Boolean): String {
    if (throwable is OutOfMemoryError) {
        val where = if (inArchive) {
            "；压缩包内编辑还要同时保留解压副本，建议先把文件解压到本地再编辑"
        } else {
            ""
        }
        return "内存不足（文档 $chars 字符，整篇操作会同时保留多份文本副本）$where；可改用查找替换分片处理"
    }
    return throwable.message?.takeIf { it.isNotBlank() } ?: "未知错误（${throwable.javaClass.simpleName}）"
}

/** 状态栏 / 错误页用的完整失败文案：「动作」失败：原因。 */
internal fun editorFailureText(action: String, throwable: Throwable, chars: Int, inArchive: Boolean): String =
    "「$action」失败：${failureReason(throwable, chars, inArchive)}"

/**
 * 保存失败原因（纯函数）：OOM 不能伪装成普通异常文案，其余沿用异常自带消息。
 *
 * `saveText` 的返回结构里 [SaveOutcome.error] 只放原因（状态栏会再拼「保存失败：」前缀），
 * 所以这里不重复动作名。
 */
internal fun saveFailureReason(throwable: Throwable, chars: Int): String =
    failureReason(throwable, chars, inArchive = false)

/** CrashLog 的附加信息：下次用户报「闪退」时一眼看出是哪个操作、多大的文件。 */
internal fun editorFailureExtra(op: String, chars: Int, inArchive: Boolean, fileSize: Long): String =
    "op=$op chars=$chars archive=$inArchive fileSize=$fileSize"

/** 整篇操作的后台阶段结果。 */
internal sealed interface WholeTextOutcome {
    /** 计算成功；文本已按原文档的换行符风格还原。 */
    data class Computed(val text: String) : WholeTextOutcome

    /** 操作本身失败（格式化语法 / 预算、行操作无结果）：保持既有提示文案。 */
    data class Failed(val error: Throwable? = null) : WholeTextOutcome

    /** 分配失败：要给「内存不足 + 先解压」的专门提示，而不是「JSON 无效」。 */
    data class OutOfMemory(val error: OutOfMemoryError) : WholeTextOutcome
}

/**
 * 后台整篇计算（**所有整篇副本都在这里**）：CRLF 归一、计算、CRLF 还原。
 *
 * 旧实现只把 `op(...)` 包在 catch 里，而 `before.replace("\r\n", "\n")`（归一）与
 * `result.replace("\n", "\r\n")`（还原）是两次整篇分配，却在 catch 之外 —— 那里抛
 * `OutOfMemoryError` 会直接穿出 `withContext(Dispatchers.Default)` → 协程未捕获 → 闪退。
 *
 * 取消照常透传（协程按取消结束）；其余 Throwable 一律收成结果，由调用方给可见提示。
 */
internal fun wholeTextOutcome(before: String, op: (String) -> String?): WholeTextOutcome = try {
    val crlf = before.contains("\r\n")
    val source = if (crlf) before.replace("\r\n", "\n") else before
    when (val result = op(source)) {
        null -> WholeTextOutcome.Failed()
        else -> WholeTextOutcome.Computed(if (crlf) result.replace("\n", "\r\n") else result)
    }
} catch (e: java.util.concurrent.CancellationException) {
    throw e
} catch (e: OutOfMemoryError) {
    WholeTextOutcome.OutOfMemory(e)
} catch (t: Throwable) {
    WholeTextOutcome.Failed(t)
}

/**
 * 编辑器边界上的统一兜底：取消照常透传，其余 Throwable（含 `OutOfMemoryError`）收成 [Result.failure]。
 *
 * 为什么需要它：编辑器用的是 `rememberCoroutineScope()`，**没有** `AppContainer.scope` 上那个
 * `CoroutineExceptionHandler`；`catch (e: Exception)` 又接不住 `Error`。主线程快照、`setText`、
 * 整篇替换这些分配的边界必须显式收 Throwable，才有机会把「闪退」变成一句提示。
 *
 * 非 inline：只用于非挂起的小段边界（挂起读取用调用点自己的 try/catch，取消语义更明确）。
 */
internal fun <T> runEditorSafe(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: java.util.concurrent.CancellationException) {
    throw e
} catch (t: Throwable) {
    Result.failure(t)
}
