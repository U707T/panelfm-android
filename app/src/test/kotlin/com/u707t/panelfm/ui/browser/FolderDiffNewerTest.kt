package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 fix-browser2 🟡2：「只复制较新」不能把「时间未知」当成最旧。
 *
 * 旧实现直接比较 `left.lastModified > right.lastModified`；FTP / 部分 WebDAV 的列表项
 * 没有时间（-1），于是「左侧 1000 vs 右侧 -1」被算成左侧较新 —— 而真实方向可能相反。
 * 两个后果：整批同名文件进候选并按 OVERWRITE 覆盖（回收站不覆盖覆盖写），且界面完全没提。
 * 新规则：两侧时间都必须 > 0 才比较；被排除的条数由 [DiffResult.unknownTimes] 显式曝光。
 */
class FolderDiffNewerTest {

    private val leftDir = VfsUri.of("local", "emulated", "/left")
    private val rightDir = VfsUri.of("local", "emulated", "/right")

    /** FTP / WebDAV 的「没有时间」哨兵值 */
    private val unknown = -1L

    private fun file(name: String, modified: Long) = FileMetadata(
        uri = leftDir.child(name),
        name = name,
        isDirectory = false,
        size = 10,
        lastModified = modified,
    )

    private fun dir(name: String, modified: Long) = FileMetadata.dir(leftDir.child(name), name, modified)

    private fun entry(
        name: String,
        state: DiffState,
        left: FileMetadata?,
        right: FileMetadata?,
    ) = DiffEntry(name, state, left, right)

    /** 两侧同名文件的 DIFFERENT 项（大小相同，只有时间不同） */
    private fun pair(name: String, leftTime: Long, rightTime: Long): DiffEntry {
        val l = file(name, leftTime)
        val r = file(name, rightTime).copy(uri = rightDir.child(name))
        return entry(name, DiffState.DIFFERENT, l, r)
    }

    private fun result(vararg entries: DiffEntry) = DiffResult(
        leftDir = leftDir,
        rightDir = rightDir,
        entries = entries.toList(),
        identical = entries.count { it.state == DiffState.IDENTICAL },
        different = entries.count { it.state == DiffState.DIFFERENT },
        onlyLeft = entries.count { it.state == DiffState.ONLY_LEFT },
        onlyRight = entries.count { it.state == DiffState.ONLY_RIGHT },
    )

    @Test
    fun `右侧时间未知时不进入「只复制较新」并计入未知条数`() {
        // 左侧 1000（已知）· 右侧 -1（未知）：旧实现算「左侧较新」→ OVERWRITE 覆盖右侧
        val diff = result(pair("a.txt", 1000L, unknown))
        assertTrue("右侧时间未知时不得进入较新候选：${diff.newerOnLeft.map { it.name }}", diff.newerOnLeft.isEmpty())
        assertEquals(1, diff.unknownTimes)
    }

    @Test
    fun `左侧时间未知时同样不参与（对称）`() {
        val diff = result(pair("a.txt", unknown, 1000L))
        assertTrue(diff.newerOnLeft.isEmpty())
        assertEquals(1, diff.unknownTimes)
    }

    @Test
    fun `两侧都未知时既不算较新也不算时间已知`() {
        val diff = result(pair("a.txt", unknown, unknown))
        assertTrue(diff.newerOnLeft.isEmpty())
        assertEquals(1, diff.unknownTimes)
    }

    @Test
    fun `两侧时间都已知时才按较新筛选`() {
        val newerLeft = result(pair("a.txt", 2000L, 1000L))
        assertEquals(listOf("a.txt"), newerLeft.newerOnLeft.map { it.name })
        assertEquals(0, newerLeft.unknownTimes)

        val olderLeft = result(pair("b.txt", 1000L, 2000L))
        assertTrue(olderLeft.newerOnLeft.isEmpty())
        assertEquals(0, olderLeft.unknownTimes)
    }

    @Test
    fun `大小不同但时间已知的项仍按时间比较`() {
        val l = file("c.bin", 1000L)
        val r = file("c.bin", 3000L).copy(uri = rightDir.child("c.bin"), size = 99L)
        val diff = result(entry("c.bin", DiffState.DIFFERENT, l, r))
        assertTrue(diff.newerOnLeft.isEmpty())
        assertEquals(0, diff.unknownTimes)
    }

    @Test
    fun `目录不参与较新候选也不计入未知条数`() {
        val l = dir("folder", unknown)
        val r = dir("folder", 5000L).copy(uri = rightDir.child("folder"))
        val diff = result(
            entry("folder", DiffState.DIFFERENT, l, r),
            // 一个真·文件项：证明未知条数只数文件对
            pair("a.txt", 1000L, unknown),
        )
        assertTrue(diff.newerOnLeft.isEmpty())
        assertEquals(1, diff.unknownTimes)
    }

    @Test
    fun `左侧较新的目录仍然单独计数（行为不变）`() {
        val l = dir("folder", 9000L)
        val r = dir("folder", 1000L).copy(uri = rightDir.child("folder"))
        val diff = result(entry("folder", DiffState.DIFFERENT, l, r))
        assertEquals(1, diff.newerDirectoriesOnLeft)
        assertTrue(diff.newerOnLeft.isEmpty())
        assertEquals(0, diff.unknownTimes)
    }

    @Test
    fun `时间未知的目录不计入左侧较新目录`() {
        val l = dir("folder", unknown)
        val r = dir("folder", 1000L).copy(uri = rightDir.child("folder"))
        val diff = result(entry("folder", DiffState.DIFFERENT, l, r))
        assertEquals(0, diff.newerDirectoriesOnLeft)
    }
}
