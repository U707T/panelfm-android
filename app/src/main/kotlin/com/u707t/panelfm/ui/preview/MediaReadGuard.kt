package com.u707t.panelfm.ui.preview

import java.io.IOException

// ================================================================================================
// 播放数据源的「零进展读」守卫（纯逻辑，`MediaReadGuardTest` 直接锁）。
//
// 背景：`InputStream` 契约允许「暂无可读数据」时返回 0，但 Media3 收到 0 只会**继续等**：
// 播放器停在缓冲态、没有错误、也没有文案，用户看到的就是「一直在转圈」。远端（SFTP / WebDAV /
// SMB）抖动时偶发 0 读并不罕见。
//
// 本仓口径（core 的 BoundedRead.kt / Streams.kt / VfsCopy.kt 都是这么写）：
// **连续 3 次 0 读 = 流没有进展** → 抛 IOException，让 Media3 归到 IO 错误，
// 走现有错误文案（「存储可能已断开」）而不是无限缓冲。
// ================================================================================================

/** 连续 0 字节读的上限；到第 3 次就判定「源已停止响应」。 */
internal const val ZeroReadLimit = 3

/**
 * 连续 0 字节读的计数（纯函数）：
 *  - `0` → 计数 +1（这一拍没有进展）；
 *  - 读到数据 / EOF（>0 或 <0）→ 归零（有进展就不算卡住）。
 */
internal fun zeroReadStreak(streak: Int, readResult: Int): Int = if (readResult == 0) streak + 1 else 0

/** 是否已经该把「零进展」变成 IO 错误。 */
internal fun shouldFailOnZeroRead(streak: Int): Boolean = streak >= ZeroReadLimit

/**
 * 与 core 主流口径**同一句**（`readBounded` / `Streams.kt` / `VfsCopy.kt`）：
 * 「读取无进展：源已停止响应（已读 N 字节）」—— 用户在播放错误文案里能和别处对上。
 *
 * 已知不一致：`PreviewLimits.kt` 还有一条更短的「读取无进展（已读 N 字节）」，
 * 那属于 core 内部的既有分歧，不在本次预览模块的改动范围内。
 */
internal fun noProgressMessage(readBytes: Long): String = "读取无进展：源已停止响应（已读 $readBytes 字节）"

/** 交给 Media3 的异常类型必须是 [IOException]（只有它会被当成数据源 IO 错误并给出可执行文案）。 */
internal fun noProgressException(readBytes: Long): IOException = IOException(noProgressMessage(readBytes))
