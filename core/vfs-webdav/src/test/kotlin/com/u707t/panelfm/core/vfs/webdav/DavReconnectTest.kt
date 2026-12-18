package com.u707t.panelfm.core.vfs.webdav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * WebDAV 超时 / 断链重连策略（[DavReconnect]）。
 *
 * 回归点：网络抖动 / 连接超时后，WebDAV 会话要么把可恢复的断链当成致命错误（用户只能
 * 退出重进），要么把 401 / 404 这类明确答复也重试三遍（白等 700ms 再报同一个错）。
 * 这里把「什么可重试、退避多久、最多几次」钉成纯 JVM 单测 —— 不需要 Android / MockWebServer。
 */
class DavReconnectTest {

    // ------------------------------------------------------------------ 可重试分类

    @Test
    fun `连接超时可重试`() {
        assertTrue(DavReconnect.isRetryableIo(SocketTimeoutException("timeout")))
        assertTrue("OkHttp 的 read timeout 也常包在 IOException 里", DavReconnect.isRetryableIo(IOException("Read timed out")))
    }

    @Test
    fun `连接被重置可重试`() {
        assertTrue(DavReconnect.isRetryableIo(SocketException("Connection reset")))
        assertTrue(DavReconnect.isRetryableIo(SocketException("Broken pipe")))
        assertTrue(DavReconnect.isRetryableIo(SocketException("Software caused connection abort: recv failed")))
        assertTrue(DavReconnect.isRetryableIo(IOException("Connection reset by peer")))
        // 系统文案会被本地化：中文 JVM / 设备上同一错误没有英文关键字，仍必须可重试
        assertTrue(DavReconnect.isRetryableIo(SocketException("您的主机中的软件中止了一个已建立的连接。")))
        assertTrue(DavReconnect.isRetryableIo(SocketException("远程主机强迫关闭了一个现有的连接。")))
    }

    @Test
    fun `流被提前关闭可重试`() {
        assertTrue(DavReconnect.isRetryableIo(EOFException("unexpected end of file")))
        // OkHttp 对「响应体短于 Content-Length」抛的是 ProtocolException，文案是断链信号
        assertTrue(DavReconnect.isRetryableIo(IOException("unexpected end of stream on http://nas:5244/")))
        assertTrue(DavReconnect.isRetryableIo(IOException("stream was reset: REFUSED_STREAM")))
    }

    @Test
    fun `包装后的断链按原因识别`() {
        assertTrue(DavReconnect.isRetryableIo(IOException("request failed", SocketException("Connection reset"))))
        assertTrue(DavReconnect.isRetryableIo(RuntimeException("wrap", SocketTimeoutException())))
    }

    // ------------------------------------------------------------------ 不可重试分类

    @Test
    fun `域名解析失败绝不重试`() {
        assertFalse(DavReconnect.isRetryableIo(UnknownHostException("nas.local")))
        // UnknownHostException 是 IOException，不能因为「是 IO」就被重试
        assertFalse(DavReconnect.isRetryableIo(IOException("Unable to resolve host \"nas.local\"")))
    }

    @Test
    fun `编程错误不重试`() {
        assertFalse(DavReconnect.isRetryableIo(NullPointerException()))
        assertFalse(DavReconnect.isRetryableIo(IllegalStateException("解析器未初始化")))
        assertFalse(DavReconnect.isRetryableIo(RuntimeException()))
    }

    @Test
    fun `用户取消不重试`() {
        assertFalse(DavReconnect.isRetryableIo(IOException("Canceled")))
        assertFalse(DavReconnect.isRetryableIo(java.util.concurrent.CancellationException("取消")))
    }

    @Test
    fun `其它 IO 与空值不重试`() {
        assertFalse(DavReconnect.isRetryableIo(null))
        assertFalse(DavReconnect.isRetryableIo(IOException("Permission denied")))
        assertFalse(DavReconnect.isRetryableIo(IOException("Socket closed")))
        // 本端主动关闭连接（用户取消 / 关流）不是断链，重试没有意义
        assertFalse(DavReconnect.isRetryableIo(SocketException("Socket closed")))
        // 端口没开 / 地址不通：重试只会再被拒绝，直接报错让用户改配置
        assertFalse(DavReconnect.isRetryableIo(ConnectException("Connection refused")))
    }

    // ------------------------------------------------------------------ 次数与退避

    @Test
    fun `次数上限为三`() {
        assertEquals("只读请求：首次 + 2 次重试", 3, DavReconnect.MAX_ATTEMPTS)
        assertEquals("Reader：连续 3 次无进展失败才失败", 3, DavReconnect.maxReaderReconnects)
        assertTrue("两者必须是同一个量级，否则用户会看到不一致的恢复行为", DavReconnect.MAX_ATTEMPTS >= DavReconnect.maxReaderReconnects)
    }

    @Test
    fun `退避递增并封顶`() {
        assertEquals(200L, DavReconnect.retryDelayMs(1))
        assertEquals(500L, DavReconnect.retryDelayMs(2))
        assertTrue("第二次退避必须更长", DavReconnect.retryDelayMs(2) > DavReconnect.retryDelayMs(1))
        assertEquals("超过退避表后沿用最后一次，不无限增长", 500L, DavReconnect.retryDelayMs(3))
        assertEquals(500L, DavReconnect.retryDelayMs(99))
    }

    @Test
    fun `非法尝试序号退化为首次退避`() {
        assertEquals(200L, DavReconnect.retryDelayMs(0))
        assertEquals(200L, DavReconnect.retryDelayMs(-1))
    }
}
