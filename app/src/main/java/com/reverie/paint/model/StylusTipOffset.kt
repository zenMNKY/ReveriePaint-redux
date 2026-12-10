/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.reverie.paint.model

/**
 * 笔尖落点校正量 (设备自然方向 px)。
 *
 * 校正量以设备自然（竖屏）方向存储，展示与微调时按当前屏幕朝向换算，
 * 因此横竖屏切换不会把补偿方向拧反。
 */
data class StylusTipOffset(
    val x: Float,
    val y: Float,
) {
    /** 修正量是否为零 (x 与 y 均为 0）。 */
    val isZero: Boolean
        get() = x == 0f && y == 0f
}
