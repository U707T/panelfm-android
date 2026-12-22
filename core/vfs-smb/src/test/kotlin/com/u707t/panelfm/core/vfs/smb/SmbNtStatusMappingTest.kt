package com.u707t.panelfm.core.vfs.smb

import com.hierynomus.mserref.NtStatus
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 5 批 🟡5：常见 NtStatus 缺映射。
 *
 * 旧实现只有 LOGON_FAILURE / ACCESS_DENIED / 两个 OBJECT_NOT_FOUND / COLLISION / DISK_FULL，
 * 其余一律 `ProtocolError("…：STATUS_XXX")` —— 用户看到的是「协议错误：STATUS_SHARING_VIOLATION」，
 * 既不知道为什么失败，也不知道该怎么办。
 */
class SmbNtStatusMappingTest {

    private val fallback = VfsUri.of("smb", "nas", "/")
    private val target = VfsUri.of("smb", "nas", "/share/docs/报告.docx")

    private fun map(status: NtStatus, uri: VfsUri? = target) = smbStatusFailure(status, "操作失败", uri, fallback)

    @Test
    fun `文件被占用归可操作文案而不是协议错误`() {
        listOf(NtStatus.STATUS_SHARING_VIOLATION, NtStatus.STATUS_FILE_LOCK_CONFLICT).forEach { status ->
            val failure = map(status)
            assertTrue("$status 不能落到 ProtocolError：$failure", failure !is VfsException.ProtocolError)
            assertTrue("$status 文案要说明被占用：${failure.message}", failure.message.orEmpty().contains("文件正被占用"))
            assertTrue("$status 文案要带路径：${failure.message}", failure.message.orEmpty().contains("报告.docx"))
            assertFalse("$status 不能露出状态码：${failure.userMessage}", failure.userMessage.contains("STATUS_"))
        }
    }

    @Test
    fun `目录非空归冲突`() {
        val failure = map(NtStatus.STATUS_DIRECTORY_NOT_EMPTY)
        assertTrue("DIRECTORY_NOT_EMPTY 应归 Conflict：$failure", failure is VfsException.Conflict)
        assertEquals(target, (failure as VfsException.Conflict).uri)
        assertFalse("不能露出状态码：${failure.userMessage}", failure.userMessage.contains("STATUS_"))
    }

    @Test
    fun `类型不符归参数错误`() {
        listOf(NtStatus.STATUS_NOT_A_DIRECTORY, NtStatus.STATUS_FILE_IS_A_DIRECTORY).forEach { status ->
            val failure = map(status)
            assertTrue("$status 应归 IllegalArgument：$failure", failure is VfsException.IllegalArgument)
            assertTrue("$status 文案要说清类型不符：${failure.message}", failure.message.orEmpty().contains("类型不符"))
            assertTrue("$status 文案要带路径：${failure.message}", failure.message.orEmpty().contains("报告.docx"))
            assertFalse("$status 不能露出状态码：${failure.userMessage}", failure.userMessage.contains("STATUS_"))
        }
    }

    @Test
    fun `NO_SUCH_FILE 与两个 OBJECT_NOT_FOUND 同档`() {
        listOf(
            NtStatus.STATUS_NO_SUCH_FILE,
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
            NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
        ).forEach { status ->
            val failure = map(status)
            assertTrue("$status 应归 NotFound：$failure", failure is VfsException.NotFound)
            assertEquals("文件不存在：报告.docx", failure.userMessage)
        }
    }

    @Test
    fun `没有更细语义的状态仍是协议错误并带原始状态`() {
        val failure = map(NtStatus.STATUS_INVALID_PARAMETER)
        assertTrue(failure is VfsException.ProtocolError)
        assertTrue("要能看出是什么操作失败：${failure.message}", failure.message.orEmpty().contains("操作失败"))
        assertTrue("要带上原始状态：${failure.message}", failure.message.orEmpty().contains("STATUS_INVALID_PARAMETER"))
    }

    // ------------------------------------------------------------------ 会话失效（第 5 批 🟡4）

    @Test
    fun `会话与共享失效状态归断线且标记需要丢弃连接`() {
        listOf(
            NtStatus.STATUS_NETWORK_NAME_DELETED,
            NtStatus.STATUS_USER_SESSION_DELETED,
            NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
            NtStatus.STATUS_FILE_CLOSED,
        ).forEach { status ->
            assertTrue("$status 必须触发连接丢弃：${smbSessionInvalidation(status)}", smbSessionInvalidation(status))
            val failure = map(status)
            assertTrue("$status 应归 Network：$failure", failure is VfsException.Network)
            assertEquals(
                VfsException.Network.Kind.DISCONNECTED,
                (failure as VfsException.Network).kind,
            )
            assertEquals("网络已断开", failure.userMessage)
        }
    }

    @Test
    fun `普通失败不会被误判成会话失效`() {
        listOf(
            NtStatus.STATUS_ACCESS_DENIED,
            NtStatus.STATUS_DISK_FULL,
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
            NtStatus.STATUS_SHARING_VIOLATION,
            NtStatus.STATUS_INVALID_PARAMETER,
        ).forEach { status ->
            assertFalse("$status 不该丢连接（否则每次权限 / 占用错误都要重连）", smbSessionInvalidation(status))
        }
    }

    @Test
    fun `服务端拒绝不跟随重解析点只有这三种状态`() {
        listOf(
            NtStatus.STATUS_NOT_SUPPORTED,
            NtStatus.STATUS_NOT_IMPLEMENTED,
            NtStatus.STATUS_INVALID_PARAMETER,
        ).forEach { assertTrue("$it 应视为「不支持该打开选项」", smbReparseOpenRefused(it)) }
        listOf(
            NtStatus.STATUS_ACCESS_DENIED,
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
        ).forEach { assertFalse("$it 是真实失败，不能静默跳过", smbReparseOpenRefused(it)) }
    }
}
