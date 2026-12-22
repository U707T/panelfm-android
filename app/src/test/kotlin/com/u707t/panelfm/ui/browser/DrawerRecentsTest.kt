package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsUris
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「后台」= 网络挂载（MT 语义）：
 *  - 只收网络协议路径：本地 / 压缩包不出现；
 *  - 每个**挂载**一行（取最近访问的那条）：有连接号按连接合并，没有连接号的旧记录按挂载点合并；
 *  - 连接已删除的记录**保留并标注**（旧实现是 `exists` 硬过滤 → 整行静默消失）；
 *  - 排除当前窗格路径；limit 生效。
 */
class DrawerRecentsTest {

    /** 一条最近记录：`conn == null` = 老版本写入、没有 `?c=` 的行 */
    private fun rec(host: String, path: String, conn: Long? = null): VfsUri {
        val base = VfsUri("dav", host, path)
        return if (conn == null) base else VfsUris.withConnection(base, conn)
    }

    private fun conn(id: Long, host: String = "nas") = DrawerConnectionRef(id, "dav", host)

    private val local = VfsUri("local", "emulated", "/Download")
    private val archive = VfsUri("archive", "zip", "/local%3A%2F%2Femulated!//a.zip!/x")

    @Test
    fun `本地与压缩包路径不出现`() {
        val out = drawerMountRows(
            uris = listOf(local, archive, rec("nas", "/Movies", 1)),
            connections = listOf(conn(1)),
            exclude = emptySet(),
        )
        assertEquals(listOf(rec("nas", "/Movies", 1)), out.map { it.uri })
    }

    @Test
    fun `每个挂载只留最近访问的一行`() {
        val newest = rec("nas", "/Movies", 7)
        val older = rec("nas", "/", 7)
        val out = drawerMountRows(
            uris = listOf(newest, older),
            connections = listOf(conn(7)),
            exclude = emptySet(),
        )
        assertEquals(1, out.size)
        assertEquals("保留最近访问的那条", newest, out.single().uri)
        assertEquals(7L, out.single().connectionId)
        assertFalse(out.single().connectionMissing)
    }

    /** 审计 🔵 的核心回归：没有 `?c=` 的旧记录不能按完整 URI 各占一行。 */
    @Test
    fun `无连接号的两条同挂载合并成一行`() {
        val newest = rec("nas", "/Movies")
        val older = rec("nas", "/Music")
        val out = drawerMountRows(
            uris = listOf(newest, older),
            // 连接还在：挂载点唯一 → 归属到它，于是旧记录与「有连接号」的记录也能合并
            connections = listOf(conn(3, "nas")),
            exclude = emptySet(),
        )
        assertEquals("同一挂载只能一行", 1, out.size)
        assertEquals(newest, out.single().uri)
        assertEquals("挂载点唯一时可以补出归属连接", 3L, out.single().connectionId)
        assertFalse("没有连接号 ≠ 连接已删除", out.single().connectionMissing)
    }

    @Test
    fun `连接已删除的行保留且标记`() {
        val live = rec("nas", "/Movies", 1)
        val gone = rec("old-box", "/Backup", 99)   // 99 号连接已不存在
        val out = drawerMountRows(
            uris = listOf(live, gone),
            connections = listOf(conn(1)),
            exclude = emptySet(),
        )
        assertEquals("不能静默删掉这一行", 2, out.size)
        val missing = out.single { it.connectionMissing }
        assertEquals(gone, missing.uri)
        assertNull("归属连接已不存在", missing.connectionId)
        assertTrue(
            "副标题要点明原因",
            drawerMountSubtitle(missing).contains("连接已删除"),
        )
        // 正常行不受影响
        assertFalse(drawerMountSubtitle(out.first { !it.connectionMissing }).contains("连接已删除"))
    }

    @Test
    fun `正常记录不受影响`() {
        val a = rec("nas", "/Movies", 5)
        val b = rec("other", "/docs", 6)
        val out = drawerMountRows(
            uris = listOf(a, b),
            connections = listOf(conn(5, "nas"), conn(6, "other")),
            exclude = emptySet(),
        )
        assertEquals(listOf(a, b), out.map { it.uri })
        assertEquals(listOf(5L, 6L), out.map { it.connectionId })
        assertTrue(out.none { it.connectionMissing })
        assertEquals("/Movies", drawerMountSubtitle(out.first())) // 没有多余后缀
    }

    @Test
    fun `排除当前窗格正在浏览的路径`() {
        val a = rec("nas", "/Movies", 7)
        val b = rec("nas", "/", 8)
        val out = drawerMountRows(
            uris = listOf(a, b),
            connections = listOf(conn(7), conn(8)),
            exclude = setOf(a.toString()),
        )
        assertEquals(listOf(b), out.map { it.uri })
    }

    @Test
    fun `limit 生效且保持最近优先`() {
        val many = (1..8).map { rec("nas$it", "/", it.toLong()) }
        val out = drawerMountRows(
            uris = many,
            connections = (1..8).map { conn(it.toLong(), "nas$it") },
            exclude = emptySet(),
            limit = 3,
        )
        assertEquals(3, out.size)
        assertEquals(listOf("nas1", "nas2", "nas3"), out.map { it.uri.authority })
    }

    /** 老记录（无 `?c=`）与带连接号的记录指向同一挂载时也要合并成一行。 */
    @Test
    fun `带连接号与不带连接号的同一挂载合并`() {
        val withId = rec("nas", "/A", 4)
        val legacy = rec("nas", "/B")
        val out = drawerMountRows(
            uris = listOf(withId, legacy),
            connections = listOf(conn(4, "nas")),
            exclude = emptySet(),
        )
        assertEquals(1, out.size)
        assertEquals(withId, out.single().uri)
        assertEquals(4L, out.single().connectionId)
    }

    /**
     * 复核 R8：**同主机多账号 + 两条都是旧记录（无 `?c=`）**。
     *
     * `byAuthority` 命中两条 → 无法判定归属（`resolved = null`）→ 去重键退化成
     * `mount:dav://nas`，两个账号的旧记录合并成一行，标题退回协议名。
     * 这是信息缺失下的**既定取舍**：合并（而不是拆成两行、也不是丢掉）比瞎猜更诚实。
     */
    @Test
    fun `同主机多账号的旧记录合并成一行且不误标已删除`() {
        val a = rec("nas", "/A")   // 旧记录：没有 ?c=
        val b = rec("nas", "/B")   // 同为旧记录
        val out = drawerMountRows(
            uris = listOf(a, b),
            // 同一 authority 有两条连接 → 无法判定是哪一个账号
            connections = listOf(conn(1, "nas"), conn(2, "nas")),
            exclude = emptySet(),
        )
        assertEquals("两个账号的旧记录只能合并成一行", 1, out.size)
        assertEquals("保留最新访问的那条", a, out.single().uri)
        assertNull("无法判定归属，不能编一个连接号", out.single().connectionId)
        assertFalse(
            "「分不清账号」不等于「连接已删除」，不能误标",
            out.single().connectionMissing,
        )
        // 没有连接名 → 标题退回协议名（不猜账号名）
        assertEquals("DAV", drawerMountTitle(out.single(), null))
        // 副标题也不该出现「连接已删除」
        assertFalse(drawerMountSubtitle(out.single()).contains("连接已删除"))
    }

    /**
     * 对照：同样的两条记录**重新访问一次**之后就带上了 `?c=`，于是能分开显示。
     *
     * 同时钉住新旧混排的预期：只有其中一条被重新访问时是「聚合行 + 该账号自己一行」，
     * 不会凭空少掉任何一条记录。
     */
    @Test
    fun `重新访问带上连接号后两个账号分开显示`() {
        val a1 = rec("nas", "/A", 1)
        val b2 = rec("nas", "/B", 2)
        val both = drawerMountRows(
            uris = listOf(a1, b2),
            connections = listOf(conn(1, "nas"), conn(2, "nas")),
            exclude = emptySet(),
        )
        assertEquals("带连接号就能分辨账号 → 两行", 2, both.size)
        assertEquals(listOf(a1, b2), both.map { it.uri })
        assertEquals(listOf(1L, 2L), both.map { it.connectionId })
        assertTrue(both.none { it.connectionMissing })
        // 有连接名时标题用连接名，不再退回协议名
        assertEquals("账号A", drawerMountTitle(both[0], "账号A"))

        // 混排：一条已带号、一条还是旧记录 → 旧记录仍单独成行（不被吞掉、也不并到某个账号）
        val legacy = rec("nas", "/C")
        val mixed = drawerMountRows(
            uris = listOf(a1, legacy),
            connections = listOf(conn(1, "nas"), conn(2, "nas")),
            exclude = emptySet(),
        )
        assertEquals("新旧混排：聚合行 + 该账号一行", 2, mixed.size)
        assertEquals(listOf(1L, null), mixed.map { it.connectionId })
    }
}
