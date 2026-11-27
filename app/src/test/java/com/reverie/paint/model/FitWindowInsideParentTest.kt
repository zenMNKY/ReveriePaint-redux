/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class FitWindowInsideParentTest {

    private fun fit(
        x: Float,
        y: Float,
        w: Float = 500f,
        h: Float = 700f,
        parentW: Float = 1080f,
        parentH: Float = 2400f,
        out: WindowOrigin = WindowOrigin(),
    ): WindowOrigin = fitWindowInsideParent(x, y, w, h, parentW, parentH, out)

    @Test
    fun `window already inside stays put`() {
        val o = fit(x = 100f, y = 200f)
        assertEquals(100f, o.x)
        assertEquals(200f, o.y)
    }

    @Test
    fun `bottom right corner expands back inside both axes`() {
        // 折叠球贴在右下角 (x=1034,y=2354), 展开成 500x700 后整窗必须回到屏内
        val o = fit(x = 1034f, y = 2354f)
        assertEquals(580f, o.x)
        assertEquals(1700f, o.y)
    }

    @Test
    fun `top left corner and negative origin are pulled to zero`() {
        val o = fit(x = -352f, y = -13f)
        assertEquals(0f, o.x)
        assertEquals(0f, o.y)
    }

    @Test
    fun `right edge only moves the x axis`() {
        val o = fit(x = 900f, y = 300f)
        assertEquals(580f, o.x)
        assertEquals(300f, o.y)
    }

    @Test
    fun `window larger than parent pins to top left`() {
        val o = fit(x = 300f, y = 300f, w = 1200f, h = 3000f)
        assertEquals(0f, o.x)
        assertEquals(0f, o.y)
    }

    @Test
    fun `invalid parent or window size leaves origin untouched`() {
        val a = fit(x = 1500f, y = 2900f, parentW = 0f)
        assertEquals(1500f, a.x)
        assertEquals(2900f, a.y)
        val b = fit(x = 1500f, y = 2900f, w = 0f)
        assertEquals(1500f, b.x)
        assertEquals(2900f, b.y)
        val c = fit(x = 1500f, y = 2900f, parentH = Float.NaN)
        assertEquals(1500f, c.x)
        assertEquals(2900f, c.y)
    }

    @Test
    fun `result is written into the supplied container`() {
        val out = WindowOrigin()
        assertSame(out, fit(x = 10f, y = 10f, out = out))
    }
}
