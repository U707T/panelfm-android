package com.u707t.panelfm.core.vfs.smb

import com.hierynomus.mserref.NtStatus
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 5 批复核 R2 / R1：流失败必须能自愈。
 *
 * 旧实现把 `file` 直接留在 reader / writer 里，`ensureOpen()` 看到 `file != null` 就短路：
 * 一次网络抖动之后那个 reader / writer 永久坏掉（视频续播、重试上传都不会自愈）。
 * 现在句柄走 [SmbStreamHandle]：失败 → `release()` → 下一次 `get()` 重新打开。
 *
 * R1：`soTimeout = 0` 之后半开连接不会自己报错，必须由「传输层超时 / 断链」触发丢弃连接。
 */
class SmbStreamRecoveryTest {

    private val target = VfsUri.of("smb", "nas", "/share/docs/报告.bin")

    // ------------------------------------------------------------------ 句柄复位（R2）

    @Test
    fun `失败后句柄复位，下一次取用会重新打开`() = runBlocking {
        var opens = 0
        val closed = mutableListOf<String>()
        val handle = SmbStreamHandle(
            open = { "handle-${++opens}" },
            close = { closed += it },
        )

        val first = handle.get()
        assertEquals("handle-1", first)
        assertEquals("连续取用不应重复打开", 1, handle.openCount)

        // 模拟一次网络抖动：句柄被复位
        handle.release()
        assertEquals(listOf("handle-1"), closed)
        assertNull("复位后必须为空，否则 ensureOpen 会一直短路", handle.current())

        val second = handle.get()
        assertEquals("第二次取用必须重新打开（这就是自愈）", "handle-2", second)
        assertEquals(2, handle.openCount)
    }

    @Test
    fun `打开失败时句柄保持为空，下一次会重试`() = runBlocking {
        var attempts = 0
        val handle = SmbStreamHandle(
            open = {
                attempts++
                if (attempts == 1) throw java.net.SocketException("Connection reset")
                "handle-ok"
            },
            close = { },
        )

        var thrown: Throwable? = null
        try {
            handle.get()
        } catch (e: Throwable) {
            thrown = e
        }
        assertTrue("第一次打开应失败：$thrown", thrown is java.net.SocketException)
        assertEquals("失败的打开不算一次成功打开", 0, handle.openCount)
        assertNull(handle.current())

        assertEquals("handle-ok", handle.get())
        assertEquals(2, attempts)
        assertEquals(1, handle.openCount)
    }

    @Test
    fun `复位可以重复调用且只关一次旧句柄`() = runBlocking {
        val closed = mutableListOf<String>()
        val handle = SmbStreamHandle(open = { "h" }, close = { closed += it })
        handle.get()
        handle.release()
        handle.release()
        assertEquals(listOf("h"), closed)
    }

    // ------------------------------------------------------------------ 丢弃连接的判据（R1 / R2）

    @Test
    fun `会话失效类状态要丢弃连接`() {
        listOf(
            NtStatus.STATUS_NETWORK_NAME_DELETED,
            NtStatus.STATUS_USER_SESSION_DELETED,
            NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
            NtStatus.STATUS_FILE_CLOSED,
        ).forEach { status ->
            assertTrue("$status 必须丢连接", smbStreamFailureDropsConnection(apiException(status)))
        }
    }

    @Test
    fun `传输层超时与断链要丢弃连接`() {
        listOf(
            java.net.SocketTimeoutException("Read timed out"),
            java.util.concurrent.TimeoutException("packet timeout"),
            java.io.EOFException("unexpected end of stream"),
            java.net.SocketException("Connection reset"),
            java.io.IOException("Broken pipe"),
        ).forEach { failure ->
            assertTrue("${failure.javaClass.simpleName} 必须丢连接（半开连接只能靠这里暴露）", smbStreamFailureDropsConnection(failure))
        }
        // smbj 对已被关掉的共享抛的是运行期异常 + 文案
        assertTrue(
            smbStreamFailureDropsConnection(com.hierynomus.smbj.common.SMBRuntimeException("\\\\nas\\share has already been closed")),
        )
    }

    @Test
    fun `单次操作的失败不该丢连接`() {
        listOf(
            VfsException.Quota("共享空间不足"),
            VfsException.NotFound(target),
            VfsException.Permission("没有访问权限"),
            apiException(NtStatus.STATUS_ACCESS_DENIED),
            apiException(NtStatus.STATUS_DISK_FULL),
            apiException(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND),
        ).forEach { failure ->
            assertFalse("${failure.javaClass.simpleName} 不是连接问题，丢连接只会让用户白等重连", smbStreamFailureDropsConnection(failure))
        }
    }

    @Test
    fun `取消永远不丢连接也不复位`() {
        val cancelled = kotlinx.coroutines.CancellationException("用户取消")
        assertFalse(smbStreamFailureDropsConnection(cancelled))
        assertFalse(smbTransportLost(cancelled))
    }

    @Test
    fun `已映射的网络错误按 kind 决定是否丢连接`() {
        fun network(kind: VfsException.Network.Kind) = VfsException.Network(kind, "测试")
        assertTrue(smbStreamFailureDropsConnection(network(VfsException.Network.Kind.UNREACHABLE)))
        assertTrue(smbStreamFailureDropsConnection(network(VfsException.Network.Kind.TIMEOUT)))
        assertTrue(smbStreamFailureDropsConnection(network(VfsException.Network.Kind.DISCONNECTED)))
        assertFalse("DNS / TLS / 局域网未授权与这条连接本身无关", smbStreamFailureDropsConnection(network(VfsException.Network.Kind.DNS)))
        assertFalse(smbStreamFailureDropsConnection(network(VfsException.Network.Kind.TLS)))
    }

    // ------------------------------------------------------------------ socket 层（R1）

    @Test
    fun `socket 工厂打开 keepalive`() {
        val factory = SmbKeepAliveSocketFactory()
        factory.createSocket().use { socket ->
            assertTrue("SO_KEEPALIVE 必须打开（soTimeout=0 之后没人会发现僵尸连接）", socket.keepAlive)
        }
    }

    @Test
    fun `smb 配置使用 keepalive 工厂`() {
        val cfg = smbBuildConfig(
            SmbConfig(
                host = "nas",
                port = 445,
                domain = "",
                user = "u",
                password = "p",
                defaultShare = "public",
                timeoutMs = 30_000L,
            ),
        )
        assertTrue("必须挂上 keepalive 工厂：${cfg.socketFactory}", cfg.socketFactory is SmbKeepAliveSocketFactory)
    }

    private fun apiException(status: NtStatus): com.hierynomus.mssmb2.SMBApiException {
        val header = com.hierynomus.mssmb2.SMB2PacketHeader()
        header.statusCode = status.value
        return com.hierynomus.mssmb2.SMBApiException(header, "test")
    }
}
