package com.u707t.panelfm.core.apk

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 畸形清单的边界校验（旧实现的三个坑，各自钉一条）：
 *
 *  1. `headerSize + 4 * count` 用 Int 算 —— `count = 0x4000_0002` 时 `4 * count` 回绕成 8，
 *     检查通过后 `ArrayList(count)` 按 10 亿容量分配 → `OutOfMemoryError`（message 是 null）；
 *  2. `stringsStart + rel` 直接当下标 —— `u8(b, p)` 抛裸的 `ArrayIndexOutOfBoundsException`；
 *  3. 属性区 `16 + attrStart + count * attrSize` 不校验 —— 同上。
 *
 * 现在统一抛 `IllegalArgumentException("清单结构异常：…")`，对话框才有可行动的信息。
 * 注意：这些用例本身就是"不 OOM"的回归 —— 真的 OOM 时 `IllegalArgumentException` 断言会失败。
 */
class AxmlMalformedTest {

    private companion object {
        const val TYPE_STRING_POOL = 0x0001
        const val TYPE_START_ELEMENT = 0x0102
    }

    private fun manifest(): ByteArray = Fixtures.baseManifest.copyOf()

    /** 按块类型找块起点（返回的是整份 AXML 内的偏移；块内偏移相对块起点） */
    private fun chunkOffset(bytes: ByteArray, type: Int): Int {
        var off = 8
        while (off + 8 <= bytes.size) {
            val size = u32(bytes, off + 4)
            if (size < 8) break
            if (u16(bytes, off) == type) return off
            off += size
        }
        error("测试夹具里没有块 type=0x${type.toString(16)}")
    }

    /** 解析必须被拒，且消息带统一前缀与具体原因 */
    private fun assertMalformed(bytes: ByteArray, vararg expected: String) {
        try {
            // 走完整读取路径：字符串池 + 元素 + 属性都会被执行
            ApkManifestReader.parse(bytes)
            fail("畸形清单应当被拒绝")
        } catch (t: IllegalArgumentException) {
            val message = t.message.orEmpty()
            assertTrue("消息必须带统一前缀：$message", message.startsWith("清单结构异常："))
            expected.forEach { assertTrue("消息应包含「$it」：$message", message.contains(it)) }
        }
    }

    @Test
    fun `字符串池 count 溢出不再按十亿容量分配（长度用 Long 算）`() {
        val bytes = manifest()
        val pool = chunkOffset(bytes, TYPE_STRING_POOL)
        // 4 * 0x4000_0002 在 Int 里是 8 → 旧检查 `headerSize + 8 <= pool.size` 会通过
        putU32(bytes, pool + 8, 0x4000_0002)
        assertMalformed(bytes, "字符串池索引越界", "count=")
    }

    @Test
    fun `字符串池 count 略微超出块大小也会被拒`() {
        val bytes = manifest()
        val pool = chunkOffset(bytes, TYPE_STRING_POOL)
        putU32(bytes, pool + 8, 4096)
        assertMalformed(bytes, "字符串池索引越界")
    }

    @Test
    fun `stringsStart 超出字符串池时报偏移异常`() {
        val bytes = manifest()
        val pool = chunkOffset(bytes, TYPE_STRING_POOL)
        val poolSize = u32(bytes, pool + 4)
        putU32(bytes, pool + 20, poolSize + 64)
        assertMalformed(bytes, "字符串池数据区偏移异常", "stringsStart=")
    }

    @Test
    fun `单条字符串的相对偏移越界时抛出可读异常`() {
        val bytes = manifest()
        val pool = chunkOffset(bytes, TYPE_STRING_POOL)
        val headerSize = u16(bytes, pool + 2)
        putU32(bytes, pool + headerSize, 0x7FFF_FFF0)
        assertMalformed(bytes, "字符串 0", "越界")
    }

    @Test
    fun `开始元素的属性区越界会被拦在 elements 阶段`() {
        val bytes = manifest()
        val element = chunkOffset(bytes, TYPE_START_ELEMENT)
        // attributeCount 从 1 改成 65535：attributeBase + count * attributeSize 冲出块尾
        putU16(bytes, element + 28, 0xFFFF)
        assertMalformed(bytes, "开始元素属性区越界", "count=65535")
    }

    @Test
    fun `attributeStart 指到块外也会被拦（旧实现直接抛下标越界）`() {
        val bytes = manifest()
        val element = chunkOffset(bytes, TYPE_START_ELEMENT)
        putU16(bytes, element + 24, 0xFFF0)
        assertMalformed(bytes, "开始元素属性区越界", "attributeStart=")
    }

    @Test
    fun `块大小为零或越界时报 AXML 块越界或块大小异常`() {
        val truncatedSize = manifest()
        val poolZero = chunkOffset(truncatedSize, TYPE_STRING_POOL)
        putU32(truncatedSize, poolZero + 4, 0)
        assertMalformed(truncatedSize, "块大小异常")

        val overrun = manifest()
        val pool = chunkOffset(overrun, TYPE_STRING_POOL)
        putU32(overrun, pool + 4, overrun.size + 1024)
        assertMalformed(overrun, "AXML 块越界")
    }

    @Test
    fun `不是 AXML 与过短输入都抛可读异常`() {
        assertMalformed(ByteArray(64) { (it * 7).toByte() }, "不是 AXML")
        assertMalformed(ByteArray(4) { 3 }, "XML 头", "越界")
    }
}
