package com.example.anatomylens

import com.example.anatomylens.ui.ScreenshotUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ScreenshotUtils] filename generation and window-to-view bounds mapping.
 */
class ScreenshotUtilsTest {

    @Test
    fun buildScreenshotFileName_matchesExpectedPrefixAndPngExtension() {
        val name = ScreenshotUtils.buildScreenshotFileName(epochMs = 1_700_000_000_000L)
        assertTrue(
            "Filename '$name' must follow AnatomyLens_yyyyMMdd_HHmmss.png",
            Regex("^AnatomyLens_\\d{8}_\\d{6}\\.png$").matches(name),
        )
    }

    @Test
    fun computeLayerBounds_mapsWindowCoordinatesIntoComposeSpace() {
        // Suppose composeView starts at y = 96px (status bar) while a child surface starts at y = 96px, x = 20px.
        val bounds = ScreenshotUtils.computeLayerBounds(
            composeLocX = 0,
            composeLocY = 96,
            viewLocX = 20,
            viewLocY = 140,
            width = 1040,
            height = 2000,
        )
        assertEquals(20f, bounds[0], 0.01f)
        assertEquals(44f, bounds[1], 0.01f)
        assertEquals(1060f, bounds[2], 0.01f)
        assertEquals(2044f, bounds[3], 0.01f)
    }
}
