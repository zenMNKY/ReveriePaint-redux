/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.reverie.paint.ui.painting.panels

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import com.reverie.paint.model.FontGroup
import com.reverie.paint.ui.painting.TextInputGuard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.reverie.paint.R
import com.reverie.paint.core.FontItem
import com.reverie.paint.core.FontManager
import com.reverie.paint.core.PaintViewModel
import com.reverie.paint.ui.theme.Morandi
import com.reverie.paint.ui.theme.Theme
import com.reverie.paint.core.showActionToast
import top.reverienook.revo.ui.RevoTextButton

/**
 * 字体选择器弹窗 (支持系统预设分类与外部 TTF/OTF 自定义字体导入、预览与管理)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FontPickerDialog(
    vm: PaintViewModel,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val cfg = vm.typographyConfig
    var customFonts by remember { mutableStateOf(FontManager.loadCustomFonts(context)) }
    val presetFonts = remember { FontManager.getPresets(context) }

    // 字体分组: activeGroupId == null 表示「全部」(保持原来的预设 / 自定义分栏), 否则只显示该分组里的字体
    var groups by remember { mutableStateOf(FontManager.loadGroups(context)) }
    var activeGroupId by remember { mutableStateOf<String?>(null) }
    var groupDialog by remember { mutableStateOf<GroupDialogState?>(null) }
    var assignFont by remember { mutableStateOf<FontItem?>(null) }
    if (activeGroupId != null && groups.none { it.id == activeGroupId }) activeGroupId = null

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val item = FontManager.importFontFromUri(context, uri)
            if (item != null) {
                customFonts = FontManager.loadCustomFonts(context)
                vm.typographyConfig = vm.typographyConfig.copy(
                    fontFamilyName = item.id,
                    fontPath = item.filePath,
                )
                vm.showActionToast(R.string.typography_font_import_success, R.drawable.ic_check)
            } else {
                vm.showActionToast(R.string.typography_font_import_failed, R.drawable.ic_alert_triangle)
            }
        }
    }

    BasicAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier
            .fillMaxWidth(0.92f)
            .clip(Theme.cornerShape(16.dp))
            .background(Morandi.panelHi)
            .border(1.dp, Morandi.hairline, Theme.cornerShape(16.dp)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 顶栏：标题与关闭按钮
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = painterResource(R.drawable.ic_text),
                        contentDescription = null,
                        tint = Morandi.accent,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.typography_font_picker_title),
                        color = Morandi.text,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Morandi.panel)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_x),
                        contentDescription = null,
                        tint = Morandi.subText,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            // 分组栏: 全部 | 各分组 | +  (点分组筛选; 长按分组重命名 / 删除)
            FontGroupBar(
                groups = groups,
                activeGroupId = activeGroupId,
                onSelect = { activeGroupId = it },
                onCreate = { groupDialog = GroupDialogState.Create },
                onEdit = { groupDialog = GroupDialogState.Edit(it) },
            )

            // 字体列表
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 4.dp),
            ) {
                val activeGroup = groups.firstOrNull { it.id == activeGroupId }
                if (activeGroup != null) {
                    val groupFonts = (presetFonts + customFonts).filter { it.id in activeGroup.fontIds }
                    if (groupFonts.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Morandi.panel.copy(alpha = 0.5f))
                                    .padding(vertical = 16.dp, horizontal = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = stringResource(R.string.font_group_empty),
                                    color = Morandi.subText,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                    items(groupFonts, key = { "g_" + it.id }) { item ->
                        val isSelected = if (item.isCustom) {
                            cfg.fontPath == item.filePath || cfg.fontFamilyName == item.id
                        } else {
                            cfg.fontPath.isNullOrBlank() && cfg.fontFamilyName == item.id
                        }
                        FontItemCard(
                            font = item,
                            selected = isSelected,
                            onSelect = {
                                vm.typographyConfig = if (item.isCustom) {
                                    cfg.copy(fontFamilyName = item.id, fontPath = item.filePath)
                                } else {
                                    cfg.copy(fontFamilyName = item.id, fontPath = null)
                                }
                            },
                            onGroups = { assignFont = item },
                            onDelete = if (item.isCustom) {
                                {
                                    FontManager.deleteCustomFont(context, item)
                                    customFonts = FontManager.loadCustomFonts(context)
                                    groups = FontManager.loadGroups(context)
                                    if (isSelected) {
                                        vm.typographyConfig = cfg.copy(fontFamilyName = "system:default", fontPath = null)
                                    }
                                }
                            } else null,
                        )
                    }
                } else {
                // 1. 系统与预设字体分类
                item {
                    Text(
                        text = stringResource(R.string.typography_font_preset_category),
                        color = Morandi.subText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 2.dp),
                    )
                }

                items(presetFonts, key = { it.id }) { item ->
                    val isSelected = cfg.fontPath.isNullOrBlank() && (
                        cfg.fontFamilyName == item.id ||
                            (item.id == "system:default" && (cfg.fontFamilyName == "default" || cfg.fontFamilyName == "系统默认")) ||
                            (item.id == "system:serif" && (cfg.fontFamilyName == "serif" || cfg.fontFamilyName == "衬线体")) ||
                            (item.id == "system:monospace" && (cfg.fontFamilyName == "monospace" || cfg.fontFamilyName == "等宽体")) ||
                            (item.id == "system:cursive" && (cfg.fontFamilyName == "cursive" || cfg.fontFamilyName == "手写体"))
                    )

                    FontItemCard(
                        font = item,
                        selected = isSelected,
                        onSelect = {
                            vm.typographyConfig = cfg.copy(fontFamilyName = item.id, fontPath = null)
                        },
                        onGroups = { assignFont = item },
                    )
                }

                // 2. 自定义导入字体分类
                item {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.typography_font_custom_category),
                        color = Morandi.subText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 2.dp),
                    )
                }

                if (customFonts.isEmpty()) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(Theme.cornerShape(8.dp))
                                .background(Morandi.panel.copy(alpha = 0.5f))
                                .padding(vertical = 16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.typography_font_empty_custom),
                                color = Morandi.subText,
                                fontSize = 12.sp,
                            )
                        }
                    }
                } else {
                    items(customFonts, key = { it.id }) { item ->
                        val isSelected = cfg.fontPath == item.filePath || cfg.fontFamilyName == item.id

                        FontItemCard(
                            font = item,
                            selected = isSelected,
                            onSelect = {
                                vm.typographyConfig = cfg.copy(
                                    fontFamilyName = item.id,
                                    fontPath = item.filePath,
                                )
                            },
                            onGroups = { assignFont = item },
                            onDelete = {
                                FontManager.deleteCustomFont(context, item)
                                customFonts = FontManager.loadCustomFonts(context)
                                groups = FontManager.loadGroups(context)
                                if (isSelected) {
                                    vm.typographyConfig = cfg.copy(fontFamilyName = "system:default", fontPath = null)
                                }
                            },
                        )
                    }
                }
                }
            }

            // 底部操作按钮：导入本地字体
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(Theme.cornerShape(10.dp))
                    .background(Morandi.accent.copy(alpha = 0.12f))
                    .border(1.dp, Morandi.accent.copy(alpha = 0.4f), Theme.cornerShape(10.dp))
                    .clickable { importLauncher.launch(arrayOf("*/*")) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_folder_plus),
                        contentDescription = null,
                        tint = Morandi.accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.typography_font_import_btn),
                        color = Morandi.accent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }

    // 新建 / 重命名 / 删除分组
    groupDialog?.let { state ->
        val editing = (state as? GroupDialogState.Edit)?.group
        var text by remember(state) { mutableStateOf(editing?.name ?: "") }
        TextInputGuard(vm)
        AlertDialog(
            onDismissRequest = { groupDialog = null },
            containerColor = Morandi.panel,
            shape = RoundedCornerShape(14.dp),
            title = {
                Text(
                    stringResource(if (editing == null) R.string.font_group_new else R.string.font_group_rename),
                    color = Morandi.text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.font_group_name_hint), color = Morandi.subText) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Morandi.text,
                        unfocusedTextColor = Morandi.text,
                        focusedBorderColor = Morandi.accent,
                        unfocusedBorderColor = Color.Transparent,
                        focusedContainerColor = Morandi.panelHi,
                        unfocusedContainerColor = Morandi.panelHi,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                RevoTextButton(
                    onClick = {
                        if (text.isNotBlank()) {
                            if (editing == null) {
                                groups = FontManager.createGroup(context, text)
                                activeGroupId = groups.lastOrNull()?.id
                            } else {
                                groups = FontManager.renameGroup(context, editing.id, text)
                            }
                            groupDialog = null
                        }
                    },
                    contentColor = Morandi.accent,
                ) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (editing != null) {
                        RevoTextButton(
                            onClick = {
                                groups = FontManager.deleteGroup(context, editing.id)
                                if (activeGroupId == editing.id) activeGroupId = null
                                groupDialog = null
                            },
                            contentColor = Morandi.accentHi,
                        ) {
                            Text(stringResource(R.string.font_group_delete))
                        }
                    }
                    RevoTextButton(onClick = { groupDialog = null }, contentColor = Morandi.subText) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            },
        )
    }

    // 把字体加入 / 移出分组 (一个字体可同时属于多个分组)
    assignFont?.let { font ->
        AlertDialog(
            onDismissRequest = { assignFont = null },
            containerColor = Morandi.panel,
            shape = RoundedCornerShape(14.dp),
            title = {
                Text(
                    stringResource(R.string.font_group_assign_title),
                    color = Morandi.text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(font.displayName, color = Morandi.subText, fontSize = 12.sp, maxLines = 1)
                    if (groups.isEmpty()) {
                        Text(
                            stringResource(R.string.font_group_assign_none),
                            color = Morandi.subText,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 6.dp),
                        )
                    }
                    groups.forEach { g ->
                        val member = font.id in g.fontIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { groups = FontManager.setFontInGroup(context, font.id, g.id, !member) }
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Checkbox(
                                checked = member,
                                onCheckedChange = null,
                                colors = CheckboxDefaults.colors(
                                    checkedColor = Morandi.accent,
                                    uncheckedColor = Morandi.border,
                                ),
                            )
                            Text(g.name, color = Morandi.text, fontSize = 13.sp, maxLines = 1)
                        }
                    }
                    RevoTextButton(
                        onClick = { groupDialog = GroupDialogState.Create },
                        contentColor = Morandi.accent,
                    ) {
                        Text(stringResource(R.string.font_group_new))
                    }
                }
            },
            confirmButton = {
                RevoTextButton(onClick = { assignFont = null }, contentColor = Morandi.accent) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
        )
    }
}

private sealed interface GroupDialogState {
    data object Create : GroupDialogState
    data class Edit(val group: FontGroup) : GroupDialogState
}

/** 分组栏: 「全部」+ 各分组 + 「+」; 点分组筛选, 长按分组弹出重命名 / 删除 */
@Composable
private fun FontGroupBar(
    groups: List<FontGroup>,
    activeGroupId: String?,
    onSelect: (String?) -> Unit,
    onCreate: () -> Unit,
    onEdit: (FontGroup) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FontGroupChip(
            text = stringResource(R.string.font_group_all),
            selected = activeGroupId == null,
            onClick = { onSelect(null) },
        )
        groups.forEach { g ->
            FontGroupChip(
                text = g.name,
                selected = activeGroupId == g.id,
                onClick = { onSelect(g.id) },
                onLongClick = { onEdit(g) },
            )
        }
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(Morandi.panel)
                .clickable(onClick = onCreate),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_plus),
                contentDescription = stringResource(R.string.font_group_new),
                tint = Morandi.subText,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

@Composable
private fun FontGroupChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) Morandi.accent.copy(alpha = 0.16f) else Morandi.panel)
            .border(
                1.dp,
                if (selected) Morandi.accent else Morandi.border.copy(alpha = 0.5f),
                RoundedCornerShape(16.dp),
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (selected) Morandi.accent else Morandi.text,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun FontItemCard(
    font: FontItem,
    selected: Boolean,
    onSelect: () -> Unit,
    onGroups: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val sampleTypeface = remember(font) { FontManager.getTypefaceForItem(context, font) }
    val sampleFontFamily = remember(sampleTypeface) { FontFamily(sampleTypeface) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(Theme.cornerShape(8.dp))
            .background(if (selected) Morandi.accent.copy(alpha = 0.14f) else Morandi.panel)
            .border(
                1.dp,
                if (selected) Morandi.accent else Morandi.hairline,
                Theme.cornerShape(8.dp),
            )
            .clickable(onClick = onSelect)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 单选状态圆环
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(if (selected) Morandi.accent else Color.Transparent)
                    .border(1.5.dp, if (selected) Morandi.accent else Morandi.hairline, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(Morandi.onAccent),
                    )
                }
            }

            // 字体名与真实字体预览
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = font.displayName,
                    color = if (selected) Morandi.accent else Morandi.text,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
                Text(
                    text = stringResource(R.string.typography_font_preview_sample),
                    color = Morandi.subText,
                    fontSize = 11.sp,
                    fontFamily = sampleFontFamily,
                    maxLines = 1,
                )
            }
        }

        // 分组按钮: 打开「加入分组」对话框
        if (onGroups != null) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onGroups),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_folder),
                    contentDescription = stringResource(R.string.typography_font_groups_btn),
                    tint = Morandi.subText.copy(alpha = 0.7f),
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        // 删除按钮 (仅限自定义字体)
        if (onDelete != null) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_trash),
                    contentDescription = stringResource(R.string.typography_font_delete),
                    tint = Morandi.subText.copy(alpha = 0.7f),
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}
