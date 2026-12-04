/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 字体分组 (类似 CSP 的字体收纳): 一个分组包含若干字体 id, 一个字体可同时属于多个分组。
 * 字体 id 既可以是内置预设 (如 "system:serif"), 也可以是导入的自定义字体 (如 "custom_xxx.ttf")。
 */
data class FontGroup(
    val id: String,
    val name: String,
    val fontIds: List<String> = emptyList(),
)

/** 字体分组的序列化与合并 (纯 JSON 逻辑, 可单测; 本地存储与备份共用同一格式) */
object FontGroupsCodec {

    fun decode(json: String?): List<FontGroup> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            val out = ArrayList<FontGroup>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                val name = o.optString("name")
                if (id.isBlank() || name.isBlank()) continue
                val fonts = ArrayList<String>()
                val fa = o.optJSONArray("fonts")
                if (fa != null) {
                    for (j in 0 until fa.length()) {
                        val fid = fa.optString(j)
                        if (fid.isNotBlank() && fid !in fonts) fonts.add(fid)
                    }
                }
                out.add(FontGroup(id, name, fonts))
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun encode(groups: List<FontGroup>): String {
        val arr = JSONArray()
        for (g in groups) {
            arr.put(
                JSONObject()
                    .put("id", g.id)
                    .put("name", g.name)
                    .put("fonts", JSONArray(g.fontIds)),
            )
        }
        return arr.toString()
    }

    /**
     * 恢复备份时合并分组: 按 id 对齐; 本地已有的分组保留本地名称并取字体并集, 备份里独有的分组原样加入。
     * 不会因为恢复而丢掉本地已建的分组或分组里的字体。
     */
    fun merge(local: List<FontGroup>, incoming: List<FontGroup>): List<FontGroup> {
        val byId = LinkedHashMap<String, FontGroup>()
        local.forEach { byId[it.id] = it }
        for (g in incoming) {
            val existing = byId[g.id]
            byId[g.id] = if (existing == null) g else existing.copy(fontIds = (existing.fontIds + g.fontIds).distinct())
        }
        return byId.values.toList()
    }

    fun withMembership(groups: List<FontGroup>, groupId: String, fontId: String, member: Boolean): List<FontGroup> =
        groups.map {
            if (it.id != groupId) it
            else if (member) it.copy(fontIds = (it.fontIds + fontId).distinct())
            else it.copy(fontIds = it.fontIds - fontId)
        }

    fun withoutFont(groups: List<FontGroup>, fontId: String): List<FontGroup> =
        groups.map { it.copy(fontIds = it.fontIds - fontId) }
}
