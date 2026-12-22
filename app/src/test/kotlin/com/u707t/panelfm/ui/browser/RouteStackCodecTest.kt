package com.u707t.panelfm.ui.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 路由栈的可持久化形态（审计 🟡：Activity 重建后回落到浏览页）。
 *
 * 这里只测**纯逻辑**：token 编解码、哪些页可保存、恢复时如何降级/截断。
 * `Screen ↔ SavedRoute` 的映射在 AppRoot（Compose 文件），由 PSI + 人工核对 + 真机兜。
 */
class RouteStackCodecTest {

    private val browser = encodeRoute(SavedRoute.Browser)!!
    private val settings = encodeRoute(SavedRoute.Settings)!!
    private val home = encodeRoute(SavedRoute.Home)!!
    private val preview = encodeRoute(SavedRoute.Preview("local://root//sdcard/a.txt", "EDITOR"))!!
    private val diff = encodeRoute(SavedRoute.TextDiff("dav://nas/x", "dav://nas/y"))!!

    @Test
    fun `编解码往返保持不变`() {
        val routes = listOf(
            SavedRoute.Browser,
            SavedRoute.Home,
            SavedRoute.Tasks,
            SavedRoute.Settings,
            SavedRoute.Bookmarks,
            SavedRoute.LanScan,
            SavedRoute.NetToolbox,
            SavedRoute.TextToolbox,
            SavedRoute.Trash,
            SavedRoute.Apps,
            SavedRoute.Remote,
            SavedRoute.Resume,
            SavedRoute.ConnectionEdit(12),
            SavedRoute.Preview("dav://nas:5244/dav/My Movies/a b.txt", "AUTO"),
            SavedRoute.TextDiff("local://root//sdcard/x", "local://root//sdcard/y"),
        )
        routes.forEach { route ->
            val token = encodeRoute(route)
            assertTrue("$route 应当可保存", token != null)
            assertEquals(route, decodeRoute(token!!))
        }
    }

    @Test
    fun `未知版本或未知页一律不认`() {
        assertNull(decodeRoute("v2\u0000browser"))
        assertNull(decodeRoute("v1\u0000whatisthis"))
        assertNull(decodeRoute("v1"))
        assertNull("缺 URI 的预览", decodeRoute("v1\u0000preview\u0000EDITOR"))
        assertNull("缺一侧的对比", decodeRoute("v1\u0000diff\u0000dav://nas/x"))
        // 恢复时遇到不认的 token 就截断，前面的页保留
        assertEquals(
            listOf(SavedRoute.Browser),
            restoreRouteStack(listOf(browser, "v1\u0000whatisthis", settings)),
        )
    }

    @Test
    fun `预览与对比的 URI 解析不了就截断`() {
        // 预览 URI 失效：整条栈停在它前面（不会恢复出一个永远打不开的页）
        assertEquals(
            listOf(SavedRoute.Browser),
            restoreRouteStack(listOf(browser, preview), uriOk = { false }),
        )
        // 对比只要有一侧失效就算失效
        assertEquals(
            listOf(SavedRoute.Browser),
            restoreRouteStack(listOf(browser, diff), uriOk = { it.endsWith("/x") }),
        )
        // 两侧都在 → 正常恢复
        assertEquals(
            listOf(SavedRoute.Browser, SavedRoute.TextDiff("dav://nas/x", "dav://nas/y")),
            restoreRouteStack(listOf(browser, diff), uriOk = { true }),
        )
    }

    @Test
    fun `新建连接表单不可保存并截断整条栈`() {
        // 新建表单（id 为空）没有可恢复的身份：prefill 是一次性草稿，恢复成空表单没有意义
        assertNull(encodeRoute(SavedRoute.ConnectionEdit(null)))
        assertEquals(
            "遇到不可保存的页就停，不在栈中间留洞",
            listOf(browser),
            saveRouteTokens(listOf(SavedRoute.Browser, SavedRoute.ConnectionEdit(null), SavedRoute.Settings)),
        )
        // 编辑已存在连接：按 id 保存
        assertEquals(
            listOf(browser, "v1\u0000connedit\u00007"),
            saveRouteTokens(listOf(SavedRoute.Browser, SavedRoute.ConnectionEdit(7))),
        )
    }

    @Test
    fun `恢复出来的栈根页一定是浏览器`() {
        assertEquals(listOf(SavedRoute.Browser), restoreRouteStack(emptyList()))
        assertEquals(listOf(SavedRoute.Browser), restoreRouteStack(listOf("garbage")))
        // 存档只有 Home（不该发生，但脏数据要能兜住）：补一个 Browser 在最前面，
        // 保证返回手势（stack.size > 1）与「根页」语义仍然成立
        assertEquals(
            listOf(SavedRoute.Browser, SavedRoute.Home),
            restoreRouteStack(listOf(home)),
        )
    }

    @Test
    fun `恢复出来的栈保持原始顺序与整段内容`() {
        val restored = restoreRouteStack(listOf(browser, settings, preview), uriOk = { true })
        assertEquals(
            listOf(
                SavedRoute.Browser,
                SavedRoute.Settings,
                SavedRoute.Preview("local://root//sdcard/a.txt", "EDITOR"),
            ),
            restored,
        )
    }

    @Test
    fun `栈顶已经是同一个预览时不再叠一层`() {
        assertFalse(
            "uri + mode 都相同：重建后不该再 push 一次",
            previewPushNeeded("local://root//a", "AUTO", "local://root//a", "AUTO"),
        )
        assertTrue(
            "模式不同（看代码 → 编辑）是另一页",
            previewPushNeeded("local://root//a", "AUTO", "local://root//a", "EDITOR"),
        )
        assertTrue(previewPushNeeded(null, null, "local://root//a", "AUTO"))
    }

    /** 复核 P2-1：分隔符是 NUL，载荷里带 NUL 会被拆段 → 恢复成**另一个路径**（静默指错文件）。 */
    @Test
    fun `载荷含分隔符的页不可保存也不会静默指错文件`() {
        val poisoned = SavedRoute.Preview("local://root//a\u0000b", "AUTO")
        assertNull("含 NUL 的 URI 必须判不可保存", encodeRoute(poisoned))
        assertNull(
            "对比的任一侧带 NUL 也一样",
            encodeRoute(SavedRoute.TextDiff("local://root//x", "local://root//y\u0000z")),
        )
        assertNull(
            "mode 里带 NUL（理论上不会发生，但编码侧必须一致）",
            encodeRoute(SavedRoute.Preview("local://root//a", "AUTO\u0000X")),
        )
        // 截断：坏页之后的栈不再保存（不会写出一个「看着正常」的 token）
        assertEquals(
            listOf(browser),
            saveRouteTokens(listOf(SavedRoute.Browser, poisoned, SavedRoute.Settings)),
        )
        // 解码侧同样要拒：多出来的段说明载荷带过 NUL 或是外部脏数据，绝不按前几段猜
        assertNull("多一段的 preview token", decodeRoute("v1\u0000preview\u0000AUTO\u0000local://root//a\u0000b"))
        assertNull("多一段的 diff token", decodeRoute("v1\u0000diff\u0000a\u0000b\u0000c"))
        assertNull("多一段的无参页 token", decodeRoute("v1\u0000browser\u0000junk"))
        assertNull("多一段的连接编辑 token", decodeRoute("v1\u0000connedit\u00003\u0000junk"))
    }

    /**
     * 复核 P2-2：截断必须是 `break` 而不是 `continue`。
     *
     * 3 层以上才咬得住：`[Browser, 有效页, 不可恢复页, 有效页]` 必须剩下**前两层**；
     * 若改成 `continue`，第 4 层会被保留（且它上面的父页已经不存在）。
     */
    @Test
    fun `中间层不可恢复时后面所有层都不保留`() {
        val brokenPreview = "v1\u0000preview\u0000AUTO\u0000local://root//gone"
        val restored = restoreRouteStack(
            listOf(browser, settings, brokenPreview, encodeRoute(SavedRoute.Trash)!!),
            uriOk = { it != "local://root//gone" },
        )
        assertEquals("坏层之后全部丢弃（continue 会留下 Trash，从而变红）", 2, restored.size)
        assertEquals(listOf(SavedRoute.Browser, SavedRoute.Settings), restored)

        // 同样的形状，换成「token 不认」：结论一致
        val unknown = restoreRouteStack(listOf(browser, settings, "v1\u0000what", home))
        assertEquals(listOf(SavedRoute.Browser, SavedRoute.Settings), unknown)
    }
}
