/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OklchLabAxesTest {

    private val eps = 1e-4f

    @Test
    fun `a and b round trip through lch`() {
        val c = OklchColor(0.6f, 0.15f, 40f)
        val back = OklchColor.fromLab(c.l, c.a, c.b, fallbackHue = 0f)
        assertEquals(c.l, back.l, eps)
        assertEquals(c.c, back.c, eps)
        assertEquals(c.h, back.h, 0.01f)
    }

    @Test
    fun `withA keeps lightness and b`() {
        val c = OklchColor(0.7f, 0.12f, 250f)
        val moved = c.withA(0.05f)
        assertEquals(c.l, moved.l, eps)
        assertEquals(c.b, moved.b, eps)
        assertEquals(0.05f, moved.a, eps)
    }

    @Test
    fun `withB keeps lightness and a`() {
        val c = OklchColor(0.7f, 0.12f, 130f)
        val moved = c.withB(-0.08f)
        assertEquals(c.l, moved.l, eps)
        assertEquals(c.a, moved.a, eps)
        assertEquals(-0.08f, moved.b, eps)
    }

    @Test
    fun `dragging a through the neutral axis does not reset hue`() {
        // 色相 180° 时 b≈0; 把 a 拖到 0 后彩度为 0, 色相沿用 180° 而不是 atan2(0,0)=0
        val c = OklchColor(0.5f, 0.1f, 180f)
        val neutral = c.withA(0f)
        assertEquals(0f, neutral.c, eps)
        assertEquals(180f, neutral.h, 0f)
    }

    @Test
    fun `a slider sweep is monotonic and never jumps`() {
        // 固定 L 与 b, 把 a 从 -R 扫到 +R: 每一步读回的 a 必须等于设定值 (滑块不回跳)
        var c = OklchColor(0.6f, 0.1f, 200f)
        val fixedB = c.b
        var a = -OklchColor.AB_RANGE
        while (a <= OklchColor.AB_RANGE) {
            c = c.withA(a)
            assertEquals(a, c.a, eps)
            assertEquals(fixedB, c.b, eps)
            a += 0.01f
        }
    }

    @Test
    fun `out of range input is clamped to the slider range`() {
        val c = OklchColor(0.5f, 0.1f, 10f).withA(5f)
        assertEquals(OklchColor.AB_RANGE, c.a, eps)
    }

    @Test
    fun `a b far outside srgb reports out of gamut and still yields a valid hex`() {
        val c = OklchColor(0.5f, 0.1f, 10f).withA(OklchColor.AB_RANGE).withB(-OklchColor.AB_RANGE)
        assertFalse(c.isInGamut())
        val hex = c.toHex(clip = true)
        assertTrue(Regex("#[0-9A-F]{6}").matches(hex))
        // 裁切保持色相: 裁后颜色必须落回色域内
        assertTrue(c.clipToGamut().isInGamut())
    }

    @Test
    fun `srgb colour is inside gamut after lab round trip`() {
        val c = OklchColor.fromHex("#3A7BD5")
        assertTrue(OklchColor.fromLab(c.l, c.a, c.b, c.h).isInGamut())
    }
}
