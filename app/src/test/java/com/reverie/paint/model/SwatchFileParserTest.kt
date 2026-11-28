/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.model

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SwatchFileParserTest {

    private fun bytes(block: DataOutputStream.() -> Unit): ByteArray {
        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).block() // DataOutputStream 为大端序
        return bos.toByteArray()
    }

    private fun DataOutputStream.acoColor(space: Int, w: Int, x: Int, y: Int, z: Int) {
        writeShort(space); writeShort(w); writeShort(x); writeShort(y); writeShort(z)
    }

    private fun DataOutputStream.acoName(name: String) {
        writeInt(name.length + 1)
        name.forEach { writeChar(it.code) }
        writeChar(0)
    }

    private fun DataOutputStream.aseName(name: String) {
        writeShort(name.length + 1)
        name.forEach { writeChar(it.code) }
        writeChar(0)
    }

    @Test
    fun `aco v1 rgb and cmyk`() {
        val data = bytes {
            writeShort(1); writeShort(2)
            acoColor(0, 65535, 0, 0, 0)                 // 红
            acoColor(2, 0, 65535, 65535, 65535)         // 纯青 (反相存储)
        }
        val r = SwatchFileParser.parse(data, "My Set.aco")
        assertEquals(1, r.size)
        assertEquals("My Set", r[0].name)
        assertEquals(listOf("#FF0000", "#00FFFF"), r[0].colors)
    }

    @Test
    fun `aco with v1 and v2 sections uses v2 once`() {
        val data = bytes {
            writeShort(1); writeShort(2)
            acoColor(0, 65535, 0, 0, 0)
            acoColor(0, 0, 65535, 0, 0)
            writeShort(2); writeShort(2)
            acoColor(0, 65535, 0, 0, 0); acoName("Red")
            acoColor(0, 0, 65535, 0, 0); acoName("Green")
        }
        val r = SwatchFileParser.parse(data, "x.aco")
        assertEquals(listOf("#FF0000", "#00FF00"), r.single().colors)
    }

    @Test
    fun `aco has no swatch count limit`() {
        val n = 3000
        val data = bytes {
            writeShort(1); writeShort(n)
            repeat(n) { acoColor(0, 65535, 0, 0, 0) }
        }
        assertEquals(n, SwatchFileParser.parse(data, "big.aco").single().colors.size)
    }

    @Test
    fun `aco hsb and grayscale`() {
        val data = bytes {
            writeShort(1); writeShort(2)
            acoColor(1, 0, 65535, 65535, 0)   // 色相 0 / 饱和度 100% / 明度 100% = 红
            acoColor(8, 10000, 0, 0, 0)       // 灰度满值 = 白
        }
        assertEquals(listOf("#FF0000", "#FFFFFF"), SwatchFileParser.parse(data, "h.aco").single().colors)
    }

    @Test
    fun `lab white maps to white`() {
        val data = bytes {
            writeShort(1); writeShort(1)
            acoColor(7, 10000, 0, 0, 0)
        }
        assertEquals("#FFFFFF", SwatchFileParser.parse(data, "l.aco").single().colors.single())
    }

    @Test
    fun `ase groups become separate palettes`() {
        val data = bytes {
            writeBytes("ASEF"); writeShort(1); writeShort(0)
            writeInt(5)
            // 组外颜色: 灰度 0.5
            writeShort(0x0001)
            val g = bytes { aseName("Mid"); writeBytes("Gray"); writeFloat(0.5f); writeShort(2) }
            writeInt(g.size); write(g)
            // 组 Warm
            writeShort(0xC001)
            val gs = bytes { aseName("Warm") }
            writeInt(gs.size); write(gs)
            writeShort(0x0001)
            val c = bytes {
                aseName("Red"); writeBytes("RGB ")
                writeFloat(1f); writeFloat(0f); writeFloat(0f); writeShort(2)
            }
            writeInt(c.size); write(c)
            writeShort(0xC002); writeInt(0)
            // 组外第二个颜色: CMYK 全零 = 白
            writeShort(0x0001)
            val k = bytes {
                aseName("White"); writeBytes("CMYK")
                writeFloat(0f); writeFloat(0f); writeFloat(0f); writeFloat(0f); writeShort(2)
            }
            writeInt(k.size); write(k)
        }
        val r = SwatchFileParser.parse(data, "Set.ase")
        assertEquals(listOf("Set", "Warm"), r.map { it.name })
        assertEquals(listOf("#808080", "#FFFFFF"), r[0].colors)
        assertEquals(listOf("#FF0000"), r[1].colors)
    }

    @Test
    fun `garbage and truncated input never throws`() {
        assertTrue(SwatchFileParser.parse(ByteArray(0), "a.aco").isEmpty())
        assertTrue(SwatchFileParser.parse(byteArrayOf(1, 2, 3), "a.ase").isEmpty())
        val truncated = bytes {
            writeShort(1); writeShort(5)
            acoColor(0, 65535, 0, 0, 0)
        }
        // 声明 5 个只有 1 个: 不抛异常 (空或部分结果均可)
        SwatchFileParser.parse(truncated, "t.aco")
    }
}
