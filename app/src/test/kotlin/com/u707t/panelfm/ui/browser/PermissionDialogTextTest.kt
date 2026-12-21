package com.u707t.panelfm.ui.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 权限对话框（MT 0x7f0c0096）的纯逻辑：读数与结果文案。
 *
 * 审计 fix-browser2：协议层已经会往返特殊位（SFTP 读 / FTP 写），界面这边只剩两件事 ——
 * 读数按 12 位（4 位八进制）展示，以及把「已修改」改成「已提交」（生效与否以服务器返回为准）。
 */
class PermissionDialogTextTest {

    @Test
    fun `权限读数按 12 位八进制展示（含特殊位）`() {
        // 0644 / 0755：补齐到 4 位，位数固定才好和 ls -l、服务器返回值对数
        assertEquals("0644", permissionOctal(0b110_100_100))
        assertEquals("0755", permissionOctal(0b111_101_101))
        // 4755 = SUID + rwxr-xr-x；旧读数会把它裁成 "755"
        assertEquals("4755", permissionOctal(0b100_111_101_101))
        // 2775 = SGID + rwxrwxr-x · 1777 = 粘滞 + rwxrwxrwx
        assertEquals("2775", permissionOctal(0b010_111_111_101))
        assertEquals("1777", permissionOctal(0b001_111_111_111))
        // 全特殊位
        assertEquals("7777", permissionOctal(0b111_111_111_111))
        // 高位杂质（非 POSIX mode 位）被 12 位掩码挡掉
        assertEquals("0755", permissionOctal(0b1_000_000_111_101_101))
        assertEquals("0000", permissionOctal(0))
    }

    @Test
    fun `结果文案说的是已提交而不是已修改`() {
        val ok = permissionSubmittedText("4755", ok = 1, failed = 0)
        assertTrue(ok, ok.contains("权限已提交"))
        assertTrue(ok, ok.contains("4755"))
        assertTrue("必须带上「以服务器返回为准」的语义", ok.contains("服务器返回"))
        assertFalse("旧文案会误导用户以为特殊位一定生效", ok.contains("权限已修改为"))
    }

    @Test
    fun `部分失败时如实给出成功与失败条数`() {
        val partial = permissionSubmittedText("2755", ok = 3, failed = 2)
        assertTrue(partial, partial.contains("权限已提交"))
        assertTrue(partial, partial.contains("成功 3 项"))
        assertTrue(partial, partial.contains("失败 2 项"))
    }
}
