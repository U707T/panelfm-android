package com.u707t.panelfm.core.vfs.archive

/**
 * 被替换掉的压缩包挂载的**延迟回收器**（第 6 批 🟡3）。
 *
 * 背景：重新挂载压缩包时不能立刻 close 上一代实例 —— 后台 reader / 解压任务可能还握着它
 * （见 `AppContainer.openArchive` 的注释），提前关掉会让正在进行的复制当场失败。
 * 但旧实现只有「进」没有「出」：`retiredArchives` 是个无上限集合，唯一的清理点是进程退出，
 * 于是每一次「包内改名 / 口令重试 / 源版本变化」都会泄漏一代挂载句柄
 * （ZIP 持 RandomAccessFile + 索引，远程包还多一份 `cache/tmp/archives` 副本）。
 *
 * 回收策略（两条互为兜底）：
 *  - **宽限期**：[sweep] 只关退役超过 [graceMillis] 的实例，给后台 reader 收尾时间；
 *  - **有界**：[retire] 时退役数超过 [maxRetired] 就立刻关最旧的（宽限期让位于「不无限增长」）。
 *
 * 当前在用（`archives` 表里）的实例永远不经过这里，由调用方保证。
 * 纯 JVM、无 Android 依赖，回收逻辑可直接单测（见 `RetiredArchiveRecyclerTest`）。
 */
class RetiredArchiveRecycler<T : AutoCloseable>(
    /** 最多保留多少代「退役但还没关」的挂载 */
    private val maxRetired: Int = DEFAULT_MAX_RETIRED,
    /** 退役后至少等多久才主动关（毫秒） */
    private val graceMillis: Long = DEFAULT_GRACE_MILLIS,
) {
    private class Slot<T>(val item: T, val retiredAt: Long)

    private val lock = Any()
    private val slots = ArrayDeque<Slot<T>>()

    /** 当前还挂着的退役实例数（超过 [maxRetired] 会立刻关掉最旧的） */
    val size: Int get() = synchronized(lock) { slots.size }

    /**
     * 登记一个刚被替换下来的挂载；返回这次顺手关掉的实例数。
     * [now] 只在测试里显式传入（生产用系统时钟）。
     */
    fun retire(item: T, now: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        slots.addLast(Slot(item, now))
        var closed = 0
        while (slots.size > maxRetired) {
            closeQuietly(slots.removeFirst().item)
            closed++
        }
        closed
    }

    /** 关掉所有已过宽限期的退役实例；返回这次关掉的个数。 */
    fun sweep(now: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        var closed = 0
        // 退役时间按插入递增，所以「从最旧的开始」判断即可
        while (true) {
            val head = slots.firstOrNull() ?: break
            if (now - head.retiredAt < graceMillis) break
            slots.removeFirst()
            closeQuietly(head.item)
            closed++
        }
        closed
    }

    /** 全部关掉（容器退出）；返回关掉的个数。 */
    fun closeAll(): Int = synchronized(lock) {
        val closed = slots.size
        while (slots.isNotEmpty()) closeQuietly(slots.removeFirst().item)
        closed
    }

    private fun closeQuietly(item: T) {
        runCatching { item.close() } // 关闭失败只能吞掉：退役实例已经没人再关心它了
    }

    companion object {
        /** 默认最多保留 2 代：第三代退役时最旧的那代必须还回去 */
        const val DEFAULT_MAX_RETIRED = 2

        /** 默认宽限期 30 秒：足够后台 reader 收尾，又不至于长时间占着句柄 */
        const val DEFAULT_GRACE_MILLIS = 30_000L
    }
}
