package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.common.Fmt

// ================================================================================================
// 「转为 APK」写盘阶段的两块纯逻辑：空间预检与字节进度文案。
//
// 单独成文件是为了能被纯 JVM 单测直接覆盖（不碰 Compose / Android）：
//  * 预检阈值 1.05 与「拿不到可用空间就不拦」的口径，改歪了很难在真机上发现；
//  * 写盘进度既要百分比又要字节数，格式细节回归起来很费眼。
// ================================================================================================

/** 写盘前按「产物大小 + 5% 余量」判定：文件系统元数据 / 块对齐都会额外占一点空间。 */
internal const val TARGET_SPACE_MARGIN = 1.05

/**
 * 目标目录空间是否不够（纯函数）。
 *
 * @param outputBytes 待写入产物的字节数
 * @param freeBytes `VirtualFileSystem.space(目标父目录)` 的可用字节；null / 负数表示拿不到可信值，
 *   `0` 是「真的没有可用空间」，必须拦下
 * @return null = 放行；非 null = 直接展示给用户的缺口说明（此时一个字节都不要写）
 */
internal fun targetSpaceShortfall(outputBytes: Long, freeBytes: Long?): String? {
    // 拿不到可用空间（SFTP / WebDAV / S3 等大多没有 space()）时不拦：写失败会走正常错误提示，
    // 总比「把远端目录误判成 0 字节可用」直接禁止转换好
    if (freeBytes == null || freeBytes < 0L) return null
    if (outputBytes <= 0L) return null
    if (outputBytes.toDouble() <= freeBytes.toDouble() * TARGET_SPACE_MARGIN) return null
    return "目标目录空间不足：需要 ${Fmt.size(outputBytes)}，可用 ${Fmt.size(freeBytes)}；" +
        "未写入目标文件，请清理空间后重试"
}

/**
 * 写盘阶段在总进度条上的起点。
 *
 * 解压 / 合并 / 签名都只在应用缓存的 tmp 里跑，真正把产物写进目标目录（可能是远端）
 * 才是耗时不可控的最后一步：几十 MB 写到 WebDAV / SFTP 可能要几十秒到几分钟。
 * 所以 [overallOf] 不再让 SIGN 直接顶到 100%，而是和本常量一起把最后 5% 留给写盘：
 * 转换结束 95%，写盘进度 0 → 100% 时总进度条走 95% → 100%，不会出现
 * 「签名一结束就 100% 不动，看着像卡死」。
 */
internal const val WRITE_PROGRESS_START = 0.95f

/** 写盘字节进度折算成总进度：[WRITE_PROGRESS_START] → 1.0（写满才到 100%）。 */
internal fun writeOverallFraction(done: Long, total: Long): Float {
    val inner = if (total <= 0L) 1f else (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    return WRITE_PROGRESS_START + inner * (1f - WRITE_PROGRESS_START)
}

/**
 * 写盘阶段的进度文案：`正在写入目标目录… 42% (12.30 M / 29.00 M)`。
 *
 * 百分比是**写盘自身**的进度（0 → 100），不是总进度：写远端时用户更需要知道
 * 「已经传了多少字节」；总进度条由 [writeOverallFraction] 负责。
 */
internal fun writeStageText(done: Long, total: Long): String =
    if (total > 0L) {
        "正在写入目标目录… ${Fmt.percent(done, total)}% (${Fmt.size(done)} / ${Fmt.size(total)})"
    } else {
        "正在写入目标目录… ${Fmt.size(done)}"
    }
