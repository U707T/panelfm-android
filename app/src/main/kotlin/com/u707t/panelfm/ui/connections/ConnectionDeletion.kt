package com.u707t.panelfm.ui.connections

import com.u707t.panelfm.core.model.ConnectionConfig

/**
 * 删除连接的结果（是否成功 + 给用户看的一句话）。
 *
 * 为什么单独抽出来：第二轮审计 🟡3 的另一半是「失败没有任何提示」——`HomeScreen` /
 * `SideDrawer` 的删除直接 `connectionDao.delete(id)`，异常从点击回调冒到协程里，
 * 用户看到的是弹窗关掉、连接还在（或者更糟：进程挂掉）。这里把「删了什么 / 失败怎么说」
 * 固化成可单测的纯函数，UI 只负责显示 [message]。
 */
internal data class ConnectionDeleteOutcome(val ok: Boolean, val message: String)

/** 连接在提示文案里的名字：备注 → 主机 → id，避免出现「删除『』」。 */
internal fun connectionLabel(config: ConnectionConfig): String =
    config.name.ifBlank { config.host }.ifBlank { "连接 #${config.id}" }

/**
 * 包住一次「删连接」：成功给确认，失败给「删除失败：…（配置仍在）」。
 *
 * [remove] 是 DAO 的删除入口（`ConnectionDao.delete`），返回 true 表示连接行确实被删。
 * 记录本就不存在（false）不算失败：列表刷新后它一样消失，报错只会让用户怀疑没删干净。
 */
internal inline fun deleteConnectionGuarded(
    config: ConnectionConfig,
    remove: (Long) -> Boolean,
): ConnectionDeleteOutcome {
    val label = connectionLabel(config)
    return runCatching { remove(config.id) }.fold(
        onSuccess = { removed ->
            if (removed) {
                ConnectionDeleteOutcome(true, "已删除「$label」")
            } else {
                ConnectionDeleteOutcome(true, "「$label」已不存在，列表已刷新")
            }
        },
        onFailure = { e ->
            ConnectionDeleteOutcome(
                false,
                "删除失败：${e.message ?: e.javaClass.simpleName}（配置仍在）",
            )
        },
    )
}
