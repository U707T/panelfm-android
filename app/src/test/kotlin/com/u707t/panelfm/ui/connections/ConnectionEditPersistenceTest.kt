package com.u707t.panelfm.ui.connections

import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.model.ConnectionType
import com.u707t.panelfm.core.vfs.sftp.SftpAuth
import com.u707t.panelfm.core.vfs.sftp.SftpConfig
import com.u707t.panelfm.core.vfs.sftp.SftpSecrets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 编辑连接保存路径的两条持久化缺陷（审计 🔵7 / 🔵8）：
 *
 *  7. `buildConfig()` 只带 `id`，`ConnectionDao.toValues` 又无条件写 `sort_order` /
 *     `last_used_at` —— 编辑保存一次就把拖拽排序与 `touch()` 记下的最近使用时间清零；
 *  8. SFTP 私钥模式下密码框「显示为空且 disabled」，但 `state.password` 保留着回填的旧口令，
 *     `buildSecret()` 仍把它写回 KeyStore 里的密文，用户没有任何途径清除。
 */
class ConnectionEditPersistenceTest {

    // ---------------------------------------------------------------- 🔵7

    @Test
    fun `编辑保存保留 sortOrder 与 lastUsedAt`() {
        val existing = ConnectionConfig(
            id = 7,
            type = ConnectionType.WEBDAV,
            name = "nas",
            host = "nas.lan",
            sortOrder = 3,
            lastUsedAt = 1_700_000_000_000L,
        )
        val state = ConnectionEditState(existing, "pw", null, null, null)
        state.name = "nas-renamed"
        val saved = state.buildConfig()
        assertEquals("拖拽排序不能因为保存一次就归零", 3, saved.sortOrder)
        assertEquals("最近使用时间不能因为保存一次就归零", 1_700_000_000_000L, saved.lastUsedAt)
        assertEquals("nas-renamed", saved.name)
        assertEquals(7L, saved.id)
    }

    @Test
    fun `新建连接的两列取默认值`() {
        val state = ConnectionEditState(null, null, "box.lan", 22, ConnectionType.SFTP)
        val saved = state.buildConfig()
        assertEquals(0, saved.sortOrder)
        assertEquals(0L, saved.lastUsedAt)
    }

    // ---------------------------------------------------------------- 🔵8

    @Test
    fun `SFTP 私钥模式保存时丢弃旧登录口令，私钥口令照旧保留`() {
        val existing = ConnectionConfig(
            id = 3,
            type = ConnectionType.SFTP,
            name = "box",
            host = "box.lan",
            options = mapOf(
                SftpConfig.OPT_AUTH to SftpAuth.KEY.name,
                SftpConfig.OPT_KEY_PATH to "/data/keys/id_ed25519",
            ),
        )
        val state = ConnectionEditState(existing, "old-password", null, null, null)
        // 回填仍在（表单值不变，只是界面上被隐藏 + disabled）
        assertEquals("old-password", state.password)
        state.keyPassphrase = "pp"
        val secret = state.buildSecret()
        assertNotNull(secret)
        val parsed = SftpSecrets.parse(secret)
        assertNull("私钥模式不能再把旧口令写回密文", parsed.password)
        assertEquals("pp", parsed.keyPassphrase)
    }

    @Test
    fun `SFTP 密码模式仍然原样写回密码`() {
        val existing = ConnectionConfig(id = 4, type = ConnectionType.SFTP, name = "box", host = "box.lan")
        val state = ConnectionEditState(existing, "pw", null, null, null)
        assertEquals("pw", SftpSecrets.parse(state.buildSecret()).password)
    }
}
