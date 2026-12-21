package com.u707t.panelfm.core.vfs.s3

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsReader
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.kxml2.io.KXmlParser
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.nio.file.Files

/**
 * S3 reader 的条件续读（审计 🔵）。
 *
 * 旧实现失败后 `closeStream()`，下次 read 无条件重发 GET：S3 是对象存储，两次 GET 之间
 * 对象完全可能被整体替换，而 `Range` 只是字节偏移 —— 不校验版本就会把新对象的后半段
 * 接在旧对象的前半段后面，拼出「看起来完整、实际两代内容」的文件。
 *
 * 现在：首读记住 `ETag` / `Last-Modified`，重开时带 `If-Match`（或 `If-Unmodified-Since`），
 * 412 明确报「对象已在服务端变化，请重新打开」。
 *
 * 注意 S3 reader **不自动重试**：断链那一次 `read` 会抛 `Network`（可重试），
 * 上层再读一次才会带着条件头重开 —— 用例按这个真实调用序列写。
 *
 * **单测环境 `android.util.Xml` 是桩（`newPullParser()` 返回 null），必须通过
 * [S3Client.parserFactory] 换成 kxml2**：本类目前只走 `openGet`（不解析 XML），
 * 但同包其它路径（head / list）一旦被引入就会 NPE，setup 保持与既有 S3 测试一致。
 */
class S3ReaderVersionTest {

    private lateinit var originalParserFactory: () -> XmlPullParser

    @Before
    fun setUp() {
        originalParserFactory = S3Client.parserFactory
        S3Client.parserFactory = { KXmlParser() }
    }

    @After
    fun tearDown() {
        S3Client.parserFactory = originalParserFactory
    }

    private fun config(endpoint: String) =
        S3Config(endpoint, "endpoint", "AK", "SK", "us-east-1", true, null, null, 2_000)

    private fun environment() = VfsEnv(
        AppDirs(Files.createTempDirectory("s3files").toString(), Files.createTempDirectory("s3cache").toString()),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    /** 首读：完整响应但只送一半就断链（带 ETag / Last-Modified）。 */
    private fun MockWebServer.enqueueTruncatedFirstRead() {
        enqueue(
            MockResponse()
                .setHeader("ETag", "\"v1\"")
                .setHeader("Last-Modified", "Thu, 01 Oct 2026 10:00:00 GMT")
                .setBody("0123456789abcdef")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
    }

    /**
     * 读到**终态**错误为止：断链产生的 `Network` 是可重试的（再读一次就从 pos 条件续读），
     * 这里把它当作中间态跳过，返回第一个不可重试的异常。
     */
    private suspend fun readUntilTerminalFailure(reader: VfsReader): Throwable {
        val buffer = ByteArray(4)
        repeat(12) {
            val error = runCatching { reader.read(buffer, 0, buffer.size) }.exceptionOrNull()
            if (error != null && error !is VfsException.Network) return error
        }
        throw AssertionError("没有等到终态错误：始终是可重试的网络中断")
    }

    /** 断链后继续读到 [expected] 字节（每次 read 会被 reader 用条件头续上）。 */
    private suspend fun readAll(reader: VfsReader, expected: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4)
        repeat(16) {
            if (out.size() >= expected) return@repeat
            val result = runCatching { reader.read(buffer, 0, buffer.size) }
            val n = result.getOrNull() ?: return@repeat
            if (n < 0) return@repeat
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun `续读带If-Match_服务端回412时明确报对象已变化`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueTruncatedFirstRead()
            // 对象在两代 GET 之间被改写：条件不命中 → 412
            server.enqueue(MockResponse().setResponseCode(412))
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val reader = vfs.openRead(VfsUri.of("s3", "bucket", "/movie.mp4"))
            try {
                val failure = readUntilTerminalFailure(reader)
                assertTrue("必须是终态错误（不是网络可重试）：$failure", failure is VfsException.ProtocolError)
                assertTrue(
                    "文案要告诉用户重新打开：${failure.message}",
                    failure.message.orEmpty().contains("对象已在服务端变化，请重新打开"),
                )
                assertEquals("首读要绑定版本", "\"v1\"", reader.etag)
                val first = server.takeRequest()
                val second = server.takeRequest()
                assertNull("首读不该带条件头", first.getHeader("If-Match"))
                assertEquals("续读必须从已读位置继续", "bytes=8-", second.getHeader("Range"))
                assertEquals("续读必须带首读的 ETag", "\"v1\"", second.getHeader("If-Match"))
                assertNull("有 ETag 就不必再用时间条件", second.getHeader("If-Unmodified-Since"))
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }

    @Test
    fun `条件命中时续读正常完成`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueTruncatedFirstRead()
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 8-15/16")
                    .setBody("89abcdef"),
            )
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val reader = vfs.openRead(VfsUri.of("s3", "bucket", "/movie.mp4"))
            try {
                val bytes = readAll(reader, expected = 16)
                assertEquals("同版本续读要拼出完整内容", "0123456789abcdef", bytes.decodeToString())
                assertTrue("Last-Modified 要解析成毫秒时间戳：${reader.lastModified}", reader.lastModified > 0)
                server.takeRequest()
                assertEquals("\"v1\"", server.takeRequest().getHeader("If-Match"))
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }

    @Test
    fun `没有ETag时用Last-Modified做条件续读`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            // 首读：只有 Last-Modified，没有 ETag
            server.enqueue(
                MockResponse()
                    .setHeader("Last-Modified", "Thu, 01 Oct 2026 10:00:00 GMT")
                    .setBody("0123456789abcdef")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 8-15/16")
                    .setBody("89abcdef"),
            )
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val reader = vfs.openRead(VfsUri.of("s3", "bucket", "/movie.mp4"))
            try {
                readAll(reader, expected = 16)
                assertNull("首读没有 ETag", reader.etag)
                server.takeRequest()
                val second = server.takeRequest()
                assertNull("没有 ETag 就不发 If-Match", second.getHeader("If-Match"))
                assertEquals(
                    "退路：用首读的 Last-Modified 做 If-Unmodified-Since",
                    "Thu, 01 Oct 2026 10:00:00 GMT",
                    second.getHeader("If-Unmodified-Since"),
                )
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }

    @Test
    fun `服务端忽略条件但总大小变化时同样报对象已变化`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueueTruncatedFirstRead()
            // 忽略 If-Match 的兼容实现：仍然回 206，但 Content-Range 的总大小变了
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 8-15/24")
                    .setBody("89abcdef"),
            )
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val reader = vfs.openRead(VfsUri.of("s3", "bucket", "/movie.mp4"))
            try {
                val failure = readUntilTerminalFailure(reader)
                assertTrue("总大小变化必须明确失败：$failure", failure is VfsException.ProtocolError)
                assertTrue(
                    "文案要告诉用户重新打开：${failure.message}",
                    failure.message.orEmpty().contains("对象已在服务端变化，请重新打开"),
                )
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }
}
