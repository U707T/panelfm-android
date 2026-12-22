package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.model.ConnectionType
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsUris

/**
 * 「后台」段的数据整理（纯逻辑，可单测）。
 *
 * MT 语义：**后台 = 网络挂载** —— 只收网络协议路径（本地 / 压缩包不属于这里），
 * 且每个挂载只显示一行（取该挂载最近访问的一条路径）。
 *
 * ## 为什么需要这一版（审计 🔵）
 *
 * 旧实现是 `distinctBy { VfsUris.connectionId(uri) ?: uri.toString() }` + `exists` 硬过滤：
 *  - **没有 `?c=` 的旧 `path_history` 行**（老版本写入）按完整 URI 去重 → 同一挂载下的
 *    `/Movies`、`/Music`、`/Docs` 各占一行，抽屉里看起来像三台服务器；
 *  - `locator.find` 解析不到的行整行**静默消失** —— 连接被删掉之后，用户既看不到那条记录，
 *    也不知道为什么「后台」少了东西。
 *
 * 现在：先按**挂载身份**归类，再按最新一条去重，并且把「连接已删除」的行保留 + 标注。
 */

/** 连接集合的最小投影：纯逻辑不依赖 `ConnectionConfig`（它带口令引用等字段）。 */
internal data class DrawerConnectionRef(val id: Long, val scheme: String, val authority: String)

/**
 * 抽屉「后台」的一行。
 *
 * @param connectionId 归属连接；null = 既没有 `?c=` 也对不上任何已存在的挂载点
 * @param connectionMissing true = 记录里的连接**已被删除**：行保留但要点明（旧实现直接让整行消失）
 */
internal data class DrawerMountRow(
    val uri: VfsUri,
    val connectionId: Long?,
    val connectionMissing: Boolean,
)

/**
 * 最近访问 → 「后台」列表。
 *
 * 去重键（先到先得 = 最新优先，[uris] 必须是时间倒序，`recentPaths` 已保证）：
 *  - 能归属到某个连接（`?c=` 命中，或挂载点在连接集合里唯一）→ `conn:<id>`：
 *    **同一挂载的多条路径合并成一行**，这条对有连接号和无连接号的记录同样生效；
 *  - 归属不到（连接已删 / 挂载点不唯一）→ `mount:<scheme>://<authority>`：
 *    旧记录没有 `?c=`，这时的最佳挂载身份就是协议 + 主机端口。
 *
 * @param connections 当前存活的连接（已删除的连接不在里面 → 那些行会带 [DrawerMountRow.connectionMissing]）
 * @param exclude 当前两个窗格正在浏览的 uri 字符串
 */
internal fun drawerMountRows(
    uris: List<VfsUri>,
    connections: List<DrawerConnectionRef>,
    exclude: Set<String>,
    limit: Int = 6,
): List<DrawerMountRow> {
    val byId = connections.associateBy { it.id }
    val byAuthority = connections.groupBy { it.mountKey }
    val rows = ArrayList<DrawerMountRow>(limit)
    val seen = HashSet<String>(limit * 2)

    for (uri in uris) {
        // 只放网络挂载：ConnectionType 里除 LOCAL 之外的协议（archive 等也不属于）
        if (ConnectionType.ofScheme(uri.scheme)?.let { it != ConnectionType.LOCAL } != true) continue
        if (uri.toString() in exclude) continue

        val rawId = VfsUris.connectionId(uri)
        val sameAuthority = byAuthority["${uri.scheme}://${uri.authority}"].orEmpty()
        val resolved = when {
            rawId != null -> byId[rawId]              // 有连接号：以它为准
            sameAuthority.size == 1 -> sameAuthority.single() // 旧记录：挂载点唯一就归属它
            else -> null                               // 挂载点不存在 / 同主机多账号分不清
        }
        // 有连接号却查不到连接 = 那条连接已被删除（不是「挂载点不存在」）
        val missing = rawId != null && resolved == null
        val key = resolved?.let { "conn:${it.id}" } ?: "mount:${uri.scheme}://${uri.authority}"
        if (!seen.add(key)) continue                   // 同一挂载只留最近的一条
        rows += DrawerMountRow(uri, resolved?.id, missing)
        if (rows.size >= limit) break
    }
    return rows
}

/** 行的副标题：路径 +（连接已删除时）标注；纯字符串，单测钉住。 */
internal fun drawerMountSubtitle(row: DrawerMountRow): String {
    val path = row.uri.displayPath.ifEmpty { "/" }
    return if (row.connectionMissing) "$path · 连接已删除" else path
}

/**
 * 行的标题：优先显示连接名，拿不到连接名时退回**协议名**（本地 → 「本地存储」）。
 *
 * 什么时候会拿不到名字：连接已删除；或**同主机多账号且记录是旧记录（无 `?c=`）** ——
 * 那种情况下抽屉无从知道是哪一个账号，只能按挂载点合并成一行并用协议名兜底
 * （信息缺失下的既定取舍，见 [drawerMountRows] 的去重键说明）。抽成纯函数是为了让这条
 * 行为能被单测钉住，而不是埋在 Compose 的 `when` 里。
 */
internal fun drawerMountTitle(row: DrawerMountRow, connectionName: String?): String =
    connectionName?.ifBlank { null } ?: when (row.uri.scheme) {
        "local" -> "本地存储"
        else -> row.uri.scheme.uppercase()
    }

/** 挂载身份：协议 + 主机端口（与 `AppContainer.connectionByAuthority` 同一口径）。 */
private val DrawerConnectionRef.mountKey: String get() = "$scheme://$authority"
