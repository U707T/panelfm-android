package com.u707t.panelfm.ui.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 压缩包内条目路径推导 + 加载失败是否保留列表：两条都是**纯字符串逻辑**
 * （见 BrowserPureLogic.kt，之所以抽出来就是为了能被这里直接钉住）。
 *
 * 背景（🟡1）：旧实现用「执行那一刻的窗格路径 + item.name」反推条目名，
 * 而 `archiveEditor()` 里的 `container.openArchive()` 是 suspend（远程包可能整包重下），
 * 这期间列表仍可点、可导航 —— 用户在 `/b` 里选中屏幕上那行 `/a/file.txt` 按删除，
 * 实际删掉的是 `/b/file.txt`（同名条目 = 删错数据）。
 */
class BrowserPureLogicTest {

    /**
     * 真机形态：宿主压缩包 URI 被 `VfsUri.encodeHost` 编成一串。
     * ⚠️ 这些函数吃的是 **`VfsUri.path`**（`"/<encoded host>!/inner"`，不含 `archive://zip` 前缀），
     * 与 `ArchiveVfs.parseInner` / `parseEncodedHost` 完全同一口径。
     */
    private val hostPath = "/local%3A%2F%2Femulated%2F%2FDownload%2Fx.zip"

    private fun archivePath(inner: String) = "$hostPath!/$inner"

    @Test
    fun `条目路径只依赖条目自身 URI`() {
        // 同一个条目，不论用户此刻在包内哪个目录，推导结果都一样 ——
        // 函数签名里根本没有「当前窗格路径」这个入参，这就是修复本身。
        val item = archivePath("a/file.txt")
        assertEquals("a/file.txt", archiveEntryPathOf(item))
        assertEquals("a/file.txt", archiveEntryPathOf(item))
    }

    @Test
    fun `同名条目在不同目录不会互相串位`() {
        // 旧实现：窗格在 /b 时，选中列表里的 /a/file.txt 会算出 "b/file.txt"
        val a = archiveEntryPathOf(archivePath("a/file.txt"))
        val b = archiveEntryPathOf(archivePath("b/file.txt"))
        assertEquals("a/file.txt", a)
        assertEquals("b/file.txt", b)
    }

    @Test
    fun `深层目录与包根的条目都按完整条目名给出`() {
        assertEquals("x/y/z.bin", archiveEntryPathOf(archivePath("x/y/z.bin")))
        assertEquals("root.txt", archiveEntryPathOf(archivePath("root.txt")))
        // 目录条目（URI 末尾带 / 或条目名带尾斜杠）也要归一化
        assertEquals("dir/sub", archiveEntryPathOf(archivePath("dir/sub/")))
    }

    @Test
    fun `不是压缩包路径时给出空串而不是猜一个名字`() {
        // item.name 猜测会让写操作删到包里同名的根条目 —— 宁可空串（调用方跳过并提示）
        assertEquals("", archiveEntryPathOf("local://emulated/Download/a/file.txt"))
        assertEquals("", archiveEntryPathOf(""))
    }

    @Test
    fun `包内路径解析与 ArchiveVfs parseInner 同规则`() {
        // 与 com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseInner 对齐的固定期望值
        // （那边写着 `path.substring(idx + 2).trim('/')`；若分隔约定变化，两处一起改）
        assertEquals("a/b", archiveInnerPathOf(archivePath("a/b")))
        assertEquals("a/b", archiveInnerPathOf(archivePath("/a/b/")))
        assertEquals("", archiveInnerPathOf("$hostPath!/"))
        assertEquals("", archiveInnerPathOf(hostPath))
    }

    @Test
    fun `宿主编码串提取`() {
        assertEquals("local%3A%2F%2Femulated%2F%2FDownload%2Fx.zip", archiveEncodedHostOf(archivePath("a")))
        assertNull(archiveEncodedHostOf("/!/"))
        // 只有宿主、没有 `!/`：整段就是宿主（与 ArchiveVfs.parseEncodedHost 同口径）
        assertEquals("local%3A%2F%2Femulated%2F%2FDownload%2Fx.zip", archiveEncodedHostOf(hostPath))
    }

    @Test
    fun `同一个包内换目录仍算同一个包`() {
        assertTrue(
            sameArchiveLocation(
                "archive", archivePath("b"),
                "archive", archivePath("a/deep"),
            )
        )
    }

    @Test
    fun `同目录判断覆盖本机、网络、压缩包与连接身份`() {
        assertTrue(
            samePaneDirectory(
                "local", "emulated", "/Download", null,
                "local", "emulated", "/Download/", null,
            )
        )
        assertTrue(
            samePaneDirectory(
                "sftp", "nas:22", "/home/u", 3L,
                "sftp", "nas:22", "/home/u/", null,
            )
        )
        assertTrue(
            samePaneDirectory(
                "archive", "zip", archivePath("dir"), null,
                "archive", "zip", archivePath("dir/"), null,
            )
        )
        assertFalse(
            samePaneDirectory(
                "sftp", "nas:22", "/home/u", 3L,
                "sftp", "nas:22", "/home/u", 7L,
            )
        )
        assertFalse(
            samePaneDirectory(
                "local", "emulated", "/Download", null,
                "local", "emulated", "/Music", null,
            )
        )
        assertFalse(
            samePaneDirectory(
                "archive", "zip", archivePath("a"), null,
                "archive", "zip", archivePath("b"), null,
            )
        )
    }

    @Test
    fun `切到另一个包或切出压缩包都不再是同一个包`() {
        val otherHost = "/local%3A%2F%2Femulated%2F%2FDownload%2Fy.zip"
        assertFalse(
            sameArchiveLocation(
                "archive", "$otherHost!/a",
                "archive", archivePath("a"),
            )
        )
        assertFalse(sameArchiveLocation("local", "/Download/x.zip", "archive", archivePath("a")))
        assertFalse(sameArchiveLocation("archive", archivePath("a"), "local", "/Download/x.zip"))
    }

    @Test
    fun `同一目录刷新失败要保留列表`() {
        val key = "local://emulated//Download"
        assertTrue(keepsListingOnLoadFailure(key, key, null, null))
        // 同一条连接（含「有一侧未知」）都算同一目录
        assertTrue(keepsListingOnLoadFailure(key, key, 7L, 7L))
        assertTrue(keepsListingOnLoadFailure(key, key, null, 7L))
    }

    @Test
    fun `换目录失败与从未加载过都不保留`() {
        assertFalse(keepsListingOnLoadFailure("local://emulated//Download", "local://emulated//DCIM", null, null))
        // loadedUri == null（第一次加载就失败）：没有可保留的内容
        assertFalse(keepsListingOnLoadFailure(null, "local://emulated//Download", null, null))
    }

    @Test
    fun `同主机两个账号不能互相保留列表`() {
        // `VfsUris.stripped` 去掉了 ?c=：A 账号的列表不能留在 B 账号的窗格里
        val key = "dav://nas:5244/dav"
        assertFalse(keepsListingOnLoadFailure(key, key, 1L, 2L))
    }

    // ---------------------------------------------------------------- 活动标签下标映射（P1）

    @Test
    fun `活动下标按原始 tab_index 映射到紧凑列表`() {
        // 3 个标签、第 0 个不可达 → restored 只剩 2 项；库说 active=2 → 应落在紧凑下标 1
        assertEquals(1, resolveActiveIndex(listOf(1, 2), 2))
        // 全部可达：原样对应
        assertEquals(0, resolveActiveIndex(listOf(0, 1, 2), 0))
        assertEquals(2, resolveActiveIndex(listOf(0, 1, 2), 2))
        // 首尾被跳过：只剩中间那条时，库说 0（首）和 2（尾）都落到同一项
        assertEquals(0, resolveActiveIndex(listOf(1), 0))
        assertEquals(0, resolveActiveIndex(listOf(1), 2))
    }

    @Test
    fun `库里的活动标签本身不可达时落到最近的前一条`() {
        // 库里 active = 1，但 tab_index=1 那条本轮不可达（列表是 [0,2]）
        assertEquals(0, resolveActiveIndex(listOf(0, 2), 1))
        // 越过末尾 → 最后一条（位置语义：至少在列表尾端附近）
        assertEquals(1, resolveActiveIndex(listOf(0, 2), 9))
    }

    @Test
    fun `库值为 null 或越界时给出可回落的结果`() {
        assertEquals(-1, resolveActiveIndex(listOf(0, 1), null))
        assertEquals(-1, resolveActiveIndex(emptyList(), 0))
        // 下标比所有存活项都小（记录的是已被删掉的最前面那条）→ 0
        assertEquals(0, resolveActiveIndex(listOf(3, 4), 0))
    }

    // ---------------------------------------------------------------- 先入队、再提示（审计 🟡1）

    @Test
    fun `入队返回值到 UI 结论的映射`() {
        assertEquals(EnqueueUiOutcome.Queued, enqueueUiOutcome(accepted = true, merged = false))
        assertEquals(EnqueueUiOutcome.Merged, enqueueUiOutcome(accepted = true, merged = true))
        // 引擎门禁拒绝（「仅 Wi-Fi」）：调用方不许再补「已开始」
        assertEquals(EnqueueUiOutcome.Rejected, enqueueUiOutcome(accepted = false, merged = false))
    }

    @Test
    fun `只有真的建了任务才提示已开始且保留数量与目标`() {
        assertEquals("复制 3 项 → /sdcard/Download", enqueueStartedMessage(EnqueueUiOutcome.Queued, "复制", 3, "/sdcard/Download"))
        assertEquals("移动 1 项 → dav://nas:5244/dav", enqueueStartedMessage(EnqueueUiOutcome.Queued, "移动", 1, "dav://nas:5244/dav"))
        // 被拒绝：入队层已经弹过原因，这里再说「复制 N 项」就是自相矛盾
        assertNull(enqueueStartedMessage(EnqueueUiOutcome.Rejected, "复制", 3, "/sdcard/Download"))
        // 已合并：不能盖掉入队层的「已合并到进行中的任务」
        assertNull(enqueueStartedMessage(EnqueueUiOutcome.Merged, "复制", 3, "/sdcard/Download"))
        // 空间告警：确认框本身就是提示，任务还没建
        assertNull(enqueueStartedMessage(EnqueueUiOutcome.SpaceWarn, "复制", 3, "/sdcard/Download"))
    }

    @Test
    fun `被拒绝与空间告警都保留选择集`() {
        assertTrue(clearsSelectionAfterEnqueue(EnqueueUiOutcome.Queued))
        // 合并进既有任务 = 任务确实存在，选择集可以收
        assertTrue(clearsSelectionAfterEnqueue(EnqueueUiOutcome.Merged))
        assertFalse(clearsSelectionAfterEnqueue(EnqueueUiOutcome.Rejected))
        // 用户可能点「取消」，也可能去别的目标重试：选择集必须还在
        assertFalse(clearsSelectionAfterEnqueue(EnqueueUiOutcome.SpaceWarn))
    }

    // ---------------------------------------------------------------- 细化搜索的派生过滤（审计 🟡2）

    private val names: (String) -> String = { it }
    private val contains: (String, String) -> Boolean = { name, q -> name.contains(q, ignoreCase = true) }

    @Test
    fun `细化关键字对后续到达的批次同样生效`() {
        // 旧实现只对「点确认那一刻」的列表 filter 一次：next batch 一来，条件就失效了
        val first = refineResults(listOf("a.jpg", "b.png"), "jpg", names, contains)
        assertEquals(listOf("a.jpg"), first)
        val second = refineResults(listOf("a.jpg", "b.png", "c.jpg"), "jpg", names, contains)
        assertEquals(listOf("a.jpg", "c.jpg"), second)
    }

    @Test
    fun `没有结果或没有关键字时按原样给出`() {
        // 还没有搜索结果：保持 null，不伪造一个空列表（对话框据此决定是否显示）
        assertNull(refineResults(null, "jpg", names, contains))
        // 关键字为空 = 不筛（与目录过滤同口径：空白就是「不筛」）
        assertEquals(listOf("a.jpg", "b.png"), refineResults(listOf("a.jpg", "b.png"), "", names, contains))
        assertEquals(listOf("a.jpg", "b.png"), refineResults(listOf("a.jpg", "b.png"), "   ", names, contains))
        assertEquals(emptyList<String>(), refineResults(emptyList<String>(), "jpg", names, contains))
    }

    @Test
    fun `细化关键字是替换而不是累积`() {
        // 复核 🟡2：关键字每次都对**全量**结果筛一遍 —— 同一关键字重复应用必须幂等，
        // 否则「二次细化」会越筛越窄（用户在对话框里看到 0 条却不知道为什么）。
        val all = listOf("a.jpg", "b.png", "c.jpg", "d.JPG")
        val once = refineResults(all, "jpg", names, contains)
        assertEquals(listOf("a.jpg", "c.jpg", "d.JPG"), once)
        assertEquals(once, refineResults(once, "jpg", names, contains))
        // 换关键字 = 换条件重筛（不是在上一次结果里再筛）
        assertEquals(listOf("b.png"), refineResults(all, "png", names, contains))
    }

    // ---------------------------------------------------------------- 菜单文案 / 滚动记忆（🔵3、🔵4）

    @Test
    fun `多选时打开方式文案说明只对第一项生效`() {
        assertEquals("打开方式…", openWithMenuLabel(1))
        assertEquals("打开方式（仅第一项）…", openWithMenuLabel(2))
        assertEquals("打开方式（仅第一项）…", openWithMenuLabel(9))
    }

    @Test
    fun `过滤期间不写回滚动记忆`() {
        // 过滤中列表下标是「过滤后」的口径：写回去会把真实位置擦成 0（审计 🔵4）
        assertFalse(shouldWriteScrollMemory(filtered = true))
        assertTrue(shouldWriteScrollMemory(filtered = false))
    }

    // ---------------------------------------------------------------- 删除结果文案（回收站 / 直删）

    private fun summary(
        trashed: Int = 0,
        rejected: Int = 0,
        cleanupFailed: Int = 0,
        noSpace: Int = 0,
        reason: String? = null,
        fastDelete: Boolean = false,
        remoteOnlyCount: Int = 0,
        sourceCount: Int = trashed + remoteOnlyCount,
    ) = trashDeleteSummary(
        trashed = trashed,
        trashRejected = rejected,
        trashCleanupFailed = cleanupFailed,
        trashNoSpace = noSpace,
        noSpaceReason = reason,
        fastDelete = fastDelete,
        remoteOnlyCount = remoteOnlyCount,
        sourceCount = sourceCount,
    )

    @Test
    fun `空间不足要报出原因而不是「已移入回收站 0 项」`() {
        // 审计 🟡：旧实现落在「已移入回收站 0 项（可还原）」，用户既不知原因也不知是哪一项
        val msg = summary(trashed = 0, noSpace = 1, reason = "空间不足：movie.iso（需要 3.0 GB，剩余 12 MB）")
        assertTrue(msg, msg.contains("未能移动"))
        assertTrue(msg, msg.contains("movie.iso"))
        assertFalse("不能只说『0 项』", msg == "已移入回收站 0 项（可还原）")
        // 没有具体原因时也要给出可读的兜底
        assertEquals(
            "已移入回收站 2 项（1 项未能移动：回收站所在卷空间不足）",
            summary(trashed = 2, noSpace = 1),
        )
    }

    @Test
    fun `归属拒绝与源清理不完整的优先级高于空间不足`() {
        // 拒绝最危险，必须先说明；空间不足的计数这时让位（不丢，只是不抢话）
        val rejected = summary(trashed = 1, rejected = 2, noSpace = 3, reason = "x")
        assertTrue(rejected, rejected.contains("包含回收站目录"))
        val cleanup = summary(trashed = 1, cleanupFailed = 1, noSpace = 3, reason = "x")
        assertTrue(cleanup, cleanup.contains("源清理不完整"))
    }

    @Test
    fun `日常成功路径的文案保持不变`() {
        assertEquals("已移入回收站 3 项（可还原）", summary(trashed = 3, remoteOnlyCount = 0))
        assertEquals("已极速删除 4 项", summary(fastDelete = true, sourceCount = 4))
        assertEquals("已删除 2 项", summary(trashed = 0, remoteOnlyCount = 2))
        assertEquals(
            "已删除 5 项（其中 2 项移入回收站）",
            summary(trashed = 2, remoteOnlyCount = 3, sourceCount = 5),
        )
    }

    // ---------------------------------------------------------------- 搜索可见性 / 文案（审计 🟡）

    @Test
    fun `有结果就该能从菜单重开，对话框开着时不重复给入口`() {
        // 旧实现返回浏览页后结果已随页面销毁丢失，菜单里那一行根本不出现（这就是「空承诺」）
        assertTrue(searchMenuVisible(hasResults = true, dialogOpen = false))
        assertFalse(searchMenuVisible(hasResults = true, dialogOpen = true))
        assertFalse(searchMenuVisible(hasResults = false, dialogOpen = false))
    }

    @Test
    fun `菜单文案与计数同源且标明搜索中`() {
        assertEquals("搜索结果（120） · 搜索中", searchMenuLabel(120, searching = true))
        assertEquals("搜索结果（3）", searchMenuLabel(3, searching = false))
        // 0 条也要给入口（用户可能刚清除过滤 / 细化条件筛掉了全部）
        assertEquals("搜索结果（0）", searchMenuLabel(0, searching = false))
    }

    @Test
    fun `返回浏览页时的两种提示都带同一条数`() {
        assertTrue(searchRunningNotice(42).contains("搜索继续中"))
        assertTrue(searchRunningNotice(42).contains("42"))
        assertTrue(searchRunningNotice(42).contains("搜索结果"))
        assertTrue(searchFinishedNotice(42).contains("42"))
        assertTrue(searchFinishedNotice(42).contains("搜索结果"))
        // 两句话必须是不同的场景，不能靠同一句含糊过去
        assertNotEquals(searchRunningNotice(42), searchFinishedNotice(42))
    }

    @Test
    fun `达到上限与数量过多才提示，其它收尾不打扰`() {
        // 上限文案用**原始**命中数（撞到引擎上限），与「当前显示多少行」无关
        assertEquals("搜索结果达到上限（8000 条），请缩小搜索范围", searchCapNotice(capped = true, stopped = false, count = 8000))
        assertEquals("搜索结果数量过多，已停止搜索", searchCapNotice(capped = false, stopped = true, count = 300))
        // 用户主动停止（不到 300 条）由 stopSearch 自己提示，这里不重复
        assertNull(searchCapNotice(capped = false, stopped = true, count = 120))
        assertNull(searchCapNotice(capped = false, stopped = false, count = 500))
    }

    @Test
    fun `细化后的显示列表就是三处计数用的那份`() {
        // 三处（结果对话框 / ⋮ 菜单 / 提示）都读 refineResults 的产物：
        // 原始 3 条、细化后 1 条 → 菜单与提示都必须说 1，不能说 3（否则点开只有一行）
        val all = listOf("a.jpg", "b.png", "c.jpg")
        val visible = refineResults(all, "png", names, contains).orEmpty()
        assertEquals(1, visible.size)
        assertEquals(searchMenuLabel(visible.size, searching = false), "搜索结果（1）")
        assertTrue(searchRunningNotice(visible.size).contains("（已找到 1 条）"))
    }

    @Test
    fun `收尾窗口内清除搜索后结果不得复活`() {
        // 复核 R9：作业已把 searching 置 false、结果还没写回的那段窗口里点「清除搜索」。
        // clearSearch 现在**无条件**推进代次（不再只在 searching == true 时推进），
        // 于是这次迟到的写回被 searchWriteAllowed 拒绝 —— 结果不会复活。
        val captured = 7              // 作业启动时捕获的代次
        val afterClear = captured + 1 // 清除 → 代次推进
        assertFalse("清除之后迟到的写回必须被拒", searchWriteAllowed(captured, afterClear))
        // 反证：如果清除没有推进代次（旧实现只在 searching==true 时推进），写回就会被放行 = 结果复活
        assertTrue("旧路径（代次没动）会放行写回，正是那个 bug", searchWriteAllowed(captured, captured))
    }
}
