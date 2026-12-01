package com.u707t.panelfm.core.data

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `PanelDb.onCreate` 的语句顺序守卫（v2.7.1）。
 *
 * ## 为什么需要这条测试
 *
 * v2.7.0 把 `CREATE UNIQUE INDEX ... ON task_record(task_id)` 放到了
 * `CREATE TABLE task_record` **之前**。后果不是「索引没建成」而是：
 * `SQLiteOpenHelper.onCreate` 抛 `no such table: main.task_record` → 事务回滚 →
 * 库版本停在 0 → **之后每次打开都重跑 onCreate 再失败** →
 * 全新安装的用户整个持久化层报废（连接 / 书签 / 历史 / 断点 / 标签页 / 任务全不可用）。
 *
 * 老库升级走 `onUpgrade`（那时建表早已完成），所以**只有新装路径中招** ——
 * 恰恰是最容易被自测漏掉的路径，而 CI 的单元测试也不覆盖 SQLiteOpenHelper。
 *
 * ## 这条测试怎么守住它
 *
 * 不依赖 Android 的 SQLite：直接把 `PanelDb.kt` 的**源码文本**读进来，
 * 按出现顺序检查「每一条 `CREATE INDEX ... ON <表>` 都在 `CREATE TABLE <表>` 之后」。
 * 粗糙但有效 —— 它拦的正是这类「语句顺序写错」的错误。
 *
 * 纯文本分析，可以在隔离 JVM 里跑（不需要 Android SDK）。
 */
class PanelDbStatementOrderTest {

    /**
     * 从 `PanelDb.kt` 里抽出 `onCreate` 的方法体。
     *
     * 只看 onCreate：`onUpgrade` 里的顺序是另一套约束（那里表已存在），
     * 混在一起检查会误报。
     */
    private fun onCreateBody(): String {
        val source = locatePanelDbSource()
        val text = source.readText()
        val start = text.indexOf("override fun onCreate(")
        require(start >= 0) { "找不到 onCreate" }
        // onCreate 体结束于 onUpgrade 之前
        val end = text.indexOf("override fun onUpgrade(", start)
        require(end > start) { "找不到 onUpgrade（无法界定 onCreate 范围）" }
        return text.substring(start, end)
    }

    /**
     * 从测试运行目录向上找 `PanelDb.kt`。
     *
     * 兼容两种工作目录：
     *  - Gradle：模块目录（`core/data`）或其上级；
     *  - 隔离 JVM 脚本：**工作区根**（`panelfm-fix` 的上一级），此时要多走一层。
     */
    private fun locatePanelDbSource(): java.io.File {
        val relative = "core/data/src/main/kotlin/com/u707t/panelfm/core/data/PanelDb.kt"
        var dir: java.io.File? = java.io.File(".").absoluteFile
        repeat(10) {
            val base = dir ?: return@repeat
            // ① 当前目录本身就是 panelfm-fix
            java.io.File(base, relative).takeIf { it.isFile }?.let { return it }
            // ② 当前目录下有 panelfm-fix 子目录（隔离脚本从工作区根运行）
            java.io.File(base, "panelfm-fix/$relative").takeIf { it.isFile }?.let { return it }
            dir = base.parentFile
        }
        error("找不到 PanelDb.kt（工作目录：${java.io.File(".").absolutePath}）")
    }

    @Test
    fun `每一条 CREATE INDEX 都排在其目标表的 CREATE TABLE 之后`() {
        val body = onCreateBody()
        // 抽出所有建表语句：CREATE TABLE <name>
        val tables = Regex("""CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)""", RegexOption.IGNORE_CASE)
            .findAll(body)
            .associate { it.groupValues[1].lowercase() to it.range.first }
        assertTrue("onCreate 里应当有建表语句", tables.isNotEmpty())

        // 抽出所有建索引语句：CREATE [UNIQUE] INDEX ... ON <table>(...)
        val indexes = Regex(
            """CREATE\s+(?:UNIQUE\s+)?INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)\s+ON\s+(\w+)""",
            RegexOption.IGNORE_CASE,
        ).findAll(body).toList()

        for (idx in indexes) {
            val indexName = idx.groupValues[1]
            val table = idx.groupValues[2].lowercase()
            val tablePos = tables[table]
                ?: error("索引 $indexName 指向的表 $table 在 onCreate 里没有 CREATE TABLE")
            assertTrue(
                "索引 $indexName 建在表 $table 之前（位置 ${idx.range.first} < ${tablePos}）—— " +
                    "SQLite 会抛 no such table，新装用户首启即废库",
                idx.range.first > tablePos,
            )
        }
    }

    @Test
    fun `task_id 上有唯一索引`() {
        val body = onCreateBody()
        // 原子 upsert（insertWithOnConflict CONFLICT_REPLACE）依赖这条唯一索引，
        // 没有它「同一任务只有一行」就没有数据库级保证。
        assertTrue(
            "task_record(task_id) 应有 UNIQUE 索引（TaskRecordDao.insert 的 upsert 依赖它）",
            Regex(
                """CREATE\s+UNIQUE\s+INDEX[^;]*ON\s+task_record\s*\(\s*task_id""",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(body),
        )
    }
}
