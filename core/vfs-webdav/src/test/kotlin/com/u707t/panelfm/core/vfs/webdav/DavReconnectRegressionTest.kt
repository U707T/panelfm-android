package com.u707t.panelfm.core.vfs.webdav

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files

/**
 * WebDAV 超时 / 断链自动重连的协议回归（MockWebServer）。
 *
 * 覆盖四类真机/现场问题：
 *  1. 浏览器每次刷新都调 `connect()`，旧实现每次都发 PROPFIND（慢 + 抖动时连环超时）；
 *  2. 首个 PROPFIND 的 TCP 连接被断（服务器重启 / 网关掐连接）后，用户重试应该能成功；
 *  3. 流式 GET 读到一半断链时，应从已读位置用 `Range` 续读，而不是把半截内容交给预览；
 *  4. 401 这类明确答复绝不重试（否则用户白等退避，看到的还是同一个错）。
 *
 * 这些用例由 CI 的 `testDebugUnitTest` 执行（本地无 Android SDK，不能跑 Gradle）。
 */
class DavReconnectRegressionTest {

    private fun config(port: Int) = DavConfig(
        host = "127.0.0.1",
        port = port,
        secure = false,
        basePath = "/",
        user = "",
        password = null,
        userAgent = "test",
        trustSelfSigned = false,
        timeoutMs = 1_000L,
    )

    private fun environment() = VfsEnv(
        AppDirs(Files.createTempDirectory("davfiles").toString(), Files.createTempDirectory("davcache").toString()),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    // ------------------------------------------------------------------ connect 幂等

    @Test
    fun connectIsIdempotentAndOnlyProbesOnce() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            // 多备一份响应：第二次 connect 若又发了 PROPFIND，会拿到响应并把 requestCount 顶到 2，
            // 让断言失败而不是把测试挂住。
            server.enqueue(MockResponse().setResponseCode(207))
            server.enqueue(MockResponse().setResponseCode(207))
            val vfs = WebDavVfs(config(server.port), environment())
            try {
                vfs.connect()
                assertEquals(VfsState.Ready, vfs.state.value)
                vfs.connect()
                assertEquals("已 Ready 时 connect 必须直接返回，不再发 PROPFIND", 1, server.requestCount)
                vfs.close()
                assertEquals(VfsState.Idle, vfs.state.value)
                vfs.connect()
                assertEquals("close() 后状态回到 Idle，下次 connect 要重新真正探测", 2, server.requestCount)
                assertEquals(VfsState.Ready, vfs.state.value)
                assertEquals("PROPFIND", server.takeRequest().method)
            } finally {
                vfs.close()
            }
        }
    }

    // ------------------------------------------------------------------ PROPFIND 断链重试

    @Test
    fun transientPropfindDisconnectIsRetried() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            // 首次探测的 TCP 连接在应答前被断（DISCONNECT_AT_START 不产生响应，客户端看到 IOException）。
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            server.enqueue(MockResponse().setResponseCode(207))
            val vfs = WebDavVfs(config(server.port), environment())
            try {
                vfs.connect()
                assertEquals("一次断链应被自动重试后连接成功", VfsState.Ready, vfs.state.value)
                assertEquals("首次断开 + 第二次成功 = 2 个 PROPFIND 请求", 2, server.requestCount)
                // DISCONNECT_AT_START 的第一次连接可能来不及被解析成完整请求（method 为空），
                // 这里只校验真正成功的那一次是 Depth:0 的连接探测。
                val successful = List(server.requestCount) { server.takeRequest() }.last()
                assertEquals("PROPFIND", successful.method)
                assertEquals("0", successful.getHeader("Depth"))
            } finally {
                vfs.close()
            }
        }
    }

    // ------------------------------------------------------------------ Reader Range 续读

    @Test
    fun readerReconnectsWithRangeAfterTruncatedBody() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            // 第一次 GET：Content-Length=16，但只发一半（8 字节）就断链 → OkHttp 抛
            // ProtocolException("unexpected end of stream")，正是要透明续读的场景。
            server.enqueue(
                MockResponse()
                    .setBody("0123456789abcdef")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            // 续读请求必须带 `Range: bytes=8-`；服务器返回剩余 8 字节。
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 8-15/16")
                    .setBody("89abcdef"),
            )
            val vfs = WebDavVfs(config(server.port), environment())
            val reader = vfs.openRead(VfsUri.of("dav", "127.0.0.1:${server.port}", "/movie.mp4"))
            try {
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4)
                while (true) {
                    val n = reader.read(buffer, 0, buffer.size)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
                assertEquals("断链续读后必须拼出完整内容", "0123456789abcdef", out.toByteArray().decodeToString())
                val first = server.takeRequest()
                val second = server.takeRequest()
                assertEquals("GET", first.method)
                assertNull("首次完整读取不应带 Range", first.getHeader("Range"))
                assertEquals("GET", second.method)
                assertEquals("续读必须从已读位置继续，不能从头再来", "bytes=8-", second.getHeader("Range"))
                assertEquals(2, server.requestCount)
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }

    @Test
    fun readerFailsAfterThreeConsecutiveReconnectsWithoutProgress() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            // 连接建立后立刻被断、一个字节都读不到：连续 3 次无进展才允许失败（首次 + 2 次重连）。
            // 多备几份：不同平台上 OkHttp 可能对「连接级」失败做一次内部重试，多放几条避免队列空时挂住。
            repeat(12) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
            val vfs = WebDavVfs(config(server.port), environment())
            val reader = vfs.openRead(VfsUri.of("dav", "127.0.0.1:${server.port}", "/bad.bin"))
            try {
                val failure = runCatching { reader.read(ByteArray(4), 0, 4) }.exceptionOrNull()
                assertTrue("3 次无进展后必须失败，不能无限重连：$failure", failure is VfsException.Network)
                val message = failure?.message.orEmpty()
                assertTrue("失败文案要告诉用户已重连几次、可重试：$message", message.contains("已重连 2 次，可重试"))
                assertTrue(
                    "至少应有首次 + 2 次重连的 3 个 GET 请求，实际 ${server.requestCount}",
                    server.requestCount >= 3,
                )
                assertTrue("网络失败后会话状态应为 Error", vfs.state.value is VfsState.Error)
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }

    // ------------------------------------------------------------------ 401 不重试

    @Test
    fun authFailureIsNotRetried() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            // 多备一份：401 若被错误地重试，requestCount 会变成 2。
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setResponseCode(401))
            val vfs = WebDavVfs(config(server.port), environment())
            try {
                val error = runCatching { vfs.connect() }.exceptionOrNull()
                assertTrue("401 应报 VfsException.Auth：$error", error is VfsException.Auth)
                assertEquals("认证失败绝不重试", 1, server.requestCount)
                assertTrue("连接失败后状态应为 Error", vfs.state.value is VfsState.Error)
            } finally {
                vfs.close()
            }
        }
    }

    // ------------------------------------------------------------------ readFullyAt 重试一次 + 状态恢复

    @Test
    fun readFullyAtRetriesOnceThenPublishesErrorAndRecovers() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(207))
            // 两次 Range 请求都只送半个 body 后断开：应用层只重试一次，第二次仍失败 → 放弃。
            repeat(2) {
                server.enqueue(
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-3/16")
                        .setBody("0123")
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
                )
            }
            // 恢复后的成功响应
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-3/16")
                    .setBody("0123"),
            )
            val vfs = WebDavVfs(config(server.port), environment())
            val reader = vfs.openRead(VfsUri.of("dav", "127.0.0.1:${server.port}", "/file"))
            try {
                vfs.connect()
                val failure = runCatching { reader.readFullyAt(0, 4) }.exceptionOrNull()
                assertTrue("两次失败后应抛 VfsException.Network：$failure", failure is VfsException.Network)
                assertTrue("网络失败后状态应为 Error", vfs.state.value is VfsState.Error)
                assertEquals("connect + 首次 + 重试一次 = 3 个请求", 3, server.requestCount)

                val requests = List(3) { server.takeRequest() }
                assertEquals("PROPFIND", requests[0].method)
                assertEquals("bytes=0-3", requests[1].getHeader("Range"))
                assertEquals("重试必须重新发 Range 请求", "bytes=0-3", requests[2].getHeader("Range"))

                assertEquals("恢复后应能读到内容", "0123", reader.readFullyAt(0, 4).decodeToString())
                assertEquals("成功的读取应把会话状态恢复 Ready", VfsState.Ready, vfs.state.value)
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }
}
