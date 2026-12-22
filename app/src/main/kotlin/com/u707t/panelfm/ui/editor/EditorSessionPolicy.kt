package com.u707t.panelfm.ui.editor

import com.u707t.panelfm.core.common.sha256Hex
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.regex.PatternSyntaxException

/*
 * 编辑器会话策略（纯常量 + 纯函数，不依赖 Android / Compose，可单测）。
 *
 * 这里放四组「口径」，它们的共同点是**错了用户会丢东西或看到假信息**：
 *  1. 保存前的「文件是否被外部改过」：以前只有「变过 / 没变过」两态，而 `stat` 失败（断连、权限、
 *     被删除）都被当成「变过」—— 每次断网保存都要多弹一次覆盖确认，提示还写着「被其他程序修改」，
 *     把「文件没了」和「读不到」混成一句话；
 *  2. 只读挂载（压缩包内条目）该不该给保存按钮、给什么常驻提示：以前 `canSave` 完全不看
 *     `capabilities.writable`，编辑完按保存必然失败，还得多走一趟错误路径才知道；
 *  3. 「全部替换」的空匹配正则（`^` / `a*` / `(?=x)`）会在零宽处反复插入替换文本，
 *     不是「替换了几处」而是把文件撑爆；
 *  4. 退到后台的草稿该不该写、回来该不该提示恢复。
 *
 * 回归测试：`EditorSessionPolicyTest` / `EditorDraftTest`（`.panelfm-tools/runs/fix-editor/`）。
 */

// ---------------------------------------------------------------------------------------------
// 1) 保存前的外部改动判定（四态）
// ---------------------------------------------------------------------------------------------

/**
 * `stat` 的三态结果：**「取不到」不等于「文件没了」**，这是旧实现最要命的一处混淆。
 */
internal sealed interface StatProbe {
    /** stat 成功。远端 VFS 常给不出大小 / 修改时间（-1），这里如实带过去。 */
    data class Available(val size: Long, val modified: Long) : StatProbe

    /** 明确「不存在」（协议回答 NotFound）：文件被删除 / 移动 / 改名。 */
    data object Missing : StatProbe

    /** 取不到（断连 / 权限 / 超时 / 其它异常）：既不能断言变了，也不能断言没了。 */
    data class Unknown(val reason: String? = null) : StatProbe
}

/** 保存前的外部改动结论（四态）。 */
internal enum class ExternalChange {
    /** 大小 / 修改时间都没变（或两边都拿不到可比值）：不拦。 */
    UNCHANGED,

    /** 确实变了：拦一次，问用户要不要覆盖。 */
    CHANGED,

    /** 文件已经不在原位置：说明「继续保存会重新创建它」，仍要用户确认。 */
    MISSING,

    /** 无法确认：**不拦**，只提示一句「未能确认是否被改动」。宁可少拦，也别天天误报。 */
    UNKNOWN,
}

/**
 * 保存前的改动判定（纯函数）。
 *
 * 口径（宁少勿误报）：
 *  - [StatProbe.Unknown] → [ExternalChange.UNKNOWN]（不拦，只提示）；
 *  - [StatProbe.Missing] → [ExternalChange.MISSING]；
 *  - 大小两边都已知且不同 → [ExternalChange.CHANGED]；
 *  - 修改时间两边都已知（> 0）且不同 → [ExternalChange.CHANGED]；
 *  - 其余 → [ExternalChange.UNCHANGED]（远端给不出 mtime 时只看大小）。
 */
internal fun externalChangeSince(
    beforeSize: Long,
    beforeModified: Long,
    probe: StatProbe,
): ExternalChange = when (probe) {
    is StatProbe.Unknown -> ExternalChange.UNKNOWN
    StatProbe.Missing -> ExternalChange.MISSING
    is StatProbe.Available -> when {
        beforeSize >= 0 && probe.size >= 0 && beforeSize != probe.size -> ExternalChange.CHANGED
        beforeModified > 0 && probe.modified > 0 && beforeModified != probe.modified -> ExternalChange.CHANGED
        else -> ExternalChange.UNCHANGED
    }
}

/**
 * 改动结论 → 保存前的交互（纯数据）：要不要弹确认、弹什么、以及不拦时状态栏说一句什么。
 *
 * [askConfirm] = false 时 [prompt] 为 null，调用方继续保存；[notice] 非空表示「保存完成后
 * 状态里要补一句」，避免用户以为系统确认过文件没变。调用方还可按 [change] 决定确认框标题与
 * 确认按钮文案（「覆盖保存」/「仍然保存」）。
 */
internal data class SaveGuard(
    val change: ExternalChange,
    val askConfirm: Boolean,
    val prompt: String?,
    val notice: String?,
) {
    /** 确认框标题（纯函数口径：不存在 ≠ 被别人改过）。 */
    val title: String get() = if (change == ExternalChange.MISSING) "文件已不存在" else "文件已被外部修改"

    /** 确认按钮文案。 */
    val confirmLabel: String get() = if (change == ExternalChange.MISSING) "仍然保存" else "覆盖保存"
}

/** 改动结论 → 提示文案（纯函数）。[name] 是展示给用户的文件名。 */
internal fun saveGuardFor(change: ExternalChange, name: String): SaveGuard = when (change) {
    ExternalChange.UNCHANGED ->
        SaveGuard(change, askConfirm = false, prompt = null, notice = null)
    ExternalChange.CHANGED -> SaveGuard(
        change,
        askConfirm = true,
        // 旧文案对「被删除」也这么说，用户会以为有人改了文件；现在只在真的变了时才这么讲
        prompt = "「$name」在编辑器打开后被其他程序修改过，继续保存会覆盖那些改动。",
        notice = null,
    )
    ExternalChange.MISSING -> SaveGuard(
        change,
        askConfirm = true,
        prompt = "「$name」已被删除或移动，继续保存会重新创建它。",
        notice = null,
    )
    ExternalChange.UNKNOWN -> SaveGuard(
        change,
        askConfirm = false,
        prompt = null,
        notice = "未能确认文件是否被改动（stat 取不到元数据），已按当前内容保存",
    )
}

// ---------------------------------------------------------------------------------------------
// 2) 只读挂载（压缩包内条目）
// ---------------------------------------------------------------------------------------------

/**
 * 保存按钮 / 保存入口是否可用（纯函数）。
 *
 * [readOnly] 来自 `VfsCapabilities.writable == false`：压缩包内条目就是这种 —— 编辑得动、
 * 但写不回去。旧实现只看「脏不脏」，于是保存按钮永远亮着，按下去必然失败。
 */
internal fun editorSaveEnabled(dirty: Boolean, diskBusy: Boolean, readOnly: Boolean): Boolean =
    dirty && !diskBusy && !readOnly

/**
 * 只读挂载的常驻提示（纯函数）：说明原因与出路，而不是等用户点了保存才报错。
 *
 * 措辞跟着实际能力走（复核 R2）：横幅上的动作是「复制原件到窗格」，它复制的是磁盘上的原文件，
 * **不包含本次编辑**。所以这里只说「拿一份副本出去 / 到可写目录里编辑」，不能暗示「能保存修改」。
 */
internal fun readOnlyNotice(inArchive: Boolean): String = if (inArchive) {
    "压缩包内条目只读：编辑内容无法写回压缩包；可先「复制原件到窗格」拿副本，或解压到本地再编辑（副本不含本次编辑）"
} else {
    "该位置只读：编辑内容无法保存；可先「复制原件到窗格」拿副本，或复制到可写目录后再编辑（副本不含本次编辑）"
}

// ---------------------------------------------------------------------------------------------
// 3) 查找替换的两处口径
// ---------------------------------------------------------------------------------------------

/**
 * 「全部替换」的空匹配防护（纯函数）：返回拒绝文案；null = 可以执行。
 *
 * 为什么必须拦：`replaceAll` 处理零宽匹配时会在每个零宽位置插入替换文本，`a*` 在
 * 「abc」上就有 4 个零宽命中（b 前 / c 前 / 末尾…），替换文本非空时把文档撑成 N 倍；
 * `^` 更常见（用户只想改行首，但库的 replaceAll 不是「逐处替换」）。这类操作**没有撤销的直觉**，
 * 结束后用户看到的是一份被插满文本的文件。
 *
 * 探测方式：拿一组短探针跑 `findAll`，只要出现**零长度**匹配就判危险。
 * 只测空串是不够的 —— `(?=x)` 这类零宽断言在空串上不命中（后面没有 x），但在真实文本里
 * 命中的正是零宽位置。探针覆盖 `<``^``a*``(?=x)``$` 这些常见构造；探针里没有的文字
 * （如 `(?=某个特定词)`）仍可能漏过，此时也只在该词出现的位置零宽，属已知边界。
 *
 * 正则语法本身有错时不拦（由 sora 抛 `PatternSyntaxException`，走既有的「正则表达式有误」）。
 */
internal fun zeroWidthRegexRefusal(pattern: String, useRegex: Boolean): String? {
    if (!useRegex || pattern.isEmpty()) return null
    val regex = try {
        Regex(pattern)
    } catch (e: PatternSyntaxException) {
        return null
    } catch (e: IllegalArgumentException) {
        return null
    }
    val zeroWidth = ZERO_WIDTH_PROBES.any { probe ->
        regex.findAll(probe).any { it.range.isEmpty() }
    }
    if (!zeroWidth) return null
    return "该正则可匹配空字符串（如 ^ / a*），已拒绝全部替换；请补充上下文，或用「替换」逐处处理"
}

/**
 * 零宽探测用的探针：覆盖行首 / 行尾锚点、`a*` 这类可空量词、以及 `(?=x)` 这类零宽断言。
 * 放多个短串而不是一个大串：`^` / `$` 需要独立的首尾，拼接会互相干扰。
 */
private val ZERO_WIDTH_PROBES = listOf("", "x", "a1", " ", "x\n", "foo", "_")

/**
 * 「找不到文本」的状态栏文案（纯函数）：**只描述真正传给库的选项**。
 *
 * 库的 `SearchOptions` 是单选类型：正则模式优先，`wholeWord` 在正则下根本不会传下去。
 * 旧文案却照旧宣称「已开启全词匹配」，用户会以为全词生效、到处找不到文本。
 */
internal fun notFoundMessageText(useRegex: Boolean, wholeWord: Boolean, matchCase: Boolean): String = when {
    useRegex && matchCase -> "找不到文本（已开启正则表达式和区分大小写）"
    useRegex -> "找不到文本（已开启正则表达式）"
    wholeWord && matchCase -> "找不到文本（已开启全词匹配和区分大小写）"
    wholeWord -> "找不到文本（已开启全词匹配）"
    matchCase -> "找不到文本（已开启区分大小写）"
    else -> "找不到文本"
}

/**
 * 查找的在飞状态（纯逻辑，从 `EditorFindController` 抽出来才可单测）。
 *
 * 它记三件事：结果是否就绪（未就绪时 `matchedPositionCount == 0` 不能当「找不到」）、
 * 就绪后要执行的动作（下个 / 替换）、以及「抑制一次自动重搜的状态刷新」。
 *
 * **`reset()` 必须把抑制标记一起清掉**（审计 🔵）：旧实现在 `close()` 里没有复位
 * `suppressSearchStatus`，只要有一次「全部替换」后自动重搜没回来（用户立刻关条 / 又搜了别的），
 * 这条标记就永久留在 true，之后每次搜索结果就绪都被吃掉 —— 状态栏再不更新。
 */
internal class SearchInFlight {
    private var pending: (() -> Unit)? = null
    private var ready = false
    private var suppress = false

    /** 结果是否已就绪（未就绪时不能把 0 命中当「找不到」）。 */
    val resultsReady: Boolean get() = ready

    /** 是否有动作挂在「结果就绪后执行」。 */
    val hasPending: Boolean get() = pending != null

    /** 新查询提交 / 关闭查找条 / 替换收尾：清掉全部在飞状态（含残留的抑制标记）。 */
    fun reset() {
        pending = null
        ready = false
        suppress = false
    }

    /** 挂一个「结果就绪后执行」的动作（下个 / 替换）；已有动作时保留最先挂的那个。 */
    fun defer(action: () -> Unit) {
        if (pending == null) pending = action
    }

    /** 「全部替换」后抑制一次自动重搜的状态刷新（否则「已替换 N 处」会被覆盖）。 */
    fun suppressNextRefresh() {
        suppress = true
    }

    /**
     * 结果就绪（主线程、延后一帧调用）。
     *
     * @return true = 调用方应刷新状态栏；false = 有挂起动作要执行 / 这次刷新被抑制
     */
    fun onPublished(): Boolean {
        ready = true
        val action = pending
        if (action != null) {
            pending = null
            action()
            return false
        }
        if (suppress) {
            suppress = false
            return false
        }
        return true
    }
}

// ---------------------------------------------------------------------------------------------
// 4) 未保存草稿（页面重建 / 进程回收的兜底）
// ---------------------------------------------------------------------------------------------

/*
 * 为什么需要草稿：路由栈是 `remember`（`AppRoot.kt`），`dirty` 只在内存里。Activity 一旦被
 * 重建（改字号 / 语言 / 密度、低内存回收），栈回落到浏览页，正文与脏标记一起消失 —— 用户的
 * 「还没保存」在没有任何提示的情况下就没了。路由栈的 `remember` 是上游根因（不在本单元范围），
 * 编辑器侧能做的兜底是：退到后台时把正文落到 `cache/editor-draft/`，下次打开同一 uri 再问一句。
 */

/** 草稿保留窗口：与物化缓存同一档（3 天），过期草稿在打开时按龄清掉。 */
internal const val DRAFT_RETENTION_MS = 3L * 24 * 3600 * 1000

/** 草稿目录（应用私有 cache 下；不进回收站、不同步）。 */
internal fun editorDraftDir(cacheDir: String): File = File(cacheDir, "editor-draft")

/**
 * 草稿文件名：uri 的 SHA-256 前 8 字节（16 位十六进制）。
 *
 * 不用文件名：uri 里有 `/`、`:`、`?` 与压缩包内的 `!/`，直接当文件名会非法 / 超长；
 * 用短哈希则「同一 uri → 同一草稿」，且目录里看不出用户文件路径（隐私）。
 */
internal fun editorDraftFileName(uri: String): String =
    sha256Hex(uri.toByteArray(Charsets.UTF_8), takeBytes = 8) + ".txt"

/** 打开时对草稿的处置结论。 */
internal enum class DraftRestore {
    /** 没有草稿 / 草稿已失效：什么都不做。 */
    NOTHING,

    /** 有比源文件新的草稿：问用户「恢复 / 丢弃 / 取消」。 */
    PROMPT,

    /** 草稿比源文件旧或同时间：源文件已经是更新的一版，草稿没价值（顺手删掉）。 */
    STALE,
}

/**
 * 草稿要不要提示恢复（纯函数）。
 *
 * 判据是「草稿比源文件新」（[draftModified] > [sourceModified]）：源文件的修改时间在用户
 * 保存后会前移，所以草稿不比它新就说明内容已经在文件里了。
 *
 * - [sourceModified] <= 0（远端拿不到 mtime）时**照样提示**：宁可多问一句，也别把用户的
 *   未保存内容静默丢掉；
 * - 草稿超过整篇操作上限（[limitChars]）不恢复：那种大小的草稿本身就不该存在（写的时候就拦了），
 *   真出现说明是旧版本 / 人工放的，按失效处理。
 */
internal fun draftRestoreDecision(
    draftModified: Long,
    draftChars: Int,
    sourceModified: Long,
    limitChars: Int,
): DraftRestore = when {
    draftModified <= 0L -> DraftRestore.NOTHING
    draftChars <= 0 -> DraftRestore.NOTHING
    draftChars > limitChars -> DraftRestore.STALE
    sourceModified > 0 && draftModified <= sourceModified -> DraftRestore.STALE
    else -> DraftRestore.PROMPT
}

/**
 * 退到后台时要不要落草稿（纯函数）。
 *
 * 只在「有改动 + 没有整篇操作在跑 + 不超限」时写：整篇操作途中正文是中间态，落下去等于
 * 下次拿回一份半成品；超限（`wholeTextOpLimitChars` 同口径）则连整篇快照都不做 ——
 * 这一步在 `ON_STOP` 的主线程上，给 8 MB 文档做 toString 本身就可能被系统判 ANR。
 */
internal fun draftShouldWrite(
    dirty: Boolean,
    textOpBusy: Boolean,
    chars: Int,
    limitChars: Int,
): Boolean = dirty && !textOpBusy && chars > 0 && chars <= limitChars

/** 草稿时间的展示文案（对话框里「保存于 …」）。 */
internal fun draftTimestampText(epochMillis: Long): String =
    runCatching { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMillis)) }
        .getOrDefault("$epochMillis")
