package com.u707t.panelfm.ui.connections

import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.model.ConnectionType
import com.u707t.panelfm.core.vfs.webdav.DavConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第二轮审计（v2.10.0 之后）的连接页回归：每条都写成「回退旧实现必红」。
 *
 *  🟡1 主机指纹没有任何恢复路径 → [HostKeyTarget] / [forgetHostKeyLabel] / [staleHostKeyTarget]
 *  🟡2 全局「信任自签证书」对新建连接无效 → [ConnectionEditState] 的 `trustSelfSignedDefault`
 *  🟡3 删除连接失败无提示 → [deleteConnectionGuarded]
 *  🔵5 443 预填恒 `http://` → [secureForPort]（同时补状态行配色 [connStatusTone]）
 */
class ConnectionDefaultsAndCleanupTest {

    // ---------------------------------------------------------------- 🟡2 全局默认

    @Test
    fun `新建连接按全局信任自签开关取初值并落库`() {
        val state = ConnectionEditState(
            existing = null,
            rawSecret = null,
            prefillHost = "nas.lan",
            prefillPort = 5006,
            initialType = ConnectionType.WEBDAV,
            trustSelfSignedDefault = true,
        )
        // 旧实现：初值固定 `existing?.option(...) ?: false`，这两条都会红
        assertTrue("新建连接要继承全局开关", state.trustSelfSigned)
        assertEquals("true", state.buildConfig().option(ConnectionConfig.OPT_TRUST_SELF_SIGNED))
        // 关键：协议层 `option(...) ?: trustSelfSignedDefault` 的兜底永远轮不到键存在时，
        // 所以真正生效的口径是「库里写下的值」，这里断言它确实能让 DavConfig 打开信任
        val dav = DavConfig.from(state.buildConfig(), null, "u", trustSelfSignedDefault = false)
        assertTrue("全局开关必须真的生效，而不是只写在设置页里", dav.trustSelfSigned)
    }

    @Test
    fun `全局关闭时新建连接仍然不信任自签`() {
        val state = ConnectionEditState(null, null, "nas.lan", 5006, ConnectionType.WEBDAV, false)
        assertFalse(state.trustSelfSigned)
        assertEquals("false", state.buildConfig().option(ConnectionConfig.OPT_TRUST_SELF_SIGNED))
    }

    @Test
    fun `编辑既有连接按连接自己的值，不被全局默认覆盖`() {
        val existing = ConnectionConfig(
            id = 12,
            type = ConnectionType.WEBDAV,
            name = "nas",
            host = "nas.lan",
            port = 5006,
            options = mapOf(ConnectionConfig.OPT_TRUST_SELF_SIGNED to "false"),
        )
        val state = ConnectionEditState(existing, null, null, null, null, trustSelfSignedDefault = true)
        assertFalse("连接级 false 必须压过全局 true", state.trustSelfSigned)
        assertEquals("false", state.buildConfig().option(ConnectionConfig.OPT_TRUST_SELF_SIGNED))

        val trusted = existing.copy(options = mapOf(ConnectionConfig.OPT_TRUST_SELF_SIGNED to "true"))
        val on = ConnectionEditState(trusted, null, null, null, null, trustSelfSignedDefault = false)
        assertTrue("连接级 true 不因全局关闭而丢", on.trustSelfSigned)
    }

    // ---------------------------------------------------------------- 🔵5 端口 → TLS

    @Test
    fun `443 与 8443 默认走 TLS`() {
        assertTrue(secureForPort(443))
        assertTrue(secureForPort(8443))
        assertFalse(secureForPort(80))
        assertFalse(secureForPort(5244))
        assertFalse(secureForPort(8080))
    }

    @Test
    fun `扫描到 443 预填的 WebDAV URL 是 https`() {
        val state = ConnectionEditState(null, null, "192.168.1.9", 443, ConnectionType.WEBDAV)
        // 旧实现 `WebDavUrl.build(prefillHost, prefillPort ?: 80, false, "/")` 恒成 http
        assertEquals("https://192.168.1.9:443/", state.url)
        assertTrue("同一次预填里 secure 也必须一致", state.secure)
        assertEquals(443, state.port.toInt())

        val plain = ConnectionEditState(null, null, "192.168.1.9", 5244, ConnectionType.WEBDAV)
        assertEquals("http://192.168.1.9:5244/", plain.url)
        assertFalse(plain.secure)
    }

    // ---------------------------------------------------------------- 🟡1 主机指纹

    @Test
    fun `按钮文案写明要清的是哪一对 host port`() {
        assertEquals("忘记主机指纹（nas.lan:22）", forgetHostKeyLabel(HostKeyTarget("nas.lan", 22)))
        // 主机还没填时按钮置灰，但文案不能变成空字符串
        assertEquals("忘记主机指纹（host:port）", forgetHostKeyLabel(null))
        assertEquals(HostKeyTarget("nas.lan", 2222), hostKeyTarget(" nas.lan ", "2222"))
        assertNull(hostKeyTarget("   ", "22"))
        assertNull(hostKeyTarget("nas.lan", "0"))
        assertNull(hostKeyTarget("nas.lan", "70000"))
        assertNull(hostKeyTarget("nas.lan", "abc"))
    }

    @Test
    fun `主机或端口改动后提示旧指纹仍保留`() {
        val original = HostKeyTarget("nas.lan", 22)
        // 没改（大小写不算改：host 不区分大小写）
        assertNull(staleHostKeyTarget(original, HostKeyTarget("NAS.lan", 22)))
        // 改了主机 / 改了端口：都要提示，且提示的是**旧**那一对
        assertEquals(original, staleHostKeyTarget(original, HostKeyTarget("nas2.lan", 22)))
        assertEquals(original, staleHostKeyTarget(original, HostKeyTarget("nas.lan", 2222)))
        // 新建（没有 original）不提示；主机清空时也不提示（用户还没填完）
        assertNull(staleHostKeyTarget(null, HostKeyTarget("nas.lan", 22)))
        assertNull(staleHostKeyTarget(original, null))
    }

    @Test
    fun `旧指纹提示不能说成已清除`() {
        val hint = staleHostKeyHint(HostKeyTarget("nas.lan", 22))
        assertTrue(hint.contains("nas.lan:22"))
        assertFalse("不能静默清，也不能谎称已清", hint.contains("已清除"))
        assertTrue(hint.contains("仍保留"))
    }

    // ---------------------------------------------------------------- 🟡3 删除失败要说话

    @Test
    fun `删除失败给出配置仍在的提示`() {
        val config = ConnectionConfig(id = 5, type = ConnectionType.SFTP, name = "box", host = "box.lan")
        val failed = deleteConnectionGuarded(config) { throw IllegalStateException("database is locked") }
        assertFalse(failed.ok)
        assertEquals("删除失败：database is locked（配置仍在）", failed.message)

        val ok = deleteConnectionGuarded(config) { true }
        assertTrue(ok.ok)
        assertEquals("已删除「box」", ok.message)

        // 记录本就不存在：不算失败（列表刷新后一样消失）
        val gone = deleteConnectionGuarded(config) { false }
        assertTrue(gone.ok)
        assertTrue(gone.message.contains("已不存在"))
    }

    @Test
    fun `没有备注的连接用主机名做提示`() {
        val config = ConnectionConfig(id = 7, type = ConnectionType.FTP, name = "", host = "10.0.0.7")
        assertEquals("10.0.0.9", connectionLabel(config.copy(host = "10.0.0.9")))
        assertEquals("连接 #7", connectionLabel(config.copy(host = "")))
    }

    // ---------------------------------------------------------------- 状态行配色

    @Test
    fun `失败与中止文案一律按 error 上色`() {
        listOf(
            "连接失败：认证失败",
            "保存失败：配置或口令未写入，原配置与凭据保持不变。请稍后重试。",
            "创建失败：配置或口令未写入，数据库中未留下半成品。请稍后重试。",
            "保存已取消：无法确认原口令状态，原凭据保持不变。请先重试读取。",
            "私钥导入失败：无法读取私钥文件",
            "URL 格式不正确，示例：http://192.168.1.9:5244/dav",
            "未读取到默认网关（当前网络可能没有默认路由，如仅移动数据 / VPN）",
            "端口必须在 1–65535 之间（当前：99999）",
            "起始路径必须以 /public 开头（共享名），或留空表示共享根",
            "清除主机指纹失败：database is locked",
        ).forEach { text ->
            assertEquals("应为 error：$text", ConnStatusTone.ERROR, connStatusTone(text))
        }
    }

    @Test
    fun `成功与进行中文案按各自语气上色`() {
        listOf(
            "连接成功：根目录 12 项",
            "已清除主机指纹（nas.lan:22），下次连接将重新记录",
            "已导入私钥：id_ed25519",
            "公钥已复制到剪贴板",
            "已填入默认网关：192.168.1.1",
            "当前主机就是默认网关：192.168.1.1",
        ).forEach { text ->
            assertEquals("应为 success：$text", ConnStatusTone.SUCCESS, connStatusTone(text))
        }
        listOf(
            "正在测试读取文件列表…",
            "正在与服务器交互，请稍候…",
            "",
        ).forEach { text ->
            assertEquals("应为 neutral：$text", ConnStatusTone.NEUTRAL, connStatusTone(text))
        }
    }

    @Test
    fun `已取消不会被通用成功前缀染成成功色`() {
        // 判定顺序有意义：ERROR 分支必须先看「已取消」，否则会落到 startsWith("已")
        assertEquals(ConnStatusTone.ERROR, connStatusTone("已取消"))
    }
}
