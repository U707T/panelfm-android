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
    fun `等待后欠账保留而不是清零`() {
        val limiter = RateLimiter(bytesPerSecond = 1000)
        val first = limiter.consume(2000, nowMs = 0)
        assertTrue(first > 0)
        // 旧语义「等待后清零」会让这里返回 0；新语义保留欠账（1000-1000=0 之后仍会被后续灌满触发）
        limiter.consume(1000, nowMs = first)
        val third = limiter.consume(1000, nowMs = first)
        assertTrue("欠账应保留：持续灌数据必须持续受限", third > 0)
    }

    @Test
    fun `reset 清掉欠账`() {
        val limiter = RateLimiter(bytesPerSecond = 1000)
        assertTrue(limiter.consume(5000, nowMs = 0) > 0)
        limiter.reset()
        assertEquals(0L, limiter.consume(500, nowMs = 0))
    }

    @Test
    fun `匀速传输不触发限速`() {
        // 稳态：每 chunk 的耗时正好等于「按设定速率应耗的时间」→ 不该被限速。
        // 这证明限速器不会把正常速度的传输拖慢（第一版曾因时间不还账而永远超预算）。
        val bps = 10_000L
        val chunk = 3_000L
        val limiter = RateLimiter(bps)
        var now = 0L
        var waited = 0L
        repeat(40) {
            waited += limiter.consume(chunk, nowMs = now)
            now += chunk * 1000L / bps
        }
        assertEquals("匀速传输不应被额外限速", 0L, waited)
    }

    @Test
    fun `突发传输被限速但单次等待有上限`() {
        // 突发：chunk 远大于「一个窗口的预算」。
        //
        // 如实说明这里的设计取舍：单次等待封顶 1000ms（一次最多睡一个窗口），
        // 所以**单个超大 chunk** 的实际速率会高于设定值 —— 这是刻意的：
        // 不封顶的话「暂停很久后恢复」会算出几十秒的睡眠，表现为卡死。
        // 真实传输的 chunk 是 256 KB，与常见档位（≥256 KB/s）同量级，不会触发这种极端。
        //
        // 本测试钉住的是「确实被限速了」而不是「精确跑满」：
        val bps = 10_000L
        val chunk = 30_000L       // 一次就要 3 秒的预算
        val limiter = RateLimiter(bps)
        var now = 0L
        var waited = 0L
        repeat(10) {
            val w = limiter.consume(chunk, nowMs = now)
            waited += w
            now += w
        }
        assertTrue("突发场景必须触发限速（waited=$waited）", waited > 0)
        // 每次最多睡 1000ms → 10 个突发 chunk 的累计等待应在 9~10 秒之间
        assertTrue("累计等待应接近封顶值（waited=$waited）", waited >= 9_000L)
        assertTrue("单次等待不得超过 1000ms（waited=$waited）", waited <= 10 * 1000L)
    }

    @Test
    fun `时间流逝会还掉预算`() {
        val limiter = RateLimiter(bytesPerSecond = 1000)
        // 灌满一个窗口的预算
        assertEquals(0L, limiter.consume(1000, nowMs = 0))
        // 时间过了 1 秒：预算被还清，下一窗口可再传满
        assertEquals(0L, limiter.consume(1000, nowMs = 1000))
        // 过了 10 秒，还能继续
        assertEquals(0L, limiter.consume(1000, nowMs = 11_000))
    }

    @Test
    fun `超预算按速率折算等待而不是永远封顶`() {
        // bps=1000，灌 3000 → 超出 2000 → 理论上要等 2000ms，但单次封顶 1000ms。
        val limiter = RateLimiter(bytesPerSecond = 1000)
        val first = limiter.consume(3000, nowMs = 0)
        assertEquals("单次等待应封顶 1000ms", 1000L, first)
        // 时间推进了 1000ms：按 1000 B/s 还掉 1000 字节预算，
        // 剩余欠账 = 2000（超出）- 1000（扣掉一个窗口）- 1000（时间还账）= 0 → 不等待
        assertEquals("欠账被时间还清后不应再等", 0L, limiter.consume(1000, nowMs = first))
    }

    @Test
    fun `真实链路下实测速率贴近设定值`() {
        // 这条测试复刻 TransferTask 的真实调用方式：
        //   - chunk = 256 KB（BUFFER_SIZE）
        //   - chunk 之间有少量 IO 耗时（这里取 2ms，模拟本地/局域网）
        //   - 超预算时 delay(waitMs)，时间推进
        //
        // 它抓的是「等待花掉的时间被重复还账」这类错误：
        // 曾把 `windowBytes -= bps` 和「按流逝时间还账」叠加使用，
        // 导致 sleep 被抵消，实测速率 2~20 倍（档位越大越离谱）。
        val cases = listOf(256L * 1024, 1L * 1024 * 1024, 5L * 1024 * 1024, 20L * 1024 * 1024)
        for (bps in cases) {
            val chunk = 256L * 1024
            val ioMs = 2L
            val limiter = RateLimiter(bps)
            var now = 0L
            var totalBytes = 0L
            repeat(1500) {
                now += limiter.consume(chunk, nowMs = now)
                now += ioMs
                totalBytes += chunk
            }
            val effectiveBps = totalBytes * 1000.0 / now
            val ratio = effectiveBps / bps
            assertTrue(
                "档位 ${bps / 1024}KB/s 实测 ${(effectiveBps / 1048576).toInt()}MB/s = ${"%.2f".format(ratio)}x，" +
                    "应落在 0.9~1.1 倍（限速必须真的生效）",
                ratio in 0.9..1.1,
            )
        }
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
