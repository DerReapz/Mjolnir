package app.mjolnir.android.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LicencesTest {
    @Test fun theListHasConcentusAndRnnoiseWithTheirTexts() {
        val list = bundledLicences()
        assertEquals(listOf("Concentus", "RNNoise"), list.map { it.name })
        assertTrue(list.all { it.licence == "BSD-3-Clause" })
        for (l in list) {
            assertTrue(l.text.isNotBlank(), "${l.name} has no text")
            assertTrue(l.text.contains("Redistribution and use in source and binary forms"), "${l.name} is not the licence text")
        }
        assertTrue(list[1].text.contains("Mozilla"))
    }

    @Test fun aMissingResourceReadsAsAnEmptyText() {
        val list = loadLicences { null }
        assertEquals(listOf("Concentus", "RNNoise"), list.map { it.name })
        assertTrue(list.all { it.text.isEmpty() })
    }
}
