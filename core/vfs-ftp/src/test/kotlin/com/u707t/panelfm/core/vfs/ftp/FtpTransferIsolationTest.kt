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
        /**
         * 元数据命令阻塞闸门（两个 latch）：`listEntered` 在命令开始时 countDown（测试据此确认
         * 「已拿到控制锁」），`listRelease` 让命令挂住直到测试放行 —— 用来**显式占住控制锁**
         * （`withControl` 在命令执行期间持锁），替代旧用例「writer 独占控制锁」的前提。
         */
        var listEntered: CountDownLatch? = null
        var listRelease: CountDownLatch? = null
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
        override fun mlistDir(path: String): Array<FTPFile> {
            listEntered?.countDown()                    // 通知测试「命令已开始、锁已拿到」
            listRelease?.await(3, TimeUnit.SECONDS)     // 挂住，直到测试放行
            return arrayOf(FTPFile().apply { name = "existing"; type = FTPFile.FILE_TYPE })
        }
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

    /**
     * 控制锁被占用时，`connect()` 必须**等待且可取消**（不是无限挂起，也不能把 Ready 改坏）。
     *
     * 上传改成独立控制连接后，原来「writer 独占控制锁」的前提没了，所以这里改成**显式占锁**：
     * 让一条元数据命令卡在 `mlistDir` 里（`withControl` 在命令执行期间持锁），
     * 于是 `connect()` 依然面对真实锁竞争 —— 保护力不变，只是换了个占锁方式。
     */
    @Test(timeout = 5000) fun cancelledConnectWaitingForControlLockPreservesReadyState() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = Client().apply { listEntered = entered; listRelease = release }
        val vfs = vfs { client }
        try {
            vfs.connect()
            val listJob = launch(start = CoroutineStart.UNDISPATCHED) { vfs.list(VfsUri.of("ftp", "test", "/pub")) }
            assertTrue("元数据命令必须先拿到控制锁", entered.await(2, TimeUnit.SECONDS))
            try {
                val pending = launch(start = CoroutineStart.UNDISPATCHED) { vfs.connect() }
                assertFalse("锁被占住时 connect 不能直接完成", pending.isCompleted)
                assertEquals(VfsState.Ready, vfs.state.value)
                pending.cancelAndJoin()
                assertEquals("取消等锁不能把已就绪的会话状态改坏", VfsState.Ready, vfs.state.value)
            } finally {
                release.countDown()
                listJob.cancelAndJoin()
            }
        } finally { vfs.close() }
    }

    /**
     * 上传使用**自己的控制连接**：上传进行中元数据命令（list）必须立即返回，不等 30s 的「忙」。
     *
     * 旧实现从第一块数据起就占着控制锁，一个大文件上传会让整个 FTP 会话不可用。
     */
    @Test(timeout = 5000) fun uploadDoesNotBlockMetadataCommands() = runBlocking {
        val clients = mutableListOf<Client>()
        val env = VfsEnv(AppDirs(".", "."), PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default))
        val cfg = FtpConfig("test", 21, "test", null, "/", false, false, true, false, "UTF-8")
        val vfs = FtpVfs(cfg, env, clientFactory = { Client().also { clients += it } }, controlWaitMs = 300)
        try {
            vfs.connect()
            val writer = vfs.openWrite(VfsUri.of("ftp", "test", "/destination"), 8)
            try {
                writer.write(ByteArray(4), 0, 4)   // 上传已开始，数据连接 + 独立控制连接都在
                val items = runCatching { kotlinx.coroutines.withTimeoutOrNull(2_000) { vfs.list(VfsUri.of("ftp", "test", "/pub")) } }
                    .getOrNull()
                assertTrue("上传期间 list 必须立即返回（拿到结果），实际 null = 仍在等锁", items != null)
                assertEquals(1, items!!.size)
                assertTrue("上传应使用独立连接（共享 + 上传 = 2 条）", clients.size >= 2)
                writer.commit()
            } finally {
                runCatching { writer.close() }
            }
        } finally { vfs.close() }
    }

    /**
     * 审计 P0：**非持有者**（占位失败）的 abort 不能删掉别人的占位。
     *
     * 旧实现在 `releaseClient()` 里先 `activeUploads.remove(path)` 再判 `dataClient`：
     * 第二个 writer 被拒（没拿到 dataClient）后 abort 会把第一个的占位删掉，
     * 第三个 writer 于是能并发写同一目标 —— 两个上传互相截断 `.panelfm.part`。
     */
    @Test(timeout = 5000) fun nonOwnerAbortKeepsForeignClaim() = runBlocking {
        val vfs = vfs { Client() }
        try {
            vfs.connect()
            val first = vfs.openWrite(VfsUri.of("ftp", "test", "/claimed.bin"), 8)
            try {
                first.write(ByteArray(4), 0, 4)          // 第一个持位
                val second = vfs.openWrite(VfsUri.of("ftp", "test", "/claimed.bin"), 8)
                val rejected = runCatching { second.write(ByteArray(4), 0, 4) }.exceptionOrNull()
                assertTrue("第二个必须被拒：$rejected", rejected is VfsException.Io)
                runCatching { second.abort() }            // 非持有者收尾
                // 关键断言：第一个的占位还在，第三个仍然写不进去
                val third = vfs.openWrite(VfsUri.of("ftp", "test", "/claimed.bin"), 8)
                val stillRejected = runCatching { third.write(ByteArray(4), 0, 4) }.exceptionOrNull()
                assertTrue(
                    "非持有者 abort 不能删掉别人的占位（第三个必须仍被拒）：$stillRejected",
                    stillRejected is VfsException.Io,
                )
                runCatching { third.abort() }
                first.commit()                            // 持有者正常收尾
            } finally {
                runCatching { first.close() }
            }
            // 持有者释放后，占位确实被清掉：新 writer 可以开始
            val after = vfs.openWrite(VfsUri.of("ftp", "test", "/claimed.bin"), 4)
            try {
                assertTrue(runCatching { after.write(ByteArray(4), 0, 4) }.exceptionOrNull() == null)
                after.commit()
            } finally {
                runCatching { after.close() }
            }
        } finally { vfs.close() }
    }

    /** 审计 P1：`close()` 必须断开 writer 自己的连接并清掉占位（否则会话关闭后目标被永久占住）。 */
    @Test(timeout = 5000) fun closeDisconnectsWriterAndClearsClaim() = runBlocking {
        val clients = mutableListOf<Client>()
        val vfs = vfs { Client().also { clients += it } }
        vfs.connect()
        val writer = vfs.openWrite(VfsUri.of("ftp", "test", "/closing.bin"), 8)
        writer.write(ByteArray(4), 0, 4)
        val writerClient = clients.last()
        assertTrue("writer 应持有自己的连接", writerClient.connected)

        vfs.close()
        assertFalse("close() 必须断开 writer 的连接", writerClient.connected)

        // 占位也被清掉：同一目标可以重新开始上传（不需要等旧 writer 收尾）
        val fresh = vfs.openWrite(VfsUri.of("ftp", "test", "/closing.bin"), 4)
        try {
            assertTrue(
                "close() 后占位必须已清除，新上传不应被「已有上传」挡住",
                runCatching { fresh.write(ByteArray(4), 0, 4) }.exceptionOrNull() == null,
            )
            fresh.commit()
        } finally {
            runCatching { fresh.close() }
            runCatching { writer.close() }
            vfs.close()
        }
    }
    /** 同一目标同时只允许一个上传（独立连接后不再由控制锁兜住）。 */
    @Test(timeout = 5000) fun secondWriterOnSameTargetIsRejected() = runBlocking {
        val vfs = vfs { Client() }
        try {
            vfs.connect()
            val first = vfs.openWrite(VfsUri.of("ftp", "test", "/same.bin"), 8)
            try {
                first.write(ByteArray(4), 0, 4)
                val second = vfs.openWrite(VfsUri.of("ftp", "test", "/same.bin"), 8)
                val failure = runCatching { second.write(ByteArray(4), 0, 4) }.exceptionOrNull()
                assertTrue("第二个 writer 必须被拒绝：$failure", failure is VfsException.Io)
                assertTrue(
                    "文案要说清是「已有上传在进行」：${failure?.message}",
                    failure?.message.orEmpty().contains("已有上传在进行"),
                )
                runCatching { second.abort() }
                // 第一个不受影响
                first.commit()
            } finally {
                runCatching { first.close() }
            }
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
                // 共享控制连接 + 读流独立连接 + 上传独立连接 = 3
                assertEquals(3, clients.size)
                assertEquals("共享控制连接不参与数据传输", 0, clients[0].stores)
                assertEquals("读流连接只下载", 0, clients[1].stores)
                assertEquals("上传用自己的连接", 1, clients[2].stores)
            } finally { reader.close() }
            assertTrue(runCatching { vfs.touch(VfsUri.of("ftp", "test", "/existing")) }.exceptionOrNull() is VfsException.Conflict)
            assertEquals("touch 走共享控制连接，不产生 STOR", 0, clients[0].stores)
        } finally { vfs.close() }
    }

    /**
     * 审计 🟡4：上传独占控制连接时，浏览器刷新调用的 `connect()` 不能无限转圈。
     *
     * 旧实现用无上限的 `controlMutex.withLock`：传输期间（或某条异常路径没释放锁时）
     * 「浏览」永远不返回，用户只能强杀应用。现在与命令入口同一口径，等不到就给「忙」文案。
     */
    /**
     * 控制锁等待上限：拿不到就报「忙」，而不是无限等（`controlWaitMs` 可缩短）。
     *
     * 与上一条同理：改用**显式占锁**（卡住的元数据命令），不再借上传独占。
     */
    @Test(timeout = 5000) fun connectReportsBusyInsteadOfWaitingForeverForControlLock() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = Client().apply { listEntered = entered; listRelease = release }
        val env = VfsEnv(AppDirs(".", "."), PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default))
        val cfg = FtpConfig("test", 21, "test", null, "/", false, false, true, false, "UTF-8")
        val vfs = FtpVfs(cfg, env, clientFactory = { client }, controlWaitMs = 150)
        try {
            vfs.connect()
            val listJob = launch(start = CoroutineStart.UNDISPATCHED) { vfs.list(VfsUri.of("ftp", "test", "/pub")) }
            assertTrue("元数据命令必须先拿到控制锁", entered.await(2, TimeUnit.SECONDS))
            try {
                val failure = runCatching { vfs.connect() }.exceptionOrNull()
                assertTrue("控制连接被占住时必须报「忙」而不是一直等：$failure", failure is VfsException.ProtocolError)
                assertTrue("文案要说明可能正在传输：${failure?.message}", failure?.message.orEmpty().contains("忙"))
                assertEquals("等待超时不能把已就绪的会话状态改坏", VfsState.Ready, vfs.state.value)
            } finally {
                release.countDown()
                listJob.cancelAndJoin()
            }
            // 超时路径绝不能把锁留在别人手里：锁释放后建连必须照常成功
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
