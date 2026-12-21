package com.u707t.panelfm.core.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.model.ConnectionType
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** 连接配置读写（口令走 [SecretStore]，这里有且只有 secretRef）。 */
class ConnectionDao(private val db: PanelDb) {

    private val json = Json { ignoreUnknownKeys = true }
    private val mapSer = MapSerializer(String.serializer(), String.serializer())

    fun all(): List<ConnectionConfig> = db.readableDatabase.query(
        "connection", null, null, null, null, null, "sort_order ASC, id ASC"
    ).use { c ->
        val out = ArrayList<ConnectionConfig>()
        while (c.moveToNext()) out.add(c.toConfig())
        out
    }

    fun insert(config: ConnectionConfig): Long {
        val values = config.toValues(includeCreatedAt = true)
        values.remove("id")
        val id = db.writableDatabase.insert("connection", null, values)
        if (id > 0) {
            // 建行时还没有 id（toValues 只能写占位 "conn-0"）；回填规范 ref，与 SecretStore / delete 的
            // 计算口径 "conn-<id>" 保持一致 —— 避免列里长期躺着永不正确的值（第 10 批 🔵2）。
            db.writableDatabase.update(
                "connection",
                ContentValues().apply { put("secret_ref", secretRef(id)) },
                "id = ?", arrayOf(id.toString()),
            )
        }
        return id
    }

    /** 配置与凭据同事务写入；任一步骤失败都会回滚，false 表示记录缺失或凭据写失败。 */
    fun updateWithSecret(config: ConnectionConfig, secretStore: SecretStore, secret: String?): Boolean {
        val database = db.writableDatabase
        database.beginTransaction()
        try {
            if (database.update(
                    "connection",
                    config.toValues(includeCreatedAt = false),
                    "id = ?",
                    arrayOf(config.id.toString()),
                ) <= 0
            ) return false
            if (!secretStore.put(secretRef(config.id), secret)) return false
            database.setTransactionSuccessful()
            return true
        } finally {
            database.endTransaction()
        }
    }

    /** 新连接与凭据同事务插入；失败时不留下孤儿配置或密文。 */
    fun insertWithSecret(config: ConnectionConfig, secretStore: SecretStore, secret: String?): Long {
        val database = db.writableDatabase
        database.beginTransaction()
        try {
            val id = insert(config)
            if (id <= 0) return -1L
            if (!secretStore.put(secretRef(id), secret)) return -1L
            database.setTransactionSuccessful()
            return id
        } finally {
            database.endTransaction()
        }
    }

    /** 返回受影响行数；0 = 记录已不存在（调用方必须提示，不能当作保存成功）。 */
    fun update(config: ConnectionConfig): Int {
        // 注意：update 不能带上 created_at —— 否则每次编辑连接都会把「创建时间」改成当前时间，
        // 侧边栏按创建时间排序 / 展示会随之漂移（旧实现 toValues() 里无条件写 created_at）。
        return db.writableDatabase.update("connection", config.toValues(includeCreatedAt = false), "id = ?", arrayOf(config.id.toString()))
    }

    /**
     * 删除连接及其关联数据：配置、口令、书签、路径历史、标签页引用，**同一事务**。
     *
     * 为什么不能再只删两张表（审计 🟡3）：
     *  - `bookmark.connection_id` / `path_history.connection_id` 留着指向一个不存在的连接：
     *    书签点开必然失败，路径历史每次进入浏览器都会参与补全；删了重建还会被旧行“认领”。
     *  - `tab_session.connection_id` 同理：冷启动恢复出来的标签页指向已删连接。
     *  - 中途失败（磁盘满 / 库损坏）会留下「配置没了、口令还在」或反之的半态，因此收进事务。
     *
     * `known_host` **故意不级联**：主机指纹属于主机（host, port），不属于某一条连接；
     * 两条连接指向同一台 NAS 时删掉一条就把指纹清掉，等于静默降级成重新 TOFU。
     * 需要清除时由编辑页的「忘记主机指纹」显式执行（`HostKeyDao.forget`）。
     *
     * @return true = `connection` 行确实被删掉；false = 记录本就不存在（调用方按「已删除」处理即可）。
     */
    fun delete(id: Long): Boolean {
        val database = db.writableDatabase
        database.beginTransaction()
        try {
            val removed = database.delete("connection", "id = ?", arrayOf(id.toString()))
            database.delete("secret", "ref = ?", arrayOf(secretRef(id)))
            database.delete("bookmark", "connection_id = ?", arrayOf(id.toString()))
            database.delete("path_history", "connection_id = ?", arrayOf(id.toString()))
            // tab_session 在历史库里可能缺表（v8 迁移自愈失败会降级），缺表不该挡住删除：
            // 主键是 (pane, tab_index)，与连接只是弱引用。
            runCatching { database.delete("tab_session", "connection_id = ?", arrayOf(id.toString())) }
            database.setTransactionSuccessful()
            return removed > 0
        } finally {
            database.endTransaction()
        }
    }

    fun touch(id: Long) {
        val values = ContentValues().apply { put("last_used_at", System.currentTimeMillis()) }
        db.writableDatabase.update("connection", values, "id = ?", arrayOf(id.toString()))
    }

    fun secretRef(id: Long) = "conn-$id"

    private fun ConnectionConfig.toValues(includeCreatedAt: Boolean) = ContentValues().apply {
        put("id", id)
        put("type", type.name)
        put("name", name)
        put("host", host)
        put("port", port)
        put("user", user)
        put("secret_ref", secretRef ?: secretRef(id))
        put("base_path", basePath)
        put("group_name", group)
        put("options_json", json.encodeToString(mapSer, options))
        put("sort_order", sortOrder)
        put("last_used_at", lastUsedAt)
        // created_at 只在 insert 时写；update 保留库里原值（见 update() 注释）
        if (includeCreatedAt) put("created_at", System.currentTimeMillis())
    }

    private fun Cursor.toConfig(): ConnectionConfig {
        val id = getLong(getColumnIndexOrThrow("id"))
        val typeName = getString(getColumnIndexOrThrow("type"))
        val optionsJson = getString(getColumnIndexOrThrow("options_json")) ?: "{}"
        val options: Map<String, String> = runCatching {
            json.decodeFromString(mapSer, optionsJson)
        }.getOrDefault(emptyMap())
        return ConnectionConfig(
            id = id,
            type = runCatching { ConnectionType.valueOf(typeName) }.getOrDefault(ConnectionType.WEBDAV),
            name = getString(getColumnIndexOrThrow("name")) ?: "",
            host = getString(getColumnIndexOrThrow("host")) ?: "",
            port = getInt(getColumnIndexOrThrow("port")),
            user = getString(getColumnIndexOrThrow("user")) ?: "",
            secretRef = getString(getColumnIndexOrThrow("secret_ref")),
            basePath = getString(getColumnIndexOrThrow("base_path")) ?: "/",
            group = getString(getColumnIndexOrThrow("group_name")) ?: "",
            options = options,
            sortOrder = getInt(getColumnIndexOrThrow("sort_order")),
            lastUsedAt = getLong(getColumnIndexOrThrow("last_used_at")),
        )
    }

}
