package com.u707t.panelfm.core.data

// ================================================================================================
// 本地数据「只增不减」的回收策略（**纯逻辑，无 Android 依赖**）
//
// 审计 🔵4：`path_history` 每次目录加载写一行、`reader_pos_*` 每本书记一行，全仓只有
// 「手动清空」一个出口 —— 用了两年的库只增不减。这里把「留多少 / 多久前丢掉」集中成常量，
// 语句构建与时间计算都是纯函数，可纯 JVM 单测（见 RetentionPoliciesTest）。
// ================================================================================================

/**
 * 路径历史（`path_history`）回收策略。
 *
 * 两条规则叠加，代价都是「一次 DELETE」：
 *  1. 超过 [MAX_AGE_DAYS] 天没访问的记录直接丢（「最近使用」本就没有意义了）；
 *  2. 只保留最近 [MAX_ROWS] 条，防止天天访问的目录把表撑大。
 *
 * [PRUNE_INTERVAL_MS] 控制触发频率：`recordVisit` 是每次目录加载都跑的热路径，
 * 不能每次都做两条 DELETE。用**时间戳**而不是进程内计数：计数在频繁冷启动时会不断归零、
 * 可能长时间不触发回收；时间戳跨进程也成立。
 */
object PathHistoryRetention {

    /** 最多保留的行数（按 visited_at 从新到旧）。 */
    const val MAX_ROWS = 1000

    /** 超过这么多天没访问就丢。 */
    const val MAX_AGE_DAYS = 180

    /** 两次回收之间的最小间隔（6 小时）。 */
    const val PRUNE_INTERVAL_MS = 6L * 60 * 60 * 1000

    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** 早于这个时间戳的记录算过期。 */
    fun cutoffMillis(now: Long): Long = now - MAX_AGE_DAYS * DAY_MS

    /** 过期行的条件（`SQLiteDatabase.delete` 的 where 子句）；参数 = [cutoffMillis]。 */
    fun expiredWhere(): String = "visited_at < ?"

    /**
     * 只保留最近 N 行的条件；参数 = 行数上限。
     *
     * `uri` 是 `path_history` 的主键（NOT NULL），`NOT IN` 子查询不会踩到 NULL 陷阱。
     */
    fun trimWhere(): String =
        "uri NOT IN (SELECT uri FROM path_history ORDER BY visited_at DESC LIMIT ?)"

    /**
     * 这次 `recordVisit` 该不该顺手回收一次。
     *
     * @param lastPruneAt 上一次回收的时间戳；0（本进程还没回收过）也算「该回收」，
     *   于是每次冷启动后的第一次目录加载就会兜一次。
     */
    fun shouldPrune(now: Long, lastPruneAt: Long): Boolean =
        lastPruneAt <= 0L || now - lastPruneAt >= PRUNE_INTERVAL_MS
}

/**
 * 阅读位置（`reader_pos_<sha1(uri)>`）回收策略。
 *
 * 旧实现每打开一本书就留一个键、永不删除（`clearReadingPosition` 全仓零调用）。
 * 两条出口：
 *  1. **调用方显式判定「读完」**时才删（[epubFinished] / [pdfFinished]）——
 *     ⚠️ 不能用「比例 ≥ 0.99」当读完：EPUB 的 fraction 是**章内滚动比例**，
 *     把第 3 章滚到底就会命中，等于删掉整本书的续读点（用户可见的进度丢失）；
 *  2. 键数超过 [MAX_ENTRIES] 时按值里的时间戳裁掉最旧的（同一次 `edit` 内完成，不额外 IO）。
 */
object ReaderPositionRetention {

    /** 键名前缀（`PrefsStore.positionKey` 必须用它拼）。 */
    const val PREFIX = "reader_pos_"

    /** 「滚到这一页/这一章的底部」的浮点容差（`scrollY / range` 很少正好 1.0）。 */
    const val FINISHED_FRACTION = 0.99f

    /** 最多保留多少条位置记录。 */
    const val MAX_ENTRIES = 200

    /** `positionKey(uri)` 的键名（放在这里是为了与 [PREFIX] 同源，避免两处各写一份）。 */
    fun keyName(uriSha1: String): String = PREFIX + uriSha1

    /**
     * EPUB 是否读完：**只有最后一章**滚到底才算。
     *
     * 用「等于最后一章」而不是「≥ 最后一章」：下标越界（书变短、恢复时章节表不一致）时
     * 一律判「没读完」—— 宁可不清理，也不能把续读点删掉。
     *
     * @param chapterIndex 当前章下标（0-based）
     * @param chapterCount 总章数
     * @param chapterProgress 章内滚动比例（0..1），不是整书进度
     */
    fun epubFinished(chapterIndex: Int, chapterCount: Int, chapterProgress: Float): Boolean =
        chapterCount > 0 &&
            chapterIndex == chapterCount - 1 &&
            chapterProgress.coerceIn(0f, 1f) >= FINISHED_FRACTION

    /**
     * PDF 是否读完：停在最后一页才算（`pageIndex` 为 0-based 页下标）。
     *
     * 注意 2 页文档的第 1 页 fraction 也是 0，所以过去「按比例判读完」会让这类文档永远不记忆。
     */
    fun pdfFinished(pageIndex: Int, pageCount: Int): Boolean =
        pageCount > 0 && pageIndex >= pageCount - 1

    /** 从 `index|fraction|at` 里取时间戳；脏数据按 0（最旧）处理，也就是优先被裁掉。 */
    fun timestampOf(raw: Any?): Long = (raw as? String)?.substringAfterLast('|')?.toLongOrNull() ?: 0L

    /** 有多少条需要删掉才能回到 [MAX_ENTRIES] 以内（0 = 不用裁）。 */
    fun overflow(count: Int): Int = if (count > MAX_ENTRIES) count - MAX_ENTRIES else 0
}

/**
 * 活动标签下标校正：库里存的是「当时的标签下标」，标签数变少（关过标签 / 恢复时跳过了
 * 不可达的标签）之后必须夹回范围内 —— 否则冷启动会停在错误标签，甚至越界。
 */
internal fun clampActiveTabIndex(active: Int, size: Int): Int =
    if (size <= 0) 0 else active.coerceIn(0, size - 1)
