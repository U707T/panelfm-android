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

    /** 🟡3：SSH_FX_FAILURE 是「服务器拒绝」，不是网络错误（旧实现归成 Network 会误导排查方向）。 */
    @Test
    fun `服务器拒绝的失败码不归网络错误`() {
        val refusal = sftpServerRefusal(SftpConstants.SSH_FX_FAILURE, target)
        assertTrue("必须是 Io：$refusal", refusal is VfsException.Io)
        assertTrue("文案要点明服务器拒绝：${refusal.message}", refusal.message.orEmpty().contains("服务器拒绝了该操作"))
    }

    /** R1：连接层状态码（连接丢失 / 无连接）是断链，必须归可重试的网络错误。 */
    @Test
    fun `连接层状态码归可重试的网络错误`() {
        val lost = sftpConnectionLostFailure(SftpConstants.SSH_FX_CONNECTION_LOST, "connection lost", null)
        assertTrue("SSH_FX_CONNECTION_LOST 必须是 Network：$lost", lost is VfsException.Network)
        val network = lost as VfsException.Network
        assertEquals(VfsException.Network.Kind.UNREACHABLE, network.kind)
        assertTrue("文案要是可重试的连接中断：${network.message}", network.message.orEmpty().contains("连接中断"))
        assertTrue("文案要说明可重试：${network.message}", network.message.orEmpty().contains("可重试"))

        val none = sftpConnectionLostFailure(SftpConstants.SSH_FX_NO_CONNECTION, null, null)
        assertTrue("SSH_FX_NO_CONNECTION 同样是 Network：$none", none is VfsException.Network)
        assertTrue("没有 message 时用状态码名字兜底：${none?.message}", none?.message.orEmpty().contains("SSH_FX_NO_CONNECTION"))

        assertEquals(
            "其它状态码不走这条路径",
            null,
            sftpConnectionLostFailure(SftpConstants.SSH_FX_FAILURE, "failure", null),
        )

        // 真正可达的入口（mapSftp 委托给 sftpErrorFor）：连接层状态码必须走断链口径
        val viaMapper = sftpErrorFor(SftpException(SftpConstants.SSH_FX_CONNECTION_LOST, "lost"), target)
        assertTrue("mapSftp 归类也必须是 Network：$viaMapper", viaMapper is VfsException.Network)
        assertTrue("文案要是连接中断：${viaMapper.message}", viaMapper.message.orEmpty().contains("连接中断"))
        val noConn = sftpErrorFor(SftpException(SftpConstants.SSH_FX_NO_CONNECTION, "none"), target)
        assertTrue("SSH_FX_NO_CONNECTION 同样：$noConn", noConn is VfsException.Network)
        val refused = sftpErrorFor(SftpException(SftpConstants.SSH_FX_FAILURE, "failure"), target)
        assertTrue("通用拒绝仍是 Io：$refused", refused is VfsException.Io)
    }

    /**
     * 🟡3：OpenSSH（v3）对「已存在」只回通用的 SSH_FX_FAILURE → touch / mkdir 必须探测后报 Conflict。
     *
     * 端到端跑不出来：MINA（本地服务端）对重名回的是 `SSH_FX_FILE_ALREADY_EXISTS`，
     * 只有真实 OpenSSH 才会走「通用 FAILURE + 探测」这条路，所以这里锁判定函数本身。
     */
    @Test
    fun `通用失败码加目标存在必须归冲突`() {
        val conflict = sftpExistingConflict(SftpConstants.SSH_FX_FAILURE, target, targetExists = true)
        assertTrue("SSH_FX_FAILURE + 已存在 → Conflict：$conflict", conflict is VfsException.Conflict)
        assertEquals("已存在同名项：文件.bin", conflict?.message)
        assertEquals(
            "目标不存在时不能误报冲突（交给通用口径）",
            null,
            sftpExistingConflict(SftpConstants.SSH_FX_FAILURE, target, targetExists = false),
        )
        assertEquals(
            "其它状态码有专用语义，不走这条探测",
            null,
            sftpExistingConflict(SftpConstants.SSH_FX_PERMISSION_DENIED, target, targetExists = true),
        )
    }
    @Test
    fun `服务器拒绝的状态码不能归成网络错误`() {
        val refusal = sftpServerRefusal(SftpConstants.SSH_FX_FAILURE, target)
        assertTrue("必须是 Io 而不是 Network：$refusal", refusal is VfsException.Io)
        val message = refusal.message.orEmpty()
        assertTrue("文案要点明服务器拒绝：$message", message.contains("服务器拒绝了该操作"))
        assertTrue("文案要带状态码名字：$message", message.contains("SSH_FX_FAILURE"))
        assertTrue("文案要带路径：$message", message.contains("/share/文件.bin"))
        // 边界：读 / 写**流**的映射（sftpReadFailure / sftpWriteFailure）刻意保持「可重试的网络中断」口径 ——
        // 传输中途的 status 失败按短时可重试处理更符合用户预期（重连一次常常就好了）。
        // 这里只锁「文件操作层」的语义，避免把两套口径混为一谈。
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
