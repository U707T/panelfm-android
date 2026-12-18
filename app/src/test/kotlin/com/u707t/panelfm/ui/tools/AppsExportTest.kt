package com.u707t.panelfm.ui.tools

import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.ui.browser.PaneSide
import com.u707t.panelfm.ui.browser.PaneState
import com.u707t.panelfm.ui.browser.PaneTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「导出安装包」目标选择 / 路径解析 / 空间预检的纯逻辑回归。
 *
 * 这三块以前会内联在 composable 与导出协程里：候选目录去重、自定义路径按哪种口径拼接、
 * 1.05 余量的边界都只能靠真机肉眼验证。抽到 [AppsExport] 后在这里固定行为。
 */
class AppsExportTest {

    private fun pane(uri: VfsUri): PaneState = PaneState(tabs = listOf(PaneTab(uri)))

    private fun local(path: String, authority: String = "emulated"): VfsUri =
        VfsUri.of("local", authority, path)

    // ---------------------------------------------------------------- 候选目录

    @Test
    fun `当前窗格排第一并默认选中`() {
        val focused = pane(local("/0/Download"))
        val other = pane(local("/0/Documents"))
        val list = exportDestinations(focused, other, PaneSide.RIGHT)

        assertEquals(2, list.size)
        assertEquals("当前窗格", list[0].label)
        assertEquals(PaneSide.RIGHT, list[0].side)
        assertEquals("/0/Download", list[0].uri.path)
        assertEquals("另一窗格", list[1].label)
        assertEquals(PaneSide.LEFT, list[1].side)
        assertEquals("/0/Documents", list[1].uri.path)
    }

    @Test
    fun `两个窗格路径相同只留当前窗格（尾斜杠不算差异）`() {
        val focused = pane(local("/0/Download"))
        val other = pane(local("/0/Download/"))
        val list = exportDestinations(focused, other, PaneSide.LEFT)

        assertEquals(1, list.size)
        assertEquals("当前窗格", list[0].label)
        assertEquals(PaneSide.LEFT, list[0].side)
    }

    @Test
    fun `两个窗格都在根目录也只留当前窗格`() {
        val list = exportDestinations(pane(local("/")), pane(local("/")), PaneSide.LEFT)
        assertEquals(1, list.size)
    }

    @Test
    fun `路径相同但存储不同不算重复`() {
        val focused = pane(local("/sdcard", authority = "emulated"))
        val other = pane(local("/sdcard", authority = "root"))
        val list = exportDestinations(focused, other, PaneSide.LEFT)

        assertEquals(2, list.size)
        assertEquals("emulated", list[0].uri.authority)
        assertEquals("root", list[1].uri.authority)
    }

    @Test
    fun `路径相同但连接号不同不算重复（同主机多账号）`() {
        val focused = pane(VfsUri.of("dav", "nas:5244", "/dav/x", query = "c=1"))
        val other = pane(VfsUri.of("dav", "nas:5244", "/dav/x", query = "c=2"))
        assertEquals(2, exportDestinations(focused, other, PaneSide.LEFT).size)
    }

    // ---------------------------------------------------------------- 自定义路径

    @Test
    fun `空白输入返回 null`() {
        val anchor = local("/0/Download")
        assertNull(resolveExportPath(anchor, ""))
        assertNull(resolveExportPath(anchor, "   "))
        assertNull(resolveExportPath(anchor, "\n\t "))
    }

    @Test
    fun `绝对路径落在锚点存储内（scheme 与连接号不变）`() {
        val anchor = VfsUri.of("sftp", "nas:22", "/home/u", query = "c=7")
        val resolved = resolveExportPath(anchor, "  /srv/apk  ")!!

        assertEquals(VfsUri.of("sftp", "nas:22", "/srv/apk", query = "c=7"), resolved)
        assertEquals("sftp", resolved.scheme)
        assertEquals("nas:22", resolved.authority)
        assertEquals("c=7", resolved.query)
    }

    @Test
    fun `相对路径拼在锚点目录下并去掉首尾空白`() {
        val anchor = local("/0/Download")
        assertEquals(local("/0/Download/sub"), resolveExportPath(anchor, "sub"))
        assertEquals(local("/0/Download/sub/dir"), resolveExportPath(anchor, "  sub/dir  "))
        // 带 / 的是锚点存储内的绝对路径（不是相对当前目录）
        assertEquals(local("/x"), resolveExportPath(anchor, "/x"))
    }

    @Test
    fun `锚点在根目录时相对路径不会多出斜杠`() {
        assertEquals(local("/sub"), resolveExportPath(local("/"), "sub"))
    }

    @Test
    fun `点点段按 VfsUri 语义原样保留`() {
        val anchor = local("/0/Download")
        // VfsUri 不做段级归一化：路径解析留给各协议实现（与历史记录 / 书签口径一致）
        assertEquals("/0/Download/..", resolveExportPath(anchor, "..")!!.path)
        assertEquals("/0/Download/../x", resolveExportPath(anchor, "../x")!!.path)
        assertEquals("/0/Download/./x", resolveExportPath(anchor, "./x")!!.path)
        assertEquals("/../x", resolveExportPath(anchor, "/../x")!!.path)
    }

    @Test
    fun `越界的相对路径仍以锚点存储为边界（不换成别的 scheme 或 authority）`() {
        val anchor = local("/0/Download")
        val resolved = resolveExportPath(anchor, "../../../etc")!!
        assertEquals("local", resolved.scheme)
        assertEquals("emulated", resolved.authority)
        assertEquals("/0/Download/../../../etc", resolved.path)
    }

    // ---------------------------------------------------------------- 空间预检

    @Test
    fun `空间充足不报错`() {
        assertNull(exportSpaceError(100L, 1000L))
        assertNull(exportSpaceError(1000L, 1000L))
    }

    @Test
    fun `刚好 1_05 倍放行，超过才报错`() {
        // 1000 * 1.05 = 1050：边界本身放行（按需求是严格大于才拦）
        assertNull(exportSpaceError(1050L, 1000L))
        assertEquals("空间不足：需要 1.03 K / 可用 1000 B", exportSpaceError(1051L, 1000L))
        // 非整除值：999 * 1.05 = 1048.95 → 1048 放行、1049 拦
        assertNull(exportSpaceError(1048L, 999L))
        assertNotNull(exportSpaceError(1049L, 999L))
    }

    @Test
    fun `空间未知（负数）不拦`() {
        assertNull(exportSpaceError(10_000L, -1L))
    }

    @Test
    fun `需要 0 字节或可用 0 字节的边界`() {
        assertNull(exportSpaceError(0L, 0L))
        // 可用空间为 0 且确实要写：明确报缺，而不是放行后写到一半失败
        assertNotNull(exportSpaceError(1L, 0L))
    }

    @Test
    fun `超大数值不会溢出成负数而误放行`() {
        val huge = Long.MAX_VALUE / 2
        assertNull(exportSpaceError(huge / 2, huge))
        assertNotNull(exportSpaceError(huge, huge / 2))
    }
}
