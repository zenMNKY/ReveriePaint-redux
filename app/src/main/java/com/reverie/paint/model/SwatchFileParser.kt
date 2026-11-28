/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.model

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow
import kotlin.math.roundToInt

/** 从色板文件解析出的一个色板组: 名称 + 按文件顺序排列的 #RRGGBB 色值 (无数量上限) */
data class ImportedSwatchPalette(val name: String, val colors: List<String>)

/**
 * Adobe 色板文件解析器 (纯 Kotlin, 无 Android 依赖, 可单测):
 * - `.aco` Photoshop 色板: v1 / v2 (同时存在时取 v2), 一个文件 -> 一个色板组
 * - `.ase` Adobe Swatch Exchange: 每个颜色组 -> 一个色板组, 组外的颜色归入以文件名命名的色板组
 *
 * 色彩空间: RGB / HSB / CMYK / Lab / 灰度。专色等其它空间的条目会被跳过。
 * CMYK 与 Lab 没有 ICC 配置文件可用, 采用标准的朴素换算 (CMYK 直接换算, Lab 视为 D50 后转 sRGB)。
 * 文件损坏时不抛异常, 返回已解析出的部分 (或空列表)。
 */
object SwatchFileParser {

    fun parse(bytes: ByteArray, fileName: String): List<ImportedSwatchPalette> {
        val baseName = fileName.substringBeforeLast('.').ifBlank { "Swatches" }
        val result = runCatching {
            when {
                isAse(bytes) -> parseAse(bytes, baseName)
                fileName.endsWith(".ase", ignoreCase = true) -> parseAse(bytes, baseName)
                else -> parseAco(bytes, baseName)
            }
        }.getOrDefault(emptyList())
        return result.filter { it.colors.isNotEmpty() }
    }

    private fun isAse(b: ByteArray): Boolean =
        b.size >= 4 && b[0] == 'A'.code.toByte() && b[1] == 'S'.code.toByte() &&
            b[2] == 'E'.code.toByte() && b[3] == 'F'.code.toByte()

    // ------------------------------------------------------------------ ACO

    private class AcoColor(val space: Int, val w: Int, val x: Int, val y: Int, val z: Int)

    internal fun parseAco(bytes: ByteArray, name: String): List<ImportedSwatchPalette> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)

        /** 读取 [n] 个条目; v2 条目在颜色数据后多一个 u32 名称长度 (字符数, 含结尾 0) + UTF-16BE 名称 */
        fun readSection(n: Int, withNames: Boolean): List<String> {
            val out = ArrayList<String>()
            for (i in 0 until n) {
                val c = AcoColor(
                    buf.short.toInt() and 0xFFFF,
                    buf.short.toInt() and 0xFFFF,
                    buf.short.toInt() and 0xFFFF,
                    buf.short.toInt() and 0xFFFF,
                    buf.short.toInt() and 0xFFFF,
                )
                if (withNames) {
                    val nameChars = buf.int
                    val nameBytes = nameChars.toLong() * 2L
                    if (nameChars < 0 || nameBytes > buf.remaining()) throw BufferUnderflowException()
                    buf.position(buf.position() + nameBytes.toInt())
                }
                acoToRgb(c)?.let { out.add(it) }
            }
            return out
        }

        val version = buf.short.toInt() and 0xFFFF
        val count = buf.short.toInt() and 0xFFFF
        if (version == 2) {
            return listOf(ImportedSwatchPalette(name, readSection(count, withNames = true)))
        }
        // v1 段在前, 通常紧跟同样颜色的 v2 段 (多了名称); v2 能读出内容时优先采用
        var chosen = readSection(count, withNames = false)
        if (buf.remaining() >= 4 && (buf.short.toInt() and 0xFFFF) == 2) {
            val v2Count = buf.short.toInt() and 0xFFFF
            val v2 = runCatching { readSection(v2Count, withNames = true) }.getOrDefault(emptyList())
            if (v2.isNotEmpty()) chosen = v2
        }
        return listOf(ImportedSwatchPalette(name, chosen))
    }

    private fun acoToRgb(c: AcoColor): String? = when (c.space) {
        0 -> rgbHex(c.w / 257f, c.x / 257f, c.y / 257f)
        1 -> hsbToHex(c.w / 65535f * 360f, c.x / 65535f, c.y / 65535f)
        // ACO 的 CMYK 为反相存储: 0 = 100% 油墨, 65535 = 0%
        2 -> cmykToHex(1f - c.w / 65535f, 1f - c.x / 65535f, 1f - c.y / 65535f, 1f - c.z / 65535f)
        7 -> labToHex(c.w / 100f, c.x.toShort() / 100f, c.y.toShort() / 100f)
        8 -> {
            val g = (c.w / 10000f).coerceIn(0f, 1f) * 255f
            rgbHex(g, g, g)
        }
        else -> null
    }

    // ------------------------------------------------------------------ ASE

    private class Builder(val name: String) {
        val colors = ArrayList<String>()
    }

    internal fun parseAse(bytes: ByteArray, fileName: String): List<ImportedSwatchPalette> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        buf.position(4)
        buf.short // major
        buf.short // minor
        val blocks = buf.int

        val all = ArrayList<Builder>()
        val root = Builder(fileName)
        all.add(root)
        val stack = ArrayList<Builder>()
        stack.add(root)

        try {
            var i = 0
            while (i < blocks && buf.remaining() >= 6) {
                i++
                val type = buf.short.toInt() and 0xFFFF
                val length = buf.int
                if (length < 0 || length > buf.remaining()) break
                val end = buf.position() + length
                when (type) {
                    0xC001 -> {
                        val group = Builder(readUtf16(buf).ifBlank { fileName })
                        all.add(group)
                        stack.add(group)
                    }
                    0xC002 -> if (stack.size > 1) stack.removeAt(stack.size - 1)
                    0x0001 -> {
                        readUtf16(buf) // 颜色名 (色板只存色值)
                        val model = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
                        val hex = when (model) {
                            "RGB " -> rgbHex(buf.float * 255f, buf.float * 255f, buf.float * 255f)
                            "CMYK" -> cmykToHex(buf.float, buf.float, buf.float, buf.float)
                            "LAB " -> labToHex(buf.float * 100f, buf.float, buf.float)
                            "Gray" -> buf.float.let { rgbHex(it * 255f, it * 255f, it * 255f) }
                            else -> null
                        }
                        if (hex != null) stack.last().colors.add(hex)
                    }
                }
                buf.position(end) // 以块长度为准, 容忍未知扩展字段
            }
        } catch (_: BufferUnderflowException) {
            // 文件被截断: 保留已解析部分
        }
        return all.map { ImportedSwatchPalette(it.name, it.colors) }
    }

    /** 读取 [u16 字符数(含结尾 0)] + UTF-16BE 字符 */
    private fun readUtf16(buf: ByteBuffer): String {
        val len = buf.short.toInt() and 0xFFFF
        val sb = StringBuilder()
        for (i in 0 until len) {
            val ch = buf.short.toInt() and 0xFFFF
            if (ch != 0) sb.append(ch.toChar())
        }
        return sb.toString()
    }

    // ----------------------------------------------------------- 色彩换算

    private fun toByte(v: Float): Int = v.roundToInt().coerceIn(0, 255)

    private fun rgbHex(r: Float, g: Float, b: Float): String =
        "#%02X%02X%02X".format(toByte(r), toByte(g), toByte(b))

    private fun cmykToHex(c: Float, m: Float, y: Float, k: Float): String {
        val cc = c.coerceIn(0f, 1f); val mm = m.coerceIn(0f, 1f)
        val yy = y.coerceIn(0f, 1f); val kk = k.coerceIn(0f, 1f)
        return rgbHex(
            255f * (1f - cc) * (1f - kk),
            255f * (1f - mm) * (1f - kk),
            255f * (1f - yy) * (1f - kk),
        )
    }

    private fun hsbToHex(hDeg: Float, s: Float, v: Float): String {
        val h = ((hDeg % 360f) + 360f) % 360f / 60f
        val ss = s.coerceIn(0f, 1f); val vv = v.coerceIn(0f, 1f)
        val i = h.toInt()
        val f = h - i
        val p = vv * (1f - ss)
        val q = vv * (1f - ss * f)
        val t = vv * (1f - ss * (1f - f))
        val (r, g, b) = when (i % 6) {
            0 -> Triple(vv, t, p)
            1 -> Triple(q, vv, p)
            2 -> Triple(p, vv, t)
            3 -> Triple(p, q, vv)
            4 -> Triple(t, p, vv)
            else -> Triple(vv, p, q)
        }
        return rgbHex(r * 255f, g * 255f, b * 255f)
    }

    /** CIE Lab (D50, Adobe 惯例) -> sRGB, 超出色域的分量直接夹取 */
    private fun labToHex(l: Float, a: Float, b: Float): String {
        val fy = (l + 16f) / 116f
        val fx = fy + a / 500f
        val fz = fy - b / 200f
        fun inv(t: Float): Float {
            val t3 = t * t * t
            return if (t3 > 0.008856f) t3 else (t - 16f / 116f) / 7.787f
        }
        val x = inv(fx) * 0.9642f
        val y = inv(fy)
        val z = inv(fz) * 0.8249f
        // XYZ(D50) -> 线性 sRGB (Bradford 适配后的矩阵)
        val rl = 3.1338561f * x - 1.6168667f * y - 0.4906146f * z
        val gl = -0.9787684f * x + 1.9161415f * y + 0.0334540f * z
        val bl = 0.0719453f * x - 0.2289914f * y + 1.4052427f * z
        fun gamma(c: Float): Float {
            val v = c.coerceIn(0f, 1f)
            return if (v <= 0.0031308f) 12.92f * v else 1.055f * v.toDouble().pow(1.0 / 2.4).toFloat() - 0.055f
        }
        return rgbHex(gamma(rl) * 255f, gamma(gl) * 255f, gamma(bl) * 255f)
    }
}
