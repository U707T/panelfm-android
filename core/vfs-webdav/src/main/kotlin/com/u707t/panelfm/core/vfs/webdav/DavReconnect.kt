package com.u707t.panelfm.core.vfs.webdav

import java.io.EOFException
import java.io.IOException
import java.net.BindException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * WebDAV 超时 / 断链自动重连策略（纯 Kotlin，不依赖 Android / OkHttp 具体类）。
 *
 * 单独抽出来的目的：
 *  1. 「什么算可重试的 IO 失败」只有这一处口径，只读请求重试与 Reader 续读共用；
 *  2. 纯 JVM 可测（见 `DavReconnectTest`），不需要 Android SDK / MockWebServer。
 *
 * 适用范围：只读请求（PROPFIND / GET / HEAD / OPTIONS）与流式 GET 续读。
 * **写请求（PUT / MOVE / DELETE 等）不自动重试** —— 重复执行可能覆盖或重复写入数据。
 */
object DavReconnect {

    /** 只读请求的总尝试次数：首次 + 2 次重试。 */
    const val MAX_ATTEMPTS: Int = 3

    /** 流式读取「连续失败且没有任何字节进展」的上限；达到后不再自动续读。 */
    const val maxReaderReconnects: Int = 3

    /** 第 1 / 2 次重试前的退避（毫秒）；失败的尝试都按这个序列递增。 */
    private val RETRY_DELAYS_MS = longArrayOf(200L, 500L)

    /** cause 链最多检查几层，避免异常自引用时死循环。 */
    private const val MAX_CAUSE_DEPTH = 8

    /**
     * 第 [failedAttempt] 次尝试失败后的退避时长（毫秒）。
     *
     * @param failedAttempt 已经失败的尝试序号（从 1 开始）；越界（<=1 或超过退避表）
     *   分别退化为首次 200ms / 最后一次 500ms，不做无上限指数退避 —— 用户等的是「重连」，
     *   不是「等半分钟再告诉我还是超时」。
     */
    fun retryDelayMs(failedAttempt: Int): Long {
        val index = (failedAttempt - 1).coerceIn(0, RETRY_DELAYS_MS.lastIndex)
        return RETRY_DELAYS_MS[index]
    }

    /**
     * 是否为「换一条连接就可能成功」的传输层 IO 失败。
     *
     * 判定刻意保守，只认超时、连接被重置 / 中断、对端提前关流这几类：
     *  - [UnknownHostException]（DNS 解析失败）**不重试**：域名 / 网络配置不对，重试只是拖延报错；
     *  - 编程错误（NPE / IllegalStateException 等）不重试；
     *  - 用户取消（`CancellationException` / OkHttp 的 `IOException("Canceled")`）不重试；
     *  - 会沿 cause 链查找：`VfsException.Network` 包着真实 IOException 时同样能识别。
     *
     * 注意：像 OkHttp 的 `ProtocolException("unexpected end of stream")` 也归为断链
     * —— 那是「对端在响应体中途关流」的典型表现，与真正的协议实现错误靠文案区分。
     */
    fun isRetryableIo(t: Throwable?): Boolean {
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth++ < MAX_CAUSE_DEPTH) {
            if (isRetryableSingle(current)) return true
            val cause = current.cause
            current = if (cause === current) null else cause
        }
        return false
    }

    private fun isRetryableSingle(t: Throwable): Boolean = when {
        // 先排除：UnknownHostException 是 IOException，但属于「配置问题」，重试无意义。
        t is UnknownHostException -> false
        t is SocketTimeoutException -> true
        t is EOFException -> true
        // 端口关闭 / 没有路由：重试只会再被同样拒绝，先报给用户去检查地址与网络。
        t is ConnectException -> false
        t is NoRouteToHostException -> false
        t is BindException -> false
        // SocketException 覆盖 Connection reset / Broken pipe / Software caused connection abort；
        // 这些文案会被系统语言本地化（中文 JVM 上同一错误是中文），所以**按类型**判定，
        // 只排除「本端主动关流」的那两种（取消时可能出现，重试没有意义）。
        t is SocketException -> !t.message.orEmpty().isLocalClose()
        t is IOException -> t.message.orEmpty().hasTransientSignal()
        else -> false
    }

    private fun String.isLocalClose(): Boolean {
        val text = lowercase()
        return text.contains("socket closed") ||
            text.contains("closed by interrupt") ||
            text.contains("socket is closed")
    }

    private fun String.hasTransientSignal(): Boolean {
        val text = lowercase()
        return TRANSIENT_SIGNALS.any { text.contains(it) }
    }

    /** 各平台 / OkHttp / Okio 对同一类断链的常见文案（统一小写比较）。 */
    private val TRANSIENT_SIGNALS = arrayOf(
        "connection reset",
        "reset by peer",
        "broken pipe",
        "software caused connection abort",
        "connection abort",
        "unexpected end of stream",
        "stream was reset",
        "connection closed unexpectedly",
        "timed out",
        // 同一批系统级断链的中文文案（Windows / 部分本地化 JVM）
        "中止了一个已建立的连接",
        "强迫关闭了一个现有的连接",
        "连接被重置",
    )
}
