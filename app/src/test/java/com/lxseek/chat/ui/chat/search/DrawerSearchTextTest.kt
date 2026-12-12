package com.lxseek.chat.ui.chat.search

import com.lxseek.chat.ui.chat.caseInsensitiveMatchRanges
import org.junit.Assert.assertEquals
import org.junit.Test

class DrawerSearchTextTest {
    @Test
    fun highlightedRangesUseTheOriginalOffsetsAfterUnicodeCaseExpansion() {
        val text = "İX İx"
        val matches = caseInsensitiveMatchRanges(text, "x")
        assertEquals(listOf(1..1, 4..4), matches)
        assertEquals(listOf("X", "x"), matches.map { text.substring(it) })
        assertEquals("…X…", drawerSnippetAroundMatch(text, "x", radius = 0))
    }

    @Test
    fun snippetNeverBisectsAnEmojiSurrogatePair() {
        assertEquals(
            "…😃X😃…",
            drawerSnippetAroundMatch("aaaa😃X😃tail", "x", radius = 1),
        )
    }

    @Test
    fun noMatchAndSmallSnippetsKeepTheOriginalText() {
        assertEquals("long Î text", drawerSnippetAroundMatch("long Î text", "absent", radius = 1))
        assertEquals("hi", drawerSnippetAroundMatch("hi", "I"))
    }
}
