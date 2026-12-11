package com.u707t.panelfm.ui.preview

import java.io.File
import kotlin.math.sqrt

/*
 * 预览侧的纯策略（不依赖 Android / Compose / 协程），回归测试见 `PreviewResumePolicyTest`
 * （`.panelfm-tools/run-preview-crash-tests.ps1` 与 `run-text-zoom-tests.ps1` 都会编译本文件）。
 */

/**
 * 预览加载租约的**保底**时长（装载没报就绪时的上限）。
 *
 * v2.8.9 的租约是「固定 5 秒后无条件撤回」，与「这次装载是否真的走完」无关：远程 / 压缩包 /
 * 大文本预览只要装载超过 5 秒，第 5 秒起就失去了保护，v2.8.9 想堵的「打开就卡死 → 重启又打开」
 * 循环仍会复现（审计 🟡）。现在撤租约由内容就绪驱动（查看器 ready 回调），这里只是保底上限，
 * 取 30 秒：既覆盖慢装载，又不会让一次真的卡死永久挡住自动恢复。
 *
 * 阈值本身不参与卡顿判定 —— 主线程真被占满时延时回调根本不会跑，解除占用后才会到点。
 */
internal const val PREVIEW_LOAD_LEASE_MILLIS = 30_000L

/**
 * 内容就绪**之后**仍要保留的租约时长。
 *
 * 「就绪」只代表元数据 / 模式解析完（编辑器则代表整篇装载结束），**不等于首帧内容已经画出来**：
 * PDF / 图片 / EPUB 的位图解码与渲染排在后面几帧，超大页被 native OOM / ANR 杀掉时不会留下
 * uncaught 崩溃日志 —— 那种情况只能靠租约识别。就绪即撤等于把保护缩到 1~2 帧，比 v2.8.9 无条件
 * 守 5 秒还弱，正好抵消「PDF 单页 OOM 兜底」的收益（复核阻塞 1）。取 2 秒覆盖首帧渲染窗口。
 */
internal const val PREVIEW_LOAD_LEASE_MIN_HOLD_MILLIS = 2_000L

/**
 * 租约还需要保持多久（纯函数）。
 *
 * - **未就绪**：守满 [PREVIEW_LOAD_LEASE_MILLIS]（30 秒，慢装载 / 远程 / 压缩包）；
 * - **已就绪**：再守 [PREVIEW_LOAD_LEASE_MIN_HOLD_MILLIS]（首帧渲染窗口），不是 0。
 *
 * 语义与 `PreviewScreen` 的两段等待一致：先等就绪（最多 30 秒），就绪后再守最短保留期。
 */
internal fun previewLeaseHoldMs(contentReady: Boolean): Long =
    if (contentReady) PREVIEW_LOAD_LEASE_MIN_HOLD_MILLIS else PREVIEW_LOAD_LEASE_MILLIS

/**
 * 自动恢复文本文件的体积上限。
 *
 * 自动恢复发生在启动首屏：把上次正在编辑的大文本再整篇装进编辑器，等于把同样的卡顿/内存
 * 峰值重演一遍。超过这个体积只回到文件列表（用户仍可手动打开）。
 */
internal const val RESUME_TEXT_MAX_BYTES = 1024L * 1024

/** 导航离开又回来也算新意图：比较栈的身份，而非只有相同页面名称。 */
internal class PreviewResumeAttempt(private val initialStack: List<*>) {
    private var invalidated = false

    fun invalidate() { invalidated = true }

    fun isCurrent(stack: List<*>, hasExplicitRequest: Boolean): Boolean =
        !invalidated && stack === initialStack && !hasExplicitRequest
}

/** 保存预览后发生进程级崩溃时，启动回到文件列表，避免自动恢复再次触发同一崩溃。 */
internal fun previewCrashedSince(openedAt: Long, crashLogs: List<File>): Boolean = crashLogs.any {
    it.name.startsWith("crash-") && it.name.endsWith("-uncaught.txt") &&
        it.isFile && it.lastModified() >= openedAt
}

/**
 * 上次打开停在「加载中」没走完 —— ANR / OOM / 卡死被系统杀掉时不会留下 uncaught 崩溃日志，
 * 只看崩溃日志会漏判，于是重启后自动恢复同一个文件、再卡死一次（循环闪退）。
 */
internal fun previewLeaseBlocksResume(leaseAt: Long?): Boolean = leaseAt != null

/** 文本文件（含未识别格式）超过 [RESUME_TEXT_MAX_BYTES] 时不做自动恢复。 */
internal fun resumeTextTooHeavy(isText: Boolean, size: Long): Boolean =
    isText && size > RESUME_TEXT_MAX_BYTES

/**
 * 压缩包内文件（`archive://`）不参与启动自动恢复。
 *
 * 原因：重启后宿主压缩包要先重新挂载（远程包还要整包下载）才能 `stat`，挂载时序不确定；
 * 而压缩包内的文本往往很大，自动恢复 = 解压副本 + 编辑器整篇文档 + 之后的格式化副本
 * 再叠一遍内存峰值 —— 等于把上次的闪退条件重演一次（2026-12-08 压缩包内格式化闪退修复）。
 *
 * 不写恢复记录就不会自动恢复；用户仍可从列表手动打开该文件。
 */
internal fun resumeBlockedForScheme(scheme: String): Boolean = scheme == "archive"

// ---------------------------------------------------------------------------------------------
// PDF 单页渲染的内存预算与失败降级（纯函数）
// ---------------------------------------------------------------------------------------------

/*
 * 背景（审计 🟡）：`PdfPage` 的单页渲染只 catch `Exception`，而 `createBitmap` / `eraseColor` /
 * `invertInPlace` 失败时抛的是 `OutOfMemoryError`（`Error`，`catch (Exception)` 接不住），
 * 它会从 `LaunchedEffect` 冒到主线程默认处理器 → 进程闪退，且 `CrashLog` 里没有任何上下文。
 * 除了把 catch 改成 `Throwable`，单页预算也要留出余量：`pdfViewportRenderSize` 最多给到
 * 4M 像素（ARGB_8888 = 16 MiB 一页），滚动时 LazyColumn 同时保有多页，放大档峰值几十 MB。
 *
 * 这里只放纯算术与文案，`PdfScreen` 负责调用；回归测试见 `PreviewResumePolicyTest`。
 */

/** 单页位图的像素预算（ARGB_8888 每像素 4 字节 → 3M 像素 ≈ 12 MiB 一页）。 */
internal const val PDF_PAGE_PIXEL_BUDGET = 3_000_000L

/**
 * 把 `pdfViewportRenderSize` 的结果再压进单页预算（纯函数，只缩不放、保持比例）。
 *
 * 预算内原样返回（放大档仍然更清晰）；超预算按面积等比缩小 —— 宁可这一页糊一点，也不要
 * 让一页 16 MiB 的分配在滚动时把进程顶掉。
 */
internal fun pdfPageSizeWithinBudget(
    width: Int,
    height: Int,
    budget: Long = PDF_PAGE_PIXEL_BUDGET,
): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 1 to 1
    val pixels = width.toLong() * height.toLong()
    if (pixels <= budget) return width to height
    val scale = sqrt(budget.toDouble() / pixels.toDouble())
    return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
}

/**
 * PDF 渲染失败的 `CrashLog` 附加信息（纯函数）：页号 / 总页数 / 缩放 / **预算前**想要的像素 /
 * 实际分配的像素 / 预算 / 是否内存不足。
 *
 * `desired` 与 `px` 分开记：只有 `px` 永远 ≤ 预算，看不出这一次到底是被预算夹过（夹过说明
 * 超预算页被降采样，糊一点属预期）还是分配真的失败（预算失效 / 文档损坏）。
 * release 包看不到 logcat，这行字段是唯一线索（参见 `editorFailureExtra` 的同款做法）。
 */
internal fun pdfRenderFailureExtra(
    pageIndex: Int,
    pageCount: Int,
    zoom: Float,
    desiredWidth: Int,
    desiredHeight: Int,
    width: Int,
    height: Int,
    error: Throwable,
): String {
    val pixels = if (width > 0 && height > 0) width.toLong() * height.toLong() else 0L
    val desired = if (desiredWidth > 0 && desiredHeight > 0) {
        "${desiredWidth}x${desiredHeight}=${desiredWidth.toLong() * desiredHeight.toLong()}"
    } else {
        "-"
    }
    return "page=${pageIndex + 1}/$pageCount zoom=$zoom desired=$desired " +
        "px=${width}x$height($pixels) budget=$PDF_PAGE_PIXEL_BUDGET oom=${error is OutOfMemoryError}"
}
