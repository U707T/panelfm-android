package com.u707t.panelfm.core.vfs.archive

import com.u707t.panelfm.core.vfs.VfsException
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.archivers.zip.ZipUtil
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * 第 6 批 🟡1：加密 ZIP 写侧把「0 字节读」当 EOF → 静默截断。
 *
 * 用**可注入的假 reader** 直接锁住 [EncryptedZipWriter] 的三条口径：
 *  1. 偶发 0 读（远端正常现象）必须容忍，内容 / 声明大小 / CRC 全部完整；
 *  2. 连续 3 次 0 读判源已卡死 → [VfsException.Io]（与 VfsCopy / TransferTask 同口径）；
 *  3. 实际写入字节数与声明大小不符 → 硬失败（旧实现只记一条 `Logx.w`）。
 */
class EncryptedZipWriterEmptyReadTest {

    /** 可注入的源：偶发返回 0（[emptyEvery]）、永远返回 0（[alwaysEmpty]），读到头返回 -1 */
    private class Source(
        private val raw: ByteArray,
        private val emptyEvery: Int = 0,
        private val alwaysEmpty: Boolean = false,
    ) {
        private var pos = 0
        private var calls = 0

        fun read(buf: ByteArray): Int {
            calls++
            if (alwaysEmpty) return 0
            if (emptyEvery > 0 && calls % emptyEvery == 0) return 0
            if (pos >= raw.size) return -1
            val n = minOf(buf.size, raw.size - pos)
            System.arraycopy(raw, pos, buf, 0, n)
            pos += n
            return n
        }
    }

    private fun write(name: String, source: Source, declaredSize: Long, store: Boolean = false): ByteArray {
        val bos = ByteArrayOutputStream()
        val writer = EncryptedZipWriter(bos, PASSWORD, store = store)
        writer.putFileStreaming(name, System.currentTimeMillis(), declaredSize) { buf -> source.read(buf) }
        writer.finish()
        return bos.toByteArray()
    }

    /** 用生产读侧（[ZipCryptoReader]）解回来 */
    private fun readBack(zipBytes: ByteArray, name: String): ByteArray {
        val file = java.io.File.createTempFile("enc-empty-read", ".zip").apply { writeBytes(zipBytes) }
        try {
            ZipFile.builder().setFile(file).get().use { zf ->
                val entry = zf.getEntry(name) ?: throw AssertionError("条目不存在：$name")
                // 写侧 bit3 置位 → 校验字节是 DOS 时间高字节（与 EncryptedZipWriter 一致）
                val check = ZipUtil.toDosTime(entry.time)[1]
                return ZipCryptoReader.decrypt(zf.getRawInputStream(entry), PASSWORD, check, entry.method)
                    .use { it.readBytes() }
            }
        } finally {
            file.delete()
        }
    }

    private fun meta(zipBytes: ByteArray, name: String): Pair<Long, Long> {
        val file = java.io.File.createTempFile("enc-empty-meta", ".zip").apply { writeBytes(zipBytes) }
        try {
            ZipFile.builder().setFile(file).get().use { zf ->
                val entry = zf.getEntry(name) ?: throw AssertionError("条目不存在：$name")
                return entry.size to entry.crc
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `源偶发 0 读不得截断：内容、声明大小与 CRC 都覆盖全文`() {
        val raw = ByteArray(300_000) { (it * 31 % 251).toByte() }
        val zipBytes = write("payload.bin", Source(raw, emptyEvery = 4), raw.size.toLong())

        val (size, crc) = meta(zipBytes, "payload.bin")
        assertEquals("中央目录声明的大小应为全文", raw.size.toLong(), size)
        assertEquals("CRC 必须覆盖全文", CRC32().apply { update(raw) }.value, crc)
        assertArrayEquals("解回来的内容必须与源逐字节一致", raw, readBack(zipBytes, "payload.bin"))
    }

    @Test
    fun `仅存储条目偶发 0 读同样不截断`() {
        val raw = ByteArray(200_000) { (it * 7 % 256).toByte() }
        val zipBytes = write("stored.bin", Source(raw, emptyEvery = 3), raw.size.toLong(), store = true)

        assertEquals("声明大小应为全文", raw.size.toLong(), meta(zipBytes, "stored.bin").first)
        assertArrayEquals("解回来的内容必须与源逐字节一致", raw, readBack(zipBytes, "stored.bin"))
    }

    @Test
    fun `连续 0 读判源已卡死：抛 VfsException Io`() {
        val raw = ByteArray(4096)
        val err = runCatching {
            write("stuck.bin", Source(raw, alwaysEmpty = true), raw.size.toLong())
        }.exceptionOrNull()

        assertTrue("必须是 VfsException.Io，实际 ${err?.javaClass?.name}", err is VfsException.Io)
        assertTrue(
            "文案应说明连续 0 读没有进展，实际：${(err as VfsException).userMessage}",
            err.userMessage.contains("没有任何进展"),
        )
    }

    @Test
    fun `声明大小为未知（-1）不做校验：正常产出且内容完整`() {
        // WebDAV（缺 getcontentlength）/ FTP 的来源 stat.size = -1：契约是「-1 = 未声明，跳过校验」。
        // 若把它折成 0，硬校验会把「实际 N 字节 vs 声明 0 字节」判成截断 → 本来能压的源 100% 失败。
        val raw = ByteArray(120_000) { (it * 13 % 251).toByte() }
        val zipBytes = write("unknown.bin", Source(raw), declaredSize = -1L)

        assertEquals("声明未知时条目大小仍应为实际字节数", raw.size.toLong(), meta(zipBytes, "unknown.bin").first)
        assertArrayEquals("内容必须完整", raw, readBack(zipBytes, "unknown.bin"))
    }

    @Test
    fun `声明为 0 但源非空仍要硬失败`() {
        // 空的「声明」是真实信号（源声明 0 字节却读出数据 = 源被改写 / 复用了错误元数据），不能放过
        val raw = "not empty".toByteArray()
        val err = runCatching {
            write("zero.bin", Source(raw), declaredSize = 0L)
        }.exceptionOrNull()

        assertTrue("必须是硬失败，实际 ${err?.javaClass?.name}", err is VfsException.Io)
        assertTrue(
            "文案应包含条目名与声明/实际字节数，实际：${(err as VfsException).userMessage}",
            err.userMessage.contains("zero.bin") && err.userMessage.contains("不符"),
        )
    }

    @Test
    fun `实际字节数与声明大小不符必须硬失败`() {
        val raw = "short".toByteArray()
        val err = runCatching {
            write("size.bin", Source(raw), raw.size + 10L)
        }.exceptionOrNull()

        assertTrue("必须硬失败（旧实现只记日志），实际 ${err?.javaClass?.name}", err is VfsException.Io)
        assertTrue(
            "文案应包含条目名与声明/实际字节数，实际：${(err as VfsException).userMessage}",
            err.userMessage.contains("size.bin") && err.userMessage.contains("不符"),
        )
    }

    private companion object {
        const val PASSWORD = "pw"
    }
}
