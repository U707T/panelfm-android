package com.u707t.panelfm.core.apk

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 转换的资源上限与进度语义（都是纯函数 / 纯合并，不碰 Android，不碰签名）：
 *
 *  - [requiredSpaceBytes]：work 里 base + 全部分包 + merged 的峰值估算（分包按 2.5 倍）；
 *  - [insufficientSpaceMessage]：空间不足时给用户看的 MB 数字；
 *  - [extractBudget]：单个条目的解压上限（4 GB 地板 + 声明大小 / 压缩比放宽）；
 *  - [ApkMerger] 的 MERGE 进度：分母必须是**解压后**字节，且单调不回落（旧实现用压缩后长度，
 *    很快就饱和到 1.0，UI 停在 85%）。
 */
class ApkConvertLimitsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val fourGb = 4L * 1024 * 1024 * 1024
    private val oneGb = 1024L * 1024 * 1024

    // ---------------------------------------------------------------- 磁盘预检

    @Test
    fun `峰值空间 = 3 乘（base 加分包）：解压产物 merged 签名产物同时在盘`() {
        assertEquals(300L, requiredSpaceBytes(100L, 0L))
        assertEquals(600L, requiredSpaceBytes(100L, 100L))
        // 系数必须钉住：旧口径 base + 2.5 × 分包 会系统性偏低（下面这组只算 175 MB，实际 390 MB）
        val hundredMb = 100L * 1024 * 1024
        val thirtyMb = 30L * 1024 * 1024
        assertEquals(390L * 1024 * 1024, requiredSpaceBytes(hundredMb, thirtyMb))
        assertEquals(3L * (oneGb + 1000L * 1024 * 1024), requiredSpaceBytes(oneGb, 1000L * 1024 * 1024))
    }

    @Test
    fun `大小未知（负数）按 0 处理，不会算出负需求`() {
        assertEquals(0L, requiredSpaceBytes(-1L, -1L))
        // 分包同样计 3 份：120 * 3 = 360
        assertEquals(360L, requiredSpaceBytes(-1L, 120L))
    }

    @Test
    fun `峰值估算不溢出`() {
        assertEquals(Long.MAX_VALUE, requiredSpaceBytes(Long.MAX_VALUE, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, requiredSpaceBytes(Long.MAX_VALUE, 0L))
    }

    @Test
    fun `空间不足的提示带 MB 数字且不吞掉原因`() {
        val message = insufficientSpaceMessage(300L * 1024 * 1024, 120L * 1024 * 1024)
        assertTrue(message, message.startsWith("可用空间不足："))
        assertTrue(message, message.contains("需要约 300 MB"))
        assertTrue(message, message.contains("当前 120 MB"))
    }

    // ---------------------------------------------------------------- 解压上限

    @Test
    fun `解压上限有 4 GB 地板，正常 APK 不会被误拦`() {
        assertEquals(fourGb, extractBudget(declaredSize = 1024L, compressedSize = 512L))
        // 声明大小缺失（-1）也不至于变成 0 上限
        assertEquals(fourGb, extractBudget(declaredSize = -1L, compressedSize = -1L))
        assertEquals(fourGb, extractBudget(declaredSize = 200L * 1024 * 1024, compressedSize = 2L * 1024 * 1024))
        assertEquals(fourGb, extractBudget(declaredSize = oneGb, compressedSize = 4L * 1024 * 1024))
    }

    @Test
    fun `声明大小与压缩比都会抬高上限（只挡构造包）`() {
        assertEquals(10L * oneGb, extractBudget(declaredSize = 5L * oneGb, compressedSize = 1024L))
        assertEquals(200L * 5L * oneGb, extractBudget(declaredSize = 1024L, compressedSize = 5L * oneGb))
        // 天文数字不能溢出成负数
        assertEquals(Long.MAX_VALUE, extractBudget(Long.MAX_VALUE, Long.MAX_VALUE))
    }

    // ---------------------------------------------------------------- MERGE 进度

    @Test
    fun `MERGE 进度以解压后字节为分母且单调不回落`() {
        // 全零内容压缩比极高：旧实现的分母（压缩后文件长度）只有几 KB，done 却按 600 KB 累加
        val base = zipOf(
            File(tmp.root, "progress-base.apk"),
            linkedMapOf(
                "AndroidManifest.xml" to Fixtures.baseManifest,
                "classes.dex" to ByteArray(200_000),
            ),
        )
        val split = zipOf(
            File(tmp.root, "progress-split.apk"),
            linkedMapOf(
                "classes.dex" to ByteArray(300_000),
                "assets/blob.bin" to ByteArray(100_000),
            ),
        )
        val samples = ArrayList<Pair<Long, Long>>()
        ApkMerger.merge(base, listOf(split), null, File(tmp.root, "progress-merged.apk")) { done, total ->
            samples += done to total
        }

        assertTrue("应当上报进度", samples.isNotEmpty())
        val total = samples.last().second
        assertTrue("分母必须按解压后大小（≈600 KB），实际 $total", total >= 600_000L)
        assertTrue("分母不该等于压缩后的文件长度", total > base.length() + split.length())

        var previous = -1L
        samples.forEach { (done, _) ->
            assertTrue("进度不能回落：$done < $previous", done >= previous)
            previous = done
        }
        assertEquals("收尾要对齐到分母，否则进度条会停在 99%", total, samples.last().first)
    }
}
