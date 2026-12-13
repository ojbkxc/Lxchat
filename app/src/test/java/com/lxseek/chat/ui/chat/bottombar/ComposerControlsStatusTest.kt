package com.lxseek.chat.ui.chat.bottombar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerControlsStatusTest {
    @Test
    fun idleHasNoSpecialStatesAndContextWarnsOnlyNearTheLimit() {
        val idle = composerControlsStatus(true, false, false, 79, 100)
        assertFalse(idle.thinking)
        assertFalse(idle.webSearch)
        assertNull(idle.contextWarningPercent)

        val active = composerControlsStatus(true, true, true, 80, 100)
        assertTrue(active.thinking)
        assertTrue(active.webSearch)
        assertEquals(80, active.contextWarningPercent)
        assertEquals(100, composerControlsStatus(true, false, false, Int.MAX_VALUE, Int.MAX_VALUE - 1).contextWarningPercent)
        assertNull(composerControlsStatus(true, false, false, 99, 0).contextWarningPercent)
        assertEquals(ComposerControlsStatus(false, false, null), composerControlsStatus(false, true, true, 90, 100))
    }

    @Test
    fun primaryActionPreservesQueuedDraftsAndAlwaysAllowsVoiceToStop() {
        assertEquals(ComposerActionIcon.IDLE, composerActionIcon(false, false, false, false, false, false))
        assertEquals(ComposerActionIcon.STOP, composerActionIcon(false, true, false, false, false, false))
        assertEquals(ComposerActionIcon.SEND, composerActionIcon(true, true, false, false, false, false))
        assertEquals(ComposerActionIcon.PENDING, composerActionIcon(true, false, false, true, false, false))
        assertEquals(ComposerActionIcon.STOP_VOICE, composerActionIcon(true, true, false, false, true, false))
        assertEquals(ComposerActionIcon.STOP_DICTATION, composerActionIcon(false, false, false, false, false, true))
    }

    @Test
    fun standardEditionStopsTheSearch() {
        val attempted = mutableListOf<String>()
        assertTrue(openSupportedStockApp {
            attempted.add(it)
            true
        })
        assertEquals(listOf("com.hexin.plat.android"), attempted)
    }

    @Test
    fun supremeEditionIsTheOnlyFallback() {
        val attempted = mutableListOf<String>()
        assertTrue(openSupportedStockApp {
            attempted.add(it)
            it == "com.hexin.plat.android.supremacy"
        })
        assertEquals(listOf("com.hexin.plat.android", "com.hexin.plat.android.supremacy"), attempted)
    }

    @Test
    fun unavailableDoesNotAttemptMorePackages() {
        val attempted = mutableListOf<String>()
        assertFalse(openSupportedStockApp {
            attempted.add(it)
            false
        })
        assertEquals(2, attempted.size)
    }

    @Test
    fun stockPromptAppendsWithoutReplacingAnExistingDraft() {
        val prompt = "Explain the attached chart"
        val typed = "Look at volume first. "
        assertEquals(prompt, stockDraftPromptSuffix(0, prompt))
        assertEquals(typed + "\n\n" + prompt, typed + stockDraftPromptSuffix(typed.length, prompt))
    }

    @Test
    fun stockRecipeChoicesHaveDistinctTaskAndLabelResources() {
        val choices = StockScreenshotRecipe.entries
        assertEquals(3, choices.size)
        assertEquals(3, choices.map { it.title }.distinct().size)
        assertEquals(3, choices.map { it.task }.distinct().size)
    }
}
