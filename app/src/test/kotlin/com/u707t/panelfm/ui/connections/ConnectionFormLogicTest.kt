package com.u707t.panelfm.ui.connections

import com.u707t.panelfm.core.model.ConnectionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 协议切换 / 根路径 / SMB 共享名的一致性的回归锁（v2.0.24）。 */
class ConnectionFormLogicTest {

    @Test
    fun `切到 S3 强制清空根路径`() {
        assertEquals("/", basePathOnTypeChange(ConnectionType.WEBDAV, ConnectionType.S3, "/dav", "/dav"))
        assertEquals("/", basePathOnTypeChange(ConnectionType.FTP, ConnectionType.S3, "/home/user", null))
        // 落库同样强制 "/"：S3 的 basePath 是对象前缀，不能带隐藏值
        assertEquals("/", configBasePath(ConnectionType.S3, "/dav"))
        assertEquals("/", configBasePath(ConnectionType.S3, ""))
    }

    @Test
    fun `WebDAV 自动带出的根路径在切走后重置`() {
        assertEquals(
            "/",
            basePathOnTypeChange(ConnectionType.WEBDAV, ConnectionType.FTP, "/dav", "/dav"),
        )
    }

    @Test
    fun `用户手改过的根路径不跟着协议切换重置`() {
        assertEquals(
            "/home/data",
            basePathOnTypeChange(ConnectionType.WEBDAV, ConnectionType.FTP, "/home/data", "/dav"),
        )
        assertEquals(
            "/media",
            basePathOnTypeChange(ConnectionType.FTP, ConnectionType.SMB, "/media", null),
        )
    }

    @Test
    fun `非 S3 的空根路径收敛为斜杠`() {
        assertEquals("/", configBasePath(ConnectionType.FTP, "  "))
        assertEquals("/home", configBasePath(ConnectionType.FTP, " /home "))
    }

    @Test
    fun `SMB 起始路径可以是共享根或共享名下的子目录`() {
        assertNull(smbPathProblem("/", "public"))
        assertNull(smbPathProblem("/public", "public"))
        assertNull(smbPathProblem("/public/docs", "public"))
        // 大小写不敏感（SMB 共享名本身不区分大小写）
        assertNull(smbPathProblem("/Public/Docs", "public"))
        // 共享名为空时不校验：起始路径自己表达
        assertNull(smbPathProblem("/anything", ""))
    }

    @Test
    fun `SMB 起始路径与共享名冲突时给出可执行文案`() {
        val problem = smbPathProblem("/media/docs", "public")
        assertEquals("起始路径必须以 /public 开头（共享名），或留空表示共享根", problem)
        // 只是前缀相同但不在同一段（/public2 不是 /public 的子目录）
        assertEquals(true, smbPathProblem("/public2", "public") != null)
    }

    // ---------------------------------------------------------------- 管理共享写入开关（v3.0.0）

    @Test
    fun `管理共享开关的读口径与 core 的 optionFlag 一致`() {
        // 直接委托 core 的 SmbConfig.optionFlag；这条把 token 表锁在 app 侧入口上，
        // 防止有人把委托改回 `== "true"`（那会让库里手填的 "1" 显示成关闭并在保存时丢键）。
        listOf("1", "true", "TRUE", " yes ", "on", "On").forEach {
            assertTrue("「$it」应视为打开", smbAdminWriteEnabled(it))
        }
        listOf(null, "", "  ", "0", "false", "FALSE", "off", "no", "enabled", "yes2").forEach {
            assertFalse("「$it」不应视为打开", smbAdminWriteEnabled(it))
        }
    }

    @Test
    fun `管理共享开关只在打开时写 true`() {
        assertEquals("true", smbAdminWriteOptionValue(true))
        // 关闭写 null = 不落键（缺省即 false，避免 options_json 里堆无意义的 "false"）
        assertNull(smbAdminWriteOptionValue(false))
    }
}
