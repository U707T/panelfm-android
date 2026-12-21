package com.u707t.panelfm.core.vfs.sftp

import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.common.SftpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SFTP 状态码**语义只有一份定义**（审计 🔵 / R-A4）。
 *
 * 旧实现里 `SftpSession.mapError` 与 `SftpVfs.mapSftp` 是两套独立判断，改一处忘另一处就会出现
 * 「同一个 SSH_FX_PERMISSION_DENIED，列表时说没权限、连接时说网络错误」。
 *
 * 现在 `sftpFailureKind` 是唯一的口径来源：
 *  - 文件层（有真实路径）→ `sftpStatusFailure` 渲染成 NotFound / Permission / Conflict / Quota；
 *  - 会话层（连接 / 通道阶段，**没有**目标路径）→ 只认与路径无关的 Quota / Permission，
 *    其余状态码按连接错误处理（不伪造 uri —— 那是明确的审计禁区）。
 *
 * 注意：会话层与文件层**不会**给出逐字相同的文案（会话层没有路径可写），
 * 所以这里断言的是「真实可达路径上的行为」与「同一份语义类别」。
 */
class SftpStatusConsistencyTest {

    private val target = VfsUri.of("sftp", "nas", "/share/文件.bin")

    @Test
    fun `状态码语义类别只有一份定义`() {
        assertEquals(SftpFailureKind.NotFound, sftpFailureKind(SftpConstants.SSH_FX_NO_SUCH_FILE))
        assertEquals(SftpFailureKind.NotFound, sftpFailureKind(SftpConstants.SSH_FX_NO_SUCH_PATH))
        assertEquals(SftpFailureKind.Permission, sftpFailureKind(SftpConstants.SSH_FX_PERMISSION_DENIED))
        assertEquals(SftpFailureKind.Conflict, sftpFailureKind(SftpConstants.SSH_FX_FILE_ALREADY_EXISTS))
        assertEquals(SftpFailureKind.Quota, sftpFailureKind(SftpConstants.SSH_FX_NO_SPACE_ON_FILESYSTEM))
        assertEquals(SftpFailureKind.Quota, sftpFailureKind(SftpConstants.SSH_FX_QUOTA_EXCEEDED))
        assertEquals("未知状态码没有语义类别", null, sftpFailureKind(SftpConstants.SSH_FX_FAILURE))
    }

    @Test
    fun `文件层按同一份类别渲染异常`() {
        listOf(
            Triple(SftpConstants.SSH_FX_NO_SUCH_FILE, SftpFailureKind.NotFound, VfsException.NotFound::class.java),
            Triple(SftpConstants.SSH_FX_NO_SUCH_PATH, SftpFailureKind.NotFound, VfsException.NotFound::class.java),
            Triple(SftpConstants.SSH_FX_PERMISSION_DENIED, SftpFailureKind.Permission, VfsException.Permission::class.java),
            Triple(SftpConstants.SSH_FX_FILE_ALREADY_EXISTS, SftpFailureKind.Conflict, VfsException.Conflict::class.java),
            Triple(SftpConstants.SSH_FX_NO_SPACE_ON_FILESYSTEM, SftpFailureKind.Quota, VfsException.Quota::class.java),
            Triple(SftpConstants.SSH_FX_QUOTA_EXCEEDED, SftpFailureKind.Quota, VfsException.Quota::class.java),
        ).forEach { (status, kind, expected) ->
            assertEquals("状态 $status 的语义类别", kind, sftpFailureKind(status))
            val failure = sftpStatusFailure(status, target)
            assertTrue("状态 $status 应有映射", failure != null)
            assertEquals("状态 $status 的异常类型必须由同一份类别决定", expected, failure!!.javaClass)
        }
        assertEquals("未知状态码没有映射", null, sftpStatusFailure(SftpConstants.SSH_FX_FAILURE, target))
    }

    @Test
    fun `会话层只归与路径无关的两类其余按连接错误`() {
        // 权限 / 配额与具体文件无关：连接阶段也能给出一致的类型
        assertTrue(
            sftpSessionFailure(SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "denied"), "连接失败")
                is VfsException.Permission,
        )
        assertTrue(
            sftpSessionFailure(SftpException(SftpConstants.SSH_FX_QUOTA_EXCEEDED, "quota"), "连接失败")
                is VfsException.Quota,
        )
        // 不存在 / 冲突需要真实路径：会话层不伪造 uri，按连接/通道错误处理
        assertTrue(
            sftpSessionFailure(SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "nofile"), "连接失败")
                is VfsException.Network,
        )
        assertTrue(
            sftpSessionFailure(SftpException(SftpConstants.SSH_FX_FILE_ALREADY_EXISTS, "exists"), "连接失败")
                is VfsException.Network,
        )
    }

    @Test
    fun `未知状态码与普通异常仍按连接错误处理`() {
        assertTrue(
            sftpSessionFailure(SftpException(SftpConstants.SSH_FX_FAILURE, "failure"), "连接失败")
                is VfsException.Network,
        )
        val refused = sftpSessionFailure(java.net.ConnectException("refused"), "连接失败")
        assertTrue(refused is VfsException.Network)
        assertEquals(VfsException.Network.Kind.REFUSED, (refused as VfsException.Network).kind)
        val timeout = sftpSessionFailure(java.net.SocketTimeoutException("timeout"), "连接失败")
        assertEquals(VfsException.Network.Kind.TIMEOUT, (timeout as VfsException.Network).kind)
        val existing = VfsException.Auth("认证失败（401）", 401)
        assertTrue("已有语义原样返回", sftpSessionFailure(existing, "连接失败") === existing)
    }
}
