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
 * 出路只有一个：把文档变小（解压 / 拆分）。**不再提「改用查找替换」** —— 见 [tooLargeText]。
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
 *
 * **不再把「改用查找替换」当出路**：「全部替换」本身也是主线程整篇替换 + 撤销栈重建，
 * 同口径限流之后，它同样会拒绝超大文档；让用户照做等于再撞一次同类 ANR。
 * 出路只能是「把文档变小」（解压 / 拆分 / 另存副本）。
 */
internal fun tooLargeText(label: String, chars: Int, limit: Int, inArchive: Boolean): String {
    val subject = if (inArchive) "压缩包内的文档" else "文档"
    val advice = if (inArchive) {
        "压缩包内编辑还要同时保留解压副本，建议先把文件解压到本地再编辑，或拆分成更小的文件后分片处理"
    } else {
        "建议先拆分成更小的文件（或另存为更小的副本）后再处理"
    }
    return "${subject}有 $chars 字符，超过「$label」的处理上限（$limit）；$advice"
}

/**
 * 「全部替换」的体积门禁（纯函数）：null = 可以执行；否则是可直接展示的拒绝提示。
 *
 * 为什么需要它：`ed.searcher.replaceAll()` 与格式化 / 行操作是同一类工作 —— 主线程整篇
 * 替换 + 撤销栈重建（见文件头的 ANR 说明），却一直零检查。几 MB 的 JSON 一样能把主线程
 * 占满数秒；而在超限提示里让用户「改用查找替换」，正好把人送进这条路。
 * 所以这里沿用 [wholeTextOpRefusal] 的同一口径（压缩包内取更保守的上限）。
 */
internal fun replaceAllRefusal(chars: Int, inArchive: Boolean = false): String? =
    wholeTextOpRefusal(chars, "全部替换", inArchive)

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
        return "内存不足（文档 $chars 字符，整篇操作会同时保留多份文本副本）$where；建议先拆分成更小的文件后分片处理"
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
    /** 计算成功；`keepEol` 通道下文本已按原文档的换行符风格还原（否则就是 `op` 的原始输出）。 */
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
 *
 * @param keepEol 计算前后是否按原文档的换行符风格（CRLF）归一 + 还原。默认 true = 行操作 / 格式化
 *   的既有口径；**换行符转换必须传 false** —— 那两步恰好把转换结果改回原样，详见下面的 eol 段。
 */
internal fun wholeTextOutcome(
    before: String,
    keepEol: Boolean = true,
    op: (String) -> String?,
): WholeTextOutcome = try {
    val crlf = keepEol && before.contains("\r\n")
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

// ---------------------------------------------------------------------------------------------
// 换行符转换（LF / CRLF）的换算口径
// ---------------------------------------------------------------------------------------------

/*
 * 为什么换算要单独抽成纯函数（审计 🔴）：换行符转换以前也走 [wholeTextOutcome] 的通用通道 ——
 * 那一步先把 CRLF 归一成 LF，算完再把 LF 还原成 CRLF。可转换本身就是在改换行符，于是：
 *  - 纯 CRLF 文件选 LF：算完又被还原回 CRLF，结果与原文相同 → 状态栏谎报「换行符已经是 LF」；
 *  - 混合 CRLF + LF 选 LF：同样被还原成 CRLF，用户以为转成了 LF，存下去的却仍是 CRLF；
 *  - 含孤立 CR（`\r` 单独出现）：归一后残留的 `\r` 又跟着「`\n` → `\r\n`」被重写，
 *    出现 `\r\r\n`，等于凭空多一次换行 / 吞掉一行，保存后文件就坏了。
 *
 * 所以：换算只在这里做一次（单遍重建，只分配一份结果），通用通道用 keepEol = false 让开；
 * 「已经是目标换行符」也按**换算结果**判定，而不是按「有没有出现过 CRLF」猜。
 *
 * 纯函数（不依赖 Android / Compose），回归见 `EditorTextOpsTest`。
 */

/** 目标换行符的展示名（状态栏文案用）。 */
internal fun eolLabel(crlf: Boolean): String = if (crlf) "CRLF" else "LF"

/**
 * 文本的换行符风格：[eolLabel] 的两档，加上老 Mac 的纯 `CR` 与两种以上混用的「混合」。
 *
 * 只扫换行符形态、不分配整篇副本；给「从 X → Y」的文案用（混合文件以前会被说成单纯的 CRLF）。
 */
internal fun eolStyleName(text: String): String {
    var crlf = false
    var bareLf = false
    var bareCr = false
    var i = 0
    while (i < text.length) {
        when (text[i]) {
            '\r' -> {
                if (i + 1 < text.length && text[i + 1] == '\n') {
                    crlf = true
                    i++
                } else {
                    bareCr = true
                }
            }
            '\n' -> bareLf = true
        }
        i++
    }
    return when {
        crlf && (bareLf || bareCr) -> "混合"
        crlf -> "CRLF"
        bareCr && !bareLf -> "CR"
        else -> "LF"
    }
}

/**
 * 是否还需要转换到目标换行符（false = 已经是目标风格，可以直接报「已经是…」）。
 *
 * 判据就是「换算会不会改到东西」：目标 LF 时任何 `\r` 都要转换；目标 CRLF 时任何「前面不是
 * `\r` 的 `\n`」或「后面不是 `\n` 的 `\r`」都要转换。O(n) 扫描、不分配整篇副本 ——
 * 大文件上「先算一遍再决定」不能又变成一次整篇复制。
 */
internal fun eolNeedsConversion(text: String, crlf: Boolean): Boolean {
    if (!crlf) return text.indexOf('\r') >= 0
    for (i in text.indices) {
        when (text[i]) {
            '\r' -> if (i + 1 >= text.length || text[i + 1] != '\n') return true
            '\n' -> if (i == 0 || text[i - 1] != '\r') return true
        }
    }
    return false
}

/**
 * 转换到目标换行符（纯函数）：CRLF 与孤立 CR 都算**一次**换行，按目标重建。
 *
 * 单遍重建而不是「先归一成 LF 再展开 CRLF」：后者在大文件上是两份整篇副本
 * （整篇操作的体积口径见 [wholeTextOpRefusal]），中间态漏一步就是上文那种 `\r\r\n`。
 */
internal fun convertEol(text: String, crlf: Boolean): String {
    val sb = StringBuilder(text.length + 16)
    var i = 0
    while (i < text.length) {
        when (val c = text[i]) {
            '\r' -> {
                sb.append(if (crlf) "\r\n" else "\n")
                // `\r\n` 是一次换行：紧跟的 `\n` 一起消费掉，不能算成两次
                i += if (i + 1 < text.length && text[i + 1] == '\n') 2 else 1
            }
            '\n' -> {
                sb.append(if (crlf) "\r\n" else "\n")
                i++
            }
            else -> {
                sb.append(c)
                i++
            }
        }
    }
    return sb.toString()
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

// ---------------------------------------------------------------------------------------------
// 保存前 .bak 备份的轮换口径（纯常量 + 纯函数）
// ---------------------------------------------------------------------------------------------

/*
 * 背景（审计 🟡）：旧实现每次保存都用 `AppContainer.uniqueChild` 取 `name.bak` / `name.bak (1)`
 * / …，每保存一次就在源目录多一份**完整副本**，无上限、无清理，而且立刻出现在双窗格列表里
 * （保存后 `refreshAll`）。编辑一个几 MB 的文件几十次，目录里就堆出几十份同体积副本。
 *
 * 现在固定复用 `<name>.bak` / `<name>.bak.2` / `<name>.bak.3` 三代：保存时先把老备份依次后移
 * 一代、写成功后再清理超出的与 legacy 遗留。名字不带空格括号 —— 列表里看得懂，也不会被当成
 * 「用户文件」。
 *
 * 顺序约束（复核阻塞 2）：**旧备份只能在新备份落盘之后删**。先删后写的话，升级后第一次保存
 * 只要复制失败（配额 / 权限 / 断连 / 服务端 412），就是「唯一的旧备份被删 + 新备份没生成 +
 * 源文件已被覆盖」，用户不可恢复。
 *
 * 判定放在这里（而不是 `EditorFileIo.kt`）的原因：`EditorFileIo` 依赖 `AppContainer`，
 * 进不了纯 JVM 回归（`run-text-zoom-tests.ps1` 只编译本文件），轮换算错就等于删错文件。
 */

/** 备份保留份数（含本次新写的那一份）。 */
internal const val BACKUP_KEEP_COUNT = 3

/**
 * 第 [slot] 代备份名（1 = 最新）：`a.txt.bak`、`a.txt.bak.2`、`a.txt.bak.3`…
 *
 * 刻意不用空格 / 括号：旧版的 `a.txt.bak (1)` 在列表里既像用户自己的文件，也没法排序清理。
 */
internal fun backupNameAt(name: String, slot: Int): String =
    if (slot <= 1) "$name.bak" else "$name.bak.$slot"

/** 一次保存前的备份轮换计划（纯数据，由 `EditorFileIo.backupBeforeSave` 执行）。 */
internal data class BackupRotation(
    /**
     * 改名前必须腾空的目标位（rename 不覆盖已存在目标）。
     *
     * 只有「要挪到最老一代」且那一代确实占着时非空；删的是本轮轮换本来就要淘汰的那一份。
     */
    val removeBeforeShift: List<String>,
    /**
     * **新备份写成功之后**才删的旧备份：超出保留份数的 `.bak.N` 与旧版 `uniqueChild` 留下的
     * `name.bak (n)`。
     *
     * 顺序很重要（复核阻塞 2）：旧实现先删后写，升级后第一次保存只要复制失败（配额 / 权限 /
     * 断连 / 服务端 412），就会「唯一的旧备份被删 + 新备份没生成 + 源文件已被覆盖」—— 不可恢复。
     */
    val removeAfterWrite: List<String>,
    /** 保存前要做的改命，从旧到新**倒序**执行（先腾最老的一代，避免互相覆盖） */
    val shifts: List<Pair<String, String>>,
    /** 这次备份写入的名字（永远是最新一代 = [backupNameAt] 的 slot 1） */
    val target: String,
)

/**
 * 计算保存前的备份轮换（纯函数）。
 *
 * - `removeBeforeShift`：只为腾出改命目标位而删（本轮轮换本就要淘汰的最老一代）；
 * - `shifts`：从 `BACKUP_KEEP_COUNT - 1` 起往下一代一代挪，保证落盘后总数不超过保留份数；
 * - `target`：本次写入的 `<name>.bak`；
 * - `removeAfterWrite`：溢出代与 legacy 备份，**写入成功之后**才删 —— 写失败时历史备份必须还在。
 *
 * 协议不支持 rename 时调用方只做「写 target」+ `removeAfterWrite`（退化为只留最新一份），
 * 因此这里的计划本身与协议能力无关。
 */
internal fun backupRotationPlan(name: String, existing: List<String>): BackupRotation {
    val pool = existing.toSet()
    val stale = LinkedHashSet<String>()
    // 序号备份：name.bak.<slot>，超出保留份数的都是上一轮的遗留
    for (candidate in pool) {
        val prefix = "$name.bak."
        if (candidate.startsWith(prefix)) {
            val slot = candidate.removePrefix(prefix).toIntOrNull()
            if (slot != null && slot > BACKUP_KEEP_COUNT) stale += candidate
        }
    }
    // 旧版 uniqueChild 留下的 name.bak (1) / name.bak (2)…
    val legacy = Regex("^" + Regex.escape("$name.bak") + " \\(\\d+\\)$")
    pool.filterTo(stale) { legacy.matches(it) }

    val beforeShift = LinkedHashSet<String>()
    val shifts = ArrayList<Pair<String, String>>()
    for (slot in BACKUP_KEEP_COUNT - 1 downTo 1) {
        val from = backupNameAt(name, slot)
        if (from in pool) {
            val to = backupNameAt(name, slot + 1)
            // 只有「移到最老一代」时目标位可能还占着一份旧备份（部分协议 rename 不覆盖），
            // 其余目标位会被本次改命腾空，不必删 —— 否则等于多删一份还能留的备份。
            if (slot == BACKUP_KEEP_COUNT - 1 && to in pool) beforeShift += to
            shifts += from to to
        }
    }
    // 第 1 代（最新）的位置也会被本次写入覆盖；它在 pool 里时不用删，覆盖写就行。
    val target = backupNameAt(name, 1)
    stale.remove(target)
    beforeShift.remove(target)
    return BackupRotation(
        removeBeforeShift = beforeShift.toList(),
        removeAfterWrite = stale.toList(),
        shifts = shifts,
        target = target,
    )
}
