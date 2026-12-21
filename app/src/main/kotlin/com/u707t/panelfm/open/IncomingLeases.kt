package com.u707t.panelfm.open

import java.util.concurrent.ConcurrentHashMap

/**
 * 预览 / 编辑器打开的接收副本的「租约」（2026-12-22 审计复核 🔵3）。
 *
 * ## 为什么需要它
 *
 * 用户点头确认后 `AppRoot` 会立刻 `consume()` 把状态打回 [IncomingState.Idle]，
 * 于是 [IncomingCache.protectionNames] 不再保护这一份 —— 它退化成普通缓存文件。
 * 之后只要再收到一次大文件触发容量清理（512 MB 上限），**正在看的那一份就会被删掉**：
 * 视频播一半黑屏、图片/PDF 翻页报「文件不存在」、编辑器保存时报错。
 *
 * 租约把「这一份正在被谁用着」从状态机里拿出来单独记：进入预览/编辑器前
 * `acquire(name)`，退出时 `release(name)`，`protectionNames` 把它并进保护集合。
 *
 * ## 为什么是计数而不是 set
 *
 * 同名的副本可能同时被两处打开（双窗格左右各开一次预览、预览里再进编辑器）。
 * 用 set 时先退出的那一处 `release` 会把还在用的租约一起撤掉；用计数则
 * 只有最后一个 `release` 才真正归还。
 *
 * 纯 JVM 类（不碰 Android），直接可单测。
 */
internal class IncomingLeases {

    private val counts = ConcurrentHashMap<String, Int>()

    /** 登记一次使用；返回当前的租约数（仅用于日志/测试断言）。 */
    fun acquire(name: String): Int {
        if (name.isBlank()) return 0
        return counts.compute(name) { _, current -> (current ?: 0) + 1 } ?: 0
    }

    /**
     * 归还一次使用。返回 true = 该名字**已无**租约（可以重新交给清理规则）。
     *
     * 多还（没登记就 release）不报错：`finally` 里重复调用比崩掉一个预览更可取。
     */
    fun release(name: String): Boolean {
        if (name.isBlank()) return true
        var remaining = 0
        counts.compute(name) { _, current ->
            val next = (current ?: 0) - 1
            remaining = next
            if (next <= 0) null else next
        }
        return remaining <= 0
    }

    /** 当前所有受租约保护的名字（快照，可直接并进清理的保护集合）。 */
    fun names(): Set<String> = if (counts.isEmpty()) emptySet() else HashSet(counts.keys)

    fun clear() = counts.clear()
}
