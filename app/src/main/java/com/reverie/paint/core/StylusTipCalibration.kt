/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.reverie.paint.core

import com.reverie.paint.model.StylusTipOffset

/**
 * 笔尖落点校正: 修正量以设备自然方向存储，展示/微调按当前屏幕朝向换算。
 * 屏幕朝向 (display.rotation) 与设备自然坐标的换算:
 * - 0: 相同
 * - 90: 显示→设备 (x,y)→(y,−x)；设备→显示 (x,y)→(−y,x)
 * - 180: 互为反方向 (x,y)→(−x,−y)
 * - 270: 显示→设备 (x,y)→(−y,x)；设备→显示 (x,y)→(y,−x)
 */

private fun displayToDevice(x: Float, y: Float, rotation: Int): Pair<Float, Float> = when (rotation) {
    90 -> Pair(y, -x)
    180 -> Pair(-x, -y)
    270 -> Pair(-y, x)
    else -> Pair(x, y)
}

private fun deviceToDisplay(x: Float, y: Float, rotation: Int): Pair<Float, Float> = when (rotation) {
    90 -> Pair(-y, x)
    180 -> Pair(-x, -y)
    270 -> Pair(y, -x)
    else -> Pair(x, y)
}

/** 返回当前修正量的设备自然坐标 (在当前 [rotation] 下换算到显示坐标) */
fun PaintViewModel.stylusTipOffsetForDisplay(rotation: Int): StylusTipOffset {
    ensureStylusTipOffsetLoaded()
    val stored = stylusTipOffset
    val (dx, dy) = deviceToDisplay(stored.x, stored.y, rotation)
    return StylusTipOffset(dx, dy)
}

/**
 * 按校准板轻点反解修正量: 目标 (十字中心) 减去上报点 (笔尖位置) 得到显示坐标修正量，
 * 再换算为设备自然坐标存入。
 */
fun PaintViewModel.calibrateStylusTipFromTap(
    targetX: Float,
    targetY: Float,
    tapX: Float,
    tapY: Float,
    displayRotation: Int,
) {
    ensureStylusTipOffsetLoaded()
    val displayOffset = StylusTipOffset(targetX - tapX, targetY - tapY)
    val (dx, dy) = displayToDevice(displayOffset.x, displayOffset.y, displayRotation)
    val stored = StylusTipOffset(dx, dy)
    stylusTipOffset = stored
    persistStylusTipOffset(stored)
}

/** 方向键微调: (dx, dy) 为显示坐标增量，换算后累加到设备自然坐标。 */
fun PaintViewModel.nudgeStylusTipOffset(dx: Int, dy: Int, rotation: Int) {
    ensureStylusTipOffsetLoaded()
    val current = stylusTipOffsetForDisplay(rotation)
    val displayOffset = StylusTipOffset(current.x + dx.toFloat(), current.y + dy.toFloat())
    val (ux, uy) = displayToDevice(displayOffset.x, displayOffset.y, rotation)
    val stored = StylusTipOffset(ux, uy)
    stylusTipOffset = stored
    persistStylusTipOffset(stored)
}

/** 复位修正量到零。 */
fun PaintViewModel.resetStylusTipOffset() {
    ensureStylusTipOffsetLoaded()
    val stored = StylusTipOffset(0f, 0f)
    stylusTipOffset = stored
    persistStylusTipOffset(stored)
}
