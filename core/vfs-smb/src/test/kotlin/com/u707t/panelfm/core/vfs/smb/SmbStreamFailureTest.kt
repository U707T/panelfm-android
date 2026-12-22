package com.u707t.panelfm.core.vfs.smb

import com.hierynomus.mserref.NtStatus
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 5 批 🟡2：写侧异常归一。
 *
 * 旧实现 `write` / `ensureOpen` / `commit` 三处都没有 `mapError`：上传失败时
 * `STATUS_DISK_FULL ...` 这类 smbj 英文原文直出 UI，而顶部会话状态还写着「就绪」。
 * 这里覆盖三类最常遇到的失败（配额 / 文件被占用 / 断链）与取消透传。
 */
class SmbStreamFailureTest {

    private val fallback = VfsUri.of("smb", "nas", "/")
    private val target = VfsUri.of("smb", "nas", "/share/docs/报告.docx")

    /** 构造真实的 smbj 异常（状态码走 packet header，smbj 只提供这个入口）。 */
    private fun apiException(status: NtStatus): com.hierynomus.mssmb2.SMBApiException {
        val header = com.hierynomus.mssmb2.SMB2PacketHeader()
        header.statusCode = status.value
        return com.hierynomus.mssmb2.SMBApiException(header, "test")
    }

    // ------------------------------------------------------------------ 三类常见写失败

    @Test
    fun `写侧配额不足归Quota且不冒充网络错误`() {
        val failure = smbWriteFailure(apiException(NtStatus.STATUS_DISK_FULL), target, fallback)
        assertTrue("DISK_FULL 必须归配额：$failure", failure is VfsException.Quota)
        assertEquals("共享空间不足", failure.userMessage)
        assertFalse(
            "配额问题不能露出英文原文：${failure.message}",
            failure.message.orEmpty().contains("STATUS_DISK_FULL"),
        )
    }

    @Test
    fun `写侧文件被占用给出可操作文案`() {
        val failure = smbWriteFailure(apiException(NtStatus.STATUS_SHARING_VIOLATION), target, fallback)
        assertTrue("被占用不能归成协议错误：$failure", failure !is VfsException.ProtocolError)
        assertTrue("文案要说清是被占用：${failure.message}", failure.message.orEmpty().contains("文件正被占用"))
        assertTrue("文案要指出是哪个文件：${failure.message}", failure.message.orEmpty().contains("/share/docs/报告.docx"))
        assertTrue(
            "userMessage 也必须是这句话（UI 只读 userMessage）：${failure.userMessage}",
            failure.userMessage.contains("文件正被占用"),
        )

        val locked = smbWriteFailure(apiException(NtStatus.STATUS_FILE_LOCK_CONFLICT), target, fallback)
        assertTrue("字节区间锁同口径：${locked.message}", locked.message.orEmpty().contains("文件正被占用"))
    }

    @Test
    fun `写侧断链归一成可重试网络错误并保留cause`() {
        val reset = java.net.SocketException("Connection reset by peer")
        val failure = smbWriteFailure(reset, target, fallback)
        assertTrue("必须是网络错误：$failure", failure is VfsException.Network)
        val network = failure as VfsException.Network
        assertEquals(VfsException.Network.Kind.UNREACHABLE, network.kind)
        assertTrue("文案要说明写入中断：${network.message}", network.message.orEmpty().contains("写入中断"))
        assertTrue("文案要说明可重试：${network.message}", network.message.orEmpty().contains("可重试"))
        assertTrue("必须保留原始异常", network.cause === reset)
        assertEquals("UI 文案必须是中文", "无法访问该地址", network.userMessage)
        assertFalse(
            "userMessage 不能露出英文原文：${network.userMessage}",
            network.userMessage.contains("reset", ignoreCase = true),
        )
    }

    @Test
    fun `写侧超时归TIMEOUT且文案是写入中断`() {
        val failure = smbWriteFailure(java.net.SocketTimeoutException("Read timed out"), target, fallback)
        assertEquals(VfsException.Network.Kind.TIMEOUT, (failure as VfsException.Network).kind)
        assertTrue(failure.message.orEmpty().contains("写入中断"))
        assertEquals("连接超时：请检查网络或端口", failure.userMessage)
    }

    @Test
    fun `读写两侧只差文案前缀`() {
        val reset = java.net.SocketException("broken pipe")
        val read = smbReadFailure(reset, target, fallback).message.orEmpty()
        val write = smbWriteFailure(reset, target, fallback).message.orEmpty()
        assertTrue(read.contains("读取中断"))
        assertTrue(write.contains("写入中断"))
        assertEquals("除前缀外应完全一致", read.replace("读取中断", "写入中断"), write)
    }

    // ------------------------------------------------------------------ 既有语义原样保留

    @Test
    fun `写侧已是VfsException时原样返回`() {
        val quota = VfsException.Quota("共享空间不足")
        assertTrue(smbWriteFailure(quota, target, fallback) === quota)
    }

    @Test
    fun `写侧非IO异常不冒充网络问题`() {
        val failure = smbWriteFailure(IllegalStateException("句柄未打开"), target, fallback)
        assertTrue("非 IO 应归协议错误：$failure", failure is VfsException.ProtocolError)
        assertTrue("文案要说明是写入中断：${failure.message}", failure.message.orEmpty().contains("写入中断"))
    }

    @Test
    fun `写侧取消原样透传`() {
        val cancelled = kotlinx.coroutines.CancellationException("用户取消上传")
        var thrown: Throwable? = null
        try {
            smbWriteFailure(cancelled, target, fallback)
        } catch (e: Throwable) {
            thrown = e
        }
        assertTrue("取消必须原样抛出：$thrown", thrown === cancelled)
    }
}
