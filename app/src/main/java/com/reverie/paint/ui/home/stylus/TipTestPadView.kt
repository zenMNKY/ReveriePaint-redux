/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.reverie.paint.ui.home.stylus

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View

/**
 * 校准弹窗里的原生试画面板 (与主画布同源: 直接吃手写笔 MotionEvent，光栅化描线，
 * 只 invalidate 自己)。面板上绘制 3x3 网格、中心十字，以及"修正后落点"标记。
 */
class TipTestPadView(context: Context) : View(context) {

    var onStrokeActiveChanged: ((Boolean) -> Unit)? = null

    var accentColor: Int = 0
    var padColor: Int = 0
    var gridColor: Int = 0
    var hintColor: Int = 0

    private var tipOffsetX: Float = 0f
    private var tipOffsetY: Float = 0f

    private val strokePath = Path()
    private var isStrokeActive: Boolean = false

    fun setTipOffset(x: Float, y: Float) {
        tipOffsetX = x
        tipOffsetY = y
        invalidate()
    }

    fun resetTestPad() {
        strokePath.reset()
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount <= 0) return false
        val toolType = event.getToolType(0)
        if (toolType != MotionEvent.TOOL_TYPE_STYLUS && toolType != MotionEvent.TOOL_TYPE_ERASER) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isStrokeActive = true
                strokePath.moveTo(event.getX(0), event.getY(0))
                onStrokeActiveChanged?.invoke(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (isStrokeActive) {
                    strokePath.lineTo(event.getX(0), event.getY(0))
                }
            }
            MotionEvent.ACTION_UP -> {
                if (isStrokeActive) {
                    isStrokeActive = false
                    onStrokeActiveChanged?.invoke(false)
                }
            }
            else -> Unit
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(padColor)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val step = w / 3f

        // 3x3 网格
        val gridPaint = Paint().apply { color = gridColor }
        for (i in 1..2) {
            canvas.drawLine(step * i, 0f, step * i, h, gridPaint)
            canvas.drawLine(0f, step * i, w, step * i, gridPaint)
        }

        val cx = w / 2f
        val cy = h / 2f

        // 中心十字 + 中心点 (hintColor 用于靶心点)
        val accentPaint = Paint().apply {
            color = accentColor
            style = Paint.Style.STROKE
            strokeWidth = 1.4f
        }
        canvas.drawLine(cx - 18f, cy, cx + 18f, cy, accentPaint)
        canvas.drawLine(cx, cy - 18f, cx, cy + 18f, accentPaint)
        val hintPaint = Paint().apply { color = hintColor }
        canvas.drawCircle(cx, cy, 4f, hintPaint)

        // 笔触描线 (accentColor)
        val strokePaint = Paint().apply {
            color = accentColor
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        canvas.drawPath(strokePath, strokePaint)

        // "修正后落点"标记 = 十字中心 + 修正量
        if (tipOffsetX != 0f || tipOffsetY != 0f) {
            val mx = cx + tipOffsetX
            val my = cy + tipOffsetY
            if (mx in -20f..(w + 20f) && my in -20f..(h + 20f)) {
                val linePaint = Paint().apply { color = accentColor }
                canvas.drawLine(cx, cy, mx, my, linePaint)
                val circlePaint = Paint().apply { color = accentColor }
                canvas.drawCircle(mx, my, 6f, circlePaint)
            }
        }
    }
}
