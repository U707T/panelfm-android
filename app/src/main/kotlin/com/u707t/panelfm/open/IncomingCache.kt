package com.u707t.panelfm.open

import java.io.File

/**
 * `cache/incoming` 的清理策略（纯文件逻辑，可单测）。
 *
 * 规则：先按年龄删（7 天），再按容量删（512 MB，最旧优先）；
 * 超过 1 小时的 `.part` 是上次中断的残片，单独清掉。
 */
internal object IncomingCache {

    const val MAX_BYTES = 512L * 1024 * 1024
    const val MAX_AGE_MS = 7L * 24 * 3600 * 1000
    const val PART_MAX_AGE_MS = 3600L * 1000

    /** @return 删除的文件数（仅用于日志/测试断言）。 */
    fun cleanup(
        dir: File,
        now: Long = System.currentTimeMillis(),
        maxBytes: Long = MAX_BYTES,
        maxAgeMs: Long = MAX_AGE_MS,
        partMaxAgeMs: Long = PART_MAX_AGE_MS,
        protectedNames: Set<String> = emptySet(),
    ): Int {
        val files = dir.listFiles()?.filter { it.isFile } ?: return 0
        var deleted = 0
        var total = 0L
        // 最新的在前：容量超限时保留新的、删旧的。
        files.sortedByDescending { it.lastModified() }.forEachIndexed { index, f ->
            if (f.name in protectedNames) {
                total += f.length()
                return@forEachIndexed
            }
            val age = now - f.lastModified()
            if (f.name.endsWith(INCOMING_PART_SUFFIX) && age > partMaxAgeMs) {
                if (f.delete()) deleted++
                return@forEachIndexed
            }
            if (age > maxAgeMs) {
                if (f.delete()) deleted++
                return@forEachIndexed
            }
            total += f.length()
            // index == 0 是刚收到的最新文件：即使它自己就超过 maxBytes 也不删
            // （删掉用户正要打开的东西，比缓存暂时超限更糟）。
            if (index > 0 && total > maxBytes) {
                // 删掉后把体积从累计里扣掉，否则一旦超限会把后面所有旧文件全删光。
                total -= f.length()
                if (f.delete()) deleted++
            }
        }
        return deleted
    }

    /**
     * 本次清理要保护的文件名：**正在写**的名字 + 当前 [IncomingState.Ready] / [IncomingState.Batch]
     * 引用的副本名 + **正在被预览 / 编辑器打开**的副本名（[leased]，审计 🔵3）。
     *
     * 旧实现把每个成功接收的 `target.name` 永久塞进保护集合，`cleanup` 命中就直接
     * `return@forEachIndexed`，连年龄和容量两条规则一起跳过。于是「用其他应用打开」同一文件
     * 三次会生成 `a.pdf` / `a (1).pdf` / `a (2).pdf` 三份并常驻整个进程生命周期
     * （1.5 GB 视频 ≈ 4.5 GB），与 `docs/OPEN-WITH.md` 承诺的 512 MB 上限矛盾。
     * 保护只应覆盖「正在写的临时文件」和「用户当前正要打开/正在看的那一份」。
     */
    fun protectionNames(
        state: IncomingState,
        writing: Set<String>,
        leased: Set<String> = emptySet(),
    ): Set<String> {
        val out = HashSet<String>(writing.size + leased.size + 4)
        out += writing
        // 已被预览 / 编辑器打开的副本（审计 🔵3）：状态离开 Ready 之后它们只是普通缓存文件，
        // 没有这份租约就会被下一次容量清理删掉 —— 正在看的东西不该被后台清理动。
        out += leased
        when (state) {
            is IncomingState.Ready -> out += state.name
            // 只有落在接收目录里的副本需要保护；[IncomingState.BatchItem.isCopy] = false 的是原文件。
            is IncomingState.Batch -> state.items.filter { it.isCopy }.forEach { out += it.name }
            else -> Unit
        }
        return out
    }
}
