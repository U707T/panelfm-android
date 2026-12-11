package com.u707t.panelfm.core.vfs.archive

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * 测试用的**手工 ZIP 容器**构造器。
 *
 * 存在的理由：本组回归要覆盖的两种包，commons-compress 的写侧根本造不出来 ——
 *  1. 含**同名重复条目**的包（编辑器必须能删掉其中一个，第 6 批 🟡4）；
 *  2. **WinZip AES** 包（method 99 + extra 0x9901，第 6 批 🟡2）。
 * 这里按 APPNOTE 的最小合法结构手写字节：本地头（+数据）序列、中央目录、EOCD。
 */
internal object HandmadeZip {

    data class Entry(
        val name: String,
        val data: ByteArray = ByteArray(0),
        /** 0 = STORED；99 = WinZip AES（本仓只有传统 ZipCrypto 读侧） */
        val method: Int = METHOD_STORED,
        /** general purpose flags（bit0 = 加密，bit6 = 强加密） */
        val flags: Int = 0,
        /** 额外的 extra 字段原始字节（例如 [aesExtra]） */
        val extra: ByteArray = ByteArray(0),
    )

    const val METHOD_STORED = 0
    const val METHOD_AES = 99
    const val AES_EXTRA_ID = 0x9901

    /** WinZip AES 的 extra 字段：版本 2 / 售商 "AE" / 强度 3（AES-256）/ 实际压缩方法 8（deflate） */
    fun aesExtra(): ByteArray =
        u16(AES_EXTRA_ID) + u16(7) + byteArrayOf(0x02, 0x00) + "AE".toByteArray() +
            byteArrayOf(0x03) + u16(8)

    fun build(entries: List<Entry>): ByteArray {
        val out = ByteArrayOutputStream()
        val localOffsets = ArrayList<Int>(entries.size)
        entries.forEach { e ->
            localOffsets += out.size()
            val name = e.name.toByteArray(Charsets.UTF_8)
            val stored = e.method == METHOD_STORED
            val crc = if (stored) crcOf(e.data) else 0L
            val size = if (stored) e.data.size.toLong() else 0L
            out.write(u32(0x04034b50L))                    // local file header
            out.write(u16(20))                             // version needed
            out.write(u16(e.flags))
            out.write(u16(e.method))
            out.write(u16(0)); out.write(u16(0x21))        // time / date（1980-01-01，足够合法）
            out.write(u32(crc)); out.write(u32(size)); out.write(u32(size))
            out.write(u16(name.size)); out.write(u16(e.extra.size))
            out.write(name); out.write(e.extra); out.write(e.data)
        }
        val cdStart = out.size()
        entries.forEachIndexed { i, e ->
            val name = e.name.toByteArray(Charsets.UTF_8)
            val stored = e.method == METHOD_STORED
            val crc = if (stored) crcOf(e.data) else 0L
            val size = if (stored) e.data.size.toLong() else 0L
            out.write(u32(0x02014b50L))                    // central directory header
            out.write(u16(20)); out.write(u16(20))         // version made by / needed
            out.write(u16(e.flags))
            out.write(u16(e.method))
            out.write(u16(0)); out.write(u16(0x21))
            out.write(u32(crc)); out.write(u32(size)); out.write(u32(size))
            out.write(u16(name.size)); out.write(u16(e.extra.size)); out.write(u16(0))
            out.write(u16(0)); out.write(u16(0)); out.write(u32(0))
            out.write(u32(localOffsets[i].toLong()))
            out.write(name); out.write(e.extra)
        }
        val cdSize = out.size() - cdStart
        out.write(u32(0x06054b50L))                        // EOCD
        out.write(u16(0)); out.write(u16(0))
        out.write(u16(entries.size)); out.write(u16(entries.size))
        out.write(u32(cdSize.toLong())); out.write(u32(cdStart.toLong()))
        out.write(u16(0))
        return out.toByteArray()
    }

    private fun crcOf(data: ByteArray): Long = CRC32().apply { update(data) }.value

    private fun u16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())

    private fun u32(v: Long) = byteArrayOf(
        (v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte(),
    )
}

