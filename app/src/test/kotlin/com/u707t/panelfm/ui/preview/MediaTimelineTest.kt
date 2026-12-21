package com.u707t.panelfm.ui.preview

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaTimelineTest {
    @Test fun `unknown duration has no playable range`() {
        assertEquals(0f, timelineFraction(1000, -1), 0f)
        assertEquals(0f, timelineFraction(0, 0), 0f)
        assertEquals(0L, timelineTarget(1f, -1))
    }

    @Test fun `buffer and pointer clamp to both ends`() {
        assertEquals(0f, timelineFraction(-5, 100), 0f)
        assertEquals(1f, timelineFraction(150, 100), 0f)
        assertEquals(0L, timelineTarget(-0.1f, 5000))
        assertEquals(5000L, timelineTarget(1.2f, 5000))
        assertEquals(12_345L, timelineTarget(0.5f, 24_690))
        assertEquals(86_400_001L, timelineTarget(1f, 86_400_001))
    }

    @Test fun `labels stay aligned as minutes and hours change`() {
        assertEquals("1:01", elapsedLabel(61_000, 120_000))
        assertEquals("09:59", elapsedLabel(599_000, 600_000))
        assertEquals("10:00", elapsedLabel(600_000, 600_000))
        assertEquals("0:00:00", elapsedLabel(-1, 3_600_000))
        assertEquals("0:59:59", elapsedLabel(3_599_000, 3_600_000))
        assertEquals("1:00:00", elapsedLabel(3_600_000, 3_600_000))
    }

    /**
     * 底栏时间列的**宽度恒定**（「跨过 9:59 会跳宽度」回归）。
     *
     * `MediaBottomBar` 左右两列都调 [elapsedLabel]（右列入参即总长），所以只要同一总时长下
     * 任何位置的标签等长，进度条两端就不会随播放被文字挤动 —— 这是纯函数能锁住的那部分 UI 行为。
     * 覆盖：59 秒 / 9:59 / 整 10 分钟 / 59:59 / 整 1 小时 / 10 小时以上（两位小时）。
     */
    @Test fun `时间列在一整段播放里宽度不变`() {
        val durations = listOf(
            59_000L,          // < 10 分钟：m:ss 原样
            599_000L,         // 差 1 秒到 10 分钟
            600_000L,         // 恰好 10 分钟
            3_599_000L,       // 差 1 秒到 1 小时
            3_600_000L,       // 恰好 1 小时
            7_200_000L,       // 2 小时
            36_000_000L,      // 10 小时（小时位变两位）
            86_400_000L,      // 24 小时（播放器允许的最大总长）
        )
        durations.forEach { duration ->
            val leftWidth = elapsedLabel(0, duration).length
            var position = 0L
            while (position <= duration) {
                assertEquals(
                    "duration=$duration position=$position 左侧时间列宽度跳变",
                    leftWidth,
                    elapsedLabel(position, duration).length,
                )
                position += 7_000
            }
            // 右列（总时长）：必须与左列等宽
            assertEquals(
                "duration=$duration 右侧总时长列与左侧不等宽",
                leftWidth,
                elapsedLabel(duration, duration).length,
            )
        }
    }

    /** 小时列按总时长补零，而不是按当前标签的字符数硬补（旧写法会得到 "00000:00"）。 */
    @Test fun `小时列补零跟随总时长位数`() {
        assertEquals("0:00:00", elapsedLabel(0, 3_600_000))
        assertEquals("00:00:00", elapsedLabel(0, 86_400_000))
        assertEquals("10:00:00", elapsedLabel(36_000_000, 86_400_000))
        // 位置越过总时长也不许变窄（seekPreview 可能短暂超出）
        assertEquals(8, elapsedLabel(90_000_000, 86_400_000).length)
    }

    @Test fun `speed uses compact whole and fractional labels`() {
        assertEquals("1×", speedLabel(1f))
        assertEquals("1.25×", speedLabel(1.25f))
        assertEquals("2×", speedLabel(2f))
    }
}
