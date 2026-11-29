package com.noyclic.questphonexr.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HandMeshPaletteTest {
    @Test
    fun paletteHasDistinctOpaquePresetsWithNormalizedRgbValues() {
        assertTrue(HandMeshPalette.entries.size >= 8)
        assertEquals(HandMeshPalette.entries.size, HandMeshPalette.entries.map { it.colorArgb }.distinct().size)
        HandMeshPalette.entries.forEach { palette ->
            assertTrue(palette.red in 0f..1f)
            assertTrue(palette.green in 0f..1f)
            assertTrue(palette.blue in 0f..1f)
            assertEquals(0xFF000000.toInt(), palette.colorArgb and 0xFF000000.toInt())
        }
    }

    @Test
    fun unknownOrMissingPreferenceFallsBackToCyan() {
        assertEquals(HandMeshPalette.CYAN, HandMeshPalette.fromStoredName(null))
        assertEquals(HandMeshPalette.CYAN, HandMeshPalette.fromStoredName("not-a-palette"))
    }

    @Test
    fun storedNamesResolveToTheExactPalette() {
        HandMeshPalette.entries.forEach { palette ->
            assertEquals(palette, HandMeshPalette.fromStoredName(palette.name))
        }
    }
}
