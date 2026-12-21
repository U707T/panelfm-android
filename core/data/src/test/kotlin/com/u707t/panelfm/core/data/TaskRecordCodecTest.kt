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
    @Test fun explicitDestinationsSurvivePersistenceIncludingSpecialCharacters() {
        val destinations = mapOf(
            uri("/a") to uri("/dest/folder (1)/a (1)"),
            uri("/b\nc") to uri("/dest/d?e#f%g"),
            VfsUri.of("sftp", "host:22", "/目录/\"文件\"", "c=7") to
                VfsUri.of("dav", "host", "/备份/文件 (1)", "c=8"),
        )
        assertEquals(destinations, TaskRecordDao.decodeDestinations(TaskRecordDao.encodeDestinations(destinations)))
        assertEquals(emptyMap<VfsUri, VfsUri>(), TaskRecordDao.decodeDestinations(null))
        assertEquals(emptyMap<VfsUri, VfsUri>(), TaskRecordDao.decodeDestinations("{}"))
    }

    @Test fun corruptDestinationsDoNotFallBackToDefaultTargets() {
        listOf("invalid", "", "null", "[]", "{\"bad-source\":\"local://emulated/dest\"}",
            "{\"local://emulated/a\":\"bad-destination\"}").forEach {
            assertNull("坏目标记录应被拒绝：$it", TaskRecordDao.decodeDestinations(it))
        }
    }

    private fun uri(path: String) = VfsUri.of("local", "emulated", path)

    @Test fun persistedPathsPreserveTrailingWhitespace() {
        val sources = listOf(uri("/a\n"), uri("/b "), uri("/c\t"))
        val destinations = sources.associateWith { uri("/dest" + it.path) }
        assertEquals(sources, TaskRecordDao.decodeSources(TaskRecordDao.encodeSources(sources)))
        assertEquals(destinations, TaskRecordDao.decodeDestinations(TaskRecordDao.encodeDestinations(destinations)))
    }

    @Test
    fun `源列表含换行和特殊字符可原样读回`() {
        val sources = listOf(uri("/a.txt"), uri("/dir/b\nc.bin"), uri("/含中文/文件?x#y%z.txt"))
        val encoded = TaskRecordDao.encodeSources(sources)
        assertEquals(sources, TaskRecordDao.decodeSources(encoded))
    }

    @Test
    fun `空源列表和旧版空串均安全解码`() {
        assertEquals(emptyList<VfsUri>(), TaskRecordDao.decodeSources(TaskRecordDao.encodeSources(emptyList())))
        assertEquals(emptyList<VfsUri>(), TaskRecordDao.decodeSources(""))
        assertEquals(emptyList<VfsUri>(), TaskRecordDao.decodeSources(null))
    }

    @Test
    fun `旧版逐行源列表仍可恢复`() {
        val sources = listOf(uri("/a.txt"), uri("/dir/b.bin"), uri("/含中文/文件.txt"))
        assertEquals(sources, TaskRecordDao.decodeSources(sources.joinToString("\n")))
    }

    @Test
    fun `损坏的 JSON 源列表不作为旧格式恢复`() {
        assertTrue(TaskRecordDao.decodeSources("[\"local://emulated/a\",\nlocal://emulated/b").isEmpty())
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
            TaskRecordStatus.CANCELLED, TaskRecordStatus.INTERRUPTED,
        )
        // 2026-12-22 审计新增 INTERRUPTED（冷启动收敛出来的终态）：必须落在终态一侧，
        // 否则「横幅每次冷启动复现 + 历史永久多一条」两个症状都会回来。
        assertEquals(8, all.size)
        assertEquals(TaskRecordStatus.FINISHED, TaskRecordStatus.FINISHED + TaskRecordStatus.INTERRUPTED)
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
