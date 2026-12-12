package com.u707t.panelfm.core.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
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
    /**
     * 冷启动是否应停在这个标签上（库里的 `is_active` 列，v8）。
     *
     * 活动下标过去只存在 DataStore（`PrefsStore.saveActiveTabs`），而 `onStop` 的同步落库
     * 只写 `tab_session` 行、不写它 —— 两步之间有窗口，冷启动可能停到错误的标签
     * （审计 🔵6）。`is_active` 让「标签组 + 选中项」在同一个事务里生效。
     */
    val isActive: Boolean = false,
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

    /** 整组覆盖某个窗格的标签页（先删后插，同一事务）。活动下标不动。 */
    fun replacePane(pane: String, tabs: List<TabSession>) = savePane(pane, tabs, activeIndex = null)

    /**
     * 整组覆盖某个窗格的标签页，**同事务**写入「哪一个是活动标签」（v8 · 审计 🔵6）。
     *
     * @param activeIndex 活动标签在 [tabs] 里的下标；越界自动夹回范围内（标签可能刚被关掉）。
     *   `null` = 本次不记录（所有行 `is_active = 0`，读侧按「未记录」处理，
     *   调用方回落到 DataStore 里的 `active_tab_left/right`）。
     */
    fun savePane(pane: String, tabs: List<TabSession>, activeIndex: Int?) {
        val dbw = db.writableDatabase
        val active = activeIndex?.let { clampActiveTabIndex(it, tabs.size) } ?: -1
        // v2.9.1（审计 16-🟡3）：写侧与读侧同口径容错。
        // 读侧早就用 `runCatching` 读 is_active（老库 / 迁移失败的老库都按「未记录」回落），
        // 写侧却无条件 put 这一列：列一旦缺失，`insertWithOnConflict` 会在事务内抛
        // SQLiteException，`endTransaction()` 回滚掉下面的 delete —— 该窗格原有标签组被删、
        // 新的没写进去，表现是「重启后标签全丢」。缺列时省略这一列，标签本身仍然持久化。
        val hasActive = hasIsActiveColumn(dbw)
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
                    if (hasActive) put("is_active", if (index == active) 1 else 0)
                    put("updated_at", now)
                }
                dbw.insertWithOnConflict("tab_session", null, values, 5 /* CONFLICT_REPLACE */)
            }
            dbw.setTransactionSuccessful()
        } finally {
            dbw.endTransaction()
        }
    }

    /**
     * `tab_session.is_active` 是否存在。
     *
     * 只用于「写侧能不能带这一列」：v8 迁移失败的老库里它不存在，`PRAGMA table_info`
     * 本身也可能因为缺表而返回空游标 —— 两种情况都返回 false（省略该列），与读侧的
     * `runCatching` 回落是一致的口径。
     */
    private fun hasIsActiveColumn(dbw: SQLiteDatabase): Boolean = runCatching {
        dbw.rawQuery("PRAGMA table_info(tab_session)", null).use { c ->
            var found = false
            while (c.moveToNext()) if (c.getString(1) == "is_active") found = true
            found
        }
    }.getOrDefault(false)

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
                        // 老库（v7 及更早）没有这一列 / 或从未记录过 → false = 「未记录」
                        isActive = runCatching { c.getInt(c.getColumnIndexOrThrow("is_active")) == 1 }
                            .getOrDefault(false),
                    )
                )
            }
        }
        return out
    }

    /**
     * 库里记录的活动标签下标（`is_active = 1` 的那一行）。
     *
     * `null` = 没有记录（老库 / 只走了异步 `replacePane`）—— 调用方应回落到
     * `PrefsStore.activeTabs()`，不要当成「第一个标签」。
     *
     * 复用 [tabsOf]（同一个解析路径，读侧容错一致）：非法 URI 的行会被跳过，
     * 此时宁可回落 DataStore 的下标，也不返回一个对不上的位置。
     */
    fun activeIndexOf(pane: String): Int? = tabsOf(pane).firstOrNull { it.isActive }?.tabIndex

    /** 清空全部（「恢复默认布局」/ 数据清理用）。 */
    fun clear() {
        runCatching { db.writableDatabase.delete("tab_session", null, null) }
    }
}
