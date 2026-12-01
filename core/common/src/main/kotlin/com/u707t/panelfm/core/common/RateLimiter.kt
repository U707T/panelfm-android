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
     *
     * ## 记账口径（v2.7.0 审计修正）
     *
     * 超预算时**只扣掉已经用掉的预算**（`windowBytes -= bytesPerSecond`），
     * 而不是清零重来。旧写法把窗口字节清零 → 下一个 chunk 立刻又攒满一整个窗口的预算，
     * 等于「每窗口睡一次、但每窗口能传两倍」→ **实际速率约为设定值的 2 倍**。
     */
    fun consume(bytes: Long, nowMs: Long = System.currentTimeMillis()): Long {
        if (!enabled || bytes <= 0) return 0L
        if (windowStartMs == 0L) {
            windowStartMs = nowMs
            windowBytes = 0L
        }
        // 关键：先把「从上次记账到现在」这段时间产生的预算还掉。
        //
        // 不还就会出两种错：
        //  - 时间流逝不扣账 → windowBytes 单调增长，第二个窗口起永远「超预算」；
        //  - 每次超预算就整窗口清零 → 每窗口睡一次却能传两窗口的量（实际速率约 2 倍）。
        // 这里按毫秒线性还账：`elapsed * bps / 1000`，最多还到 0（不产生负余额）。
        val elapsed = (nowMs - windowStartMs).coerceAtLeast(0L)
        if (elapsed > 0L) {
            val earned = elapsed * bytesPerSecond / 1000L
            windowBytes = (windowBytes - earned).coerceAtLeast(0L)
            windowStartMs = nowMs
        }
        windowBytes += bytes
        if (windowBytes <= bytesPerSecond) return 0L
        // 超出的字节按速率折算成需要等待的时间；上限 1 秒（一次最多睡一个窗口，
        // 防止「暂停很久后恢复」时算出几十秒的睡眠）。
        val over = windowBytes - bytesPerSecond
        val waitMs = ((over * 1000L + bytesPerSecond - 1) / bytesPerSecond).coerceIn(1L, 1000L)
        // 只扣掉一个窗口的预算，保留欠账留到下一轮继续还（清零会让实际速率翻倍）。
        windowBytes -= bytesPerSecond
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
