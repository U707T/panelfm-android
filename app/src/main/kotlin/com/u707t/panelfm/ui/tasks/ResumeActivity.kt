package com.u707t.panelfm.ui.tasks

import com.u707t.panelfm.core.transfer.ResumeEntry

// ================================================================================================
// 「这条断点是不是正在传」的判定（纯逻辑：无 Compose / 无 Android / 无数据库）。
//
// 为什么需要它（审计 🟡）：
//  断点页把**正在跑的传输**的检查点也列成断点。用户点「删除记录」→ ResumeDao.clear →
//  partCleaner → `engine.withDestinationLock(dest.parent)`。活跃任务正握着那个目标目录锁，
//  于是这一等可能是几小时，界面完全没反应（删除按钮点下去像死了）。
//  两层修法：
//    ① 渲染层：把属于活跃任务的 (源 → 目标目录) 标成「传输中」并禁用删除（本文件负责判定）；
//    ② 兜底层：partCleaner 等锁最多 2s，超时就当「会话忙」跳过清残片（AppContainer）。
//  判定抽成纯函数，才能在纯 JVM 单测里钉住（`ResumeActivityTest`）。
// ================================================================================================

/** 一个活跃传输的投影：源列表 + 目标目录（都按 `VfsUri.toString()` 口径）。 */
internal data class InFlightTransfer(val sources: List<String>, val destDir: String)

/**
 * 断点记录的坐标。
 *
 * [source] = 记录里的源文件；[destDir] = 记录的**目标文件所在目录**（`.part` 就在那里，
 * 也是活跃任务持锁的那个目录）。刻意用目录而不是目标文件：同一个任务可能同时传多个源，
 * 它们的目标目录相同、目标文件各不相同。
 */
internal data class ResumeCoordinate(val source: String, val destDir: String)

/** 把活跃任务展开成「正在传输的 (源 → 目标目录)」集合。 */
internal fun inFlightCoordinates(tasks: List<InFlightTransfer>): Set<ResumeCoordinate> {
    val out = HashSet<ResumeCoordinate>()
    for (task in tasks) {
        for (source in task.sources) out += ResumeCoordinate(source, task.destDir)
    }
    return out
}

/**
 * 这条断点是否正被某个活跃任务使用。
 *
 * 只做**精确**匹配（源 + 目标目录都相等）：宁可漏判（保底还有 2s 超时兜底）也不要误判 ——
 * 误判会让一条其实空闲的记录删不掉，而漏判的代价只是多等 2 秒。
 */
internal fun isResumeInFlight(coordinate: ResumeCoordinate, inFlight: Set<ResumeCoordinate>): Boolean =
    coordinate in inFlight

/**
 * 断点记录的目标目录 key：`.part` 所在目录，也是活跃任务持锁的那个目录。
 *
 * 取 `dest.parent`；目标没有父目录（根）时退回 `dest` 自身的字符串 —— 两侧都用本函数，
 * 判定与执行不会因为一处写 `parent`、另一处写自身而错位。
 */
internal fun resumeDestDirOf(entry: ResumeEntry): String =
    entry.dest.parent?.toString() ?: entry.dest.toString()

/** 一条断点记录的坐标（与活跃任务按同口径比较）。 */
internal fun resumeCoordinateOf(entry: ResumeEntry): ResumeCoordinate =
    ResumeCoordinate(entry.source.toString(), resumeDestDirOf(entry))
