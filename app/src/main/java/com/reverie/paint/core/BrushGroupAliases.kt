/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 内置笔刷分组的用户自定义: 重命名与隐藏 (「删除」)。
 *
 * 内置分组的名字来自内置笔刷自带的分组信息, 笔刷本身只读, 所以不去改笔刷的归组, 而是在显示层做两件事:
 * - [aliases]: 内置名 -> 用户改的名字, 仅影响显示; 笔刷仍按原内置名归组, 以后版本新增到该组的内置笔刷也会进同一组。
 * - [hidden]: 被用户「删除」的内置分组不再出现在分组列表; 组里的内置笔刷仍可在「全部」里找到。
 *   用同一个名字重新创建分组即可恢复。
 *
 * 这两项持久化在 brush_groups 偏好里 (随备份走, 见 BrushBackupMerge), 由 PaintViewModelBrush 读写。
 * 放在独立对象里是因为分组显示名函数 (brushCategoryDisplayName) 在很多界面里被直接调用, 不持有 ViewModel。
 */
object BrushGroupAliases {
    var aliases by mutableStateOf<Map<String, String>>(emptyMap())
    var hidden by mutableStateOf<List<String>>(emptyList())
}
