package com.u707t.panelfm.core.vfs.sftp

import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.CancellationException
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.common.SftpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * SFTP 读流错误口径（审计 🟡：非 WebDAV reader 把原始 IOException 抛给 UI）。
 *
 * 这里测的是 `SftpReader` 实际使用的两个纯函数：`sftpReadFailure` / `sftpStatusFailure`
 * （`SftpReader` 内部就是 `readFailure(e) = sftpReadFailure(e, uri).also(::publishReadFailure)`，
 * 真正的 `channel.read` 需要活的 SFTP 会话，本机 runner 不搭服务端）。
 */
class SftpReaderFailureTest {

    private val target = VfsUri.of("sftp", "nas", "/share/视频/大文件.mkv")

    @Test
    fun `IO异常归一成可重试网络错误并保留cause`() {
        val reset = SocketException("Connection reset")
        val failure = sftpReadFailure(reset, target)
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
        val failure = sftpReadFailure(SocketTimeoutException("Read timed out"), target) as VfsException.Network
        assertEquals(VfsException.Network.Kind.TIMEOUT, failure.kind)
        assertEquals("连接超时：请检查网络或端口", failure.userMessage)
    }

    @Test
    fun `状态码语义优先于网络归一`() {
        val notFound = sftpReadFailure(SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "no such file"), target)
        assertTrue("读的时候文件没了 = NotFound：$notFound", notFound is VfsException.NotFound)
        val denied = sftpReadFailure(SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "denied"), target)
        assertTrue("没权限不能归成网络错误：$denied", denied is VfsException.Permission)
        val quota = sftpReadFailure(SftpException(SftpConstants.SSH_FX_QUOTA_EXCEEDED, "quota"), target)
        assertTrue("配额不能归成网络错误：$quota", quota is VfsException.Quota)
    }

    @Test
    fun `未知状态码的SFTP异常按IO处理`() {
        val failure = sftpReadFailure(SftpException(SftpConstants.SSH_FX_FAILURE, "failure"), target)
        assertTrue("SSH_FX_FAILURE 没有更细语义，按断流处理：$failure", failure is VfsException.Network)
        assertTrue("必须保留 cause", failure.cause != null)
    }

    @Test
    fun `已有语义的VfsException原样返回`() {
        val auth = VfsException.Auth("认证失败（401）", 401)
        assertTrue(sftpReadFailure(auth, target) === auth)
    }

    /** R6①：写流断链与读侧同一套口径（SFTP 侧之前只有读侧用例）。 */
    @Test
    fun `写流断链归一成可重试写入中断`() {
        val reset = SocketException("Connection reset")
        val failure = sftpWriteFailure(reset, target)
        assertTrue("写流失败要归一到 Network：$failure", failure is VfsException.Network)
        val network = failure as VfsException.Network
        assertEquals(VfsException.Network.Kind.UNREACHABLE, network.kind)
        assertTrue("文案前缀是写入中断：${network.message}", network.message.orEmpty().contains("写入中断"))
        assertTrue("文案要说明可重试：${network.message}", network.message.orEmpty().contains("可重试"))
        assertTrue("必须保留 cause", network.cause === reset)
        assertEquals("UI 文案必须是中文", "无法访问该地址", network.userMessage)

        val timeout = sftpWriteFailure(SocketTimeoutException("Write timed out"), target)
        assertEquals(VfsException.Network.Kind.TIMEOUT, (timeout as VfsException.Network).kind)
        assertTrue("超时文案也要带写入中断：${timeout.message}", timeout.message.orEmpty().contains("写入中断"))
    }
    @Test
    fun `非IO异常不冒充网络问题`() {
        val failure = sftpReadFailure(IllegalStateException("状态错乱"), target)
        assertTrue("非 IO 应归协议错误：$failure", failure is VfsException.ProtocolError)
        assertTrue("文案要说明是读取中断：${failure.message}", failure.message.orEmpty().contains("读取中断"))
    }

    @Test
    fun `取消原样透传`() {
        val cancelled = CancellationException("用户取消")
        var thrown: Throwable? = null
        try {
            sftpReadFailure(cancelled, target)
        } catch (e: Throwable) {
            thrown = e
        }
        assertTrue("取消必须原样抛出：$thrown", thrown === cancelled)
    }

    @Test
    fun `空消息的IO异常用类名兜底`() {
        val failure = sftpReadFailure(IOException(), target) as VfsException.Network
        assertTrue("不能出现「读取中断：，可重试」：${failure.message}", failure.message.orEmpty().contains("IOException"))
    }
}
