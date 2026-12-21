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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files

/**
 * WebDAV 断链续读必须校验「还是不是同一个版本」（审计 🟡2）。
 *
 * 旧实现：`VfsReader.etag` 从来没实现过，续读只发 `Range: bytes=<pos>-`，
 * 解析出来的总大小还跨重连保留。服务器上的文件在断链期间被替换时，
 * 后半段来自新文件、前半段来自旧文件 —— 拼出来的视频 / 压缩包
 * 「看起来完整」，实际是坏文件，用户完全查不出原因。
 *
 * 现在锁住三条：
 *  1. 首读记住 ETag，续读带 `If-Range`；
 *  2. 续读拿到 200（资源已变 / 服务器不支持 Range）→ 明确报「文件已在服务器上变化，请重新打开」；
 *  3. 续读的 Content-Range 总大小和首读不同 → 同样明确报变化，且**不再自动重连**。
 */
class DavResumeVersionTest {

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

    /** 首读：带 ETag 的完整响应，但只送出前 8 字节就断链（典型的「读到一半掉线」）。 */
    private fun MockWebServer.enqueueTruncatedFirstRead(etag: String = "\"v1\"") {
        enqueue(
            MockResponse()
                .setHeader("ETag", etag)
                .setBody("0123456789abcdef")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
    }

    @Test
    fun `首读记住ETag并在续读带上If-Range`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueTruncatedFirstRead("\"v1\"")
            // 资源没变：正常 206 续上
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "\"v1\"")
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
                assertEquals("同版本续读要能拼出完整内容", "0123456789abcdef", out.toByteArray().decodeToString())
                assertEquals("reader 必须把首读的 ETag 暴露出来", "\"v1\"", reader.etag)
                assertEquals(16L, reader.size)
                val first = server.takeRequest()
                val second = server.takeRequest()
                assertNull("首次读取不该带 Range", first.getHeader("Range"))
                assertNull("首次读取不该带 If-Range", first.getHeader("If-Range"))
                assertEquals("bytes=8-", second.getHeader("Range"))
                assertEquals("续读必须带上首读的 ETag 做条件", "\"v1\"", second.getHeader("If-Range"))
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }

    @Test
    fun `续读拿到200要报文件已在服务器上变化`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueTruncatedFirstRead("\"v1\"")
            // 服务器上的文件换了一版：If-Range 不匹配 → 回 200 全量内容（长度也变了）
            server.enqueue(
                MockResponse()
                    .setHeader("ETag", "\"v2\"")
                    .setBody("NEW-CONTENT-OF-ANOTHER-FILE"),
            )
            server.enqueue(MockResponse().setHeader("ETag", "\"v2\"").setBody("NEW-CONTENT-OF-ANOTHER-FILE"))
            val vfs = WebDavVfs(config(server.port), environment())
            val reader = vfs.openRead(VfsUri.of("dav", "127.0.0.1:${server.port}", "/movie.mp4"))
            try {
                val buffer = ByteArray(4)
                var failure: Throwable? = null
                repeat(16) {
                    if (failure != null) return@repeat
                    failure = runCatching { reader.read(buffer, 0, buffer.size) }.exceptionOrNull()
                }
                assertTrue("资源变化必须明确失败，而不是把新版内容接在旧版后面：$failure", failure is VfsException.ProtocolError)
                val message = failure?.message.orEmpty()
                assertTrue("文案要告诉用户重新打开：$message", message.contains("文件已在服务器上变化，请重新打开"))
                assertEquals("资源变化不可重试，不能反复续读", 2, server.requestCount)
                assertEquals("ETag 必须保持首读时的版本，不能被新响应覆盖", "\"v1\"", reader.etag)
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }

    @Test
    fun `续读总大小变化要报文件已在服务器上变化`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueTruncatedFirstRead("\"v1\"")
            // 仍然是 206，但总大小从 16 变成 20：说明 Content-Range 指向的是另一个文件
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 8-15/20")
                    .setBody("89abcdef"),
            )
            val vfs = WebDavVfs(config(server.port), environment())
            val reader = vfs.openRead(VfsUri.of("dav", "127.0.0.1:${server.port}", "/movie.mp4"))
            try {
                val buffer = ByteArray(4)
                var failure: Throwable? = null
                repeat(16) {
                    if (failure != null) return@repeat
                    failure = runCatching { reader.read(buffer, 0, buffer.size) }.exceptionOrNull()
                }
                assertTrue("总大小变化必须明确失败：$failure", failure is VfsException.ProtocolError)
                val message = failure?.message.orEmpty()
                assertTrue("文案要告诉用户重新打开：$message", message.contains("文件已在服务器上变化，请重新打开"))
                assertTrue("要说明大小变了，便于排查：$message", message.contains("16") && message.contains("20"))
                assertEquals("不可重试：只该有首读 + 一次续读", 2, server.requestCount)
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }

    /**
     * 审计 R3：**从未绑定 ETag** 的续读（`openRead(offset>0)`：断点续传 / seek 重开）
     * 遇到服务器忽略 Range 时，真因是「服务器没响应 Range」，不是「文件变了」。
     *
     * 旧（本轮引入的）实现会把这两种情况都说成「文件已在服务器上变化，请重新打开」，
     * 用户被指向「文件被人改过」，而真正该做的是换服务器或者别期待续读。
     */
    @Test
    fun `带偏移首读拿到200时报服务器未响应Range而不是文件变化`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("0123456789abcdef"))
            val vfs = WebDavVfs(config(server.port), environment())
            val reader = vfs.openRead(
                VfsUri.of("dav", "127.0.0.1:${server.port}", "/movie.mp4"),
                offset = 8L,
            )
            try {
                val failure = runCatching { reader.read(ByteArray(4), 0, 4) }.exceptionOrNull()
                assertTrue("必须明确失败，不能把全量内容当续读内容：$failure", failure is VfsException.ProtocolError)
                val message = failure?.message.orEmpty()
                assertTrue("真因是服务器没响应 Range：$message", message.contains("服务器未响应 Range 请求"))
                assertTrue("不该说文件变了：$message", !message.contains("文件已在服务器上变化"))
                assertNull("首读没有版本可比，不该带 If-Range", reader.etag)
                val request = server.takeRequest()
                assertEquals("bytes=8-", request.getHeader("Range"))
                assertNull("没有 ETag 就不能发 If-Range", request.getHeader("If-Range"))
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }

    /**
     * 审计 R4：弱 validator（`W/"v1"`）不能用于 `If-Range`。
     *
     * RFC 7233 要求服务端忽略弱 validator 的条件并直接回 200 —— 这类 WebDAV 的续读会
     * **每次**都被判成「文件已变化」，等于把续读功能整个废掉。弱 ETag 只作为 [VfsReader.etag]
     * 暴露给上层，续读改由总大小校验兜底。
     */
    @Test
    fun `弱ETag不参与If-Range但续读仍能正常拼完`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueTruncatedFirstRead("W/\"v1\"")
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "W/\"v1\"")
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
                assertEquals("弱 ETag 也必须能正常续读", "0123456789abcdef", out.toByteArray().decodeToString())
                assertEquals("原始 ETag 仍要暴露（可能带 W/ 前缀）", "W/\"v1\"", reader.etag)
                server.takeRequest()
                val second = server.takeRequest()
                assertEquals("bytes=8-", second.getHeader("Range"))
                assertNull("弱 validator 不能用于 If-Range（服务端会忽略并回 200）", second.getHeader("If-Range"))
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }
}
