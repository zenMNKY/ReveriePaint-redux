/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.reverie.paint.core

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import com.reverie.paint.R
import com.reverie.paint.model.FontGroup
import com.reverie.paint.model.FontGroupsCodec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 字体项模型
 * @param id 唯一标识 (如 "system:default", "custom_myfont.ttf")
 * @param displayName 显示名称
 * @param filePath 本地文件路径 (自定义导入字体为实际绝对路径，系统字体为 null)
 * @param isCustom 是否为用户导入的外部字体
 */
data class FontItem(
    val id: String,
    val displayName: String,
    val filePath: String? = null,
    val isCustom: Boolean = false,
)

/**
 * 字体管理器 (统一管理系统内置预设与用户导入的外部 TTF/OTF 字体)
 */
object FontManager {
    private const val PREFS_NAME = "font_manager_prefs"
    private const val KEY_CUSTOM_FONTS = "custom_fonts_json"
    private const val KEY_FONT_GROUPS = "font_groups_json"
    /** 导入字体所在目录名 (filesDir 下); 备份引擎需要同一个名字去打包字体文件 */
    const val FONTS_DIR_NAME = "custom_fonts"

    private val typefaceCache = ConcurrentHashMap<String, Typeface>()

    var appContext: Context? = null

    private val SYSTEM_SERIF_CJK_PATHS = listOf(
        "/system/fonts/NotoSerifCJK-Regular.ttc",
        "/system/fonts/NotoSerifCJKjp-Regular.otc",
        "/system/fonts/NotoSerifCJK-Regular.otf",
        "/system/fonts/SourceHanSerifCN-Regular.otf",
        "/system/fonts/Oplus-Serif.ttf",
        "/system/fonts/SysFont-Hans-Regular.ttf",
    )

    fun getPresets(context: Context): List<FontItem> {
        return listOf(
            FontItem(id = "system:default", displayName = context.getString(R.string.typography_font_default)),
            FontItem(id = "bundled:lxgw_wenkai", displayName = context.getString(R.string.typography_font_lxgw_wenkai)),
            FontItem(id = "system:serif", displayName = context.getString(R.string.typography_font_serif)),
            FontItem(id = "system:monospace", displayName = context.getString(R.string.typography_font_monospace)),
            FontItem(id = "system:cursive", displayName = context.getString(R.string.typography_font_cursive)),
            FontItem(id = "system:sans", displayName = context.getString(R.string.typography_font_sans)),
        )
    }

    // ------------------------------------------------------------------ 字体分组

    fun loadGroups(context: Context): List<FontGroup> =
        FontGroupsCodec.decode(
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_FONT_GROUPS, null),
        )

    private fun saveGroups(context: Context, groups: List<FontGroup>): List<FontGroup> {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_FONT_GROUPS, FontGroupsCodec.encode(groups)).apply()
        return groups
    }

    /** 新建分组, 返回更新后的分组列表 */
    fun createGroup(context: Context, name: String): List<FontGroup> {
        val clean = name.trim()
        val current = loadGroups(context)
        if (clean.isBlank()) return current
        val id = "fg_${System.currentTimeMillis()}_${(0..9999).random()}"
        return saveGroups(context, current + FontGroup(id, clean))
    }

    fun renameGroup(context: Context, groupId: String, name: String): List<FontGroup> {
        val clean = name.trim()
        val current = loadGroups(context)
        if (clean.isBlank()) return current
        return saveGroups(context, current.map { if (it.id == groupId) it.copy(name = clean) else it })
    }

    fun deleteGroup(context: Context, groupId: String): List<FontGroup> =
        saveGroups(context, loadGroups(context).filter { it.id != groupId })

    fun setFontInGroup(context: Context, fontId: String, groupId: String, member: Boolean): List<FontGroup> =
        saveGroups(context, FontGroupsCodec.withMembership(loadGroups(context), groupId, fontId, member))

    fun fontsDir(context: Context): File = File(context.filesDir, FONTS_DIR_NAME)

    // ------------------------------------------------------------------ 备份 / 恢复

    /**
     * 备份用: 导入字体清单 (只记录文件名, 不记录绝对路径, 换机后才能重定位) + 字体分组。
     * 字体文件本身由备份引擎从 [FONTS_DIR_NAME] 目录单独打包。
     */
    fun exportBackupState(context: Context): String {
        val fonts = JSONArray()
        for (f in loadCustomFonts(context)) {
            val file = f.filePath?.let { File(it).name } ?: continue
            fonts.put(JSONObject().put("id", f.id).put("name", f.displayName).put("file", file))
        }
        return JSONObject()
            .put("version", 1)
            .put("fonts", fonts)
            .put("groups", JSONArray(FontGroupsCodec.encode(loadGroups(context))))
            .toString()
    }

    /**
     * 恢复备份后调用 (字体文件已写入 [FONTS_DIR_NAME]): 把清单里文件确实存在的字体按本机路径重新登记,
     * 并与本地分组合并 (不覆盖本地已有的分组)。
     */
    fun importBackupState(context: Context, json: String) {
        try {
            val root = JSONObject(json)
            val dir = fontsDir(context)
            val existing = loadCustomFonts(context).associateBy { it.id }.toMutableMap()
            val fonts = root.optJSONArray("fonts")
            if (fonts != null) {
                for (i in 0 until fonts.length()) {
                    val o = fonts.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val file = File(dir, o.optString("file"))
                    if (id.isBlank() || !file.isFile || !file.canRead()) continue
                    existing[id] = FontItem(
                        id = id,
                        displayName = o.optString("name").ifBlank { file.nameWithoutExtension },
                        filePath = file.absolutePath,
                        isCustom = true,
                    )
                }
            }
            saveCustomFonts(context, existing.values.toList())
            val incoming = FontGroupsCodec.decode(root.optJSONArray("groups")?.toString())
            if (incoming.isNotEmpty()) {
                saveGroups(context, FontGroupsCodec.merge(loadGroups(context), incoming))
            }
        } catch (_: Throwable) {
            // 备份里的字体清单损坏时忽略, 不影响其它内容的恢复
        }
    }

    fun loadCustomFonts(context: Context): List<FontItem> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val jsonStr = prefs.getString(KEY_CUSTOM_FONTS, null) ?: return emptyList()
        val list = mutableListOf<FontItem>()
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val id = obj.optString("id")
                val name = obj.optString("name")
                val path = obj.optString("path")
                if (id.isNotEmpty() && path.isNotEmpty()) {
                    val file = File(path)
                    if (file.exists() && file.canRead()) {
                        list.add(FontItem(id = id, displayName = name, filePath = path, isCustom = true))
                    }
                }
            }
        } catch (_: Throwable) {}
        return list
    }

    private fun saveCustomFonts(context: Context, fonts: List<FontItem>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val arr = JSONArray()
        for (f in fonts.filter { it.isCustom && it.filePath != null }) {
            val obj = JSONObject()
            obj.put("id", f.id)
            obj.put("name", f.displayName)
            obj.put("path", f.filePath)
            arr.put(obj)
        }
        prefs.edit().putString(KEY_CUSTOM_FONTS, arr.toString()).apply()
    }

    /**
     * 从 URI 导入用户字体并拷贝到应用内部沙盒存储
     */
    fun importFontFromUri(context: Context, uri: Uri): FontItem? {
        val contentResolver = context.contentResolver
        var originalName = "CustomFont"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1 && cursor.moveToFirst()) {
                    val n = cursor.getString(nameIndex)
                    if (!n.isNullOrBlank()) originalName = n
                }
            }
        } catch (_: Throwable) {}

        val fontsDir = File(context.filesDir, FONTS_DIR_NAME).apply { mkdirs() }
        val ext = when {
            originalName.endsWith(".otf", ignoreCase = true) -> ".otf"
            originalName.endsWith(".ttc", ignoreCase = true) -> ".ttc"
            else -> ".ttf"
        }
        val safeBaseName = originalName.substringBeforeLast(".").replace(Regex("[^a-zA-Z0-9_\\-\\u4e00-\\u9fa5]"), "_")
        val targetFile = File(fontsDir, "${safeBaseName}_${System.currentTimeMillis()}$ext")

        try {
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(targetFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return null

            val tf = Typeface.createFromFile(targetFile) ?: run {
                targetFile.delete()
                return null
            }

            val fontId = "custom_${targetFile.name}"
            typefaceCache[targetFile.absolutePath] = tf
            val displayName = originalName.substringBeforeLast(".")

            val existing = loadCustomFonts(context).toMutableList()
            val newItem = FontItem(id = fontId, displayName = displayName, filePath = targetFile.absolutePath, isCustom = true)
            existing.add(newItem)
            saveCustomFonts(context, existing)
            return newItem
        } catch (_: Throwable) {
            targetFile.delete()
            return null
        }
    }

    /**
     * 删除已导入的自定义字体
     */
    fun deleteCustomFont(context: Context, font: FontItem) {
        if (!font.isCustom || font.filePath == null) return
        try {
            File(font.filePath).delete()
            typefaceCache.remove(font.filePath)
            val list = loadCustomFonts(context).filter { it.id != font.id }
            saveCustomFonts(context, list)
            saveGroups(context, FontGroupsCodec.withoutFont(loadGroups(context), font.id))
        } catch (_: Throwable) {}
    }

    /**
     * 解析并获取 Typeface 实例
     */
    fun getTypeface(family: String, fontPath: String?, context: Context? = null): Typeface? {
        if (!fontPath.isNullOrBlank()) {
            typefaceCache[fontPath]?.let { return it }
            val file = File(fontPath)
            if (file.exists() && file.canRead()) {
                try {
                    val tf = Typeface.createFromFile(file)
                    if (tf != null) {
                        typefaceCache[fontPath] = tf
                        return tf
                    }
                } catch (_: Throwable) {}
            }
        }
        if (family == "bundled:lxgw_wenkai" || family == "霞鹜文楷") {
            typefaceCache["bundled:lxgw_wenkai"]?.let { return it }
            val ctx = context ?: appContext
            if (ctx != null) {
                try {
                    val tf = Typeface.createFromAsset(ctx.assets, "fonts/LXGWWenKaiLite-Regular.ttf")
                    if (tf != null) {
                        typefaceCache["bundled:lxgw_wenkai"] = tf
                        return tf
                    }
                } catch (_: Throwable) {}
            }
        }
        if (family == "衬线体" || family == "衬线" || family == "serif" || family == "system:serif" || family == "system:serif_cjk") {
            typefaceCache["system:serif_cjk"]?.let { return it }
            for (p in SYSTEM_SERIF_CJK_PATHS) {
                val f = File(p)
                if (f.exists() && f.canRead()) {
                    try {
                        val tf = Typeface.createFromFile(f)
                        if (tf != null) {
                            typefaceCache["system:serif_cjk"] = tf
                            return tf
                        }
                    } catch (_: Throwable) {}
                }
            }
            return Typeface.SERIF
        }
        return when (family) {
            "等宽体", "等宽", "monospace", "system:monospace" -> Typeface.MONOSPACE
            "手写体", "手写", "cursive", "system:cursive" -> Typeface.create("cursive", Typeface.NORMAL)
            "无衬线体", "黑体", "sans-serif", "system:sans" -> Typeface.SANS_SERIF
            "系统默认", "default", "system:default" -> Typeface.DEFAULT
            else -> null
        }
    }

    /**
     * 获取字体项对应的 Typeface 用于 UI 实时预览
     */
    fun getTypefaceForItem(context: Context, font: FontItem): Typeface {
        return getTypeface(font.id, font.filePath, context) ?: Typeface.DEFAULT
    }

    /**
     * 解析字体的用户可读名称
     */
    fun resolveDisplayName(context: Context, familyId: String, fontPath: String?): String {
        if (!fontPath.isNullOrBlank()) {
            val file = File(fontPath)
            val customFonts = loadCustomFonts(context)
            val match = customFonts.firstOrNull { it.id == familyId || it.filePath == fontPath }
            if (match != null) return match.displayName
            return file.nameWithoutExtension.substringBeforeLast("_")
        }
        return when (familyId) {
            "bundled:lxgw_wenkai", "霞鹜文楷" -> context.getString(R.string.typography_font_lxgw_wenkai)
            "衬线体", "衬线", "serif", "system:serif", "system:serif_cjk" -> context.getString(R.string.typography_font_serif)
            "等宽体", "等宽", "monospace", "system:monospace" -> context.getString(R.string.typography_font_monospace)
            "手写体", "手写", "cursive", "system:cursive" -> context.getString(R.string.typography_font_cursive)
            "无衬线体", "黑体", "sans-serif", "system:sans" -> context.getString(R.string.typography_font_sans)
            else -> context.getString(R.string.typography_font_default)
        }
    }
}
