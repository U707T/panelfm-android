package com.u707t.panelfm.core.vfs.ftp

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.apache.commons.net.ftp.FTPClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FTP 权限位宽（审计 🟡：写侧丢特殊位、界面还报成功）。
 *
 * 旧实现 `Integer.toOctalString(mode and 0x1FF)`：界面能勾 4xxx，但 `SITE CHMOD` 只发 `755`，
 * 服务器按 755 落盘，界面照样提示「权限已修改为 4755」。
 */
class FtpPermissionsTest {

    // Kotlin 没有八进制字面量：这里直接写「八进制值的十六进制」，注释给出对应的 chmod 写法
    private companion object {
        /** 0o4755：SUID + rwxr-xr-x */
        const val MODE_4755 = 0x9ED

        /** S_IFREG（0o100000）：服务器常把类型位一起塞进 mode */
        const val S_IFREG = 0x8000
    }

    private class Client : FTPClient() {
        val commands = mutableListOf<String>()
        /** `SITE CHMOD` 的应答码（其它阶段一律 200，否则连建连都会失败）。 */
        var siteReplyCode = 200
        private var lastReplyCode = 200
        var connected = true

        override fun connect(hostname: String, port: Int) {
            connected = true
        }
        override fun isConnected() = connected
        override fun getReplyCode() = lastReplyCode
        override fun getReplyString() = if (lastReplyCode >= 400) "500 Command not understood" else "200 Okay"
        override fun login(username: String, password: String) = true
        override fun setFileType(fileType: Int) = true
        override fun sendCommand(command: String, args: String): Int {
            commands += "$command $args"
            lastReplyCode = siteReplyCode
            return lastReplyCode
        }
        override fun disconnect() { connected = false }
        override fun logout() = true
    }

    private fun vfs(client: Client): FtpVfs = FtpVfs(
        FtpConfig("test", 21, "test", null, "/", false, false, true, false, "UTF-8"),
        VfsEnv(AppDirs(".", "."), PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default)),
        clientFactory = { client },
    )

    @Test
    fun `特殊位要原样发给服务器不能被截成9位`() = runBlocking {
        val client = Client()
        val vfs = vfs(client)
        try {
            // 带文件类型位（S_IFREG 0o100000）的输入：只剥类型位，四位八进制的特殊位要原样发出
            vfs.setPermissions(VfsUri.of("ftp", "test", "/pub/a.sh"), S_IFREG or MODE_4755)
            assertEquals("必须发送完整 12 位的四位八进制", listOf("SITE CHMOD 4755 /pub/a.sh"), client.commands)
        } finally {
            vfs.close()
        }
    }

    @Test
    fun `普通9位权限保持三位八进制`() = runBlocking {
        val client = Client()
        val vfs = vfs(client)
        try {
            vfs.setPermissions(VfsUri.of("ftp", "test", "/pub/a.txt"), 0x1A4)   // 0644
            assertEquals(listOf("SITE CHMOD 644 /pub/a.txt"), client.commands)
        } finally {
            vfs.close()
        }
    }

    @Test
    fun `能力位声明特殊权限可用`() {
        val vfs = vfs(Client())
        try {
            assertTrue("FTP 会发 4 位八进制，能力位必须如实声明", vfs.capabilities.specialPermissions)
            assertTrue("可修改权限本身仍要声明", vfs.capabilities.permissions)
        } finally {
            vfs.close()
        }
    }

    @Test
    fun `服务器拒绝特殊位时明确报错而不是静默截断`() = runBlocking {
        val client = Client().apply { siteReplyCode = 501 }
        val vfs = vfs(client)
        try {
            val failure = runCatching {
                vfs.setPermissions(VfsUri.of("ftp", "test", "/pub/a.sh"), MODE_4755)
            }.exceptionOrNull()
            assertTrue("拒绝必须显式失败：$failure", failure is VfsException.Unsupported)
            val message = failure?.message.orEmpty()
            assertTrue("要说明特殊位被拒绝、可能只支持 9 位：$message", message.contains("特殊权限位") && message.contains("4755"))
            assertEquals("仍然要发出完整四位（不能先截断再报错）", listOf("SITE CHMOD 4755 /pub/a.sh"), client.commands)
        } finally {
            vfs.close()
        }
    }
}
