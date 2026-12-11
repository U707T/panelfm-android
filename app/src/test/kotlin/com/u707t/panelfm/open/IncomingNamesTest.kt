package com.u707t.panelfm.open

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 外部 `DISPLAY_NAME` 不可信：这里锁住「不逃出缓存目录 / 保留扩展名 / 不覆盖同名」三条底线。
 */
class IncomingNamesTest {

    @Test
    fun `路径分隔符只保留最后一段`() {
        assertEquals("evil.txt", sanitizeIncomingName("../evil.txt"))
        assertEquals("evil.txt", sanitizeIncomingName("..\\evil.txt"))
        assertEquals("a.txt", sanitizeIncomingName("/tmp/a.txt"))
    }

    @Test
    fun `Windows 非法字符被替换`() {
        assertEquals("a_b_c_.txt", sanitizeIncomingName("a:b?c*.txt"))
    }

    @Test
    fun `纯点号名字回退到时间戳`() {
        val name = sanitizeIncomingName("..")
        assertTrue("必须以 incoming- 开头：$name", name.startsWith("incoming-"))
    }

    @Test
    fun `超长名字按 UTF-8 字节截断但保留扩展名`() {
        val name = sanitizeIncomingName("a".repeat(400) + ".pdf")
        val bytes = name.toByteArray(Charsets.UTF_8).size
        assertTrue("字节数必须受限：$bytes", bytes <= 255)
        assertTrue("扩展名必须保留：$name", name.endsWith(".pdf"))
    }

    /**
     * 审计 🔵6：120 是**字符**数，121 个汉字截断后仍 363 字节，超过 ext4 `NAME_MAX = 255` 字节，
     * 接收必然 ENAMETOOLONG。现在按 UTF-8 字节截断，任何语言的名字都能落盘。
     */
    @Test
    fun `CJK 长名按字节截断后不超过 NAME_MAX`() {
        val cjk = "测试文件名".repeat(60) // 300 个汉字 = 900 字节
        val name = sanitizeIncomingName("$cjk.pdf")
        val bytes = name.toByteArray(Charsets.UTF_8).size
        assertTrue("CJK 名字的字节数必须 <= 200：$bytes", bytes <= 200)
        assertTrue("扩展名必须保留：$name", name.endsWith(".pdf"))
        assertTrue("不能截出半个汉字（替换符）", !name.contains('\uFFFD'))
        assertTrue("截断后仍是完整的前缀", cjk.startsWith(name.removeSuffix(".pdf")))
    }

    /** 追加冲突后缀「 (1)」之后仍要在 NAME_MAX 以内。 */
    @Test
    fun `长名加冲突后缀也不超字节上限`() {
        val dir = Files.createTempDirectory("incoming").toFile()
        val long = sanitizeIncomingName("测".repeat(200) + ".pdf")
        File(dir, long).writeText("old")
        val next = uniqueIncomingTarget(dir, long)
        assertTrue("冲突后缀后仍要 <= 255 字节", next.name.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(next.name.endsWith(".pdf"))
    }

    @Test
    fun `同名文件追加序号而不覆盖`() {
        val dir = Files.createTempDirectory("incoming").toFile()
        File(dir, "a.txt").writeText("old")

        val first = uniqueIncomingTarget(dir, "a.txt")
        assertEquals("a (1).txt", first.name)
        first.writeText("new")

        val second = uniqueIncomingTarget(dir, "a.txt")
        assertEquals("a (2).txt", second.name)
    }

    @Test
    fun `无扩展名文件也追加序号`() {
        val dir = Files.createTempDirectory("incoming").toFile()
        File(dir, "README").writeText("old")

        assertEquals("README (1)", uniqueIncomingTarget(dir, "README").name)
    }
}
