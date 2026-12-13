package com.lxseek.chat.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class MinimalColorSchemeTest {
    private fun contrast(first: Color, second: Color): Float {
        val a = first.luminance()
        val b = second.luminance()
        return (max(a, b) + 0.05f) / (min(a, b) + 0.05f)
    }

    @Test
    fun readingAndActionColorsKeepContrastInBothModes() {
        listOf(minimalLightColorScheme(), minimalDarkColorScheme()).forEach { colors ->
            assertTrue(contrast(colors.onSurface, colors.surface) >= 4.5f)
            assertTrue(contrast(colors.onSurfaceVariant, colors.surfaceVariant) >= 4.5f)
            assertTrue(contrast(colors.onSurfaceVariant, colors.surfaceContainer) >= 4.5f)
            assertTrue(contrast(colors.onPrimary, colors.primary) >= 4.5f)
            assertTrue(contrast(colors.onError, colors.error) >= 4.5f)
        }
    }

    @Test
    fun amoledKeepsItsBlackBackground() {
        assertEquals(Color.Black, amoledDarkColorScheme().background)
    }
}
