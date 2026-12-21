package com.u707t.panelfm.ui.preview

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 播放数据源「零进展读」守卫的回归（`MediaReadGuard.kt`）。
 *
 * 要守住的行为：远端偶发 0 字节读**不能原样透传给 Media3**（它会一直等：停在缓冲态、
 * 无错误、无文案），连续 3 次就转成 IOException，走现有「存储可能已断开」的文案。
 */
class MediaReadGuardTest {

    @Test
    fun `连续 0 读才累加，读到数据或 EOF 都归零`() {
        var streak = 0
        streak = zeroReadStreak(streak, 0)
        assertEquals(1, streak)
        streak = zeroReadStreak(streak, 0)
        assertEquals(2, streak)
        assertEquals("读到数据 = 有进展", 0, zeroReadStreak(streak, 8_192))
        assertEquals("EOF 也是正常结束", 0, zeroReadStreak(streak, -1))
        // 中间夹一次数据就要重新计数（不能把「偶发 0」攒成误杀）
        assertEquals(1, zeroReadStreak(0, 0))
        assertEquals(0, zeroReadStreak(2, 1))
    }

    @Test
    fun `第 3 次连续 0 读才判失败（前两次放过）`() {
        assertFalse(shouldFailOnZeroRead(0))
        assertFalse("偶发 1 次不能断流", shouldFailOnZeroRead(1))
        assertFalse("偶发 2 次也不能断流", shouldFailOnZeroRead(2))
        assertTrue("第 3 次 = 源已停止响应", shouldFailOnZeroRead(3))
        assertTrue(shouldFailOnZeroRead(4))
    }

    @Test
    fun `模拟 Media3 的读取序列：偶发 0 读不影响，连续 0 读第 3 拍抛 IO 错误`() {
        val sequence = listOf(4_096, 0, 4_096, 0, 0, 4_096, 0, 0, 0)
        var streak = 0
        var failedAt = -1
        sequence.forEachIndexed { index, n ->
            streak = zeroReadStreak(streak, n)
            if (shouldFailOnZeroRead(streak)) {
                failedAt = if (failedAt < 0) index else failedAt
            }
        }
        assertEquals("只有最后连续三个 0 才该断流（前两组都是偶发）", 8, failedAt)
    }

    @Test
    fun `错误文案与类型：必须是 IOException 且带上已读字节`() {
        val e = noProgressException(1_234_567)
        // 返回类型在签名上就是 IOException（Media3 只把它当数据源 IO 错误），这里锁运行时类型
        assertTrue("Media3 只把 IOException 当数据源错误", IOException::class.java.isInstance(e))
        // 与 core 主流口径（BoundedRead / Streams / VfsCopy）完全同一句
        assertEquals("读取无进展：源已停止响应（已读 1234567 字节）", e.message)
        assertEquals("读取无进展：源已停止响应（已读 0 字节）", noProgressMessage(0))
        assertEquals("时长与零读上限要和既有的上限口径一致", 3, ZeroReadLimit)
    }

    /**
     * `length == 0` 的读也要计入：契约要求返回 0，但那也是「没有进展」，
     * 反复的空读不能绕过守卫（旧实现在 read() 里提前 return 0 把它漏掉了）。
     */
    @Test
    fun `零长度读同样计入连续零读`() {
        var streak = 0
        repeat(2) { streak = zeroReadStreak(streak, 0) }
        assertFalse("两次还算偶发", shouldFailOnZeroRead(streak))
        streak = zeroReadStreak(streak, 0)
        assertTrue("第三次就该报错，哪怕这次是 length==0", shouldFailOnZeroRead(streak))
    }
}
