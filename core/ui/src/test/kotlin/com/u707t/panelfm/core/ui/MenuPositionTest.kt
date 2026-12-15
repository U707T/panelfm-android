package com.u707t.panelfm.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class MenuPositionTest {
    @Test fun createMenuCentersOnPlusInPortrait() {
        // 946px 宽、加号中心 473px、菜单约 326px；按起边对齐会偏右约 96px。
        val pos = menuAboveAnchor(406, 540, 1828, 946, 2048, 326, 266, 19)
        assertEquals(MenuPosition(310, 1543), pos)
    }

    @Test fun followsAnchorNotScreenCenterForDifferentFontAndWindowSizes() {
        for (width in listOf(143, 166, 215, 314)) {
            val pos = menuAboveAnchor(240, 301, 305, 640, 380, width, 128, 8)
            assertTrue(abs(2 * pos.x + width - (240 + 301)) <= 1)
            assertEquals(305 - 8, pos.y + 128)
        }
    }

    @Test fun keepsGapAtBothEdgesWhenPossible() {
        assertEquals(8, menuAboveAnchor(0, 40, 240, 320, 320, 160, 94, 8).x)
        assertEquals(152, menuAboveAnchor(280, 320, 240, 320, 320, 160, 94, 8).x)
    }

    @Test fun tinyWindowAndTransientOversizeNeverProduceNegativeOffsets() {
        assertEquals(MenuPosition(2, 0), menuAboveAnchor(60, 100, 50, 160, 120, 156, 110, 8))
        assertEquals(MenuPosition(0, 0), menuAboveAnchor(60, 100, 50, 160, 120, 200, 140, 8))
        assertEquals(60, menuAboveAnchor(60, 100, 240, 160, 120, 100, 60, 8).y)
    }
}
