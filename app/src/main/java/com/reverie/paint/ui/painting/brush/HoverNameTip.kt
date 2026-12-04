/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.ui.painting.brush

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.reverie.paint.ui.theme.Morandi

/**
 * 悬停提示: 鼠标 / 手写笔悬停在 [content] 上时, 在它上方 (放不下则下方) 弹出显示完整 [text] 的小气泡。
 *
 * - 只响应鼠标与手写笔悬停; 手指触摸 (含长按拖动重排) 不会触发, 因此不会和长按手势冲突。
 * - 在 Initial 阶段只观察事件、不消费, 不影响内容自己的点击 / 拖动手势。
 * - 用于笔刷面板: 图标网格模式下的笔刷全名, 以及所有模式下被截断的笔刷组名。
 */
@Composable
internal fun HoverNameTip(
    text: String,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Box(
        modifier = modifier.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull() ?: continue
                    val isPointerDevice = change.type == PointerType.Mouse ||
                        change.type == PointerType.Stylus ||
                        change.type == PointerType.Eraser
                    when (event.type) {
                        PointerEventType.Enter, PointerEventType.Move -> hovered = isPointerDevice && !change.pressed
                        PointerEventType.Exit, PointerEventType.Press -> hovered = false
                        else -> Unit
                    }
                }
            }
        },
        contentAlignment = contentAlignment,
    ) {
        content()
        if (hovered && text.isNotBlank()) {
            Popup(
                popupPositionProvider = HoverTipPositionProvider,
                properties = PopupProperties(focusable = false, clippingEnabled = true),
            ) {
                Box(
                    modifier = Modifier
                        .shadow(6.dp, RoundedCornerShape(8.dp))
                        .background(Morandi.panelHi, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = text,
                        color = Morandi.text,
                        fontSize = 12.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 240.dp),
                    )
                }
            }
        }
    }
}

/** 气泡位置: 水平居中于锚点并夹在窗口内; 优先放在上方, 上方放不下改放下方 */
private object HoverTipPositionProvider : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = (anchorBounds.center.x - popupContentSize.width / 2)
            .coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        val above = anchorBounds.top - popupContentSize.height - 8
        val y = if (above >= 0) above else anchorBounds.bottom + 8
        return IntOffset(x, y)
    }
}
