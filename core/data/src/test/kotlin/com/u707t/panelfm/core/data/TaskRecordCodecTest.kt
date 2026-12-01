package com.u707t.panelfm.core.data

import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.model.VerifyMode
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务记录与标签页的编解码（v2.7.0）。
 *
 * 这两层都不碰 Android 数据库（纯字符串 / 数据类），可以在隔离 JVM 里直接跑 ——
 * 数据库本身（SQLiteOpenHelper）只能在 Android 上验证，这里只钉住「存什么、怎么读回来」。
 */
class TaskRecordCodecTest {

    private fun uri(path: String) = VfsUri.parse("local://emulated$path")

    @Test
    fun `源列表按行编码，可原样读回`() {
        val sources = listOf(uri("/a.txt"), uri("/dir/b.bin"), uri("/含中文/文件.txt"))
        val encoded = TaskRecordDao.encodeSources(sources)
        assertEquals(3, encoded.split('\n').size)
        assertEquals(sources, TaskRecordDao.decodeSources(encoded))
    }

    @Test
    fun `空源列表编码为空串并安全解码`() {
        assertEquals("", TaskRecordDao.encodeSources(emptyList()))
        assertEquals(emptyList<VfsUri>(), TaskRecordDao.decodeSources(""))
        assertEquals(emptyList<VfsUri>(), TaskRecordDao.decodeSources(null))
    }

    @Test
    fun `坏行被跳过而不是整批丢弃`() {
        val raw = "local://emulated/good.txt\nnot-a-uri\n\nlocal://emulated/also.txt"
        val decoded = TaskRecordDao.decodeSources(raw)
        // 非法行跳过；空行跳过；两条合法的都保留
        assertEquals(2, decoded.size)
        assertTrue(decoded.all { it.path.endsWith(".txt") })
    }

    @Test
    fun `未完成状态集合与终态集合互斥且覆盖全部`() {
        val all = listOf(
            TaskRecordStatus.QUEUED, TaskRecordStatus.RUNNING, TaskRecordStatus.PAUSED,
            TaskRecordStatus.WAITING, TaskRecordStatus.DONE, TaskRecordStatus.FAILED,
            TaskRecordStatus.CANCELLED,
        )
        assertEquals(7, all.size)
        all.forEach { status ->
            val unfinished = status in TaskRecordStatus.UNFINISHED
            val finished = status in TaskRecordStatus.FINISHED
            assertTrue("$status 必须二选一", unfinished != finished)
        }
    }

    @Test
    fun `记录摘要带上目标路径`() {
        val record = TaskRecord(
            id = 1,
            taskId = "abc",
            op = TransferOp.COPY,
            title = "复制 3 项",
            status = TaskRecordStatus.RUNNING,
            bytes = 0,
            fileCount = 3,
            startedAt = 0,
            endedAt = 0,
            error = null,
            sources = listOf(uri("/a.txt")),
            destDir = uri("/backup"),
            verify = VerifyMode.SIZE,
            conflict = com.u707t.panelfm.core.model.ConflictPolicy.ASK,
            okCount = 0,
            skippedCount = 0,
            failedCount = 0,
        )
        assertTrue(record.summary().contains("复制 3 项"))
        assertTrue(record.summary().contains("/backup"))
        assertTrue(record.resumable)
    }

    @Test
    fun `终态记录不再可续`() {
        val record = baseRecord().copy(status = TaskRecordStatus.DONE)
        assertFalse(record.resumable)
        assertNull(record.error)
    }

    private fun baseRecord() = TaskRecord(
        id = 1,
        taskId = "abc",
        op = TransferOp.COPY,
        title = "复制 1 项",
        status = TaskRecordStatus.DONE,
        bytes = 10,
        fileCount = 1,
        startedAt = 0,
        endedAt = 1,
        error = null,
        sources = listOf(uri("/a.txt")),
        destDir = uri("/dest"),
        verify = VerifyMode.NONE,
        conflict = com.u707t.panelfm.core.model.ConflictPolicy.ASK,
        okCount = 1,
        skippedCount = 0,
        failedCount = 0,
    )
}
