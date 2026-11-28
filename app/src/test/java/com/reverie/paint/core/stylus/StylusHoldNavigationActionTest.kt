/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.core.stylus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StylusHoldNavigationActionTest {

    @Test
    fun `hold navigation ids resolve to their own actions`() {
        assertEquals(StylusAction.CANVAS_PAN_HOLD, StylusAction.fromActionId("canvas_pan_hold"))
        assertEquals(StylusAction.CANVAS_ZOOM_HOLD, StylusAction.fromActionId("canvas_zoom_hold"))
    }

    @Test
    fun `hold navigation is flagged only for the two hold actions`() {
        assertTrue(StylusAction.CANVAS_PAN_HOLD.isHoldNavigation)
        assertTrue(StylusAction.CANVAS_ZOOM_HOLD.isHoldNavigation)
        StylusAction.entries
            .filter { it != StylusAction.CANVAS_PAN_HOLD && it != StylusAction.CANVAS_ZOOM_HOLD }
            .forEach { assertFalse(it.name, it.isHoldNavigation) }
    }

    @Test
    fun `hold ids never fall back to toggle eraser`() {
        // fromActionId 对未知 id 回退到 TOGGLE_ERASER, 新 id 必须是已注册的枚举项, 否则按键会误触橡皮切换
        assertTrue(StylusAction.fromActionId("canvas_pan_hold") != StylusAction.TOGGLE_ERASER)
        assertTrue(StylusAction.fromActionId("canvas_zoom_hold") != StylusAction.TOGGLE_ERASER)
    }

    @Test
    fun `action ids stay unique`() {
        val ids = StylusAction.entries.map { it.actionId }
        assertEquals(ids.size, ids.toSet().size)
    }
}
