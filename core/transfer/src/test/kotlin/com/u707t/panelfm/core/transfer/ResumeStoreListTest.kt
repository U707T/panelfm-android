package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 断点续传记录的列表与清理（v2.7.0「断点续传可见化」）。
 *
 * 用 [InMemoryResumeStore] 而不是真实 DAO：数据库实现只能在 Android 上跑，
 * 而这一层要钉的是**接口语义**（排序 / 按 (source,dest) 去重 / 单条清理不影响其它）。
 */
class ResumeStoreListTest {

    private fun uri(path: String) = VfsUri.parse("local://emulated$path")

    private fun entry(
        source: String,
        dest: String,
        offset: Long = 100,
        updatedAt: Long = 0,
    ) = ResumeEntry(
        taskId = "t-$source",
        itemIndex = 0,
        source = uri(source),
        dest = uri(dest),
        tempUri = null,
        offset = offset,
        total = 1000,
        validator = null,
        updatedAt = updatedAt,
    )

    @Test
    fun `空表返回空列表`() = runTest {
        assertEquals(emptyList<ResumeEntry>(), InMemoryResumeStore().list())
    }

    @Test
    fun `按更新时间倒序`() = runTest {
        val store = InMemoryResumeStore()
        store.save(entry("/a", "/d1", updatedAt = 100))
        store.save(entry("/b", "/d2", updatedAt = 300))
        store.save(entry("/c", "/d3", updatedAt = 200))
        val list = store.list()
        assertEquals(3, list.size)
        assertEquals(listOf(300L, 200L, 100L), list.map { it.updatedAt })
    }

    @Test
    fun `同一对 source-dest 只留最新一条`() = runTest {
        val store = InMemoryResumeStore()
        store.save(entry("/a", "/d", offset = 100, updatedAt = 100))
        store.save(entry("/a", "/d", offset = 500, updatedAt = 200))
        val list = store.list()
        assertEquals(1, list.size)
        assertEquals(500L, list.single().offset)
    }

    @Test
    fun `删除一条不影响其它`() = runTest {
        val store = InMemoryResumeStore()
        val keep = entry("/keep", "/d1", updatedAt = 100)
        val drop = entry("/drop", "/d2", updatedAt = 200)
        store.save(keep)
        store.save(drop)
        store.clear(drop)
        val list = store.list()
        assertEquals(1, list.size)
        assertEquals("/keep", list.single().source.path)
        assertNull(store.findFor(drop.source, drop.dest))
    }

    @Test
    fun `清理过期记录后列表同步`() = runTest {
        val store = InMemoryResumeStore()
        store.save(entry("/old", "/d1", updatedAt = 100))
        store.save(entry("/new", "/d2", updatedAt = 900))
        store.purgeStale(before = 500)
        val list = store.list()
        assertEquals(1, list.size)
        assertEquals("/new", list.single().source.path)
    }

    @Test
    fun `查找仍然按 source 与 dest 精确匹配`() = runTest {
        val store = InMemoryResumeStore()
        store.save(entry("/a", "/d1"))
        store.save(entry("/a", "/d2"))
        assertEquals("/d1", store.findFor(uri("/a"), uri("/d1"))?.dest?.path)
        assertEquals("/d2", store.findFor(uri("/a"), uri("/d2"))?.dest?.path)
        assertNull(store.findFor(uri("/a"), uri("/nope")))
    }

    @Test
    fun `列表里能区分不同目标目录的同名源`() = runTest {
        val store = InMemoryResumeStore()
        store.save(entry("/same.txt", "/dirA", updatedAt = 100))
        store.save(entry("/same.txt", "/dirB", updatedAt = 200))
        val list = store.list()
        assertEquals(2, list.size)
        assertTrue(list.all { it.source.path == "/same.txt" })
        assertEquals(setOf("/dirA", "/dirB"), list.map { it.dest.path }.toSet())
    }

    @Test
    fun `同一对 source-dest 在列表里只出现一次（LazyColumn key 的唯一性契约）`() = runTest {
        // 契约来源：ResumeScreen 用 "${source}→${dest}" 当 LazyColumn key，
        // 重复就抛 IllegalArgumentException 让整个页面崩溃。
        // 表主键是 (task_id, item_index)，同一对 (source,dest) 天然可以有多行
        // （重试失败项会产生新 task_id），所以去重是 list() 的职责。
        val store = InMemoryResumeStore()
        // 模拟「同一文件被复制两次」：不同 taskId、同一对路径
        store.save(entry("/a.bin", "/dst", offset = 100, updatedAt = 100).copy(taskId = "t1"))
        store.save(entry("/a.bin", "/dst", offset = 500, updatedAt = 300).copy(taskId = "t2"))
        val list = store.list()
        assertEquals("同一对 (source,dest) 只能有一条", 1, list.size)
        // 内存实现是「后写覆盖」（map[key] = entry），DAO 实现按 updatedAt DESC 取第一条 ——
        // 两者都满足「一对只有一条」，具体保留哪条不是契约的一部分。
        assertTrue("保留的应是有效记录", list.single().offset > 0)

        // key 唯一性：这正是 ResumeScreen 的用法
        val keys = list.map { "${it.source}→${it.dest}" }
        assertEquals("LazyColumn key 必须唯一", keys.size, keys.toSet().size)
    }
}
