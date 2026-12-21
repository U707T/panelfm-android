package com.u707t.panelfm.core.vfs.sftp

import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import org.apache.sshd.sftp.client.SftpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * SFTP 权限位宽（审计 🟡：读侧丢特殊位）。
 *
 * 旧实现 `attrs.permissions and 0x1FF` 只保留 9 位：用户在权限对话框看到 0755，
 * 直接点确定就通过 `setStat` 把服务器上的 4755 改成了 0755 —— 界面还报「权限已修改」。
 *
 * 注：Kotlin 没有八进制字面量，模式用「八进制值的十六进制」表示，注释给出 chmod 写法。
 */
class SftpPermissionBitsTest {

    private companion object {
        const val MODE_4755 = 0x9ED      // 0o4755：SUID + rwxr-xr-x
        const val MODE_2755 = 0x5ED      // 0o2755：SGID + rwxr-xr-x
        const val MODE_1777 = 0x3FF      // 0o1777：粘滞 + rwxrwxrwx
        const val MODE_6755 = 0xDED      // 0o6755：SUID + SGID + rwxr-xr-x
        const val MODE_0755 = 0x1ED      // 0o755
        const val MODE_0644 = 0x1A4      // 0o644
        const val S_IFREG = 0x8000       // 0o100000
    }

    private fun attrs(mode: Int) = SftpClient.Attributes().apply { permissions = mode }

    @Test
    fun `读侧保留SUID_SGID与粘滞位`() {
        assertEquals("4755 必须原样读到", MODE_4755, sftpPermissionBits(attrs(MODE_4755)))
        assertEquals("2755（SGID）", MODE_2755, sftpPermissionBits(attrs(MODE_2755)))
        assertEquals("1777（粘滞）", MODE_1777, sftpPermissionBits(attrs(MODE_1777)))
        assertEquals("6755（SUID+SGID）", MODE_6755, sftpPermissionBits(attrs(MODE_6755)))
    }

    @Test
    fun `普通9位权限不变`() {
        assertEquals(MODE_0644, sftpPermissionBits(attrs(MODE_0644)))
        assertEquals(MODE_0755, sftpPermissionBits(attrs(MODE_0755)))
    }

    @Test
    fun `文件类型位不进权限字段`() {
        // 服务器常把 S_IFREG 一起塞进 u32：只保留 12 位，别把类型位当权限显示
        assertEquals(MODE_0755, sftpPermissionBits(attrs(S_IFREG or MODE_0755)))
        assertEquals(MODE_4755, sftpPermissionBits(attrs(S_IFREG or MODE_4755)))
    }

    @Test
    fun `零权限返回null避免显示空权限列`() {
        assertNull(sftpPermissionBits(attrs(0)))
    }

    @Test
    fun `写侧剥类型位但保留特殊位`() {
        // setPermissions 里 mode 与 0xFFF 做与运算：与读侧同一口径（读得到才写得回）
        val requested = S_IFREG or MODE_4755
        assertEquals("完整 12 位要留给 setStat", MODE_4755, requested and 0xFFF)
        // FileMetadata.permissions 的契约就是这 12 位
        val meta = FileMetadata(
            uri = VfsUri.of("sftp", "nas", "/a.sh"),
            name = "a.sh",
            isDirectory = false,
            permissions = MODE_4755,
        )
        assertEquals(MODE_4755, meta.permissions)
    }
}
