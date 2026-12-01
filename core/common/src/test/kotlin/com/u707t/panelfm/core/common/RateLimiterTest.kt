package com.u707t.panelfm.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 传输限速（v2.7.0）：按「字节预算 + 1 秒窗口」节流。
 *
 * 口径是「稳态速率略低于设定值、突发只多睡一个窗口」，所以断言的是
 * **等待时间的量级与单调性**，不是精确到毫秒的速率 —— 精确控速是另一个设计（见 KDoc）。
 */
class RateLimiterTest {

    @Test
    fun `不限速时永远不等待`() {
        val limiter = RateLimiter(0)
        assertFalse(limiter.enabled)
        repeat(100) { assertEquals(0L, limiter.consume(1024 * 1024, nowMs = it * 10L)) }
    }

    @Test
    fun `窗口内未超预算不等待`() {
        val limiter = RateLimiter(bytesPerSecond = 1024)
        // 同一时刻连传 4 × 256 = 1024，正好等于预算
        assertEquals(0L, limiter.consume(256, nowMs = 1000))
        assertEquals(0L, limiter.consume(256, nowMs = 1000))
        assertEquals(0L, limiter.consume(256, nowMs = 1000))
        assertEquals(0L, limiter.consume(256, nowMs = 1000))
    }

    @Test
    fun `超出预算返回等待且不超过一个窗口`() {
        val limiter = RateLimiter(bytesPerSecond = 1000)
        // 一次灌 2000 字节：超出 1000 → 需要等 1000ms，但上限就是 1000ms
        val wait = limiter.consume(2000, nowMs = 0)
        assertTrue("等待时间应大于 0", wait > 0)
        assertTrue("等待时间不应超过一个窗口", wait <= 1000)
    }

    @Test
    fun `等待后窗口重置不再重复等待`() {
        val limiter = RateLimiter(bytesPerSecond = 1000)
        val first = limiter.consume(2000, nowMs = 0)
        assertTrue(first > 0)
        // 窗口已被顺延到 now+first 并清零：下一次消费在同一时刻不再超预算
        assertEquals(0L, limiter.consume(100, nowMs = first))
    }

    @Test
    fun `reset 清掉欠账`() {
        val limiter = RateLimiter(bytesPerSecond = 1000)
        assertTrue(limiter.consume(5000, nowMs = 0) > 0)
        limiter.reset()
        assertEquals(0L, limiter.consume(500, nowMs = 0))
    }

    @Test
    fun `零字节与负数不记账`() {
        val limiter = RateLimiter(bytesPerSecond = 1000)
        assertEquals(0L, limiter.consume(0, nowMs = 0))
        assertEquals(0L, limiter.consume(-5, nowMs = 0))
    }

    @Test
    fun `档位文案与白名单`() {
        assertEquals("不限速", RateLimitPresets.label(0))
        assertEquals("1 MB/s", RateLimitPresets.label(RateLimitPresets.MB1))
        // 未知档位回落不限速（设置文件被改坏时不能把传输锁死）
        assertEquals(0L, RateLimitPresets.sanitize(12345))
        assertEquals(RateLimitPresets.MB5, RateLimitPresets.sanitize(RateLimitPresets.MB5))
    }
}
