package com.u707t.panelfm.core.vfs.ftp

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FTP 列表 / stat 的健壮性（审计 🟡6 / 🔵7）。
 *
 * - **列目录失败不能退化成空目录**：commons-net 的数据连接失败不抛异常，而是返回空数组
 *   （`replyCode >= 400`），旧实现把它当「空目录」显示，用户以为文件全没了。
 * - **stat 不再每次列整个父目录**：先试 `MLST`（一条命令），命中就直接建元数据。
 */
class FtpListAndStatTest {

    private class Client : FTPClient() {
        var connected = true
        private var lastReply = 226
        var listReply = 226
        var listItems: Array<FTPFile> = emptyArray()
        var mlstItem: FTPFile? = null
        var mlistDirCalls = 0
        var listFilesCalls = 0
        var mlstFileCalls = 0
        var recordedDataTimeout: java.time.Duration? = null

        override fun connect(hostname: String, port: Int) {
            connected = true
        }
        override fun isConnected() = connected
        override fun getReplyCode() = lastReply
        override fun getReplyString() = if (lastReply >= 400) "550 Failed to open data connection" else "226 Done"
        override fun login(username: String, password: String) = true
        override fun setFileType(fileType: Int) = true
        override fun disconnect() { connected = false }
        override fun logout() = true
        override fun changeWorkingDirectory(path: String) = false

        override fun mlistDir(path: String): Array<FTPFile> {
            mlistDirCalls++
            lastReply = listReply
            return listItems
        }
        override fun listFiles(path: String): Array<FTPFile> {
            listFilesCalls++
            lastReply = listReply
            return listItems
        }
        override fun getDataTimeout(): java.time.Duration = recordedDataTimeout ?: java.time.Duration.ZERO
        override fun setDataTimeout(timeout: java.time.Duration) { recordedDataTimeout = timeout }
        override fun mlistFile(path: String): FTPFile? {
            mlstFileCalls++
            lastReply = if (mlstItem != null) 250 else 550
            return mlstItem
        }
    }

    private fun vfs(client: Client, timeoutMs: Int = 2_000): FtpVfs = FtpVfs(
        FtpConfig("test", 21, "test", null, "/", false, false, true, false, "UTF-8", timeoutMs = timeoutMs),
        VfsEnv(AppDirs(".", "."), PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default)),
        clientFactory = { client },
    )

    private fun file(name: String, size: Long) = FTPFile().apply {
        this.name = name
        this.size = size
        this.type = FTPFile.FILE_TYPE
    }

    /**
     * 🟡2 / R4：数据连接必须有 `SO_TIMEOUT`，且**不得低于 30s 下限**。
     *
     * 默认 20s 的 `cfg.timeoutMs` 在慢链路 / 服务器缓冲下会误杀大文件下载（`FtpReader` 不重试）。
     */
    @Test
    fun `数据连接超时有30秒下限`() = runBlocking {
        val shortTimeout = Client()
        val shortVfs = vfs(shortTimeout, timeoutMs = 2_000)
        try {
            shortVfs.connect()
            assertEquals(
                "配置 2s 也要抬到 30s 下限",
                java.time.Duration.ofMillis(30_000),
                shortTimeout.recordedDataTimeout,
            )
        } finally {
            shortVfs.close()
        }
    }

    @Test
    fun `数据连接超时大于下限时用配置值`() = runBlocking {
        val longTimeout = Client()
        val longVfs = vfs(longTimeout, timeoutMs = 45_000)
        try {
            longVfs.connect()
            assertEquals(
                "配置 45s 高于下限，按配置来",
                java.time.Duration.ofMillis(45_000),
                longTimeout.recordedDataTimeout,
            )
        } finally {
            longVfs.close()
        }
    }
    @Test
    fun `列目录失败必须报错而不是返回空列表`() = runBlocking {
        val client = Client().apply {
            listReply = 550
            listItems = emptyArray()
        }
        val vfs = vfs(client)
        try {
            val failure = runCatching { vfs.list(VfsUri.of("ftp", "test", "/pub")) }.exceptionOrNull()
            assertTrue("必须抛异常而不是空目录：$failure", failure is VfsException.Network)
            val message = failure?.message.orEmpty()
            assertTrue("文案要说明列目录失败并带应答码：$message", message.contains("列目录失败") && message.contains("550"))
        } finally {
            vfs.close()
        }
    }

    @Test
    fun `列目录成功时正常返回条目`() = runBlocking {
        val client = Client().apply {
            listItems = arrayOf(file("a.txt", 3), file("b.txt", 4))
        }
        val vfs = vfs(client)
        try {
            val items = vfs.list(VfsUri.of("ftp", "test", "/pub"))
            assertEquals(listOf("a.txt", "b.txt"), items.map { it.name })
        } finally {
            vfs.close()
        }
    }

    @Test
    fun `stat 优先用 MLST 不列父目录`() = runBlocking {
        val client = Client().apply { mlstItem = file("a.txt", 7) }
        val vfs = vfs(client)
        try {
            val meta = vfs.stat(VfsUri.of("ftp", "test", "/pub/a.txt"))
            assertEquals("a.txt", meta.name)
            assertEquals(7L, meta.size)
            assertFalse("命中 MLST 就不能再列父目录", client.mlistDirCalls > 0 || client.listFilesCalls > 0)
            assertEquals(1, client.mlstFileCalls)
        } finally {
            vfs.close()
        }
    }

    @Test
    fun `MLST 不支持时回退列父目录`() = runBlocking {
        val client = Client().apply {
            mlstItem = null                   // 服务器不支持 MLST / 目标不存在
            listItems = arrayOf(file("a.txt", 9))
        }
        val vfs = vfs(client)
        try {
            val meta = vfs.stat(VfsUri.of("ftp", "test", "/pub/a.txt"))
            assertEquals(9L, meta.size)
            assertTrue("应回退到列父目录", client.mlistDirCalls > 0)
        } finally {
            vfs.close()
        }
    }

    /** 写流异常归一（🟡4）：与读侧同一套口径，文案前缀「写入中断」。 */
    @Test
    fun `写流断链归一成中文网络错误`() {
        val mapped = ftpWriteFailure(java.net.SocketException("Connection reset"))
        assertTrue("写流失败要归一到 Network：$mapped", mapped is VfsException.Network)
        val network = mapped as VfsException.Network
        assertEquals(VfsException.Network.Kind.UNREACHABLE, network.kind)
        assertTrue("文案前缀是写入中断：${network.message}", network.message.orEmpty().contains("写入中断"))
        assertTrue("文案要说明可重试：${network.message}", network.message.orEmpty().contains("可重试"))
        assertFalse(
            "userMessage 不能露出英文原文：${network.userMessage}",
            network.userMessage.contains("reset", ignoreCase = true),
        )
        assertTrue("必须保留 cause", network.cause is java.net.SocketException)
    }
}
