package com.u707t.panelfm.core.vfs.webdav

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

/**
 * WebDAV 上传落位（MOVE / COPY）的错误口径（审计 🟡1）。
 *
 * 旧实现：MOVE 失败就再试 COPY，两者都「失败」就统一报
 * 「保存失败：服务器不支持 MOVE/COPY」，并把整份已上传的临时件删掉 ——
 * 于是「空间满了（507）」「目标被锁定（423）」「认证过期（401）」「网关 5xx」
 * 「网线掉了」全被说成同一句话，用户只会去换服务器 / 改网关白名单。
 *
 * 现在锁住四条口径：
 *  1. 只有 405 / 501 才降级 COPY；
 *  2. 其余状态如实归一（507 → Quota、401/403 → Auth、423 → Permission、网络 → Network）；
 *  3. COPY 也失败时文案里必须带出 COPY 的真实原因；
 *  4. MOVE 成功时不再多发一次 COPY。
 *
 * 由 CI 的 `testDebugUnitTest` 执行；本地可用 `.panelfm-tools/runs/fix-vfsnet/` 的 runner 跑。
 */
class DavPublishRegressionTest {

    private fun config(port: Int) = DavConfig(
        host = "127.0.0.1",
        port = port,
        secure = false,
        basePath = "/",
        user = "",
        password = null,
        userAgent = "test",
        trustSelfSigned = false,
        timeoutMs = 2_000L,
    )

    private fun environment() = VfsEnv(
        AppDirs(Files.createTempDirectory("davfiles").toString(), Files.createTempDirectory("davcache").toString()),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    /** 临时名探测（条件 PUT + 只删自己建的那份）。 */
    private fun MockWebServer.enqueueProbe() {
        enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"probe\""))
        enqueue(MockResponse().setResponseCode(204))
    }

    /**
     * 失败路径 / abort 路径都会再发一次清理 DELETE（`cleanupAfterFailure` 可能调用两次）：
     * 多备几条响应，避免队列空时 MockWebServer 把测试挂住。
     */
    private fun MockWebServer.enqueueCleanupTail(count: Int = 8) {
        repeat(count) { enqueue(MockResponse().setResponseCode(204)) }
    }

    /** 走完一次真实上传：openWrite（含探测）→ write → commit。返回 commit 的异常（成功为 null）。 */
    private fun uploadAndCommit(server: MockWebServer, size: Int = 4): Throwable? = runBlocking {
        val vfs = WebDavVfs(config(server.port), environment())
        val writer = vfs.openWrite(
            VfsUri.of("dav", "127.0.0.1:${server.port}", "/dir/big.bin"),
            size = size.toLong(),
        )
        try {
            writer.write(ByteArray(size), 0, size)
            runCatching { writer.commit() }.exceptionOrNull()
        } finally {
            runCatching { writer.abort() }
            vfs.close()
        }
    }

    private fun MockWebServer.recordedRequests(): List<String> =
        List(requestCount) { takeRequest().method ?: "" }

    // ------------------------------------------------------------------ 纯分类口径

    @Test
    fun `只有405和501才算方法级不支持`() {
        assertEquals(DavPublishOutcome.Ok, classifyPublishResponse(201))
        assertEquals(DavPublishOutcome.Ok, classifyPublishResponse(204))
        assertEquals(DavPublishOutcome.MethodUnsupported, classifyPublishResponse(405))
        assertEquals(DavPublishOutcome.MethodUnsupported, classifyPublishResponse(501))
        listOf(400, 401, 403, 409, 412, 423, 500, 502, 507).forEach {
            assertEquals("HTTP $it 不能当成「不支持 MOVE/COPY」", DavPublishOutcome.Failed, classifyPublishResponse(it))
        }
    }

    @Test
    fun `落位失败按真实状态归一`() {
        assertTrue(publishFailure("MOVE", 507, "/a.bin") is VfsException.Quota)
        assertTrue(publishFailure("MOVE", 401, "/a.bin") is VfsException.Auth)
        assertTrue(publishFailure("MOVE", 403, "/a.bin") is VfsException.Auth)
        assertTrue(publishFailure("MOVE", 423, "/a.bin") is VfsException.Permission)
        val protocol = publishFailure("MOVE", 502, "/a.bin")
        assertTrue(protocol is VfsException.ProtocolError)
        assertTrue("必须带上 HTTP 状态：${protocol.message}", protocol.message.orEmpty().contains("502"))
        assertTrue("必须带上目标路径：${protocol.message}", protocol.message.orEmpty().contains("/a.bin"))
    }

    @Test
    fun `COPY 兜底失败的文案要带出真实原因`() {
        val text = copyFallbackFailure(405, VfsException.Permission("保存失败：目标文件被锁定（HTTP 423）"))
        assertTrue("必须说明 MOVE 不支持：$text", text.contains("不支持 MOVE"))
        assertTrue("必须带出 COPY 的真实原因：$text", text.contains("COPY 也失败"))
        assertTrue("真实原因是锁定，不能丢：$text", text.contains("423"))
        val fromIo = copyFallbackFailure(501, IOException("connection reset"))
        assertTrue("非 VfsException 也要有原因：$fromIo", fromIo.contains("connection reset"))
    }

    // ------------------------------------------------------------------ 真实上传落位

    @Test
    fun `MOVE 遇到507必须报空间不足而不是不支持`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueProbe()
            server.enqueue(MockResponse().setResponseCode(201))   // PUT 临时件
            server.enqueue(MockResponse().setResponseCode(507))   // MOVE
            server.enqueueCleanupTail()
            val failure = uploadAndCommit(server)
            assertTrue("507 应报空间不足：$failure", failure is VfsException.Quota)
            assertFalse(
                "文案不能再说「不支持 MOVE/COPY」：${failure?.message}",
                failure?.message.orEmpty().contains("不支持 MOVE"),
            )
            assertTrue("绝不能再用 COPY 兜底（那只是换个错再失败一次）", server.recordedRequests().none { it == "COPY" })
        }
    }

    @Test
    fun `MOVE 遇到423必须报锁定`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueProbe()
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setResponseCode(423))
            server.enqueueCleanupTail()
            val failure = uploadAndCommit(server)
            assertTrue("423 应报被锁定：$failure", failure is VfsException.Permission)
        }
    }

    @Test
    fun `MOVE 遇到401必须报认证而不是不支持`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueProbe()
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueueCleanupTail()
            val failure = uploadAndCommit(server)
            assertTrue("401 应报认证失败：$failure", failure is VfsException.Auth)
        }
    }

    /**
     * 网关 5xx / 断网这类「不是服务器不支持」的失败，也必须如实报。
     *
     * 这里用 502 而不是真的掐连接：OkHttp 对「请求已发出但响应没回来」的连接级失败
     * 会自己重试（次数不受测试控制），真的断链会让用例变成「重试到哪一次」的赌博；
     * 5xx 走的是同一条 `execute()` 归一链路（IOException → Network，HTTP 状态 → httpError），
     * 断言点完全一致。
     */
    @Test
    fun `MOVE 遇到502必须如实报网关错误而不是不支持`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueProbe()
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setResponseCode(502))
            server.enqueueCleanupTail()
            val failure = uploadAndCommit(server)
            assertTrue("502 应报协议错误：$failure", failure is VfsException.ProtocolError)
            assertTrue("文案要带上真实状态码：${failure?.message}", failure?.message.orEmpty().contains("502"))
            assertFalse(
                "5xx 不能说成「服务器不支持 MOVE/COPY」：${failure?.message}",
                failure?.message.orEmpty().contains("不支持"),
            )
            assertTrue("不该再用 COPY 兜底", server.recordedRequests().none { it == "COPY" })
        }
    }

    @Test
    fun `405才降级COPY并清掉临时件`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueProbe()
            server.enqueue(MockResponse().setResponseCode(201))   // PUT 临时件
            server.enqueue(MockResponse().setResponseCode(405))   // MOVE 不支持
            server.enqueue(MockResponse().setResponseCode(201))   // COPY 成功
            server.enqueueCleanupTail()
            val failure = uploadAndCommit(server)
            assertTrue("405 应降级 COPY 并成功，实际失败：$failure", failure == null)
            val requests = List(server.requestCount) { server.takeRequest() }
            val methods = requests.map { it.method }
            assertEquals("探测 PUT / 探测 DELETE / 上传 PUT / MOVE / COPY", listOf("PUT", "DELETE", "PUT", "MOVE", "COPY"), methods.take(5))
            assertEquals("COPY 的源必须是刚上传的临时件", requests[2].path, requests[4].path)
            assertEquals(
                "COPY 的 Destination 必须是正式名",
                "http://127.0.0.1:${server.port}/dir/big.bin",
                requests[4].getHeader("Destination"),
            )
        }
    }

    @Test
    fun `COPY 也失败时文案带出真实原因`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueProbe()
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setResponseCode(501))   // MOVE 不支持
            server.enqueue(MockResponse().setResponseCode(507))   // COPY 也失败（空间不足）
            server.enqueueCleanupTail()
            val failure = uploadAndCommit(server)
            assertTrue("应报协议错误并带出 COPY 原因：$failure", failure is VfsException.ProtocolError)
            val message = failure?.message.orEmpty()
            assertTrue("要说明 MOVE 不支持（501）：$message", message.contains("501"))
            assertTrue("要带出 COPY 的真实原因：$message", message.contains("COPY 也失败") && message.contains("507"))
        }
    }
}
