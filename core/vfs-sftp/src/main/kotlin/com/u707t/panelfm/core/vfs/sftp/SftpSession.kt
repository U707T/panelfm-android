package com.u707t.panelfm.core.vfs.sftp

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.vfs.HostKeyStore
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.client.session.forward.ExplicitPortForwardingTracker
import org.apache.sshd.common.SshException
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.sftp.client.SftpClient
import org.apache.sshd.sftp.client.SftpClientFactory
import org.apache.sshd.sftp.common.SftpException
import java.net.SocketAddress
import java.security.PublicKey
import java.time.Duration
import kotlin.random.Random

/**
 * SFTP 会话：一个 SSH 会话 + 一个元数据用 SFTP channel；
 * 传输流（openRead/openWrite）各开独立 channel，避免大文件阻塞列目录。
 *
 * **数据面超时（审计 16-🟡2）**：MINA SSHD 默认不给 SSH 会话设任何空闲 / 读超时，
 * 网络被静默掐断（Wi‑Fi 切 4G、NAS 休眠、NAT 表项过期）时 `readDir` / `lstat` / `remove`
 * 会永远停在 socket 读上 —— 协程取消打断不了阻塞 IO，`TransferTask.run()` 不返回，
 * 目标目录锁也就不会释放，后续同目录任务全部排队。这里按 FTP（`connectTimeout` /
 * `defaultTimeout`）与 SMB（`withSoTimeout`）同口径给会话设上界：
 * 见 [applyDataTimeouts]。
 *
 * 跳板机：先在堡垒机上开 local port forwarding（direct-tcpip），再把目标连接指向 127.0.0.1:本地端口，
 * 从而支持多级跳板链。
 */
internal class SftpSession(
    private val cfg: SftpConfig,
    private val env: VfsEnv,
    private val hostKeys: HostKeyStore,
) : AutoCloseable {

    private var sshClient: SshClient? = null
    private var session: ClientSession? = null
    private var metaClient: SftpClient? = null

    private var jumpClient: SshClient? = null
    private var jumpSession: ClientSession? = null
    private var jumpTracker: ExplicitPortForwardingTracker? = null

    /**
     * 关闭标志。`close()` 与 `connectBlocking()` 之间没有互斥：关闭瞬间正在建连的一方
     * 可能把刚握好的一整代连接发布到字段里，随后再没人负责关闭（泄漏连接 + 会话永不回收）。
     * 发布字段前检查这个标志，已关闭就走清理分支。`connect()` 会先把它复位（允许显式重连）。
     */
    @Volatile
    private var closed = false

    /**
     * 通道恢复可用时的回调（owner 用它把会话状态从 `Error` 置回 `Ready`）。
     *
     * 会话层自己没有 `VfsState`：凭据 / 通道级故障会让上层进入 Error，而隐式重连成功后
     * 状态若停在 Error，顶部会一直显示「断开」。
     */
    @Volatile
    var onChannelReady: (() -> Unit)? = null

    private val connectMutex = Mutex()
    val metaMutex = Mutex()

    /**
     * 数据面空闲读超时（毫秒），`cfg.timeoutMs` 夹在 [MIN_DATA_IDLE_MS]–[MAX_DATA_IDLE_MS]。
     *
     * 元数据锁的等待上限从它派生（见 `SftpVfs.metaWaitMs`）：等待方必须比持锁方**晚**放弃，
     * 否则会在「持锁方即将因读超时释放锁」的同一瞬间先放弃，慢速链路上必然踩成假失败。
     */
    internal val dataIdleMs: Long = cfg.timeoutMs.coerceIn(MIN_DATA_IDLE_MS, MAX_DATA_IDLE_MS)

    /**
     * 给 SSH 会话设数据面上界（审计 16-🟡2）。只设握手超时（`connect().verify(timeout)`）不够：
     * 那只管建连，管不住之后的每一次 `readDir` / `read`。
     *
     *  - `NIO2_READ_TIMEOUT`：socket 上**多久没有收到任何字节**就关闭会话。断流后阻塞中的读
     *    会以 IOException 结束，由 `mapSftp` 映射成网络错误 —— 这是唯一能打断阻塞读的手段
     *    （协程取消做不到）。取值见 [dataIdleMs]：20 秒（默认设置）对跨公网的 NAS 太紧，
     *    2 分钟以上又等于没有上界。
     *  - `HEARTBEAT_INTERVAL`：定期发 keepalive，既能救回「空闲超时」的误杀（空闲会话不再
     *    因为没流量被判死链），也让真正断掉的链路在若干次无应答后断开。
     *  - `HEARTBEAT_NO_REPLY_MAX` 沿用 MINA 默认（3 次）—— 不给服务器无限沉默的权利。
     */
    private fun applyDataTimeouts(client: SshClient) {
        CoreModuleProperties.NIO2_READ_TIMEOUT.set(client, Duration.ofMillis(dataIdleMs))
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(client, Duration.ofMillis(HEARTBEAT_MS))
    }

    suspend fun connect() {
        connectMutex.withLock {
            // 允许 close() 后显式重连（与 FTP/WebDAV 的「关闭即可下次重建」一致）
            closed = false
            // 复用判据必须包含元数据 channel：SSH 会话活着但 channel 已死时，
            // 旧实现会一直把死 channel 发给上层（每次操作都报网络错误，且不会自愈）。
            if (session?.isOpen == true && metaClient?.isOpen == true) return
            withContext(env.dispatchers.vfs) { connectBlocking() }
        }
    }

    private fun connectBlocking() {
        if (closed) throw VfsException.Network(VfsException.Network.Kind.DISCONNECTED, "SFTP 会话已关闭")
        if (session?.isOpen == true && metaClient?.isOpen == true) return
        // Dispose any stale generation before retrying. New resources below remain local
        // until authentication and SFTP channel creation have all succeeded.
        closeResources()

        val timeout = Duration.ofMillis(cfg.timeoutMs)
        var targetHost = cfg.host
        var targetPort = cfg.port
        var ownedJumpClient: SshClient? = null
        var ownedJumpSession: ClientSession? = null
        var ownedJumpTracker: ExplicitPortForwardingTracker? = null
        var ownedClient: SshClient? = null
        var ownedSession: ClientSession? = null
        var ownedMetaClient: SftpClient? = null

        try {
            // ---- 跳板机
            cfg.jumpHost?.let { jump ->
                val jc = SshClient.setUpDefaultClient()
                ownedJumpClient = jc
                applyDataTimeouts(jc)
                val jumpVerifier = TofuServerKeyVerifier(hostKeys, jump.host, jump.port)
                jc.serverKeyVerifier = jumpVerifier
                jc.start()
                val js = try {
                    jc.connect(jump.user, jump.host, jump.port).verify(timeout).session
                } catch (e: Exception) {
                    jumpVerifier.lastRejection?.let { throw VfsException.Auth(it) }
                    throw mapError(e, "跳板机连接失败")
                }
                ownedJumpSession = js
                jumpVerifier.lastRejection?.let { throw VfsException.Auth(it) }
                if (!jump.password.isNullOrEmpty()) js.addPasswordIdentity(jump.password)
                try {
                    js.auth().verify(timeout)
                } catch (e: Exception) {
                    // 认证阶段按定义归类为 Auth（sshd 2.x 无独立的认证异常类，区分只能靠调用阶段）
                    throw if (e is VfsException) e else VfsException.Auth("跳板机认证失败：${e.message}")
                }

                // 本地端口转发：127.0.0.1:随机端口 → 目标主机:端口（等价 ssh -L）
                // 注意：必须真正 break（早先误用 return@repeat，会连开 5 个转发并泄漏）
                var tracker: ExplicitPortForwardingTracker? = null
                var lastError: Exception? = null
                for (attempt in 0 until 5) {
                    val port = Random.nextInt(30000, 60000)
                    try {
                        tracker = js.createLocalPortForwardingTracker(
                            SshdSocketAddress("127.0.0.1", port),
                            SshdSocketAddress(cfg.host, cfg.port),
                        )
                        break
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
                val active = tracker ?: throw VfsException.ProtocolError("跳板机端口转发失败：${lastError?.message}")
                ownedJumpTracker = active
                // 注意：localAddress 是 MINA 的 SshdSocketAddress（不是 java.net.InetSocketAddress），
                // 之前 as? InetSocketAddress 永远失败 → 回落到 cfg.port，跳板机连不上
                val boundPort = active.localAddress?.port ?: cfg.port
                targetHost = "127.0.0.1"
                targetPort = boundPort
                Logx.i("SftpSession", "jump host ready: 127.0.0.1:$boundPort → ${cfg.host}:${cfg.port} via ${jump.host}")
            }

            // ---- 目标连接
            val client = SshClient.setUpDefaultClient()
            ownedClient = client
            applyDataTimeouts(client)
            val verifier = TofuServerKeyVerifier(hostKeys, cfg.host, cfg.port)
            client.serverKeyVerifier = verifier
            client.start()

            val s = try {
                client.connect(cfg.user, targetHost, targetPort).verify(timeout).session
            } catch (e: Exception) {
                verifier.lastRejection?.let { throw VfsException.Auth(it) }
                throw mapError(e, "连接失败")
            }
            ownedSession = s
            verifier.lastRejection?.let { throw VfsException.Auth(it) }

            // 准备凭据也必须处在局部资源所有权范围内：缺少密码、读取/解析密钥
            // 或加入 identity 失败时，下面的统一失败清理会关闭已握手的 session/client。
            when (cfg.auth) {
                SftpAuth.PASSWORD -> {
                    if (cfg.password.isNullOrEmpty()) throw VfsException.Auth("未填写密码")
                    s.addPasswordIdentity(cfg.password)
                }
                SftpAuth.KEY -> {
                    val keyPath = cfg.keyPath ?: throw VfsException.Auth("未选择私钥文件")
                    val pairs = try {
                        SshKeys.loadKeyPairs(keyPath, cfg.keyPassphrase)
                    } catch (e: Exception) {
                        throw VfsException.Auth("私钥加载失败：${e.message}")
                    }
                    if (pairs.isEmpty()) throw VfsException.Auth("私钥文件里没有可用的密钥")
                    pairs.forEach { s.addPublicKeyIdentity(it) }
                }
            }

            try {
                s.auth().verify(timeout)
            } catch (e: Exception) {
                // 认证阶段按定义归类为 Auth（sshd 2.x 无独立的认证异常类，区分只能靠调用阶段）
                throw if (e is VfsException) e else VfsException.Auth("认证失败：${e.message}")
            }

            // 已经在 vfs 调度器上，直接阻塞式建立 SFTP channel。
            // Channel 建立失败同样属于未完成的连接，不能发布半初始化字段。
            ownedMetaClient = SftpClientFactory.instance().createSftpClient(s)
            Logx.i("SftpSession", "connected ${cfg.user}@${cfg.host}:${cfg.port} (${cfg.auth})")

            // 发布前最后一道检查：close() 与 connectBlocking 之间没有互斥，
            // 关闭瞬间发布字段会让一整代连接既不在字段里、也没人负责关（泄漏）。
            if (closed) throw VfsException.Network(VfsException.Network.Kind.DISCONNECTED, "SFTP 会话已关闭")
            jumpClient = ownedJumpClient
            jumpSession = ownedJumpSession
            jumpTracker = ownedJumpTracker
            sshClient = ownedClient
            session = ownedSession
            metaClient = ownedMetaClient
            channelReady()
        } catch (e: Exception) {
            runCatching { ownedMetaClient?.close() }
            runCatching { ownedSession?.close(true) }
            runCatching { ownedClient?.stop() }
            runCatching { ownedJumpTracker?.close() }
            runCatching { ownedJumpSession?.close(true) }
            runCatching { ownedJumpClient?.stop() }
            throw e
        }
    }

    suspend fun meta(): SftpClient {
        connect()
        val client = metaClient ?: throw VfsException.Network(VfsException.Network.Kind.DISCONNECTED, "SFTP 会话已关闭")
        channelReady()
        return client
    }

    /** 传输用新 channel（同一个 SSH 会话，互不阻塞） */
    suspend fun newChannel(): SftpClient {
        connect()
        val s = session ?: throw VfsException.Network(VfsException.Network.Kind.DISCONNECTED, "SFTP 会话已关闭")
        val channel = withContext(Dispatchers.IO) { SftpClientFactory.instance().createSftpClient(s) }
        channelReady()
        return channel
    }

    /**
     * 通道恢复可用 → 通知 owner 把会话状态从 Error 置回 Ready（与读流 `markStreamSuccess` 同款）。
     *
     * 会话层自己没有 `VfsState`，所以用回调；owner 在构造时接上。
     */
    private fun channelReady() {
        runCatching { onChannelReady?.invoke() }
    }

    /** 会话层错误 → 统一异常（连接阶段没有目标路径，状态码口径见 [sftpSessionFailure]）。 */
    private fun mapError(e: Exception, prefix: String): VfsException = sftpSessionFailure(e, prefix)

    override fun close() {
        closed = true
        closeResources()
    }

    /** 只释放资源、不置 [closed]：`connectBlocking` 丢弃旧一代时用，避免自锁。 */
    private fun closeResources() {
        runCatching { metaClient?.close() }
        runCatching { session?.close(true) }
        runCatching { sshClient?.stop() }
        runCatching { jumpTracker?.close() }
        runCatching { jumpSession?.close(true) }
        runCatching { jumpClient?.stop() }
        metaClient = null
        session = null
        sshClient = null
        jumpSession = null
        jumpClient = null
        jumpTracker = null
    }

    /** TOFU：首次记录指纹并放行；指纹变化则拒绝（并给出人类可读原因）。 */
    private class TofuServerKeyVerifier(
        private val store: HostKeyStore,
        private val host: String,
        private val port: Int,
    ) : org.apache.sshd.client.keyverifier.ServerKeyVerifier {

        var lastRejection: String? = null

        override fun verifyServerKey(session: ClientSession, remoteAddress: SocketAddress, serverKey: PublicKey): Boolean {
            val fp = SshKeys.fingerprint(serverKey)
            val known = store.fingerprint(host, port)
            return when {
                known == null -> {
                    store.trust(host, port, fp, SshKeys.keyType(serverKey))
                    true
                }
                known == fp -> true
                else -> {
                    lastRejection = "主机密钥已变化（可能存在中间人风险）\n已信任：$known\n服务器现在：$fp\n如需继续，请在连接设置里「忘记主机指纹」后重连。"
                    false
                }
            }
        }
    }
}

/** 数据面空闲读超时下限：太小（默认设置 20 秒）会在慢速公网 / 休眠唤醒后的 NAS 上频繁误杀。 */
private const val MIN_DATA_IDLE_MS = 30_000L

/** 数据面空闲读超时上限：再长就等于没有上界，「取消」要等太久。 */
private const val MAX_DATA_IDLE_MS = 120_000L

/** keepalive 间隔：保证空闲会话不被读超时误杀，同时让死链在几次无应答后断开。 */
private const val HEARTBEAT_MS = 15_000L

/**
 * 会话层错误归类（`SftpSession.mapError` 的实现，抽成顶层便于单测）。
 *
 * **状态码语义只有一份定义**：`sftpFailureKind`（`SftpVfs.kt`，与 `mapSftp`、`sftpReadFailure` 共用）。
 * 但会话层（连接 / 通道阶段）**没有目标路径**，`NotFound` / `Conflict` 需要真实 uri 才有意义，
 * 所以这里只认与路径无关的两类：配额 / 权限 —— 其余状态码按连接错误处理，
 * 不伪造 uri（那是上一轮审计明确禁止的）。
 *
 * sshd 2.x 没有独立的认证异常类：认证阶段在调用点直接归 Auth（见 `connectBlocking`）；
 * 其余 `SshException`（连接中断 / 通道故障）按网络错误处理 —— 旧实现一律归「认证失败」
 * 会把用户引向错误方向。
 */
internal fun sftpSessionFailure(e: Exception, prefix: String): VfsException {
    if (e is VfsException) return e
    if (e is SftpException) {
        when (sftpFailureKind(e.status)) {
            SftpFailureKind.Quota -> return VfsException.Quota("$prefix：服务器空间不足")
            SftpFailureKind.Permission -> return VfsException.Permission("$prefix：没有权限")
            SftpFailureKind.NotFound,
            SftpFailureKind.Conflict,
            null,
            -> Unit // 没有路径可用：按连接 / 通道错误处理（会话层不会出现「某个文件不存在」）
        }
    }
    return when (e) {
        is SshException -> VfsException.Network(VfsException.Network.Kind.UNREACHABLE, "$prefix：${e.message}", e)
        is java.net.UnknownHostException -> VfsException.Network(VfsException.Network.Kind.DNS, "$prefix：域名解析失败")
        is java.net.ConnectException -> VfsException.Network(VfsException.Network.Kind.REFUSED, "$prefix：连接被拒绝")
        is java.net.SocketTimeoutException -> VfsException.Network(VfsException.Network.Kind.TIMEOUT, "$prefix：连接超时")
        else -> VfsException.Network(VfsException.Network.Kind.UNREACHABLE, "$prefix：${e.message}", e)
    }
}
