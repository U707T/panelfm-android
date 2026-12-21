package com.u707t.panelfm.core.vfs

/** 统一异常：UI 层据此给出「文案 + 可执行动作」。 */
sealed class VfsException(message: String, val code: Int? = null, cause: Throwable? = null) :
    Exception(message, cause) {

    class Auth(message: String, code: Int? = null) : VfsException(message, code)

    class NotFound(val uri: VfsUri) : VfsException("文件不存在：${uri.namedOrPath()}")

    class Conflict(val uri: VfsUri) : VfsException("已存在同名项：${uri.namedOrPath()}")

    class Permission(message: String = "没有权限访问该位置") : VfsException(message)

    class Network(
        val kind: Kind,
        message: String,
        cause: Throwable? = null,
    ) : VfsException(message, cause = cause) {
        enum class Kind { TIMEOUT, DNS, REFUSED, UNREACHABLE, TLS, LOCAL_NETWORK_DENIED, DISCONNECTED }
    }

    class ProtocolError(message: String, cause: Throwable? = null) : VfsException(message, cause = cause)

    class Unsupported(message: String) : VfsException(message)

    class Cancelled(val uri: VfsUri? = null) : VfsException("已取消")

    class Quota(message: String) : VfsException(message)

    /**
     * 批量操作的「部分成功」（v2.7.6，审计 🟡5）。
     *
     * 逐项执行不中断（取消除外），全部跑完后一次性汇报：调用方据此提示
     * 「成功 N / 失败 M（首个原因）」并刷新列表，而不是只看到一句「删除失败」。
     */
    class PartialFailure(
        val succeeded: Int,
        val failed: Int,
        val firstName: String?,
        val firstReason: String?,
    ) : VfsException(
        "成功 $succeeded 项 / 失败 $failed 项" +
            (firstReason?.let { "（首个：${firstName ?: "?"}：$it）" } ?: ""),
    )

    class Io(message: String, cause: Throwable? = null) : VfsException(message, cause = cause)

    /**
     * 已复制、但删除源失败。
     *
     * **MOVE 快路径靠它判断「源还在、目标已完整」**（`TransferTask` 的 `sourceCopied = true`），
     * 所以「复制成功 + 删源失败」必须抛这个类型，抛 [Io] 会把语义丢掉（续传 / 断点判断会误判）。
     *
     * @param detail 额外上下文（各协议自己的数量 / 前缀，如「已复制 3 个对象到 s3://b/x/」）；
     *   为空时文案与旧版一致，不破坏既有展示。
     */
    class SourceCleanupFailed(
        val source: VfsUri,
        val target: VfsUri,
        detail: String? = null,
    ) : VfsException(
        "已复制但删除源失败：${source.displayPath}" +
            (detail?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""),
    )

    class IllegalArgument(message: String) : VfsException(message)

    /** 面向用户的一句话文案（UI 直接展示） */
    val userMessage: String
        get() {
            val msg = message ?: ""
            return when (this) {
                // 有具体原因时用具体原因：认证失败未必是「用户名/密码」问题
                // （例如压缩包口令、主机密钥变化、私钥口令），固定文案会把用户引向错误的方向。
                is Auth -> msg.ifEmpty { "认证失败：请检查用户名 / 密码 / 密钥" }
                // 与 message 用同一套兜底（审计 R2）：UI 只走 userMessage，名字为空时
                // 必须退到路径，否则 SMB「路径未知」档只显示「文件不存在：」后面什么都没有。
                is NotFound -> "文件不存在：${uri.namedOrPath()}"
                is Conflict -> "已存在同名项：${uri.namedOrPath()}"
                is Permission -> msg.ifEmpty { "没有权限" }
                is Network -> when (kind) {
                    Network.Kind.LOCAL_NETWORK_DENIED -> "系统未允许访问局域网（Android 17 需要单独授权）"
                    Network.Kind.TIMEOUT -> "连接超时：请检查网络或端口"
                    Network.Kind.DNS -> "域名解析失败"
                    Network.Kind.REFUSED -> "连接被拒绝：端口未开放？"
                    Network.Kind.UNREACHABLE -> "无法访问该地址"
                    Network.Kind.TLS -> "证书校验失败（可手动信任该证书）"
                    Network.Kind.DISCONNECTED -> "网络已断开"
                }
                is ProtocolError -> "协议错误：$msg"
                is Unsupported -> msg
                is Cancelled -> "已取消"
                is Quota -> msg
                is PartialFailure -> msg
                is Io -> "读写失败：$msg"
                is SourceCleanupFailed -> msg
                is IllegalArgument -> msg
            }
        }
}

/**
 * 文案里的资源名：文件名优先，名字为空（挂载点根 / SMB 共享根等）时退到展示路径。
 *
 * [VfsException.NotFound] / [VfsException.Conflict] 的 `message` 与 `userMessage` **必须**
 * 用同一套规则（审计 R2）：UI 只读 `userMessage`，两边不一致时「只有前缀、没有名字」的
 * 文案就会绕过所有断言直接出现在真机上。
 */
internal fun VfsUri.namedOrPath(): String = name.ifEmpty { displayPath }
