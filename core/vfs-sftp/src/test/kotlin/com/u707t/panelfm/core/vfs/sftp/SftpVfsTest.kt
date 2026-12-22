package com.u707t.panelfm.core.vfs.sftp

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.model.ConnectionType
import com.u707t.panelfm.core.vfs.HostKeyStore
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.SftpModuleProperties
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * SFTP 端到端测试：测试内起一个真的 MINA SSHD 服务端（虚拟文件系统挂到临时目录），
 * 用 [SftpVfs] 走完整的 连接 → 列目录 → 建目录 → 上传（含偏移续传）→ 下载 → 重命名 → 删除。
 */
open class SftpVfsTest {

    /**
     * 服务端协商的 SFTP 版本。
     *
     * 本类用 **v6**（MINA 默认，覆盖 `CopyMode.Overwrite` 分支）；子类 [SftpVfsV3Test] 固定
     * **v3**（OpenSSH 全线，RENAME 不能带 options）。之前单测只有 v6，所以「v3 上写入必失败」
     * 这个 🔴 生产级缺陷一直没被发现 —— 新增 v3 子类就是为了让全链路用例在两个版本下都跑。
     */
    protected open val serverVersion: Int = SftpConstants.SFTP_V6

    private lateinit var server: SshServer
    private lateinit var root: Path
    private lateinit var vfs: SftpVfs
    private var port: Int = 0
    private val createdSessions = AtomicInteger()
    private val activeSessions = AtomicInteger()

    private class MemoryHostKeys : HostKeyStore {
        val map = mutableMapOf<String, String>()
        override fun fingerprint(host: String, port: Int): String? = map["$host:$port"]
        override fun trust(host: String, port: Int, fingerprint: String, keyType: String) {
            map["$host:$port"] = fingerprint
        }
        override fun forget(host: String, port: Int) { map.remove("$host:$port") }
    }

    @Before
    fun setUp() {
        root = Files.createTempDirectory("sftp-root")
        Files.write(root.resolve("hello.txt"), "hello sftp".toByteArray())

        server = SshServer.setUpDefaultServer()
        server.host = "127.0.0.1"
        server.port = 0
        server.keyPairProvider = SimpleGeneratorHostKeyProvider(Files.createTempDirectory("sftp-hostkey").resolve("hostkey.ser"))
        server.passwordAuthenticator = PasswordAuthenticator { user, pass, _ -> user == "tester" && pass == "secret" }
        server.subsystemFactories = listOf(SftpSubsystemFactory())
        server.fileSystemFactory = VirtualFileSystemFactory(root)
        server.addSessionListener(object : SessionListener {
            override fun sessionCreated(session: Session) {
                createdSessions.incrementAndGet()
                activeSessions.incrementAndGet()
            }

            override fun sessionClosed(session: Session) {
                activeSessions.decrementAndGet()
            }
        })
        // 强制协商版本：v3（OpenSSH）下 RENAME 不能带 CopyMode，之前单测全是 v6 因此没发现
        SftpModuleProperties.SFTP_VERSION.set(server, serverVersion)
        server.start()
        port = server.port

        val env = VfsEnv(
            appDirs = AppDirs(Files.createTempDirectory("files").toString(), Files.createTempDirectory("cache").toString()),
            dispatchers = PanelDispatchers(
                io = Dispatchers.IO,
                vfs = Dispatchers.IO,
                decode = Dispatchers.Default,
                main = Dispatchers.Default,
            ),
            localNetworkAllowed = { true },
        )
        val config = ConnectionConfig(
            type = ConnectionType.SFTP,
            name = "test",
            host = "127.0.0.1",
            port = port,
            user = "tester",
            basePath = "/",
        )
        vfs = SftpVfs(SftpConfig.from(config, "secret"), env, MemoryHostKeys())
    }

    @After
    fun tearDown() {
        runCatching { vfs.close() }
        runCatching { server.stop(true) }
    }

    private fun uri(path: String) = VfsUri.of("sftp", "127.0.0.1:$port", path)

    @Test fun createAndRenameCannotOverwriteExistingFile() = runTest {
        vfs.connect()
        val before = vfs.stat(uri("/hello.txt")).size
        // 同名已存在：必须明确报 Conflict（旧实现把它当 IOException 归成网络错误）
        assertTrue(runCatching { vfs.touch(uri("/hello.txt")) }.exceptionOrNull() is VfsException.Conflict)
        assertEquals(before, vfs.stat(uri("/hello.txt")).size)
        vfs.touch(uri("/new-empty"))
        assertTrue(runCatching { vfs.rename(uri("/new-empty"), uri("/hello.txt")) }.isFailure)
        assertEquals(before, vfs.stat(uri("/hello.txt")).size)
        assertEquals(0L, vfs.stat(uri("/new-empty")).size)
    }

    /**
     * R6②：`close()` 必须把服务端会话放干净（`closed` 标志防「关闭瞬间发布一整代连接」的泄漏）。
     *
     * 用真实 MINA 服务端的会话计数断言：连上后恰好 1 条活动会话，close 后归零。
     */
    @Test
    fun `关闭后服务端会话归零`() = runTest {
        vfs.connect()
        vfs.list(uri("/"))
        assertEquals("连接后应有 1 条活动 SSH 会话", 1, activeSessions.get())
        vfs.close()
        val drained = kotlinx.coroutines.withTimeoutOrNull(5_000) {
            while (activeSessions.get() > 0) kotlinx.coroutines.delay(50)
            true
        } ?: false
        assertTrue("close 后服务端会话必须归零（否则就是泄漏）：${activeSessions.get()}", drained)
    }

    /**
     * R6① 的状态侧：写流失败要把会话状态置 Error（与读侧同一套 `publishStreamFailure`）。
     *
     * 构造方式：先写成功一小块，再停掉服务端，然后继续写 —— 通道写会以 IOException 结束，
     * 归一后应得到 `Network`（「写入中断…可重试」），且状态是 Error。
     */
    @Test
    fun `写流断链归一并把状态置Error`() = runTest {
        vfs.connect()
        val writer = vfs.openWrite(uri("/write-broken.bin"), size = 256 * 1024, offset = 0)
        try {
            writer.write(ByteArray(1024), 0, 1024)
            server.stop(true)
            val chunk = ByteArray(64 * 1024)
            var failure: Throwable? = null
            // 通道可能先吃下几块才报错：一直写到失败或写完为止
            repeat(8) {
                if (failure != null) return@repeat
                failure = runCatching { writer.write(chunk, 0, chunk.size) }.exceptionOrNull()
            }
            assertTrue("写流断链必须归一到 VfsException：$failure", failure is VfsException.Network)
            assertTrue("文案要是写入中断：${failure?.message}", failure?.message.orEmpty().contains("写入中断"))
            assertTrue("网络失败后会话状态必须是 Error：${vfs.state.value}", vfs.state.value is VfsState.Error)
        } finally {
            runCatching { writer.abort() }
        }
    }
    @Test
    fun `连接并列出根目录`() = runTest {
        vfs.connect()
        val items = vfs.list(uri("/"))
        assertTrue(items.any { it.name == "hello.txt" })
    }

    @Test
    fun `建目录 上传 下载 重命名 删除 全链路`() = runTest {
        vfs.connect()
        vfs.mkdir(uri("/sub"), parents = true)

        val payload = ByteArray(64 * 1024) { (it % 251).toByte() }
        val writer = vfs.openWrite(uri("/sub/data.bin"), size = payload.size.toLong(), offset = 0L)
        writer.write(payload, 0, payload.size)
        writer.commit()

        val stat = vfs.stat(uri("/sub/data.bin"))
        assertEquals(payload.size.toLong(), stat.size)
        assertTrue(vfs.list(uri("/sub")).any { it.name == "data.bin" })

        val reader = vfs.openRead(uri("/sub/data.bin"))
        val out = ByteArray(payload.size)
        var read = 0
        while (read < out.size) {
            val n = reader.read(out, read, out.size - read)
            if (n < 0) break
            read += n
        }
        reader.close()
        assertEquals(payload.size, read)
        assertTrue(payload.contentEquals(out))

        assertTrue(vfs.rename(uri("/sub/data.bin"), uri("/sub/renamed.bin")))
        assertEquals("renamed.bin", vfs.stat(uri("/sub/renamed.bin")).name)

        vfs.delete(listOf(uri("/sub")))
        assertTrue(runCatching { vfs.stat(uri("/sub")) }.isFailure)
    }

    @Test
    fun `上传中断后可从偏移续传`() = runTest {
        vfs.connect()
        val total = 32 * 1024
        val payload = ByteArray(total) { (it % 127).toByte() }
        val half = total / 2

        // 第一次：只写一半，然后「失败」（close 不删 .part）——模拟网络中断/进程被杀
        val w1 = vfs.openWrite(uri("/resume.bin"), size = total.toLong(), offset = 0L)
        w1.write(payload, 0, half)
        w1.close()

        // 第二次：从断点继续
        val w2 = vfs.openWrite(uri("/resume.bin"), size = total.toLong(), offset = half.toLong())
        w2.write(payload, half, total - half)
        w2.commit()

        val stat = vfs.stat(uri("/resume.bin"))
        assertEquals(total.toLong(), stat.size)

        val reader = vfs.openRead(uri("/resume.bin"))
        val out = ByteArray(total)
        var read = 0
        while (read < out.size) {
            val n = reader.read(out, read, out.size - read)
            if (n < 0) break
            read += n
        }
        reader.close()
        assertTrue("续传后的内容应与原始一致", payload.contentEquals(out))
        // 临时文件已清理
        assertTrue(vfs.list(uri("/")).none { it.name.contains("panelfm.part") })
    }

    @Test
    fun `随机读取（流媒体 seek 场景）`() = runTest {
        vfs.connect()
        val payload = ByteArray(8192) { (it % 97).toByte() }
        val w = vfs.openWrite(uri("/seek.bin"), size = payload.size.toLong(), offset = 0L)
        w.write(payload, 0, payload.size)
        w.commit()

        val reader = vfs.openRead(uri("/seek.bin"))
        val chunk = reader.readFullyAt(4096, 1024)
        assertEquals(1024, chunk.size)
        assertTrue(payload.copyOfRange(4096, 5120).contentEquals(chunk))
        reader.close()
    }

    @Test
    fun `错误的密码给出认证错误`() = runTest {
        val env = com.u707t.panelfm.core.vfs.VfsEnv(
            appDirs = AppDirs(Files.createTempDirectory("f2").toString(), Files.createTempDirectory("c2").toString()),
            dispatchers = PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
        )
        val bad = ConnectionConfig(type = ConnectionType.SFTP, name = "bad", host = "127.0.0.1", port = port, user = "tester")
        val badVfs = SftpVfs(SftpConfig.from(bad, "wrong"), env, MemoryHostKeys())
        var authFailed = false
        try {
            badVfs.connect()
        } catch (e: Exception) {
            authFailed = e is com.u707t.panelfm.core.vfs.VfsException.Auth ||
                e.message?.contains("认证", ignoreCase = true) == true
        }
        assertTrue("应当抛出认证失败，而不是超时或崩溃", authFailed)
        runCatching { badVfs.close() }
    }

    @Test
    fun `删除目录符号链接不递归删除链接目标`() = runTest {
        val target = Files.createDirectories(root.resolve("link-target"))
        val keep = Files.write(target.resolve("keep.txt"), byteArrayOf(1, 2, 3))
        val link = root.resolve("directory-link")
        try {
            Files.createSymbolicLink(link, target)
        } catch (e: Exception) {
            Assume.assumeNoException("当前运行环境不允许创建符号链接", e)
        }

        vfs.connect()
        assertTrue(vfs.stat(uri("/directory-link")).isSymlink)
        vfs.delete(listOf(uri("/directory-link")))

        assertTrue("链接目标的内容必须保留", Files.exists(keep))
        assertFalse("链接本身应被删除", Files.isSymbolicLink(link))
    }

    @Test
    fun `parents递归mkdir确认每一级并传播真实创建失败`() = runTest {
        Files.write(root.resolve("not-a-directory"), byteArrayOf(1))
        vfs.connect()

        vfs.mkdir(uri("/created/child/grandchild"), parents = true)
        assertTrue(Files.isDirectory(root.resolve("created/child/grandchild")))
        assertTrue(vfs.stat(uri("/created/child/grandchild")).isDirectory)

        assertTrue(runCatching { vfs.mkdir(uri("/not-a-directory/child"), parents = true) }.isFailure)
        assertFalse(Files.exists(root.resolve("not-a-directory/child")))
    }

    @Test
    fun `握手后密码或密钥准备失败重复重试不会遗留SSH会话`() = runTest {
        val env = VfsEnv(
            appDirs = AppDirs(Files.createTempDirectory("prepare-fail-files").toString(), Files.createTempDirectory("prepare-fail-cache").toString()),
            dispatchers = PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
        )
        val noPassword = ConnectionConfig(type = ConnectionType.SFTP, name = "missing-password", host = "127.0.0.1", port = port, user = "tester")
        val noKeyPath = ConnectionConfig(
            type = ConnectionType.SFTP,
            name = "missing-key-path",
            host = "127.0.0.1",
            port = port,
            user = "tester",
            options = mapOf(SftpConfig.OPT_AUTH to SftpAuth.KEY.name),
        )
        val candidates = listOf(
            SftpVfs(SftpConfig.from(noPassword, null), env, MemoryHostKeys()),
            SftpVfs(SftpConfig.from(noKeyPath, null), env, MemoryHostKeys()),
        )

        try {
            for (badVfs in candidates) {
                repeat(2) {
                    val createdBefore = createdSessions.get()
                    val failure = runCatching { badVfs.connect() }.exceptionOrNull()
                    assertTrue("凭据准备失败应返回认证错误，实际=${failure?.javaClass?.name}: ${failure?.message}", failure is com.u707t.panelfm.core.vfs.VfsException.Auth)
                    val expectedCreated = createdBefore + 1
                    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
                    // The server listener may be scheduled just after the client-side failure is returned.
                    // Wait for both observations rather than treating the initial active=0 as completed cleanup.
                    while (System.nanoTime() < deadline &&
                        (createdSessions.get() < expectedCreated || activeSessions.get() != 0)
                    ) {
                        Thread.sleep(25)
                    }
                    assertEquals("每次确实完成了握手", expectedCreated, createdSessions.get())
                    assertEquals(
                        "握手后凭据准备失败必须关闭服务端会话（created=${createdSessions.get()}）",
                        0,
                        activeSessions.get(),
                    )
                }
            }
        } finally {
            candidates.forEach { it.close() }
        }
    }

    @Test
    fun `空文件创建真实落盘且缺失父目录必须报错`() = runTest {
        vfs.connect()
        vfs.touch(uri("/empty.txt"))
        assertTrue(Files.isRegularFile(root.resolve("empty.txt")))
        assertEquals(0L, Files.size(root.resolve("empty.txt")))
        assertTrue(runCatching { vfs.touch(uri("/missing/empty.txt")) }.isFailure)
        assertTrue(!Files.exists(root.resolve("missing/empty.txt")))
        val writer = vfs.openWrite(uri("/missing/zero.txt"), 0, 0)
        try {
            assertTrue(runCatching { writer.commit() }.isFailure)
        } finally { writer.abort() }
    }
}
