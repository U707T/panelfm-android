package com.u707t.panelfm.ui.tasks

import com.u707t.panelfm.core.transfer.ResumeEntry
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 断点页「这条记录正在传吗」的判定（审计 🟡）。
 *
 * 背景：断点页把**活跃传输**的检查点也列出来。删这种记录会走
 * `ResumeDao.clear → partCleaner → engine.withDestinationLock(dest.parent)`，而活跃任务正握着
 * 那个目录锁 —— 旧实现无上限等锁，界面看起来完全没反应（可达数小时）。渲染层必须先认出来。
 */
class ResumeActivityTest {

    private fun entry(source: String, dest: String, taskId: String = "t1") = ResumeEntry(
        taskId = taskId,
        itemIndex = 0,
        source = VfsUri.parse(source),
        dest = VfsUri.parse(dest),
        tempUri = VfsUri.parse("$dest.part"),
        offset = 10L,
        total = 100L,
        validator = null,
        updatedAt = 1L,
    )

    @Test
    fun `活跃任务展开成源到目标目录的坐标`() {
        val keys = inFlightCoordinates(
            listOf(
                InFlightTransfer(
                    sources = listOf("local://root//sdcard/a.bin", "local://root//sdcard/b.bin"),
                    destDir = "local://root//data/x",
                ),
            ),
        )
        assertEquals(2, keys.size)
        assertTrue(ResumeCoordinate("local://root//sdcard/a.bin", "local://root//data/x") in keys)
    }

    @Test
    fun `断点记录的坐标取目标目录而不是目标文件`() {
        val e = entry("local://root//sdcard/a.bin", "local://root//data/x/a.bin")
        assertEquals(
            "活跃任务按目录持锁，坐标必须同口径（dest.parent）",
            ResumeCoordinate("local://root//sdcard/a.bin", "local://root//data/x"),
            resumeCoordinateOf(e),
        )
        assertEquals("local://root//data/x", resumeDestDirOf(e))
    }

    @Test
    fun `正在传的记录认得出来`() {
        val e = entry("local://root//sdcard/a.bin", "local://root//data/x/a.bin")
        val inFlight = inFlightCoordinates(
            listOf(InFlightTransfer(listOf(e.source.toString()), e.dest.parent!!.toString())),
        )
        assertTrue(isResumeInFlight(resumeCoordinateOf(e), inFlight))
    }

    @Test
    fun `源相同但目标目录不同不能误判`() {
        // 同一个源同时复制到两个目录：只有真正在传的那条该被禁用删除
        val e = entry("local://root//sdcard/a.bin", "local://root//data/x/a.bin")
        val inFlight = inFlightCoordinates(
            listOf(InFlightTransfer(listOf(e.source.toString()), "local://root//data/other")),
        )
        assertFalse("误判会让一条空闲记录删不掉", isResumeInFlight(resumeCoordinateOf(e), inFlight))
    }

    @Test
    fun `没有任何活跃任务时全部可删`() {
        val e = entry("local://root//sdcard/a.bin", "local://root//data/x/a.bin")
        assertFalse(isResumeInFlight(resumeCoordinateOf(e), inFlightCoordinates(emptyList())))
    }
}
