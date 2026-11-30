/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.ui.painting

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.delay

/** 展开动画的覆盖时长: 开窗 / 展开后这段时间内, 窗口每次尺寸变化都重新贴回屏内 */
private const val FIT_ARMED_MILLIS = 700L

/** 尺寸稳定多久后才落盘一次 (避免展开动画每帧 apply 偏好) */
private const val FIT_PERSIST_DEBOUNCE_MILLIS = 150L

/**
 * 快捷小窗「开窗 / 展开时整窗入屏」的共用副作用 (OKLCH / 颜色 / 图层小窗共用)。
 *
 * 折叠球在屏幕角落被点开、或在笔尖位置开窗时, 展开后的整窗会越过屏幕边缘。
 * 拖拽夹取 (clampQuickWindowsToSafeArea) 只保住拖把手, 所以这里补上整窗入屏:
 * - 仅在「开窗」与「展开」之后的 [FIT_ARMED_MILLIS] 内生效 (覆盖展开动画);
 *   之后用户手动把窗体拖到屏外、或窗口内容尺寸变化 (切换视角) 都不再干预, 只要拖把手仍在屏内即可。
 * - 旋转不在此处理 (宿主尺寸此刻可能还是旧方向的), 仍走 handleOrientationChange 的既有夹取。
 * - 位移期间不落盘, 尺寸稳定后才 [persist] 一次。
 *
 * @param fit 把窗口推回屏内, 返回坐标是否被改动 (窗口尺寸此刻已写入 ViewModel)
 * @param persist 落盘当前窗口状态
 */
@Composable
internal fun QuickWindowFitInsideEffect(
    isCollapsed: Boolean,
    windowSize: IntSize,
    fit: () -> Boolean,
    persist: () -> Unit,
    /** 变化时重新「上膛」(例如快捷操作栏切换布局后窗口形状变了, 需要再贴回屏内一次) */
    rearmKey: Any? = null,
) {
    val currentFit by rememberUpdatedState(fit)
    val currentPersist by rememberUpdatedState(persist)
    val armed = remember { BooleanArray(1) { true } }
    val movedPending = remember { BooleanArray(1) }

    LaunchedEffect(isCollapsed, rearmKey) {
        if (isCollapsed) {
            armed[0] = false
        } else {
            armed[0] = true
            delay(FIT_ARMED_MILLIS)
            armed[0] = false
        }
    }
    LaunchedEffect(isCollapsed, windowSize) {
        if (isCollapsed || !armed[0]) return@LaunchedEffect
        if (windowSize.width <= 0 || windowSize.height <= 0) return@LaunchedEffect
        if (currentFit()) movedPending[0] = true
        if (movedPending[0]) {
            delay(FIT_PERSIST_DEBOUNCE_MILLIS)
            movedPending[0] = false
            currentPersist()
        }
    }
}
