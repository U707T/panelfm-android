package com.u707t.panelfm.core.vfs.smb

import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.hierynomus.mserref.NtStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SMB 错误口径（审计 🟡3）。
 *
 * 旧实现 `mapError` 拿不到 uri，于是用共享根（`smb://host/`）伪造：
 *  - `NOT_FOUND` → 「文件不存在：/」、`COLLISION` → 「已存在同名项：/」——名字是空的，用户不知道是哪个文件；
 *  - `ACCESS_DENIED` 一律归 Auth，用户被引去反复重输密码，而真正的原因是那个目录没给权限。
 */
class SmbErrorMappingTest {

    private val fallback = VfsUri.of("smb", "nas", "/")
    private val target = VfsUri.of("smb", "nas", "/share/docs/报告.txt")

    @Test
    fun `已知道路的不存在要带上真实文件名`() {
        val notFound = smbStatusFailure(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, "读取属性失败", target, fallback)
        assertTrue(notFound is VfsException.NotFound)
        assertEquals("文件不存在：报告.txt", notFound.message)
        assertEquals("UI 只读 userMessage，必须与 message 同口径", "文件不存在：报告.txt", notFound.userMessage)
        assertEquals(target, (notFound as VfsException.NotFound).uri)

        val pathNotFound = smbStatusFailure(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, "列目录失败", target, fallback)
        assertEquals("文件不存在：报告.txt", pathNotFound.message)
        assertEquals("文件不存在：报告.txt", pathNotFound.userMessage)
    }

    @Test
    fun `已知路径的同名冲突要带上真实文件名`() {
        val conflict = smbStatusFailure(NtStatus.STATUS_OBJECT_NAME_COLLISION, "重命名失败", target, fallback)
        assertTrue(conflict is VfsException.Conflict)
        assertEquals("已存在同名项：报告.txt", conflict.message)
        assertEquals("UI 只读 userMessage，必须与 message 同口径", "已存在同名项：报告.txt", conflict.userMessage)
        assertEquals(target, (conflict as VfsException.Conflict).uri)
    }

    @Test
    fun `路径未知时才退回共享根（文案至少不为空）`() {
        val notFound = smbStatusFailure(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, "打开共享失败", null, fallback)
        assertEquals("/", (notFound as VfsException.NotFound).uri.path)
        assertTrue("文案不能是空名字：${notFound.message}", notFound.message.orEmpty().length > "文件不存在：".length)
        // 关键：真机文案走 userMessage，只断言 message 会被「空名字」缺陷绕过（审计 R2）
        assertTrue(
            "userMessage 不能只剩前缀：${notFound.userMessage}",
            notFound.userMessage.length > "文件不存在：".length,
        )
        assertEquals("文件不存在：/", notFound.userMessage)
    }

    @Test
    fun `打开共享失败时的同名冲突同样不能出现空名字`() {
        val conflict = smbStatusFailure(NtStatus.STATUS_OBJECT_NAME_COLLISION, "打开共享失败", null, fallback)
        assertTrue("userMessage 不能只剩前缀：${conflict.userMessage}", conflict.userMessage.length > "已存在同名项：".length)
        assertEquals("已存在同名项：/", conflict.userMessage)
    }

    @Test
    fun `ACCESS_DENIED 已知路径归权限、认证阶段才归认证`() {
        val onPath = smbStatusFailure(NtStatus.STATUS_ACCESS_DENIED, "读取属性失败", target, fallback)
        assertTrue("已知路径的拒绝访问是权限问题：$onPath", onPath is VfsException.Permission)
        assertTrue("文案要指出是哪个路径：${onPath.message}", onPath.message.orEmpty().contains("/share/docs/报告.txt"))

        val atAuth = smbStatusFailure(NtStatus.STATUS_ACCESS_DENIED, "连接失败", null, fallback)
        assertTrue("认证阶段的拒绝访问仍归认证：$atAuth", atAuth is VfsException.Auth)
    }

    @Test
    fun `登录失败永远归认证`() {
        listOf(null, target).forEach { uri ->
            val failure = smbStatusFailure(NtStatus.STATUS_LOGON_FAILURE, "连接失败", uri, fallback)
            assertTrue("LOGON_FAILURE 必须归认证：$failure（uri=$uri）", failure is VfsException.Auth)
        }
    }

    @Test
    fun `其余状态如实报且带上前缀`() {
        assertTrue(
            smbStatusFailure(NtStatus.STATUS_DISK_FULL, "创建文件失败", target, fallback) is VfsException.Quota,
        )
        val protocol = smbStatusFailure(NtStatus.STATUS_INVALID_PARAMETER, "重命名失败", target, fallback)
        assertTrue(protocol is VfsException.ProtocolError)
        assertTrue("要能看出是什么操作失败的：${protocol.message}", protocol.message.orEmpty().contains("重命名失败"))
        assertTrue("要带上原始状态：${protocol.message}", protocol.message.orEmpty().contains("STATUS_INVALID_PARAMETER"))
    }
}
