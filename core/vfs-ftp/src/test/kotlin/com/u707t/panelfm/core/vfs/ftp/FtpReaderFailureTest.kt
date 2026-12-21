package com.u707t.panelfm.core.vfs.ftp

import com.u707t.panelfm.core.vfs.VfsException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * FTP 读流错误口径（审计 🟡：非 WebDAV reader 把原始 IOException 抛给 UI）。
 *
 * 纯映射部分；端到端（fake stream 第 N 次 read 抛 SocketException + 会话状态迁移）见
 * `FtpTransferIsolationTest`。
 */
class FtpReaderFailureTest {

    @Test
    fun `IO异常归一成可重试网络错误并保留cause`() {
        val reset = SocketException("Connection reset")
        val failure = ftpReadFailure(reset)
        assertTrue("必须是网络错误：$failure", failure is VfsException.Network)
        val network = failure as VfsException.Network
        assertEquals(VfsException.Network.Kind.UNREACHABLE, network.kind)
        assertTrue("文案要说明读取中断：${network.message}", network.message.orEmpty().contains("读取中断"))
        assertTrue("文案要说明可重试：${network.message}", network.message.orEmpty().contains("可重试"))
        assertTrue("必须保留原始异常", network.cause === reset)
        assertEquals("UI 文案必须是中文", "无法访问该地址", network.userMessage)
    }

    @Test
    fun `超时归TIMEOUT`() {
        val failure = ftpReadFailure(SocketTimeoutException("Read timed out")) as VfsException.Network
        assertEquals(VfsException.Network.Kind.TIMEOUT, failure.kind)
        assertEquals("连接超时：请检查网络或端口", failure.userMessage)
    }

    @Test
    fun `已有语义的VfsException原样返回`() {
        val protocol = VfsException.ProtocolError("无法开始下载：550")
        assertTrue("已有语义不能被归成网络错误", ftpReadFailure(protocol) === protocol)
        val quota = VfsException.Quota("服务器空间不足")
        assertTrue(ftpReadFailure(quota) === quota)
    }

    @Test
    fun `非IO异常不冒充网络问题`() {
        val failure = ftpReadFailure(IllegalStateException("状态错乱"))
        assertTrue("非 IO 应归协议错误：$failure", failure is VfsException.ProtocolError)
        assertTrue("文案要说明是读取中断：${failure.message}", failure.message.orEmpty().contains("读取中断"))
    }

    @Test
    fun `取消原样透传`() {
        val cancelled = CancellationException("用户取消")
        var thrown: Throwable? = null
        try {
            ftpReadFailure(cancelled)
        } catch (e: Throwable) {
            thrown = e
        }
        assertTrue("取消必须原样抛出：$thrown", thrown === cancelled)
    }

    @Test
    fun `空消息的IO异常也有可读文案`() {
        val failure = ftpReadFailure(IOException()) as VfsException.Network
        assertTrue(
            "message 为空时要用类名兜底，不能出现「读取中断：，可重试」：${failure.message}",
            failure.message.orEmpty().contains("IOException"),
        )
    }
}
