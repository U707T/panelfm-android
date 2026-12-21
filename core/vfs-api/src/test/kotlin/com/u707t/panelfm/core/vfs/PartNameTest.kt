package com.u707t.panelfm.core.vfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 临时名长度保护（审计 🔵5）。
 *
 * `.名字.panelfm.part` 会固定吃掉 14 字节，旧实现无脑拼接：可写文件名区间从
 * 255 字节被压到 241 字节（汉字只剩 80 个）。名字再长一点，本地落盘报
 * `ENAMETOOLONG`、远端创建临时件直接失败 —— 用户只看到「上传失败」。
 *
 * 现在超长时截断主体 + 补原名摘要：长度不再越界，且临时名仍是原名的**纯函数**
 * （断点续传 / 失败清理都靠这个名字反查），前缀相同的两个超长名也不会共用同一份 .part。
 */
class PartNameTest {

    private fun utf8(value: String) = value.toByteArray(Charsets.UTF_8).size

    @Test
    fun `短名字保持原来的临时名形状`() {
        assertEquals(".a.txt$PART_SUFFIX", partNameOf("a.txt"))
        assertEquals("a.txt$PART_SUFFIX", plainPartNameOf("a.txt"))
        assertEquals(".app.apk.abc123def456.part", atomicTempNameOf("app.apk", "abc123def456"))
    }

    @Test
    fun `超长ASCII名字被截断且不超过255字节`() {
        val name = "a".repeat(300) + ".bin"
        val part = partNameOf(name)
        assertTrue("临时名不能超过 255 字节：${utf8(part)}", utf8(part) <= MAX_FILE_NAME_BYTES)
        assertTrue("必须仍是隐藏的临时名：$part", part.startsWith(".") && part.endsWith(PART_SUFFIX))
        assertTrue("要保留可读前缀（便于用户在服务器上认出这是谁的半成品）：$part", part.startsWith(".aaa"))
    }

    @Test
    fun `超长中文名字按字节截断且不切断字符`() {
        val name = "中文名字".repeat(30) + ".mkv"          // 120 个汉字 + 后缀 → 远超 255 字节
        val part = partNameOf(name)
        assertTrue("临时名不能超过 255 字节：${utf8(part)}", utf8(part) <= MAX_FILE_NAME_BYTES)
        // 截断点必须落在码点边界：重新编码后仍是合法字符串，且没有替换字符
        assertTrue("不能出现半个汉字：$part", !part.contains('\uFFFD'))
        assertTrue("必须仍是临时名：$part", part.startsWith(".") && part.endsWith(PART_SUFFIX))
    }

    @Test
    fun `超长名字的临时名仍然唯一且可复现`() {
        val prefix = "x".repeat(280)
        val a = partNameOf("${prefix}-a.bin")
        val b = partNameOf("${prefix}-b.bin")
        assertNotEquals("前缀相同的两个超长名不能共用同一份临时件", a, b)
        assertEquals("同一个目标名必须每次算出同一个临时名（续传要按名字 stat）", a, partNameOf("${prefix}-a.bin"))
        assertTrue("两边的临时名都要在长度上限内", utf8(a) <= MAX_FILE_NAME_BYTES && utf8(b) <= MAX_FILE_NAME_BYTES)
    }

    @Test
    fun `原子写临时名超长时保留唯一后缀`() {
        val suffix = "0123456789ab"
        val part = atomicTempNameOf("y".repeat(300) + ".apk", suffix)
        assertTrue("临时名不能超过 255 字节：${utf8(part)}", utf8(part) <= MAX_FILE_NAME_BYTES)
        assertTrue("随机后缀必须保留（并发导出不能互相覆盖）：$part", part.endsWith(".$suffix.part"))
        assertNotEquals(part, atomicTempNameOf("y".repeat(300) + ".apk", "ba9876543210"))
    }

    @Test
    fun `不带点的降级档同样受长度保护`() {
        val part = plainPartNameOf("z".repeat(300) + ".bin")
        assertTrue("临时名不能超过 255 字节：${utf8(part)}", utf8(part) <= MAX_FILE_NAME_BYTES)
        assertTrue("降级档不能带前导点：$part", !part.startsWith(".") && part.endsWith(PART_SUFFIX))
    }
}
