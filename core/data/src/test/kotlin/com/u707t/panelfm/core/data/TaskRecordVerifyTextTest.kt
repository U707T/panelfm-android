package com.u707t.panelfm.core.data

import com.u707t.panelfm.core.model.VerifyMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「校验结果」文案（v2.8.0 Wave B · A1）。
 *
 * 关键约束：**没有校验过的文件不能显示成 0 失败** —— 设置里开了 HASH 但走服务端快路径、
 * 或根本没开校验时，必须是明确的「未校验」。这是 A1 最容易写错、也最容易让用户误信的一点。
 */
class TaskRecordVerifyTextTest {

    @Test
    fun `未开启校验时明确写未校验`() {
        assertEquals("未校验（未开启校验）", verifyResultText(VerifyMode.NONE, 0, 0))
        // 即使统计字段意外非 0，NONE 也不能显示成「已校验」
        assertEquals("未校验（未开启校验）", verifyResultText(VerifyMode.NONE, 5, 0))
    }

    @Test
    fun `开启了校验但一个文件都没校验时不能冒充通过`() {
        val text = verifyResultText(VerifyMode.HASH, 0, 0)
        assertTrue(text.startsWith("未校验"))
        assertFalse(text.contains("全部通过"))
        assertFalse(text.contains("0 个"))
    }

    @Test
    fun `全部通过`() {
        assertEquals("已校验 12 个，全部通过", verifyResultText(VerifyMode.SIZE, 12, 0))
    }

    @Test
    fun `部分失败时给出通过数与失败数`() {
        assertEquals("已校验 10 个，失败 2 个", verifyResultText(VerifyMode.HASH, 10, 2))
        assertEquals("校验失败 2 个", verifyResultText(VerifyMode.HASH, 0, 2))
    }

    @Test
    fun `TaskRecord 上的便捷方法用同一口径`() {
        val record = TaskRecord(
            id = 1,
            taskId = "t",
            op = com.u707t.panelfm.core.model.TransferOp.COPY,
            title = "复制 1 项",
            status = TaskRecordStatus.DONE,
            bytes = 10,
            fileCount = 1,
            startedAt = 1,
            endedAt = 2,
            error = null,
            sources = emptyList(),
            destDir = null,
            verify = VerifyMode.SIZE,
            conflict = com.u707t.panelfm.core.model.ConflictPolicy.ASK,
            okCount = 1,
            skippedCount = 0,
            failedCount = 0,
            verifiedCount = 1,
            failedVerify = 0,
        )
        assertEquals("已校验 1 个，全部通过", record.verifyResultText())
    }
}
