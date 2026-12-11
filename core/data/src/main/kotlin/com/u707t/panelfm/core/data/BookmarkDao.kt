package com.u707t.panelfm.core.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.u707t.panelfm.core.vfs.VfsUri

data class Bookmark(val id: Long, val connectionId: Long?, val uri: VfsUri, val name: String, val createdAt: Long)

class BookmarkDao(private val db: PanelDb) {

    /** 上一次「回收路径历史」的时间戳（0 = 本进程还没回收过 → 首次访问就兜一次）。 */
    @Volatile
    private var lastPruneAt = 0L

    fun all(): List<Bookmark> {
        val out = ArrayList<Bookmark>()
        db.readableDatabase.query("bookmark", null, null, null, null, null, "sort_order ASC, created_at DESC").use { c ->
            while (c.moveToNext()) out.add(c.toBookmark())
        }
        return out
    }

    fun add(bookmark: Bookmark): Long = db.writableDatabase.insert(
        "bookmark",
        null,
        ContentValues().apply {
            if (bookmark.connectionId != null) put("connection_id", bookmark.connectionId) else putNull("connection_id")
            put("uri", bookmark.uri.toString())
            put("name", bookmark.name)
            put("created_at", System.currentTimeMillis())
        },
    )

    /** @return 实际删除的行数（v2.7.6，审计 🟡11：调用方据此如实提示成功/失败）。 */
    fun delete(id: Long): Int =
        db.writableDatabase.delete("bookmark", "id = ?", arrayOf(id.toString()))

    /**
     * 长按后拖动排序（MT `0x7f110140`）：按给定 id 顺序写回 `sort_order`。
     * 未在列表中的书签保持原值（排在其后），避免误伤。
     */
    fun reorder(orderedIds: List<Long>) {
        val dbw = db.writableDatabase
        dbw.beginTransaction()
        try {
            orderedIds.forEachIndexed { index, id ->
                dbw.execSQL("UPDATE bookmark SET sort_order = ? WHERE id = ?", arrayOf<Any?>(index, id))
            }
            dbw.setTransactionSuccessful()
        } finally {
            dbw.endTransaction()
        }
    }

    /**
     * 清空全部书签（书签抽屉 ⋮ →「清空书签」；MT 的批量删除语义 `0x7f1105a8`）。
     *
     * 只删 `bookmark` 表，不动路径历史 —— 「最近」是另一份数据，清书签不该顺带清历史。
     *
     * @return 实际删除的行数（v2.7.6，审计 🟡11）
     */
    fun clear(): Int = db.writableDatabase.delete("bookmark", null, null)

    /**
     * 路径历史：记录访问过的目录（用于「最近使用」与书签建议）。
     *
     * 不用 UPSERT（`ON CONFLICT ... DO UPDATE` 需要 SQLite ≥ 3.24；API 26–29 的设备只有
     * 3.18–3.22，旧写法在这些设备上直接语法错误——调用方虽有 runCatching 兜底不崩，
     * 但「最近使用」会永远为空。第 10 批 🟡1：改为 update → 不存在才 insert。
     */
    fun recordVisit(uri: VfsUri, connectionId: Long?) {
        val uriStr = uri.toString()
        val now = System.currentTimeMillis()
        val dbw = db.writableDatabase
        val updated = dbw.update(
            "path_history",
            ContentValues().apply {
                put("visited_at", now)
                put("connection_id", connectionId)
            },
            "uri = ?", arrayOf(uriStr),
        )
        if (updated == 0) {
            dbw.insertWithOnConflict(
                "path_history", null,
                ContentValues().apply {
                    put("uri", uriStr)
                    put("connection_id", connectionId)
                    put("visited_at", now)
                    put("hits", 1)
                },
                SQLiteDatabase.CONFLICT_IGNORE,
            )
        } else {
            dbw.execSQL("UPDATE path_history SET hits = hits + 1 WHERE uri = ?", arrayOf<Any?>(uriStr))
        }
        // 回收（审计 🔵4 / P3）：这张表每次目录加载都写一行，旧实现只有手动「清空最近记录」
        // 一个出口，用久了只增不减。按**时间戳**节流（不是进程内计数：计数在频繁冷启动时
        // 不断归零，可能长时间不触发）；清理失败绝不影响「记录访问」本身。
        if (PathHistoryRetention.shouldPrune(now, lastPruneAt)) {
            lastPruneAt = now
            runCatching { pruneHistory(now) }
        }
    }

    /**
     * 回收路径历史：先丢过期行，再把行数压回 [PathHistoryRetention.MAX_ROWS] 条。
     *
     * @return 实际删除的行数（0 = 没什么可删）
     */
    fun pruneHistory(
        now: Long = System.currentTimeMillis(),
        maxRows: Int = PathHistoryRetention.MAX_ROWS,
    ): Int {
        val dbw = db.writableDatabase
        var removed = dbw.delete(
            "path_history",
            PathHistoryRetention.expiredWhere(),
            arrayOf(PathHistoryRetention.cutoffMillis(now).toString()),
        )
        removed += dbw.delete(
            "path_history",
            PathHistoryRetention.trimWhere(),
            arrayOf(maxRows.toString()),
        )
        return removed
    }

    fun recentPaths(limit: Int = 40): List<VfsUri> {
        val out = ArrayList<VfsUri>()
        db.readableDatabase.query(
            "path_history", arrayOf("uri"), null, null, null, null, "visited_at DESC", limit.toString(),
        ).use { c ->
            while (c.moveToNext()) {
                // 历史表可能残留旧版本 / 手改的非法 URI；一条坏数据不能让整个「最近使用」崩掉
                val raw = c.getString(0) ?: continue
                runCatching { VfsUri.parse(raw) }.getOrNull()?.let { out.add(it) }
            }
        }
        return out
    }

    /**
     * 从「最近」里移除一条（书签抽屉里长按行 →「从最近中移除」）。
     *
     * 按 uri 精确匹配：`recordVisit` 对同一路径是 update，不会留重复行。
     */
    fun forgetPath(uri: VfsUri): Int =
        db.writableDatabase.delete("path_history", "uri = ?", arrayOf(uri.toString()))

    /** 清空路径历史（书签抽屉「最近」页 ⋮ →「清空最近记录」，MT `0x7f110120`） */
    fun clearHistory(): Int = db.writableDatabase.delete("path_history", null, null)

    private fun Cursor.toBookmark(): Bookmark {
        val connIndex = getColumnIndexOrThrow("connection_id")
        return Bookmark(
            id = getLong(getColumnIndexOrThrow("id")),
            connectionId = if (isNull(connIndex)) null else getLong(connIndex),
            // 同上：非法 URI 退化为「根目录」而不是抛异常（书签列表必须能打开）
            uri = runCatching { VfsUri.parse(getString(getColumnIndexOrThrow("uri"))) }
                .getOrDefault(VfsUri.of("local", "emulated", "/")),
            name = getString(getColumnIndexOrThrow("name")),
            createdAt = getLong(getColumnIndexOrThrow("created_at")),
        )
    }
}
