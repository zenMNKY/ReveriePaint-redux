/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.reverie.paint.core.stylus

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import com.reverie.paint.core.PaintViewModel

/**
 * Common contract for vendor-specific stylus drivers and hardware adaptations.
 * Implement this interface to add support for any stylus brand (e.g. OPPO, Samsung, Huawei, Xiaomi).
 */
interface StylusBrandAdapter {
    val brand: StylusBrand

    /**
     * Inspects system environment (Bluetooth devices, Build properties, system settings,
     * input device manager) to detect whether this brand's stylus is supported and connected.
     */
    fun detect(context: Context, vm: PaintViewModel): StylusDeviceDetected?

    /**
     * Lifecycle: initialize broadcast receivers, content observers, or AIDL clients.
     */
    fun register(context: Context, vm: PaintViewModel, feedbackManager: StylusFeedbackManager) {}

    /**
     * Lifecycle: unregister receivers and listeners.
     */
    fun unregister(context: Context) {}

    /**
     * Lifecycle: dispatched when host activity window focus changes.
     * Crucial for brands (like HUAWEI M-Pencil) that enforce window focus binding for gesture broadcasts.
     */
    fun onWindowFocusChanged(activity: android.app.Activity, hasFocus: Boolean) {}

    /**
     * Lifecycle: dispatched on host activity onResume.
     */
    fun onActivityResume(activity: android.app.Activity) {}

    /**
     * Lifecycle: dispatched on host activity onPause.
     */
    fun onActivityPause(activity: android.app.Activity) {}

    /**
     * Synchronize settings mirror when settings are modified.
     */
    fun syncSettings(vm: PaintViewModel, feedbackManager: StylusFeedbackManager) {}

    /**
     * Intercept or process stylus physical key events (e.g. barrel button, Bluetooth remote).
     * @return true if consumed.
     */
    fun onStylusKeyEvent(
        event: KeyEvent,
        vm: PaintViewModel,
        feedbackManager: StylusFeedbackManager,
    ): Boolean = false

    /**
     * Intercept or process stylus motion events (e.g. side button state, barrel touch, hover).
     * @return true if consumed.
     */
    fun onStylusMotionEvent(
        event: MotionEvent,
        vm: PaintViewModel,
        feedbackManager: StylusFeedbackManager,
    ): Boolean = false

    /**
     * True if the physical stylus side-button is currently tracked as held down.
     * Used by StylusDriver.isSideButtonEraseActive when devices emit KeyEvents rather than MotionEvent buttonState.
     */
    val isSideButtonPressed: Boolean get() = false

    /**
     * 笔身主键 / 副键当前是否被按住, 供「按住平移 / 缩放画布」判定 (StylusDriver.heldCanvasNavigationTool)。
     * 默认把任意侧键视为主键; 能区分两个键的适配器 (小米 / 通用) 应覆盖。
     * 适配器自己不追踪 (如 vivo) 时, 画布层会回退到 MotionEvent.buttonState 判断。
     */
    val isPrimaryButtonHeld: Boolean get() = isSideButtonPressed
    val isSecondaryButtonHeld: Boolean get() = false
    /** 第三个笔键 (通用手写笔 / 数位板的中键等) 是否被按住; 多数品牌没有 */
    val isTertiaryButtonHeld: Boolean get() = false

    /**
     * Notifies the adapter that the stylus left the hover field (ACTION_HOVER_EXIT).
     * Adapters tracking side-button state across hover events must reset it here,
     * otherwise a button held down during exit stays latched until the next hover move.
     */
    fun onStylusHoverExited(vm: PaintViewModel, feedbackManager: StylusFeedbackManager) {}

    /**
     * Flushes any pending single-click action immediately when the stylus touches down
     * to begin a stroke (without the side button held), so the stroke starts with the
     * intended tool instead of switching mid-stroke.
     * @return true if a pending action was flushed.
     */
    fun flushPendingSingleClickOnTouchDown(vm: PaintViewModel, feedbackManager: StylusFeedbackManager): Boolean = false

    /**
     * Intercept or process generic motion events (e.g. ACTION_SCROLL barrel slide).
     * @return true if consumed.
     */
    fun onGenericMotionEvent(
        event: MotionEvent,
        vm: PaintViewModel,
        feedbackManager: StylusFeedbackManager,
    ): Boolean = false

    /**
     * Release any bound service connections or hardware resources.
     */
    fun release() {}
}
