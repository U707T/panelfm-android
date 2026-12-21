package com.u707t.panelfm.core.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 重名编号规则（2026-12-22 审计 🟡：`AppContainer.uniqueChild` 生成 `name.ext (1)`）。
 *
 * 核心不变量：**序号插在扩展名之前**，产物仍是可识别的类型；目录（没有扩展名）保持 `dir (1)`。
 */
class UniqueChildNameTest {

    @Test
    fun `文件把序号插在扩展名之前`() {
        assertEquals("app (1).apk", numberedChildName("app.apk", 1))
        assertEquals("app (2).apk", numberedChildName("app.apk", 2))
        assertEquals("照片 (12).jpg", numberedChildName("照片.jpg", 12))
        assertEquals("a (1).TXT", numberedChildName("a.TXT", 1))
    }

    @Test
    fun `没有扩展名的目录保持 dir (1)`() {
        assertEquals("backup (1)", numberedChildName("backup", 1))
        assertEquals("相册 (3)", numberedChildName("相册", 3))
        assertEquals("README (1)", numberedChildName("README", 1))
    }

    @Test
    fun `隐藏文件不把点当成扩展名分隔`() {
        // `.nomedia` 的点在首位：不是「空名 + 扩展名」，否则会得到 " (1).nomedia"
        assertEquals(".nomedia (1)", numberedChildName(".nomedia", 1))
        assertEquals(".gitignore (1)", numberedChildName(".gitignore", 1))
    }

    @Test
    fun `末尾是点的名字按无扩展名处理`() {
        // 否则会生成 "name (1)." —— 末尾点在很多文件系统上还会被静默吃掉
        assertEquals("name. (1)", numberedChildName("name.", 1))
    }

    @Test
    fun `多段扩展名按最后一段拆 仍是可用文件`() {
        // 审计口径：a.tar.gz → a.tar (1).gz 可接受（.gz 类型不变）；
        // 旧实现 a.tar.gz (1) 的类型会变成 "gz (1)"，解压器直接不认。
        assertEquals("a.tar (1).gz", numberedChildName("a.tar.gz", 1))
        // 只按**最后一个**点拆（不做双扩展名合并）：结果是 photo.backup.tar (1).gz，类型仍是 .gz。
        assertEquals("photo.backup.tar (1).gz", numberedChildName("photo.backup.tar.gz", 1))
    }

    @Test
    fun `过长的尾段不当作扩展名`() {
        // 「.2024-12-22T13」这种是名字的一部分（13 字符 > 10），不是类型后缀：
        // 强行拆开会把日期挪到序号后面，用户更难认。
        assertEquals("backup.2024-12-22T13 (1)", numberedChildName("backup.2024-12-22T13", 1))
        // 长度正好 10 的尾段仍视为扩展名（边界取 ≤ 10）
        assertEquals("backup (1).2024-12-22", numberedChildName("backup.2024-12-22", 1))
        assertEquals("backup (1).abcdefghij", numberedChildName("backup.abcdefghij", 1))
    }

    @Test
    fun `尾段含路径分隔符时不当作扩展名`() {
        assertEquals("weird\\name/x (1)", numberedChildName("weird\\name/x", 1))
    }

    @Test
    fun `序号与扩展名之间的空格和括号保持 MT 口径`() {
        // MT 的行为是 "name (1)"，这里逐字符钉住，避免以后有人改成 "name(1)" 或 "name_1"
        assertEquals("dir (1)", numberedChildName("dir", 1))
        assertEquals("dir (10)", numberedChildName("dir", 10))
    }
}
