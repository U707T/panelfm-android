package com.u707t.panelfm.core.vfs.s3

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.CancellationException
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
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Files

/**
 * S3 reader 的读流错误口径（审计 🟡：非 WebDAV reader 把原始 IOException 抛给 UI）。
 *
 * 旧实现 `read()` 直接把响应体流的 IOException 抛出去：`TransferTask` 用 `e.message`
 * 生成失败原因，用户看到「unexpected end of stream」，顶部会话状态还停在「就绪」，
 * 预览 / 播放只能把它当普通失败。
 */
class S3ReaderFailureTest {

    private fun config(endpoint: String) = S3Config(endpoint, "endpoint", "AK", "SK", "us-east-1", true, null, null, 2_000)

    private fun environment() = VfsEnv(
        AppDirs(Files.createTempDirectory("s3files").toString(), Files.createTempDirectory("s3cache").toString()),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    // ------------------------------------------------------------------ 纯映射

    @Test
    fun `IO异常归一成可重试网络错误并保留cause`() {
        val reset = SocketException("Connection reset")
        val failure = s3ReadFailure(reset)
        assertTrue("必须是网络错误：$failure", failure is VfsException.Network)
        val network = failure as VfsException.Network
        assertEquals("普通 IO 归 UNREACHABLE", VfsException.Network.Kind.UNREACHABLE, network.kind)
        assertTrue("文案要说明读取中断且可重试：${network.message}", network.message.orEmpty().contains("读取中断"))
        assertTrue("文案要说明可重试：${network.message}", network.message.orEmpty().contains("可重试"))
        assertTrue("必须保留原始异常", network.cause === reset)
        assertEquals("UI 文案必须是中文，不能露出 socket 原文", "无法访问该地址", network.userMessage)
    }

    @Test
    fun `超时归TIMEOUT`() {
        val timeout = SocketTimeoutException("Read timed out")
        val failure = s3ReadFailure(timeout) as VfsException.Network
        assertEquals(VfsException.Network.Kind.TIMEOUT, failure.kind)
        assertEquals("连接超时：请检查网络或端口", failure.userMessage)
        assertTrue("必须保留 cause", failure.cause === timeout)
    }

    @Test
    fun `已有语义的VfsException原样返回不归一成网络`() {
        val quota = VfsException.Quota("服务器空间不足")
        assertTrue("配额不能被说成网络错误", s3ReadFailure(quota) === quota)
        val auth = VfsException.Auth("认证失败（403）", 403)
        assertTrue(s3ReadFailure(auth) === auth)
    }

    @Test
    fun `非IO异常不冒充网络问题`() {
        val failure = s3ReadFailure(IllegalStateException("读写状态错乱"))
        assertTrue("非 IO 应归协议错误：$failure", failure is VfsException.ProtocolError)
        assertTrue("文案仍要说明是读取中断：${failure.message}", failure.message.orEmpty().contains("读取中断"))
    }

    @Test
    fun `取消原样透传不被吞`() {
        val cancelled = CancellationException("用户取消")
        var thrown: Throwable? = null
        try {
            s3ReadFailure(cancelled)
        } catch (e: Throwable) {
            thrown = e
        }
        assertTrue("取消必须原样抛出：$thrown", thrown === cancelled)
    }

    // ------------------------------------------------------------------ 端到端（响应体中途断开）

    @Test
    fun `响应体中途断开时报网络错误并置会话Error读到数据后恢复Ready`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            // 首次 GET：声明 16 字节，只发一半就断链 → OkHttp 在 read() 上抛原始 IOException
            server.enqueue(
                MockResponse()
                    .setBody("0123456789abcdef")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            // 恢复后的完整响应（同一个 reader 会重新发 GET）
            server.enqueue(MockResponse().setBody("0123456789abcdef"))
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val uri = VfsUri.of("s3", "bucket", "/movie.mp4")
            val reader = vfs.openRead(uri)
            try {
                // 断链前 OkHttp 通常会先交出前半段字节，异常出现在后续 read 上：一直读到异常为止
                var failure: Throwable? = null
                val buffer = ByteArray(16)
                var delivered = 0
                repeat(8) {
                    if (failure != null) return@repeat
                    val result = runCatching { reader.read(buffer, delivered, 4) }
                    failure = result.exceptionOrNull()
                    result.getOrNull()?.let { n -> if (n > 0) delivered += n }
                }
                assertTrue("断链必须是 VfsException.Network：$failure", failure is VfsException.Network)
                val message = failure?.message.orEmpty()
                assertTrue("文案要说明读取中断可重试：$message", message.contains("读取中断") && message.contains("可重试"))
                val userMessage = (failure as? VfsException.Network)?.userMessage.orEmpty()
                assertFalse(
                    "UI 文案不能出现英文 socket 原文：$userMessage",
                    userMessage.contains("unexpected end of stream", ignoreCase = true) ||
                        userMessage.contains("reset", ignoreCase = true) ||
                        userMessage.contains("Connection", ignoreCase = true),
                )
                assertTrue("必须保留 cause：${failure?.cause}", failure?.cause != null)
                assertTrue("网络失败后会话状态必须是 Error：${vfs.state.value}", vfs.state.value is VfsState.Error)

                // 坏流已被丢弃：重新 openRead 会重新发 GET，读到数据后状态恢复 Ready
                val fresh = vfs.openRead(uri)
                try {
                    val recovered = ByteArray(16)
                    var total = 0
                    while (total < recovered.size) {
                        val n = fresh.read(recovered, total, recovered.size - total)
                        if (n < 0) break
                        total += n
                    }
                    assertEquals("恢复后应读到完整内容", "0123456789abcdef", recovered.decodeToString())
                    assertEquals("读到字节后会话状态要回到 Ready", VfsState.Ready, vfs.state.value)
                } finally {
                    fresh.close()
                }
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }

    @Test
    fun `readFullyAt读到一半断开同样归一`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-15/16")
                    .setBody("0123456789abcdef")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val reader = vfs.openRead(VfsUri.of("s3", "bucket", "/movie.mp4"))
            try {
                val failure = runCatching { reader.readFullyAt(0, 16) }.exceptionOrNull()
                assertTrue("readFullyAt 断链也要归一到 Network：$failure", failure is VfsException.Network)
                assertTrue("会话状态要置 Error", vfs.state.value is VfsState.Error)
                assertFalse(
                    "UI 文案不能露出英文原文：${(failure as VfsException.Network).userMessage}",
                    failure.userMessage.contains("unexpected end of stream", ignoreCase = true),
                )
            } finally {
                reader.close()
                vfs.close()
            }
        }
    }
}
