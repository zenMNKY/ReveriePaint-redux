/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.ui.painting.panels

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.reverie.paint.R
import com.reverie.paint.core.PaintViewModel
import com.reverie.paint.core.PaintViewModel.ColorPaletteItem
import com.reverie.paint.core.deletePalette
import com.reverie.paint.core.duplicatePalette
import com.reverie.paint.core.renamePalette
import com.reverie.paint.ui.painting.TextInputGuard
import com.reverie.paint.ui.theme.Morandi
import top.reverienook.revo.ui.RevoDropdownMenu
import top.reverienook.revo.ui.RevoDropdownMenuItem
import top.reverienook.revo.ui.RevoTextButton

/**
 * 色板组的「⋯」菜单 (导出色码 / 复制 / 重命名 / 删除) 及其重命名对话框。
 *
 * 主颜色面板的色板页、快捷颜色小窗与 OKLCH 小窗的色板页共用同一个实现, 放在组标题行
 * 「+」与「≡」排序把手之间; 菜单状态与对话框都在本组件内部, 调用方无需额外状态。
 */
@Composable
internal fun PaletteGroupMenuButton(
    vm: PaintViewModel,
    palette: ColorPaletteItem,
) {
    val context = LocalContext.current
    // 用 LocalResources 取字符串: 配置变化时能正确失效 (lint: LocalContextGetResourceValueCall)
    val resources = LocalResources.current

    var menuOpen by remember { mutableStateOf(false) }
    var showRename by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf("") }

    Box {
        Text(
            text = "⋯",
            color = Morandi.subText,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(CircleShape)
                .clickable { menuOpen = true }
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )

        RevoDropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            RevoDropdownMenuItem(
                text = stringResource(R.string.color_pal_export_code),
                leadingIcon = { MenuIcon(R.drawable.ic_copy, Morandi.icon) },
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("palette", palette.colors.joinToString(", ")))
                    menuOpen = false
                    Toast.makeText(context, resources.getString(R.string.color_pal_export_copied, palette.name), Toast.LENGTH_SHORT).show()
                },
            )
            RevoDropdownMenuItem(
                text = stringResource(R.string.color_pal_duplicate),
                leadingIcon = { MenuIcon(R.drawable.ic_copy, Morandi.icon) },
                onClick = {
                    vm.duplicatePalette(palette.id)
                    menuOpen = false
                    Toast.makeText(context, resources.getString(R.string.color_pal_duplicated_toast), Toast.LENGTH_SHORT).show()
                },
            )
            RevoDropdownMenuItem(
                text = stringResource(R.string.color_pal_rename),
                leadingIcon = { MenuIcon(R.drawable.ic_brush, Morandi.icon) },
                onClick = {
                    renameText = palette.name
                    showRename = true
                    menuOpen = false
                },
            )
            RevoDropdownMenuItem(
                text = stringResource(R.string.color_pal_delete),
                isDestructive = true,
                leadingIcon = { MenuIcon(R.drawable.ic_erase, Morandi.accentHi) },
                onClick = {
                    vm.deletePalette(palette.id)
                    menuOpen = false
                    Toast.makeText(context, resources.getString(R.string.color_pal_deleted_toast), Toast.LENGTH_SHORT).show()
                },
            )
        }
    }

    if (showRename) {
        TextInputGuard(vm)
        AlertDialog(
            onDismissRequest = { showRename = false },
            containerColor = Morandi.panel,
            shape = RoundedCornerShape(14.dp),
            title = {
                Text(
                    stringResource(R.string.color_pal_rename_title),
                    color = Morandi.text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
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
                        if (renameText.isNotBlank()) {
                            vm.renamePalette(palette.id, renameText.trim())
                            showRename = false
                        }
                    },
                    contentColor = Morandi.accent,
                ) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
            dismissButton = {
                RevoTextButton(onClick = { showRename = false }, contentColor = Morandi.subText) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun MenuIcon(drawableRes: Int, tint: Color) {
    Icon(
        painter = painterResource(drawableRes),
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(16.dp),
    )
}
