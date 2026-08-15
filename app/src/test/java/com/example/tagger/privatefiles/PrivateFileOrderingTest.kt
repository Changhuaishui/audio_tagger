package com.example.tagger.privatefiles

import com.example.tagger.ui.privatefiles.newestFirst
import org.junit.Assert.assertEquals
import org.junit.Test

class PrivateFileOrderingTest {
    @Test
    fun newestFilesComeFirst() {
        val old = entry("old.mp3", 10)
        val newest = entry("new.mp4", 30)
        val middle = entry("middle.jpg", 20)

        assertEquals(
            listOf("new.mp4", "middle.jpg", "old.mp3"),
            newestFirst(listOf(old, newest, middle)).map(PrivateRemoteEntry::name)
        )
    }

    private fun entry(name: String, modified: Long) = PrivateRemoteEntry(
        name = name,
        path = "${PrivatePathPolicy.ROOT}/example/$name",
        size = 1,
        modifiedAtSeconds = modified,
        mode = 0x81A4,
        isDirectory = false
    )
}
