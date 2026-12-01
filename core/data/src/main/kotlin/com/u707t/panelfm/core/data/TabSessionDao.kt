package com.u707t.panelfm.core.data

import android.content.ContentValues
import com.u707t.panelfm.core.vfs.VfsUri

/**
 * 一个窗格里一个标签页的持久化快照（v2.7.0「标签页持久化」）。
 *
 * [scrollIndex] 是**列表下标**（含首行 `..`），与 `PaneView` 的滚动记忆同一套口径：
 * 冷启动恢复时直接 `scrollToItem`，不需要再按像素偏移猜。
 */
data class TabSession(
    /** `"LEFT"` / `"RIGHT"` */
    val pane: String,
    val tabIndex: Int,
    val uri: VfsUri,
    val connectionId: Long?,
    val scrollIndex: Int,
    val updatedAt: Long,
)

/**
 * `tab_session` 表的读写（v2.7.0）。
 *
 * 为什么这张表在 v1 就建好却一直零引用：旧实现只把「两个窗格的当前路径」写进
 * DataStore（`last_left` / `last_right`），多标签页**重启即丢** —— 开了 5 个标签
 * （比如本地 + 两个 SFTP + 一个压缩包）再回来只剩 1 个。
 *
 * 设计口径：
 *  - 按 `(pane, tab_index)` 整组覆盖：一次保存 = 一个窗格的全部标签页，
 *    多出来的旧行先删（标签页被关掉后不能留在库里）；
 *  - 读侧容错：非法 URI 的行跳过，不因为一行坏数据让整个窗格恢复失败；
 *  - 写入发生在「切标签 / 开标签 / 关标签 / 导航 / 退出」这些**低频**时机，
 *    不跟滚动（滚动位置由控制器内存里的 `ScrollMemory` 负责，退出时才落一次）。
 */
class TabSessionDao(private val db: PanelDb) {

    /** 整组覆盖某个窗格的标签页（先删后插，同一事务）。 */
    fun replacePane(pane: String, tabs: List<TabSession>) {
        val dbw = db.writableDatabase
        dbw.beginTransaction()
        try {
            dbw.delete("tab_session", "pane = ?", arrayOf(pane))
            val now = System.currentTimeMillis()
            tabs.forEachIndexed { index, tab ->
                val values = ContentValues().apply {
                    put("pane", pane)
                    put("tab_index", index)
                    put("uri", tab.uri.toString())
                    if (tab.connectionId == null) putNull("connection_id") else put("connection_id", tab.connectionId)
                    put("scroll_index", tab.scrollIndex.coerceAtLeast(0))
                    put("updated_at", now)
                }
                dbw.insertWithOnConflict("tab_session", null, values, 5 /* CONFLICT_REPLACE */)
            }
            dbw.setTransactionSuccessful()
        } finally {
            dbw.endTransaction()
        }
    }

    /** 读某个窗格的标签页，按 tab_index 升序；非法行跳过。 */
    fun tabsOf(pane: String): List<TabSession> {
        val out = ArrayList<TabSession>()
        db.readableDatabase.query(
            "tab_session", null, "pane = ?", arrayOf(pane), null, null, "tab_index ASC",
        ).use { c ->
            while (c.moveToNext()) {
                val raw = runCatching { c.getString(c.getColumnIndexOrThrow("uri")) }.getOrNull() ?: continue
                val uri = runCatching { VfsUri.parse(raw) }.getOrNull() ?: continue
                val connIndex = c.getColumnIndexOrThrow("connection_id")
                out.add(
                    TabSession(
                        pane = pane,
                        tabIndex = c.getInt(c.getColumnIndexOrThrow("tab_index")),
                        uri = uri,
                        connectionId = if (c.isNull(connIndex)) null else c.getLong(connIndex),
                        scrollIndex = c.getInt(c.getColumnIndexOrThrow("scroll_index")),
                        updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
                    )
                )
            }
        }
        return out
    }

    /** 清空全部（「恢复默认布局」/ 数据清理用）。 */
    fun clear() {
        runCatching { db.writableDatabase.delete("tab_session", null, null) }
    }
}
