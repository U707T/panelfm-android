package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 搜索状态容器（`BrowserSearchStore`）的派生过滤实测。
 *
 * 为什么需要这一套：`BrowserSearchStore` 以前直接吃 `AppContainer`，纯 JVM 编译不了 ——
 * 于是「`refineResults` 少传一个参数」这种**编译期**错误只能等 CI（复核 R1 就是这么漏过去的）。
 * 现在它只依赖 `CoroutineScope`，本套件能真正编译并运行时观察 `visible` 的派生结果。
 */
class SearchStoreTest {

    private fun meta(name: String) = FileMetadata(
        uri = VfsUri.of("local", "root", "/sdcard/$name"),
        name = name,
        isDirectory = false,
    )

    @Test
    fun `可见结果按细化关键字派生且与菜单计数同源`() = runBlocking {
        val store = BrowserSearchStore(CoroutineScope(Dispatchers.Unconfined))
        // 还没有搜索结果：保持 null（⋮ 菜单据此不显示那一行）
        assertNull(store.visible.value)

        store.results.value = listOf(meta("a.jpg"), meta("b.png"), meta("c.jpg"))
        val all = withTimeout(2_000) { store.visible.first { it?.size == 3 } }.orEmpty()
        assertEquals(3, all.size)

        store.refineQuery.value = "png"
        val narrowed = withTimeout(2_000) { store.visible.first { it?.size == 1 } }.orEmpty()
        assertEquals(listOf("b.png"), narrowed.map { it.name })
        // 菜单 / 结果对话框 / 提示文案都读这一份 → 计数天然一致
        assertEquals("搜索结果（1）", searchMenuLabel(narrowed.size, searching = false))

        // 替换语义：换关键字 = 重新从**全量**结果筛，不是在上一次结果里再筛
        store.refineQuery.value = "jpg"
        val jpgs = withTimeout(2_000) { store.visible.first { it?.size == 2 } }.orEmpty()
        assertEquals(listOf("a.jpg", "c.jpg"), jpgs.map { it.name })
    }

    @Test
    fun `清除搜索后可见结果回到 null`() = runBlocking {
        val store = BrowserSearchStore(CoroutineScope(Dispatchers.Unconfined))
        store.results.value = listOf(meta("x.bin"))
        store.refineQuery.value = "bin"
        withTimeout(2_000) { store.visible.first { it != null } }

        // clearSearch 做的事：释放结果 + 清关键字（控制器里同时还推进代次）
        store.results.value = null
        store.refineQuery.value = ""
        assertNull(withTimeout(2_000) { store.visible.first { it == null } })
    }
}
