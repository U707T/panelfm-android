package com.u707t.panelfm.core.common

/**
 * 传输限速器（v2.7.0）：按「字节预算 + 时间窗口」节流，不做精确的令牌桶。
 *
 * 为什么是这个形状：
 *  - 传输循环本来就在 chunk 粒度（256 KB）上跑，每 chunk 记一次账足够平滑；
 *  - 目标是「别把带宽占满」（看视频、开会时后台还在拉 NAS 文件），
 *    而不是「精确跑满 N MB/s」——精确控速要按毫秒切片，代价与收益不成比例；
 *  - 因此实现为「累计超预算就 sleep 到预算恢复」：稳态速率略低于设定值，
 *    突发时也只多睡一个窗口，不会出现越睡越慢的累积误差。
 *
 * 线程安全：只在单个传输任务的串行循环里用（一个任务一个实例），不加锁。
 */
class RateLimiter(private val bytesPerSecond: Long) {

    /** 0 = 不限速（调用方不必每次判空，`consume` 直接返回）。 */
    val enabled: Boolean get() = bytesPerSecond > 0

    private var windowStartMs = 0L
    private var windowBytes = 0L

    /**
     * 记入 [bytes] 字节；若本窗口已超预算，返回需要等待的毫秒数（0 = 不用等）。
     *
     * 调用方负责真正 `delay`：这里不挂起，便于纯 JVM 单测直接断言返回值。
     * 返回的等待时间会**顺延窗口**，避免「睡完立刻又超」的抖动。
     */
    fun consume(bytes: Long, nowMs: Long = System.currentTimeMillis()): Long {
        if (!enabled || bytes <= 0) return 0L
        if (windowStartMs == 0L) {
            windowStartMs = nowMs
            windowBytes = 0L
        }
        windowBytes += bytes
        // 1 秒一个窗口：预算 = bytesPerSecond
        if (windowBytes <= bytesPerSecond) return 0L
        val elapsed = (nowMs - windowStartMs).coerceAtLeast(0L)
        val over = windowBytes - bytesPerSecond
        // 超出的字节按速率折算成需要额外等待的时间；上限 1 秒（一次最多睡一个窗口，
        // 防止「暂停很久后恢复」时算出几十秒的睡眠）
        val waitMs = ((over * 1000L) / bytesPerSecond).coerceIn(0L, 1000L)
        if (waitMs > 0L) {
            // 顺延窗口：从「现在 + 等待」重新开始记账
            windowStartMs = nowMs + waitMs
            windowBytes = 0L
        } else if (elapsed >= 1000L) {
            // 窗口已过且没超预算：重置窗口
            windowStartMs = nowMs
            windowBytes = 0L
        }
        return waitMs
    }

    /** 新的一轮（重新入队 / 续传）重置窗口，避免上一轮的欠账把这一轮的开头卡住。 */
    fun reset() {
        windowStartMs = 0L
        windowBytes = 0L
    }
}

/**
 * 限速档位（设置页用）：0 = 不限，其余为字节/秒。
 *
 * 只给几档而不是自由输入：手机上的限速是「别占满」的粗粒度诉求，
 * 一个数字输入框既难填又容易被填成 1 B/s 把自己锁死。
 */
object RateLimitPresets {
    const val UNLIMITED = 0L
    const val KB256 = 256L * 1024
    const val MB1 = 1L * 1024 * 1024
    const val MB5 = 5L * 1024 * 1024
    const val MB20 = 20L * 1024 * 1024

    val all: List<Long> = listOf(UNLIMITED, KB256, MB1, MB5, MB20)

    fun label(bytesPerSecond: Long): String = when (bytesPerSecond) {
        UNLIMITED -> "不限速"
        KB256 -> "256 KB/s"
        MB1 -> "1 MB/s"
        MB5 -> "5 MB/s"
        MB20 -> "20 MB/s"
        else -> if (bytesPerSecond <= 0) "不限速" else Fmt.size(bytesPerSecond) + "/s"
    }

    /** 只接受已知档位；未知值一律回落「不限速」（设置文件被改坏时不能把传输锁死）。 */
    fun sanitize(bytesPerSecond: Long): Long =
        if (bytesPerSecond in all) bytesPerSecond else UNLIMITED
}
