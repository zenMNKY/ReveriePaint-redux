/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.reverie.paint.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FontGroupsCodecTest {

    @Test
    fun `encode then decode round trips`() {
        val groups = listOf(
            FontGroup("g1", "Titles", listOf("system:serif", "custom_a.ttf")),
            FontGroup("g2", "Body", emptyList()),
        )
        assertEquals(groups, FontGroupsCodec.decode(FontGroupsCodec.encode(groups)))
    }

    @Test
    fun `decode tolerates garbage and blanks`() {
        assertTrue(FontGroupsCodec.decode(null).isEmpty())
        assertTrue(FontGroupsCodec.decode("").isEmpty())
        assertTrue(FontGroupsCodec.decode("not json").isEmpty())
        assertTrue(FontGroupsCodec.decode("[{\"id\":\"\",\"name\":\"x\"}]").isEmpty())
    }

    @Test
    fun `merge keeps local names and unions fonts, adds new groups`() {
        val local = listOf(FontGroup("g1", "Mine", listOf("a")))
        val incoming = listOf(
            FontGroup("g1", "Theirs", listOf("a", "b")),
            FontGroup("g2", "Extra", listOf("c")),
        )
        val merged = FontGroupsCodec.merge(local, incoming)
        assertEquals(listOf("g1", "g2"), merged.map { it.id })
        assertEquals("Mine", merged[0].name)
        assertEquals(listOf("a", "b"), merged[0].fontIds)
        assertEquals(listOf("c"), merged[1].fontIds)
    }

    @Test
    fun `membership toggles and font removal`() {
        val groups = listOf(FontGroup("g1", "A", listOf("x")), FontGroup("g2", "B", listOf("x", "y")))
        val added = FontGroupsCodec.withMembership(groups, "g1", "z", true)
        assertEquals(listOf("x", "z"), added[0].fontIds)
        val removed = FontGroupsCodec.withMembership(added, "g1", "x", false)
        assertEquals(listOf("z"), removed[0].fontIds)
        val gone = FontGroupsCodec.withoutFont(groups, "x")
        assertEquals(emptyList<String>(), gone[0].fontIds)
        assertEquals(listOf("y"), gone[1].fontIds)
    }
}
