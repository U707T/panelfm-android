package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 批量重命名：MT 表达式 + 查找/替换（0x7f0c0099） */
class BatchRenameTest {

    private fun item(name: String, modified: Long = 1_700_000_000_000L) = FileMetadata(
        uri = VfsUri.of("local", "emulated", "/tmp/$name"),
        name = name,
        isDirectory = false,
        size = 10,
        lastModified = modified,
    )

    @Test
    fun `表达式 P 与 S`() {
        assertEquals("photo", BatchRename.newName("{P}", item("photo.jpg"), 0))
        assertEquals(".jpg", BatchRename.newName("{S}", item("photo.jpg"), 0))
        assertEquals("photo.jpg", BatchRename.newName("{P}{S}", item("photo.jpg"), 0))
    }

    @Test
    fun `序号 N 不补零`() {
        assertEquals("a1", BatchRename.newName("a{1}", item("x.txt"), 0))
        assertEquals("a3", BatchRename.newName("a{1}", item("x.txt"), 2))
    }

    @Test
    fun `补零 zN 与 MT 文档一致（z8 得到 08 09 10 11）`() {
        // MT 0x7f1105bc 原文：{z8} 重命名会得到 08、09、10、11…
        assertEquals("08", BatchRename.newName("{z8}", item("x.txt"), 0))
        assertEquals("09", BatchRename.newName("{z8}", item("x.txt"), 1))
        assertEquals("10", BatchRename.newName("{z8}", item("x.txt"), 2))
        assertEquals("11", BatchRename.newName("{z8}", item("x.txt"), 3))
        // 补零宽度至少 2 位
        assertEquals("a01", BatchRename.newName("a{z1}", item("x.txt"), 0))
        // 起始值本身位数更多时按位数补
        assertEquals("a100", BatchRename.newName("a{z100}", item("x.txt"), 0))
    }

    @Test
    fun `序号溢出不会绕成负数`() {
        // {2147483647} + 序号 5 旧实现会 Int 溢出成负数，名字变 "-2147483642"
        val name = BatchRename.newName("{2147483647}", item("x.txt"), 5)
        assertFalse(name.startsWith("-"))
    }

    @Test
    fun `序号占位符畸形括号保持原文且不抛异常`() {
        assertEquals("x1y", BatchRename.newName("x{1}y", item("a.txt"), 0))
        assertEquals("x08y", BatchRename.newName("x{z8}y", item("a.txt"), 0))
        assertEquals("x{1y", BatchRename.newName("x{1y", item("a.txt"), 0))
        assertEquals("x}1{y", BatchRename.newName("x}1{y", item("a.txt"), 0))
        assertEquals("x{z}y", BatchRename.newName("x{z}y", item("a.txt"), 0))
    }

    @Test
    fun `序号占位符可与普通文本混合扫描`() {
        assertEquals("pre08-mid3-post", BatchRename.newName("pre{z8}-mid{3}-post", item("a.txt"), 0))
        assertEquals("pre09-mid4-post", BatchRename.newName("pre{z8}-mid{3}-post", item("a.txt"), 1))
    }

    @Test
    fun `查找替换 纯文本`() {
        // 表达式保持原名，再替换 IMG -> PIC
        val out = BatchRename.newName("{P}{S}", item("IMG_001.jpg"), 0, find = "IMG", replace = "PIC")
        assertEquals("PIC_001.jpg", out)
    }

    @Test
    fun `查找替换 正则`() {
        val out = BatchRename.newName(
            "{P}{S}", item("IMG_001.jpg"), 0,
            find = """_(\d+)""", replace = "-$1", useRegex = true,
        )
        assertEquals("IMG-001.jpg", out)
    }

    @Test
    fun `查找为空时只走表达式（MT 原文：不使用替换功能请将查找内容留空）`() {
        val out = BatchRename.newName("{P}", item("a.txt"), 0, find = "", replace = "XXX")
        assertEquals("a", out)
    }

    @Test
    fun `非法正则不抛异常且保持表达式结果`() {
        val out = BatchRename.newName("{P}{S}", item("a.txt"), 0, find = "([", replace = "x", useRegex = true)
        assertEquals("a.txt", out)
    }

    @Test
    fun `离谱的修改时间不会把预览炸掉`() {
        // SMB / FTP / S3 可能给出荒谬的时间戳；格式化在**组合期**跑过，旧实现没有兜底
        val nasty = listOf(Long.MAX_VALUE, 253402300800000L /* 公元 10000 年 */, -1L, 0L)
        nasty.forEach { ts ->
            val name = BatchRename.newName("{P}_{T}{S}", item("a.txt", modified = ts), 0)
            assertTrue("时间戳 $ts 生成了空名字", name.isNotBlank())
        }
    }

    @Test
    fun `重名检测`() {
        val items = listOf(item("a.txt"), item("b.txt"))
        assertFalse(BatchRename.hasConflict(items, "{P}{S}"))
        // 全部改成同一个名字 → 冲突
        assertTrue(BatchRename.hasConflict(items, "same"))
    }

    @Test
    fun `预览只取前 N 项`() {
        val items = (1..20).map { item("f$it.txt") }
        assertEquals(8, BatchRename.preview(items, "{P}").size)
        assertEquals(BatchRename.PREVIEW_LIMIT, BatchRename.plan(items, "{P}", "", "", false).preview.size)
    }

    @Test
    fun `previewRows 只算前 limit 项（对话框每敲一个字的成本必须是常量）`() {
        val items = (1..5000).map { item("f$it.txt") }
        val rows = BatchRename.previewRows(items, "x{z3}{S}", "", "", false)
        assertEquals(BatchRename.PREVIEW_LIMIT, rows.size)
        // 序号按原始下标算（第 3 行 index=2 → {z3} 从 3 起 → 05），说明取的是前 N 项而不是随机抽样
        assertEquals("x05.txt", rows[2].new)
    }

    @Test
    fun `plan exposes internal duplicates but allows identical names in different parents`() {
        val a = item("a.txt")
        val b = item("b.txt")
        val colliding = BatchRename.plan(listOf(a, b), "same", "", "", false).entries
        assertEquals(2, colliding.size)
        assertEquals(setOf(VfsUri.parse("local://emulated/tmp/same")), BatchRename.duplicateTargets(colliding))
        val elsewhere = b.copy(uri = VfsUri.parse("local://emulated/other/b.txt"))
        assertFalse(BatchRename.hasConflict(listOf(a, elsewhere), "same"))
    }

    @Test
    fun `默认表达式等于原名时明确标成未改变`() {
        val items = listOf(item("a.txt"), item("b.txt"), item("c.txt"))
        val plan = BatchRename.plan(items, "{P}{S}", "", "", false)
        assertTrue(plan.isEmpty)
        assertEquals(3, plan.unchanged)
        assertEquals(0, plan.invalid.size)
        assertTrue(plan.preview.all { it.note == "未改变" })
    }

    @Test
    fun `非法名字不进计划并给出原因`() {
        // 批量入口原本完全不校验：表达式写 ../ 就能把文件挪出当前目录
        listOf("../{P}{S}", "{P}/{S}", "..", "a\\b").forEach { expr ->
            val plan = BatchRename.plan(listOf(item("a.txt")), expr, "", "", false)
            assertTrue("表达式 $expr 不该产生条目", plan.isEmpty)
            assertEquals(1, plan.invalid.size)
            assertTrue(plan.invalid.first().reason.isNotBlank())
        }
        // 查找替换把名字整个清空 → 名字为空，同样拦下（不是静默跳过）
        val emptied = BatchRename.plan(listOf(item("a.txt")), "{P}{S}", find = "a.txt", replace = "")
        assertTrue(emptied.isEmpty)
        assertEquals("名字为空", emptied.invalid.single().reason)
    }

    @Test
    fun `正常名字不报错`() {
        assertNull(BatchRename.invalidNameReason("a b.txt"))
        assertNull(BatchRename.invalidNameReason("中文 名称（1）.jpg"))
        assertEquals("名字为空", BatchRename.invalidNameReason(""))
        assertEquals("名字不能是 . 或 ..", BatchRename.invalidNameReason(".."))
        assertEquals("名字不能包含 /", BatchRename.invalidNameReason("a/b"))
        assertEquals("名字不能包含 \\", BatchRename.invalidNameReason("a\\b"))
    }

    @Test
    fun `压缩包内条目的目标仍在同一层包内路径`() {
        val host = VfsUri.of("local", "emulated", "/tmp/a.zip")
        val inner = FileMetadata(
            uri = VfsUri.parse("archive://zip/${VfsUri.encodeHost(host.toString())}!/dir/x.txt"),
            name = "x.txt",
            isDirectory = false,
            lastModified = 1_700_000_000_000L,
        )
        val plan = BatchRename.plan(listOf(inner), "{P}_n{S}", "", "", false)
        val target = plan.entries.single().target
        assertEquals("archive", target.scheme)
        assertTrue(target.path, target.path.endsWith("!/dir/x_n.txt"))
    }

    @Test
    fun `轮转改名不被误判成目标占用`() = runBlocking {
        // 1 / 2 / 3 → 2 / 3 / 4：目标 2、3 正是本批的源，两步法会先把它们挪走
        val items = listOf(item("1"), item("2"), item("3"))
        val plan = BatchRename.plan(items, "{2}", "", "", false)
        assertEquals(listOf("2", "3", "4"), plan.entries.map { it.newName })
        // 目录里 2、3 都真实存在，但它们是本批的源 → 不算占用
        assertEquals(emptyList<String>(), BatchRename.occupiedTargets(plan.entries) { it.target.name != "4" })
        // 真正的外部占用要拦下
        assertEquals(listOf("4"), BatchRename.occupiedTargets(plan.entries) { it.target.name == "4" })
    }

    @Test
    fun `两步法的临时名唯一且带内部前缀`() {
        val names = (0 until 8).map { BatchRename.tempName(it, 1_700_000_000_000L) }
        assertEquals(names.size, names.toSet().size)
        assertTrue(names.all { it.startsWith(".panelfm-rename-") })
        // 不与普通文件名撞车（隐藏文件不会被列表展示，也就不会闪一下）
        assertTrue(names.all { it.startsWith(".") })
    }

    // ---- 原名里的花括号不能被当成模板（审计 fix-browser2 🟡1） -------------------
    //
    // 旧实现先在表达式上替换 {P}/{S}/{T}，再对**整串（已含原名）**跑序号扫描，
    // 于是 `报告{1}.txt` + `{P}{S}` 在 index=1 时会变成 `报告2.txt`（序号吞掉了名字里的 {1}）。

    @Test
    fun `原名里的序号占位符不会被替换（表达式 P S 必须原样保留）`() {
        val target = item("报告{1}.txt")
        assertEquals("报告{1}.txt", BatchRename.newName("{P}{S}", target, 0))
        // index 参与时也一样：名字里的 {1} 不是模板，不会变成 2 / 3
        assertEquals("报告{1}.txt", BatchRename.newName("{P}{S}", target, 1))
        val plan = BatchRename.plan(listOf(target), "{P}{S}", "", "", false)
        assertTrue("原名里的 {1} 被当成模板消费了：${plan.entries.map { it.newName }}", plan.isEmpty)
        assertEquals(1, plan.unchanged)
        assertEquals(0, plan.invalid.size)
    }

    @Test
    fun `原名里的时间占位符不会被替换成时间戳`() {
        assertEquals("a{T}.jpg", BatchRename.newName("{P}{S}", item("a{T}.jpg"), 0))
        val plan = BatchRename.plan(listOf(item("a{T}.jpg")), "{P}{S}", "", "", false)
        assertTrue(plan.isEmpty)
        assertEquals(1, plan.unchanged)
    }

    @Test
    fun `原名里的序号占位符不会被替换（含补零形式）`() {
        assertEquals("x{z8}y.txt", BatchRename.newName("{P}{S}", item("x{z8}y.txt"), 7))
        assertEquals("x{8}y.txt", BatchRename.newName("{P}{S}", item("x{8}y.txt"), 7))
    }

    @Test
    fun `表达式模板与原名里的花括号互不干扰`() {
        // 表达式侧 {P}/{S} 正常展开，原名里的 {1} 仍是字面量
        assertEquals("报告{1}_备份.txt", BatchRename.newName("{P}_备份{S}", item("报告{1}.txt"), 0))
        // 回归：单遍扫描不能把表达式里的序号一起变成字面量
        assertEquals("报告{1}3.txt", BatchRename.newName("{P}{1}{S}", item("报告{1}.txt"), 2))
        // {1} → 1（下标 0），{z8} → 08（补零到 2 位）
        assertEquals("108", BatchRename.newName("{1}{z8}", item("x.txt"), 0))
        // 混合场景：名字里的 {T} + 表达式里的 {T} —— 只有表达式那个展开
        val stamp = BatchRename.newName("{T}", item("a{T}.txt"), 0)
        assertEquals("a{T}_$stamp.txt", BatchRename.newName("{P}_{T}{S}", item("a{T}.txt"), 0))
    }
}
