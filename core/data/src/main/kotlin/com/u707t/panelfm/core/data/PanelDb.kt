package com.u707t.panelfm.core.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 轻量持久化：直接用 SQLiteOpenHelper（不引入 Room / 注解处理器），
 * 表结构按策划文档 §11 设计，后续要换 Room 只需替换 DAO 实现。
 */
class PanelDb(context: Context) : SQLiteOpenHelper(context, "panel.db", null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE connection(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              type TEXT NOT NULL,
              name TEXT NOT NULL,
              host TEXT NOT NULL DEFAULT '',
              port INTEGER NOT NULL DEFAULT 0,
              user TEXT NOT NULL DEFAULT '',
              secret_ref TEXT,
              base_path TEXT NOT NULL DEFAULT '/',
              group_name TEXT NOT NULL DEFAULT '',
              options_json TEXT NOT NULL DEFAULT '{}',
              sort_order INTEGER NOT NULL DEFAULT 0,
              last_used_at INTEGER NOT NULL DEFAULT 0,
              created_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE secret(
              ref TEXT PRIMARY KEY,
              cipher TEXT NOT NULL,
              iv TEXT NOT NULL,
              updated_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE bookmark(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              connection_id INTEGER,
              uri TEXT NOT NULL,
              name TEXT NOT NULL,
              created_at INTEGER NOT NULL DEFAULT 0,
              sort_order INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE path_history(
              uri TEXT PRIMARY KEY,
              connection_id INTEGER,
              visited_at INTEGER NOT NULL DEFAULT 0,
              hits INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE resume_entry(
              task_id TEXT NOT NULL,
              item_index INTEGER NOT NULL,
              source TEXT NOT NULL,
              dest TEXT NOT NULL,
              temp_uri TEXT,
              offset_done INTEGER NOT NULL DEFAULT 0,
              total_size INTEGER NOT NULL DEFAULT -1,
              validator TEXT,
              updated_at INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY(task_id, item_index)
            )
            """.trimIndent()
        )
        // 断点续传按 (source, dest) 路径查找（ResumeDao.findFor）——没有索引时每次全表扫描。
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_resume_source_dest ON resume_entry(source, dest)"
        )
        db.execSQL(
            """
            CREATE TABLE task_record(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              task_id TEXT NOT NULL DEFAULT '',
              op TEXT NOT NULL,
              title TEXT NOT NULL,
              status TEXT NOT NULL,
              bytes INTEGER NOT NULL DEFAULT 0,
              file_count INTEGER NOT NULL DEFAULT 0,
              started_at INTEGER NOT NULL DEFAULT 0,
              ended_at INTEGER NOT NULL DEFAULT 0,
              error TEXT,
              sources TEXT NOT NULL DEFAULT '',
              dest_dir TEXT NOT NULL DEFAULT '',
              verify TEXT NOT NULL DEFAULT 'NONE',
              conflict TEXT NOT NULL DEFAULT 'ASK',
              ok_count INTEGER NOT NULL DEFAULT 0,
              skipped_count INTEGER NOT NULL DEFAULT 0,
              failed_count INTEGER NOT NULL DEFAULT 0,
              verified_count INTEGER NOT NULL DEFAULT 0,
              failed_verify INTEGER NOT NULL DEFAULT 0,
              destinations TEXT NOT NULL DEFAULT '{}'
            )
            """.trimIndent()
        )
        // 任务记录按 task_id 查找 / 更新（v2.7.0）：每次状态推进都 UPDATE ... WHERE task_id = ?，
        // 没有索引就是全表扫描。UNIQUE 同时把「同一任务只有一行」变成数据库级约束。
        //
        // ⚠️ 必须建在 CREATE TABLE task_record **之后**。曾把它放在建表之前，
        // 新装用户首启时 onCreate 抛 `no such table: main.task_record` →
        // 事务回滚、库版本停在 0 → 之后每次打开都重跑 onCreate 再失败，
        // 整个持久化层（连接 / 书签 / 历史 / 断点 / 标签页 / 任务）全部不可用。
        // 老库升级走 onUpgrade（建表早已完成）所以只有「新装」会中招 —— 最容易被自测漏掉的路径。
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_task_record_task_id ON task_record(task_id)"
        )
        db.execSQL(CREATE_TAB_SESSION)
        db.execSQL(
            """
            CREATE TABLE known_host(
              host TEXT NOT NULL,
              port INTEGER NOT NULL,
              kind TEXT NOT NULL DEFAULT 'ssh',
              key_type TEXT NOT NULL DEFAULT '',
              fingerprint_sha256 TEXT NOT NULL,
              added_at INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY(host, port)
            )
            """.trimIndent()
        )
        db.execSQL(CREATE_PREVIEW_PREF)
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 所有迁移都是加法式（v5/v6 只是增加带 DEFAULT 的列），旧版本可以安全忽略新增列。
        // SQLiteOpenHelper 默认 onDowngrade 会直接 throw；用户用商店旧 APK 覆盖安装后，
        // 首次进入双列页 reloadConnections() 就会异常并闪退。保留 v5 数据不做破坏性回滚。
        android.util.Log.w(
            "PanelDb",
            "保留较新 schema=$oldVersion 给旧代码 version=$newVersion 使用；新增列均有 DEFAULT",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 加法式迁移：只补新表/新列，不动用户数据
        if (oldVersion < 3) {
            // 书签「长按后拖动排序」（MT 0x7f110140）：新增排序列，老数据按创建时间序（默认 0）
            runCatching { db.execSQL("ALTER TABLE bookmark ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0") }
        }
        if (oldVersion < 2) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS known_host(
                  host TEXT NOT NULL,
                  port INTEGER NOT NULL,
                  kind TEXT NOT NULL DEFAULT 'ssh',
                  key_type TEXT NOT NULL DEFAULT '',
                  fingerprint_sha256 TEXT NOT NULL,
                  added_at INTEGER NOT NULL DEFAULT 0,
                  PRIMARY KEY(host, port)
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 4) {
            // 断点续传查询按 (source, dest) 走索引（第 4 批审计 🔵4）：大目录批量复制的逐文件
            // 查找不再全表扫描。IF NOT EXISTS：v3 老库升级与 v4 新装库都安全（迁移幂等）。
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_resume_source_dest ON resume_entry(source, dest)"
            )
        }
        if (oldVersion < 5) {
            // 任务持久化（v2.7.0）：task_record 在 v1 就建好了表，但**全仓零引用** ——
            // 列只有 op/title/status/bytes/file_count，不足以重建一个可续跑的任务
            // （缺 sources / destDir / 校验 / 冲突策略 / 各项计数）。
            // 这里按「加法式迁移」补列：老行保留，新列取默认值，`task_id` 为空的老行
            // 在 TaskRecordDao.all() 里会被跳过（它们不是任何一次真实入队留下的）。
            listOf(
                "task_id TEXT NOT NULL DEFAULT ''",
                "sources TEXT NOT NULL DEFAULT ''",
                "dest_dir TEXT NOT NULL DEFAULT ''",
                "verify TEXT NOT NULL DEFAULT 'NONE'",
                "conflict TEXT NOT NULL DEFAULT 'ASK'",
                "ok_count INTEGER NOT NULL DEFAULT 0",
                "skipped_count INTEGER NOT NULL DEFAULT 0",
                "failed_count INTEGER NOT NULL DEFAULT 0",
            ).forEach { column ->
                // ALTER TABLE 不支持 IF NOT EXISTS；重复列（半途升级）用 runCatching 吞掉。
                runCatching { db.execSQL("ALTER TABLE task_record ADD COLUMN $column") }
            }
            // ⚠️ UNIQUE 索引建在**补列之后**：老库升级时 task_id 全是 ''（重复），
            // 直接建 UNIQUE 会失败。先把空 task_id 的老行清掉（它们本来就没有归属），再建索引。
            runCatching { db.execSQL("DELETE FROM task_record WHERE task_id = ''") }
            runCatching {
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_task_record_task_id ON task_record(task_id)")
            }
        }
        if (oldVersion < 6) {
            // v2.8.0（Wave B · A1）：任务记录补「校验实际结果」两列。
            // 加法式迁移：老行取 0 = 未记录（UI 按「未校验」显示，不冒充 0 失败）。
            listOf(
                "verified_count INTEGER NOT NULL DEFAULT 0",
                "failed_verify INTEGER NOT NULL DEFAULT 0",
            ).forEach { column ->
                runCatching { db.execSQL("ALTER TABLE task_record ADD COLUMN $column") }
            }
        }
        if (oldVersion < 7) {
            // 保留失败项重试的实际目标；旧任务默认空映射，不改变已有目标目录。
            val present = db.rawQuery("PRAGMA table_info(task_record)", null).use { cursor ->
                var found = false
                while (cursor.moveToNext()) if (cursor.getString(1) == "destinations") found = true
                found
            }
            if (!present) db.execSQL("ALTER TABLE task_record ADD COLUMN destinations TEXT NOT NULL DEFAULT '{}'")
        }
        if (oldVersion < 8) {
            // 标签页活动下标（审计 🔵6）：`tab_session` 补 is_active。
            //
            // v2.9.1（审计 16-🟡3）：写侧 `TabSessionDao.savePane` 过去无条件写这一列，而迁移用
            // `runCatching` 吞掉 ALTER 失败并照进版本号 —— 列没加上就再没有重试机会，此后每次保存
            // 都在事务内抛 SQLiteException，`endTransaction()` 回滚掉「先删后插」的第一步：
            // 该窗格原有标签组被删掉、新的没写进库（重启后标签全丢）。读侧一直有容错，写侧没有。
            //
            // 现在的口径：
            //  ① 先自愈建表（`IF NOT EXISTS`）：`onUpgrade` 过去从不建 `tab_session` / `preview_pref`，
            //     历史缺表的库走到 ALTER 必然失败；
            //  ② 与 v7 同口径用 `PRAGMA table_info` 探测列，只在缺列时 ALTER（不会重复加列）；
            //  ③ 失败**不向上抛**：`onUpgrade` 在 SQLiteOpenHelper 的事务里，抛出去会让本次
            //     `getWritableDatabase` 失败 —— 连接 / 口令 / 任务记录 / 断点全部不可用，
            //     代价远大于「缺 is_active 一列」。改为记日志 + 降级：降级状态由 schema 自身表达
            //     （缺列即降级），读侧 `runCatching` 与写侧 `TabSessionDao.hasIsActiveColumn`
            //     都按「无该列」回落，标签本身照常持久化。
            try {
                db.execSQL(CREATE_TAB_SESSION)
                db.execSQL(CREATE_PREVIEW_PREF)
                val present = db.rawQuery("PRAGMA table_info(tab_session)", null).use { cursor ->
                    var found = false
                    while (cursor.moveToNext()) if (cursor.getString(1) == "is_active") found = true
                    found
                }
                if (!present) {
                    db.execSQL("ALTER TABLE tab_session ADD COLUMN is_active INTEGER NOT NULL DEFAULT 0")
                }
            } catch (e: Exception) {
                // 降级：库照常可用，缺列 / 缺表由 DAO 侧按「未记录」处理（不谎报迁移成功）
                android.util.Log.w(
                    "PanelDb",
                    "v8 迁移降级（tab_session.is_active 未加上）: ${e.message}",
                )
            }
        }
    }

    companion object {
        /**
         * v8（v2.9.0 修复批）：`tab_session` 补 `is_active` —— 冷启动要停在哪个标签
         * 与标签组同事务落库（审计 🔵6，过去只写 DataStore，onStop 同步路径漏写）。
         * v7（v2.8.6）：`task_record` 补 `destinations`，重跑保留子目录与冲突改名。
         * v6（v2.8.0）：`task_record` 再补 `verified_count` / `failed_verify`（Wave B · A1）。
         * v5（v2.7.0）：`task_record` 补列 —— 任务持久化 + 冷启动恢复。
         * 老库走 [onUpgrade] 的加法式迁移，新装库直接建全量列。
         *
         * ⚠️ 迁移语句（写进升级说明/审计报告时要一致）：
         * `ALTER TABLE tab_session ADD COLUMN is_active INTEGER NOT NULL DEFAULT 0`
         */
        const val DB_VERSION = 8

        /**
         * `tab_session` 建表语句：`onCreate`（新装库）与 v8 迁移的自愈（历史缺表）共用同一份，
         * 避免两处 schema 漂移。带 `IF NOT EXISTS`：自愈时表已存在就是空操作。
         */
        val CREATE_TAB_SESSION: String = """
            CREATE TABLE IF NOT EXISTS tab_session(
              pane TEXT NOT NULL,
              tab_index INTEGER NOT NULL,
              uri TEXT NOT NULL,
              connection_id INTEGER,
              scroll_index INTEGER NOT NULL DEFAULT 0,
              is_active INTEGER NOT NULL DEFAULT 0,
              updated_at INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY(pane, tab_index)
            )
        """.trimIndent()

        /** `preview_pref` 建表语句（同一份用于 `onCreate` 与自愈；过去 `onUpgrade` 从不建它）。 */
        val CREATE_PREVIEW_PREF: String = """
            CREATE TABLE IF NOT EXISTS preview_pref(
              ext TEXT PRIMARY KEY,
              handler_id TEXT NOT NULL,
              chosen_at INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent()
    }
}
