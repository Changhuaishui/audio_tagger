package com.example.tagger.privatefiles

import org.junit.Assert.assertEquals
import org.junit.Test

class PrivateExportNameTest {
    @Test
    fun collisionGetsSuffixWithoutOverwriting() {
        val occupied = setOf("song.mp3", "song (1).mp3")
        assertEquals(
            "song (2).mp3",
            SafPrivateFileExporter.nextAvailableName("song.mp3", occupied)
        )
    }

    @Test
    fun extensionlessAndCaseInsensitiveNamesAreSafe() {
        assertEquals(
            "CACHE (1)",
            SafPrivateFileExporter.nextAvailableName("CACHE", setOf("cache"))
        )
        assertEquals(
            "bad_name.bin",
            SafPrivateFileExporter.nextAvailableName("bad/name.bin", emptySet())
        )
    }
}
