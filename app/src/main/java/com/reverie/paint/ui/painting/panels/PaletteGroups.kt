/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.ui.painting.panels

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.reverie.paint.R
import com.reverie.paint.core.PaintViewModel
import com.reverie.paint.core.PaintViewModel.ColorPaletteItem
import com.reverie.paint.core.allPalettes
import com.reverie.paint.core.movePalette
import com.reverie.paint.core.movePaletteColor
import com.reverie.paint.core.persistUserPalettes
import com.reverie.paint.core.setPaletteCollapsed
import com.reverie.paint.ui.theme.Morandi

/**
 * 色板组列表 (类似 Clip Studio 的色集): 主颜色面板的色板页与快捷颜色 / OKLCH 小窗的色板页共用。
 *
 * - 每个色板是一个可折叠的「组」: 点标题行折叠 / 展开, 折叠状态随色板持久化。
 * - 长按标题行右侧的 ≡ 把手后上下拖动即可调整组的顺序; 排在第一的组即常驻色卡
 *   (取色轮 / 方块页底部的快捷色块、和谐色 / 明暗球的「存入色板」都用它)。
 *   建议先折叠各组再排序, 列表会更短。
 * - 色数没有上限 (格子数随色数增长)。
 * - 本组件自身不滚动, 由调用方包在 verticalScroll 容器里。
 *
 * @param headerActions 标题行里 ≡ 把手左侧的额外操作 (如「⋯」菜单、「+」存入当前色)
 * @param onColorLongPress 长按某个色块
 * @param onEmptySlotClick 点击空位 (快捷存入当前色)
 */
@Composable
internal fun PaletteGroupsList(
    vm: PaintViewModel,
    onColorSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** 高亮的当前色 (默认当前画笔色; 色板页由调用方传入「面板当前色」) */
    selectedColor: String = vm.brushColor,
    compact: Boolean = false,
    headerActions: @Composable RowScope.(ColorPaletteItem) -> Unit = {},
    onColorLongPress: ((ColorPaletteItem, Int) -> Unit)? = null,
    onEmptySlotClick: ((ColorPaletteItem) -> Unit)? = null,
) {
    val haptic = LocalHapticFeedback.current
    val gap = if (compact) 6.dp else 10.dp
    val gapPx = with(LocalDensity.current) { gap.toPx() }

    // 每个组当前的高度 (px), 拖动时据此判断何时越过相邻组
    val heights = remember { mutableStateMapOf<String, Int>() }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        for (palette in vm.allPalettes) {
            // key: 组被重排后 Compose 保留各自状态, 拖动手势协程不会被打断
            key(palette.id) {
                val isDragging = draggingId == palette.id
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onSizeChanged { heights[palette.id] = it.height }
                        .zIndex(if (isDragging) 1f else 0f)
                        .graphicsLayer { translationY = if (isDragging) dragOffset else 0f }
                        .then(if (isDragging) Modifier.shadow(6.dp, RoundedCornerShape(8.dp)) else Modifier),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    PaletteGroupHeader(
                        palette = palette,
                        compact = compact,
                        onToggleCollapsed = { vm.setPaletteCollapsed(palette.id, !palette.collapsed) },
                        headerActions = headerActions,
                        dragModifier = Modifier.pointerInput(palette.id) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    draggingId = palette.id
                                    dragOffset = 0f
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dragOffset += amount.y
                                    val list = vm.allPalettes
                                    val idx = list.indexOfFirst { it.id == palette.id }
                                    if (idx < 0) return@detectDragGesturesAfterLongPress
                                    if (dragOffset > 0f && idx < list.lastIndex) {
                                        // 越过下一个组一半高度即与之交换位置
                                        val step = (heights[list[idx + 1].id] ?: 0) + gapPx
                                        if (step > 0f && dragOffset > step / 2f) {
                                            vm.movePalette(palette.id, idx + 1)
                                            dragOffset -= step
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                    } else if (dragOffset < 0f && idx > 0) {
                                        val step = (heights[list[idx - 1].id] ?: 0) + gapPx
                                        if (step > 0f && -dragOffset > step / 2f) {
                                            vm.movePalette(palette.id, idx - 1)
                                            dragOffset += step
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                    }
                                },
                                onDragEnd = {
                                    draggingId = null
                                    dragOffset = 0f
                                    vm.persistUserPalettes()
                                },
                                onDragCancel = {
                                    draggingId = null
                                    dragOffset = 0f
                                    vm.persistUserPalettes()
                                },
                            )
                        },
                    )

                    if (!palette.collapsed) {
                        val longPress: ((Int) -> Unit)? =
                            onColorLongPress?.let { cb -> { idx: Int -> cb(palette, idx) } }
                        val emptyClick: (() -> Unit)? =
                            onEmptySlotClick?.let { cb -> { cb(palette) } }
                        SquarePaletteSwatchesGrid(
                            colors = palette.colors,
                            selectedColor = selectedColor,
                            onColorSelect = onColorSelect,
                            onColorLongPress = longPress,
                            onEmptySlotClick = emptyClick,
                            // 按住色块直接拖动即可在本组内重排; 点按选色, 长按删除 (原有行为)
                            onColorMove = { from, to -> vm.movePaletteColor(palette.id, from, to) },
                        )
                    }
                }
            }
        }
    }
}

/** 组标题行: [折叠箭头 + 名称 + 色数] [额外操作] [≡ 排序把手] */
@Composable
private fun PaletteGroupHeader(
    palette: ColorPaletteItem,
    compact: Boolean,
    onToggleCollapsed: () -> Unit,
    headerActions: @Composable RowScope.(ColorPaletteItem) -> Unit,
    dragModifier: Modifier,
) {
    val fontSize = if (compact) 11.sp else 12.sp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(if (compact) 24.dp else 28.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(5.dp))
                .clickable(onClick = onToggleCollapsed)
                .padding(horizontal = 2.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                painter = painterResource(if (palette.collapsed) R.drawable.ic_chevron else R.drawable.ic_chevron_down),
                contentDescription = stringResource(
                    if (palette.collapsed) R.string.color_pal_expand else R.string.color_pal_collapse,
                ),
                tint = Morandi.subText,
                modifier = Modifier.size(12.dp),
            )
            Text(
                text = palette.name,
                color = Morandi.text,
                fontSize = fontSize,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                text = "${palette.colors.size}",
                color = Morandi.subText,
                fontSize = 9.sp,
            )
        }

        headerActions(palette)

        Spacer(Modifier.width(2.dp))
        // 排序把手: 长按后上下拖动
        androidx.compose.foundation.layout.Box(
            modifier = Modifier
                .size(if (compact) 24.dp else 28.dp)
                .then(dragModifier),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_menu),
                contentDescription = stringResource(R.string.color_pal_reorder),
                tint = Morandi.subText,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}
