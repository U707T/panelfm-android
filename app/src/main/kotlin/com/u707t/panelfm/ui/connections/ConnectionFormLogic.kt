package com.u707t.panelfm.ui.connections

import com.u707t.panelfm.core.model.ConnectionType
import com.u707t.panelfm.core.vfs.smb.SmbConfig

/**
 * 连接表单的纯逻辑（可单测）：协议切换时字段怎么迁移、SMB 的两处共享名怎么校验。
 *
 * 抽出来的原因：`ConnectionEditScreen` 是一个 700+ 行的单 Composable，这些规则原本埋在
 * UI 事件回调里，只能靠手点验证。规则本身是纯函数，放在这里就能用回归锁住。
 */

/**
 * 协议切换后的「根路径」。
 *
 * - 切到 S3：强制 `/`。S3 不显示根路径输入框，残留的 `/dav` 会变成对象 key 前缀，
 *   列表显示为空且用户无处修改。
 * - 从 WebDAV 切走，且当前值是 URL 自动带出来的（[davDerivedPath]）：重置 `/`。
 *   用户手改过的根路径不动。
 */
internal fun basePathOnTypeChange(
    from: ConnectionType,
    to: ConnectionType,
    current: String,
    davDerivedPath: String?,
): String = when {
    to == ConnectionType.S3 -> "/"
    from == ConnectionType.WEBDAV && davDerivedPath != null && current == davDerivedPath -> "/"
    else -> current
}

/** 落库的根路径：S3 永不带前缀；其余协议空值收敛为 `/`。 */
internal fun configBasePath(type: ConnectionType, basePath: String): String =
    if (type == ConnectionType.S3) "/" else basePath.trim().ifBlank { "/" }

/**
 * SMB 的「共享名」与「起始路径」必须一致：起始路径要么是共享根 `/`，要么以 `/<共享名>` 开头。
 * 返回 null = 没问题；否则是给用户看的错误文案。
 *
 * 底层 `SmbVfs.splitSmbPath` 以路径首段为共享名——两处填不一致时不会报错，只会连到错误的共享。
 */
internal fun smbPathProblem(basePath: String, share: String): String? {
    val s = share.trim().trim('/')
    if (s.isEmpty()) return null
    val p = "/" + basePath.trim().trim('/')
    val path = if (p == "/") "/" else p
    if (path == "/") return null // 共享根：由共享名决定
    val prefix = "/${s.lowercase()}"
    val lower = path.lowercase()
    return if (lower == prefix || lower.startsWith("$prefix/")) null
    else "起始路径必须以 /$s 开头（共享名），或留空表示共享根"
}

// ================================================================================================
// 第二轮审计（v2.10.0 后）新增的纯规则：都放在这里，UI 侧只做渲染
// ================================================================================================

/**
 * 端口的默认 TLS 口径：443 / 8443 是 HTTPS 的常规端口。
 *
 * 为什么要有：局域网扫描扫到 443 会预选 WebDAV，但预填 URL 的 `secure` 过去硬编码 false，
 * 于是恒为 `http://host:443/`——用户点「测试」拿到的是 HTTP 明文请求打到 TLS 端口，
 * 报错与真实原因（协议不匹配）无关。扫描预填、secure 初值、编辑页网关回填共用这一条。
 */
internal fun secureForPort(port: Int): Boolean = port == 443 || port == 8443

/**
 * `known_host` 的主键（`HostKeyDao` 以 `(host, port)` 为键）。
 *
 * 只有 [label] 给用户看：清理按钮上必须写清「清的是哪一对 host:port」，
 * 否则用户会以为清掉的是当前正在编辑的服务器（改过主机之后尤其容易误会）。
 */
internal data class HostKeyTarget(val host: String, val port: Int) {
    val label: String get() = "$host:$port"
}

/** 表单里的 host / 端口文本 → `known_host` 主键；空主机或非法端口返回 null（按钮置灰）。 */
internal fun hostKeyTarget(host: String, port: String): HostKeyTarget? {
    val h = host.trim()
    if (h.isEmpty()) return null
    val p = port.trim().toIntOrNull() ?: return null
    if (p !in 1..65535) return null
    return HostKeyTarget(h, p)
}

/** 「忘记主机指纹（host:port）」按钮文案；目标不可用时保留通用占位，按钮本身会被置灰。 */
internal fun forgetHostKeyLabel(target: HostKeyTarget?): String =
    "忘记主机指纹（${target?.label ?: "host:port"}）"

/**
 * host / port 改动后仍留在 `known_host` 里的旧指纹。
 *
 * 只在「原来有指纹」且「与当前值确实不同」时返回：切协议、改备注、改根路径都不该出现提示。
 * 返回 null = 不需要提示（含「主机被清空」—— 用户还没填完，此时提示只会误伤）。
 */
internal fun staleHostKeyTarget(original: HostKeyTarget?, current: HostKeyTarget?): HostKeyTarget? {
    if (original == null || current == null) return null
    val same = original.port == current.port && original.host.equals(current.host, ignoreCase = true)
    return if (same) null else original
}

/**
 * 旧指纹提示文案：说清「没清、也没被自动清」，并给出去清它的入口。
 *
 * 注意措辞不能说成「已清除」——第 1 条审计的另一半就是「静默清 / 静默不清」都不该发生：
 * 用户改了主机名后旧条目仍然生效，下次连回原地址还会按旧指纹校验。
 */
internal fun staleHostKeyHint(target: HostKeyTarget): String =
    "主机 / 端口已改动：原主机指纹（${target.label}）仍保留，不会自动清除；" +
        "连回原地址时仍按它校验。需要重新信任请点下面的按钮清除。"

/** 连接页状态行的语气：决定文字配色（成功 / 失败 / 中性）。 */
internal enum class ConnStatusTone { SUCCESS, ERROR, NEUTRAL }

/**
 * 状态文案 → 配色档位。
 *
 * 为什么要有：旧实现只认 `连接成功` / `连接失败` / `保存失败` / `URL` / `未读取到` 五个前缀，
 * 「创建失败」「保存已取消」「私钥导入失败」这类同样是失败/中止的文案全落在 else 支，
 * 显示成中性灰——用户看不出这次保存其实没成。
 *
 * 判定顺序有意义：「已取消」要先于通用成功前缀「已」命中，否则取消会被染成成功色。
 */
internal fun connStatusTone(text: String): ConnStatusTone = when {
    text.isBlank() -> ConnStatusTone.NEUTRAL
    text.contains("失败") || text.contains("已取消") ||
        text.startsWith("URL") || text.contains("未读取到") ||
        text.contains("必须在") || text.contains("必须以") -> ConnStatusTone.ERROR
    text.startsWith("连接成功") || text.startsWith("已") || text.startsWith("公钥已复制") ||
        text.startsWith("当前") ->
        ConnStatusTone.SUCCESS
    else -> ConnStatusTone.NEUTRAL
}

// ================================================================================================
// SMB 管理共享写入（v3.0.0）：承诺「可在连接里打开 smbAllowAdminWrite」必须有真实入口
// ================================================================================================

/**
 * 读口径：`SmbConfig.OPT_ALLOW_ADMIN_WRITE` 的值是否表示「打开」。
 *
 * 直接委托 core 的 `SmbConfig.optionFlag`（`1 / true / yes / on`，大小写不敏感），
 * 不再镜像一份 token 表：镜像版一旦与 core 漂移，就是「库里写 1、界面显示关闭、保存丢键」。
 */
internal fun smbAdminWriteEnabled(optionValue: String?): Boolean = SmbConfig.optionFlag(optionValue)

/**
 * 写口径：只在打开时写 `"true"`，关闭时**不写**（缺省即 false）。
 *
 * 不写 `"false"` 是刻意的：`SmbConfig` 的默认值就是 false，写死 `"false"` 只会让
 * `options_json` 里多出一条无意义的键，也让「以后把默认改成 true」这类调整失去空间。
 */
internal fun smbAdminWriteOptionValue(enabled: Boolean): String? = if (enabled) "true" else null
