package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.common.Fmt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「转为 APK」写盘阶段的两块纯逻辑（见 ApkConvertWrite.kt）。
 *
 * 回归点：
 *  - 空间预检的 1.05 余量：旧实现转换完直接开写，目标卷只剩一点空间时写到一半炸出
 *    ENOSPC，用户看到的是一个**名字正常、内容残缺**的 APK；
 *  - 写盘进度：签名结束时总进度曾直接算到 100%，写远端大文件时进度条整段不动。
 */
class ApkConvertWriteTest {

    @Test
    fun `空间预检按产物大小留出五个百分点余量`() {
        // 需要 105，可用 100：正好是 1.05 倍，放行
        assertNull(targetSpaceShortfall(105, 100))
        // 需要 106，可用 100：超出余量，拦下
        assertNotNull(targetSpaceShortfall(106, 100))
        assertNull(targetSpaceShortfall(1, 100))
    }

    @Test
    fun `空间不足的文案带需要与可用大小`() {
        val need = 29L * 1024 * 1024
        val free = 12L * 1024 * 1024
        val message = targetSpaceShortfall(need, free)
        assertNotNull(message)
        val text = message.orEmpty()
        assertTrue(text.contains("需要"))
        assertTrue(text.contains("可用"))
        assertTrue(text.contains(Fmt.size(need)))
        assertTrue(text.contains(Fmt.size(free)))
        assertTrue(text.contains("未写入"))
    }

    @Test
    fun `拿不到可用空间或大小未知时不拦`() {
        // SFTP / WebDAV / S3 大多没有 space()：不能把「查不到」当成「0 字节可用」
        assertNull(targetSpaceShortfall(100, null))
        assertNull(targetSpaceShortfall(100, -1))
        assertNull(targetSpaceShortfall(0, 1))
        // 0 是「真的没有空间」，必须拦下（与提取安装包的预检口径一致）
        assertNotNull(targetSpaceShortfall(100, 0))
    }

    @Test
    fun `写盘进度占最后五个百分点`() {
        assertEquals(0.95f, writeOverallFraction(0, 100), 1e-6f)
        assertEquals(0.975f, writeOverallFraction(50, 100), 1e-6f)
        assertEquals(1f, writeOverallFraction(100, 100), 1e-6f)
        // 总量未知按写完处理；超过总量也不超过 1
        assertEquals(1f, writeOverallFraction(1, 0), 1e-6f)
        assertEquals(1f, writeOverallFraction(200, 100), 1e-6f)
    }

    @Test
    fun `写盘文案带百分比与已写总字节`() {
        val total = 29_000_000L
        val done = 12_300_000L
        assertEquals(
            "正在写入目标目录… 42% (${Fmt.size(done)} / ${Fmt.size(total)})",
            writeStageText(done, total),
        )
        assertEquals(
            "正在写入目标目录… 100% (${Fmt.size(total)} / ${Fmt.size(total)})",
            writeStageText(total, total),
        )
        // 总量未知时只报已写字节（不显示「/ 0 B」）
        assertEquals("正在写入目标目录… ${Fmt.size(done)}", writeStageText(done, 0))
    }
}
