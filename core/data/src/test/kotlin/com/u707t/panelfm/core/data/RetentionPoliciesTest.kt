package com.u707t.panelfm.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地数据回收策略与「读完」判定（审计 🔵4 / 🔵6 / P1-1）。
 *
 * 这里钉的是两件容易搞错的事：
 *  1. `path_history` / `reader_pos_*` 过去只有「手动清空」一个出口，需要一条自动回收路径；
 *  2. 「读完」**不能**用比例判定（EPUB 的 fraction 是章内比例）—— 判错会删掉续读点。
 */
class RetentionPoliciesTest {

    // ------------------------------------------------------------ 路径历史回收

    @Test
    fun `过期截止时间 = now - 180 天`() {
        val now = 1_700_000_000_000L
        assertEquals(now - 180L * 24 * 60 * 60 * 1000, PathHistoryRetention.cutoffMillis(now))
        assertEquals(180, PathHistoryRetention.MAX_AGE_DAYS)
    }

    @Test
    fun `回收参数化语句：丢弃过期行 + 只留最近 1000 行`() {
        assertEquals("visited_at < ?", PathHistoryRetention.expiredWhere())
        val trim = PathHistoryRetention.trimWhere()
        assertTrue("应当用子查询保留最近 N 行：$trim", trim.startsWith("uri NOT IN (SELECT uri FROM path_history"))
        assertTrue("行数上限必须参数化：$trim", trim.endsWith("LIMIT ?)"))
        assertEquals(1000, PathHistoryRetention.MAX_ROWS)
    }

    @Test
    fun `回收节流按时间戳：本进程首次访问兜一次，之后每 6 小时一次`() {
        val now = 1_700_000_000_000L
        assertEquals(6L * 60 * 60 * 1000, PathHistoryRetention.PRUNE_INTERVAL_MS)
        assertTrue("首次访问（lastPruneAt = 0）就该回收", PathHistoryRetention.shouldPrune(now, lastPruneAt = 0L))
        assertFalse(PathHistoryRetention.shouldPrune(now, now - 1_000L))
        assertFalse(
            PathHistoryRetention.shouldPrune(now, now - PathHistoryRetention.PRUNE_INTERVAL_MS + 1),
        )
        assertTrue(
            PathHistoryRetention.shouldPrune(now, now - PathHistoryRetention.PRUNE_INTERVAL_MS),
        )
    }

    // ------------------------------------------------------------ 阅读位置回收

    @Test
    fun `键名与上限：超过 200 条按时间戳裁掉最旧的`() {
        assertEquals("reader_pos_abc123", ReaderPositionRetention.keyName("abc123"))
        assertEquals(200, ReaderPositionRetention.MAX_ENTRIES)
        assertEquals(0, ReaderPositionRetention.overflow(200))
        assertEquals(1, ReaderPositionRetention.overflow(201))
        assertEquals(37, ReaderPositionRetention.overflow(237))
    }

    @Test
    fun `从位置记录里取时间戳：脏数据按 0（最旧，优先被裁）`() {
        assertEquals(1_700_000_000_000L, ReaderPositionRetention.timestampOf("3|0.5|1700000000000"))
        assertEquals(0L, ReaderPositionRetention.timestampOf("坏数据"))
        assertEquals(0L, ReaderPositionRetention.timestampOf(null))
        assertEquals(0L, ReaderPositionRetention.timestampOf(42L))
    }

    // ------------------------------------------------------------ 「读完」判定（P1-1）

    @Test
    fun `EPUB 读完只看最后一章：中途章节滚到底不得当成读完`() {
        // 第 3 章（共 8 章）滚到底 —— P1-1 里续读点就是在这里被删掉的
        assertFalse(ReaderPositionRetention.epubFinished(chapterIndex = 2, chapterCount = 8, chapterProgress = 0.99f))
        assertFalse(ReaderPositionRetention.epubFinished(2, 8, 1f))
        // 最后一章到底 → 读完
        assertTrue(ReaderPositionRetention.epubFinished(7, 8, 0.99f))
        assertTrue(ReaderPositionRetention.epubFinished(7, 8, 1f))
        // 最后一章但还没到底 → 没读完
        assertFalse(ReaderPositionRetention.epubFinished(7, 8, 0.5f))
        // 单章文档：到底即读完
        assertTrue(ReaderPositionRetention.epubFinished(0, 1, 0.995f))
        // 章数未知 / 下标越界（书变短了）：一律不判读完，宁可不删
        assertFalse(ReaderPositionRetention.epubFinished(0, 0, 1f))
        assertFalse(ReaderPositionRetention.epubFinished(9, 8, 1f))
    }

    @Test
    fun `PDF 读完看页号：2 页文档停在第一页不算读完`() {
        // 过去用 fraction 判：第 1 页 fraction = 0/(2-1) = 0 也命中「读完」→ 永远不记忆
        assertFalse(ReaderPositionRetention.pdfFinished(pageIndex = 0, pageCount = 2))
        assertTrue(ReaderPositionRetention.pdfFinished(1, 2))
        assertTrue(ReaderPositionRetention.pdfFinished(9, 10))
        assertFalse(ReaderPositionRetention.pdfFinished(8, 10))
        // 页数未知（解析失败 / 0 页）→ 不判读完
        assertFalse(ReaderPositionRetention.pdfFinished(0, 0))
    }

    // ------------------------------------------------------------ 活动标签下标

    @Test
    fun `活动标签下标夹回范围（标签被关掉后冷启动不会停到错的标签）`() {
        assertEquals("没有标签时归零", 0, clampActiveTabIndex(3, 0))
        assertEquals("负数归一", 0, clampActiveTabIndex(-1, 3))
        assertEquals("越界夹到最后一个", 2, clampActiveTabIndex(9, 3))
        assertEquals("合法值原样", 1, clampActiveTabIndex(1, 3))
    }
}
