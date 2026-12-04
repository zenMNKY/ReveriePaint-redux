/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.reverie.paint.model

/**
 * Display modes for the brush library preset list.
 */
enum class BrushPanelViewMode(val prefValue: String) {
    /** 3-column icon grid. */
    GRID("grid"),

    /** Compact list with icon + brush name. */
    LIST("list"),

    /** Icon + brush name + S-curve stroke preview (default). */
    STROKE_ICON_NAME("stroke_icon_name"),

    /** Brush name + full-width S-curve stroke preview. */
    STROKE_NAME("stroke_name");

    val isGrid: Boolean get() = this == GRID
    val gridColumns: Int get() = 3
    val showsStrokePreview: Boolean get() = this == STROKE_ICON_NAME || this == STROKE_NAME
    val showsPresetIcon: Boolean get() = this != STROKE_NAME

    companion object {
        fun fromPrefs(modeValue: String?, legacyGridView: Boolean): BrushPanelViewMode {
            if (!modeValue.isNullOrBlank()) {
                // 已移除的「双列」视图: 以前保存过 two_column 的用户回到默认视图 (图标 + 名称 + 笔触)
                if (modeValue == "two_column") return STROKE_ICON_NAME
                entries.firstOrNull { it.prefValue == modeValue }?.let { return it }
            }
            return if (legacyGridView) GRID else STROKE_ICON_NAME
        }
    }
}
