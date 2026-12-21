package com.u707t.panelfm.ui.connections

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 局域网扫描页的两条 🔵（第二轮审计）：
 *  - 多网段文案只给最后一段补 `/24`；
 *  - `stop()` 之后立刻 `start()`，旧协程的 `finally` 会把新扫描的 `scanning` 复位。
 */
class LanScanStopAndLabelTest {

    @Test
    fun `多网段文案每段都带掩码`() {
        // 旧实现 `prefixes.joinToString(", ") + ".0/24"` → "192.168.1, 10.8.0.0/24"
        assertEquals("192.168.1.0/24, 10.8.0.0/24", lanSubnetLabel(listOf("192.168.1", "10.8.0")))
        assertEquals("172.16.5.0/24", lanSubnetLabel(listOf("172.16.5")))
        assertEquals("未检测到（请确认 Wi-Fi / 网络连接）", lanSubnetLabel(emptyList()))
    }

    @Test
    fun `停止后立刻再开始，旧协程不能复位新扫描`() {
        val gen = ScanGeneration()
        val first = gen.next()
        assertTrue("第一次扫描自己收尾时应当复位", gen.isCurrent(first))

        // stop()（旧协程还在取消路上）→ start() 领新号
        val second = gen.next()
        assertFalse("旧代号必须失效，否则它会把新扫描的 scanning 改成 false", gen.isCurrent(first))
        assertTrue(gen.isCurrent(second))

        // 再停再开一次：同样只认最新代号
        val third = gen.next()
        assertFalse(gen.isCurrent(first))
        assertFalse(gen.isCurrent(second))
        assertTrue(gen.isCurrent(third))
    }

    @Test
    fun `代号从 1 起单调递增`() {
        val gen = ScanGeneration()
        assertEquals(1, gen.next())
        assertEquals(2, gen.next())
        assertEquals(3, gen.next())
    }
}
