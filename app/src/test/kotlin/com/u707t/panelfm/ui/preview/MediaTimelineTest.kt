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

    @Test fun `speed uses compact whole and fractional labels`() {
        assertEquals("1×", speedLabel(1f))
        assertEquals("1.25×", speedLabel(1.25f))
        assertEquals("2×", speedLabel(2f))
    }
}
