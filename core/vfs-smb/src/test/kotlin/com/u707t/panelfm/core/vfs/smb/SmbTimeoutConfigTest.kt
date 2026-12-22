package com.u707t.panelfm.core.vfs.smb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 5 批 🟡3：`soTimeout` 不能当「空闲读超时」。
 *
 * 旧实现 `.withSoTimeout(cfg.timeoutMs)`（30 秒）：SMB2 **没有心跳**，会话空闲 30 秒就会
 * `SocketTimeoutException` → SMBJ 关连接并把在途请求全部 fail。后果：闲置后首次操作要重连、
 * **SMB 视频暂停 30 秒再续播直接报错**、长空闲会话反复重建。
 *
 * 修法：`withSoTimeout(0)`（SMBJ 自己的默认值），请求级超时仍由 `withTimeout` 提供；
 * 空闲 / 半开连接交给「失效状态映射 + 重连」（第 5 批 🟡4）。
 */
class SmbTimeoutConfigTest {

    private fun config(timeoutMs: Long = 30_000L) = SmbConfig(
        host = "nas",
        port = 445,
        domain = "WORKGROUP",
        user = "u",
        password = "p",
        defaultShare = "public",
        timeoutMs = timeoutMs,
    )

    @Test
    fun `socket读超时必须关闭（沿用smbj默认0）`() {
        val built = smbBuildConfig(config())
        assertEquals(
            "soTimeout 必须为 0：设成 timeoutMs 会把空闲会话判超时并让 SMBJ 关掉连接",
            0,
            built.soTimeout,
        )
    }

    @Test
    fun `请求级超时仍然生效`() {
        val built = smbBuildConfig(config(timeoutMs = 12_000L))
        assertEquals("请求级超时仍走 withTimeout(cfg.timeoutMs)", 12_000L, built.readTimeout)
        assertTrue("写超时同样要有界", built.writeTimeout > 0L)
    }

    @Test
    fun `无关的默认值不受影响`() {
        val built = smbBuildConfig(config())
        assertEquals("DFS 必须保持关闭（避免 JNA 本地库依赖）", false, built.isDfsEnabled)
    }
}
