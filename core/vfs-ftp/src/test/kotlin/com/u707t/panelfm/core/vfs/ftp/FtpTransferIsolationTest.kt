package com.u707t.panelfm.core.vfs.ftp

import com.u707t.panelfm.core.common.*
import com.u707t.panelfm.core.vfs.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FtpTransferIsolationTest {
    private class Client : FTPClient() {
        var connected = false
        var stores = 0
        var loginAccepted = true
        var connectFailure: Exception? = null
        var beforeLogin: (() -> Unit)? = null
        /** 下载流工厂：默认 3 字节；断链用例换成第 N 次 read 抛 SocketException 的流。 */
        var streamFactory: (() -> InputStream)? = null
        override fun connect(hostname: String, port: Int) {
            connected = true
            connectFailure?.let { throw it }
        }
        override fun isConnected() = connected
        override fun getReplyCode() = 226
        override fun login(username: String, password: String): Boolean {
            beforeLogin?.invoke()
            return loginAccepted
        }
        override fun setFileType(fileType: Int) = true
        override fun disconnect() { connected = false }
        override fun logout() = true
        override fun mlistFile(path: String) = FTPFile().apply { size = 3 }
        override fun mlistDir(path: String) = arrayOf(FTPFile().apply { name = "existing"; type = FTPFile.FILE_TYPE })
        override fun retrieveFileStream(path: String): InputStream =
            streamFactory?.invoke() ?: ByteArrayInputStream(byteArrayOf(1, 2, 3))
        override fun storeFileStream(path: String): java.io.OutputStream { stores++; return ByteArrayOutputStream() }
        override fun storeFile(path: String, input: InputStream): Boolean { stores++; return true }
        override fun completePendingCommand() = true
        override fun rename(from: String, to: String) = true
    }

    private fun vfs(factory: () -> FTPClient): FtpVfs {
        val env = VfsEnv(AppDirs(".", "."), PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default))
        val cfg = FtpConfig("test", 21, "test", null, "/", false, false, true, false, "UTF-8")
        return FtpVfs(cfg, env, clientFactory = factory)
    }

    @Test(timeout = 5000) fun failedConnectPublishesErrorAndCanRetry() = runBlocking {
        val rejected = Client().apply { loginAccepted = false }
        val accepted = Client()
        var attempts = 0
        val vfs = vfs { if (attempts++ == 0) rejected else accepted }
        try {
            val failure = runCatching { vfs.connect() }.exceptionOrNull()
            assertTrue(failure is VfsException.Auth)
            assertEquals(VfsState.Error(failure!!.message!!), vfs.state.value)
            assertFalse(rejected.connected)
            vfs.connect()
            assertEquals(VfsState.Ready, vfs.state.value)
            assertEquals(2, attempts)
        } finally { vfs.close() }
    }

    @Test(timeout = 5000) fun repeatedConnectKeepsExistingSessionReady() = runBlocking {
        var attempts = 0
        val vfs = vfs { attempts++; Client() }
        try {
            vfs.connect()
            vfs.connect()
            assertEquals(VfsState.Ready, vfs.state.value)
            assertEquals(1, attempts)
        } finally { vfs.close() }
    }

    @Test(timeout = 5000) fun cancelledConnectionClosesClientAndReturnsToIdle() = runBlocking {
        val client = Client().apply { connectFailure = CancellationException("cancel connect") }
        val vfs = vfs { client }
        try {
            assertTrue(runCatching { vfs.connect() }.exceptionOrNull() is CancellationException)
            assertEquals(VfsState.Idle, vfs.state.value)
            assertFalse(client.connected)
        } finally { vfs.close() }
    }

    @Test(timeout = 5000) fun cancelledConnectWaitingForWriterPreservesReadyState() = runBlocking {
        val vfs = vfs { Client() }
        try {
            vfs.connect()
            val writer = vfs.openWrite(VfsUri.of("ftp", "test", "/destination"), 0)
            try {
                writer.write(ByteArray(0), 0, 0)
                val pending = launch(start = CoroutineStart.UNDISPATCHED) { vfs.connect() }
                assertFalse(pending.isCompleted)
                assertEquals(VfsState.Ready, vfs.state.value)
                pending.cancelAndJoin()
                assertEquals(VfsState.Ready, vfs.state.value)
                writer.commit()
            } finally { writer.close() }
        } finally { vfs.close() }
    }

    @Test(timeout = 5000) fun cancellationDuringBlockingLoginDoesNotPublishOrLeakConnection() = runBlocking {
        val loginStarted = CountDownLatch(1)
        val loginMayFinish = CountDownLatch(1)
        val client = Client().apply {
            beforeLogin = {
                loginStarted.countDown()
                check(loginMayFinish.await(2, TimeUnit.SECONDS))
            }
        }
        val vfs = vfs { client }
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { vfs.connect() }
        try {
            assertTrue(loginStarted.await(2, TimeUnit.SECONDS))
            pending.cancel()
            loginMayFinish.countDown()
            pending.join()
            assertEquals(VfsState.Idle, vfs.state.value)
            assertFalse(client.connected)
            client.beforeLogin = null
            vfs.connect()
            assertEquals(VfsState.Ready, vfs.state.value)
        } finally {
            loginMayFinish.countDown()
            pending.cancelAndJoin()
            vfs.close()
        }
    }

    @Test(timeout = 5000) fun sourceReaderDoesNotHoldDestinationControlLock() = runBlocking {
        val clients = mutableListOf<Client>()
        val env = VfsEnv(AppDirs(".", "."), PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default))
        val cfg = FtpConfig("test", 21, "test", null, "/", false, false, true, false, "UTF-8")
        val vfs = FtpVfs(cfg, env, clientFactory = { Client().also { clients += it } })
        try {
            vfs.connect()
            val reader = vfs.openRead(VfsUri.of("ftp", "test", "/source"))
            try {
                val bytes = ByteArray(3)
                assertEquals(3, reader.read(bytes))
                val writer = vfs.openWrite(VfsUri.of("ftp", "test", "/destination"), 3)
                writer.write(bytes, 0, bytes.size)
                writer.commit()
                assertEquals(2, clients.size)
                assertEquals(1, clients.first().stores)
                assertEquals(0, clients.last().stores)
            } finally { reader.close() }
            assertTrue(runCatching { vfs.touch(VfsUri.of("ftp", "test", "/existing")) }.exceptionOrNull() is VfsException.Conflict)
            assertEquals(1, clients.first().stores)
        } finally { vfs.close() }
    }

    /**
     * 审计 🟡4：上传独占控制连接时，浏览器刷新调用的 `connect()` 不能无限转圈。
     *
     * 旧实现用无上限的 `controlMutex.withLock`：传输期间（或某条异常路径没释放锁时）
     * 「浏览」永远不返回，用户只能强杀应用。现在与命令入口同一口径，等不到就给「忙」文案。
     */
    @Test(timeout = 5000) fun connectReportsBusyInsteadOfWaitingForeverForControlLock() = runBlocking {
        val env = VfsEnv(AppDirs(".", "."), PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default))
        val cfg = FtpConfig("test", 21, "test", null, "/", false, false, true, false, "UTF-8")
        val vfs = FtpVfs(cfg, env, clientFactory = { Client() }, controlWaitMs = 150)
        try {
            vfs.connect()
            val writer = vfs.openWrite(VfsUri.of("ftp", "test", "/destination"), 4)
            try {
                writer.write(ByteArray(1), 0, 1)   // 上传独占控制锁
                val failure = runCatching { vfs.connect() }.exceptionOrNull()
                assertTrue("控制连接被上传占住时必须报「忙」而不是一直等：$failure", failure is VfsException.ProtocolError)
                assertTrue("文案要说明可能正在传输：${failure?.message}", failure?.message.orEmpty().contains("忙"))
                assertEquals("等待超时不能把已就绪的会话状态改坏", VfsState.Ready, vfs.state.value)
            } finally {
                writer.commit()
            }
            // 超时路径绝不能把锁留在别人手里：传输结束后建连必须照常成功
            vfs.connect()
            assertEquals(VfsState.Ready, vfs.state.value)
        } finally { vfs.close() }
    }

    /**
     * 审计 🟡：读流中断必须归一成 `VfsException.Network`（中文 + 可重试）并置会话 Error。
     *
     * 旧实现把 `stream.read()` 的原始 IOException 直接抛出去：`TransferTask` 用 `e.message`
     * 生成失败原因 → 用户看到「Connection reset」，顶部状态还写着「就绪」。
     */
    @Test(timeout = 5000) fun readerMapsSocketResetToChineseNetworkErrorAndRecoversState() = runBlocking {
        var reads = 0
        val brokenStream = object : InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                if (reads == 1) { b[off] = 7; return 1 }
                throw java.net.SocketException("Connection reset")
            }
        }
        val broken = Client().apply { streamFactory = { brokenStream } }
        var useBroken = true
        val vfs = vfs { if (useBroken) broken else Client() }
        try {
            vfs.connect()
            assertEquals(VfsState.Ready, vfs.state.value)
            val reader = vfs.openRead(VfsUri.of("ftp", "test", "/movie.mp4"))
            try {
                assertEquals("首次 read 应成功", 1, reader.read(ByteArray(1), 0, 1))
                val failure = runCatching { reader.read(ByteArray(1), 0, 1) }.exceptionOrNull()
                assertTrue("第 2 次 read 断链必须归一到 Network：$failure", failure is VfsException.Network)
                val network = failure as VfsException.Network
                assertEquals(VfsException.Network.Kind.UNREACHABLE, network.kind)
                assertTrue("文案要说明读取中断可重试：${network.message}", network.message.orEmpty().contains("读取中断"))
                assertFalse(
                    "UI 文案不能出现英文 socket 原文：${network.userMessage}",
                    network.userMessage.contains("reset", ignoreCase = true) ||
                        network.userMessage.contains("Connection", ignoreCase = true),
                )
                assertTrue("必须保留 cause：${network.cause}", network.cause is java.net.SocketException)
                assertTrue("网络失败后会话状态必须是 Error：${vfs.state.value}", vfs.state.value is VfsState.Error)
            } finally {
                reader.close()
            }

            // 网络恢复：新 reader 读到字节后，会话状态回到 Ready
            useBroken = false
            val healthy = vfs.openRead(VfsUri.of("ftp", "test", "/movie.mp4"))
            try {
                assertEquals(3, healthy.read(ByteArray(3), 0, 3))
                assertEquals("读到字节后会话状态要回到 Ready", VfsState.Ready, vfs.state.value)
            } finally {
                healthy.close()
            }
        } finally { vfs.close() }
    }
}
