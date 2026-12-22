package com.u707t.panelfm.core.vfs.smb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 5 批 🔵9：管理共享（`C$` / `ADMIN$`）护栏。
 *
 * 这类隐藏共享一进去就是整个系统盘，旧实现没有任何护栏：一次误触的「删除文件夹」
 * 就能拆掉服务器。最小方案是**只读**（浏览 / 下载照常，写操作明确拒绝），
 * 判定逻辑抽成纯函数以便单测。
 */
class SmbAdminShareTest {

    @Test
    fun `系统盘与系统目录的隐藏共享算管理共享`() {
        listOf("C$", "D$", "Z$", "ADMIN$", "admin$", "c$", "IPC$", "ipc$", "  C$  ").forEach {
            assertTrue("「$it」是管理共享", isSmbAdminShare(it))
        }
    }

    @Test
    fun `普通共享与名字里带美元符号的都不是管理共享`() {
        listOf("public", "media", "共享", "data$", "backup", "C", "C$$", "ADMIN", "", "CC$", "1$").forEach {
            assertFalse("「$it」不是管理共享（隐藏 ≠ 管理）", isSmbAdminShare(it))
        }
    }
}
