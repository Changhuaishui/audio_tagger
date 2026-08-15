package com.example.tagger.privatefiles

import org.junit.Assert.assertEquals
import org.junit.Test

class PrivateFileTypeDetectorTest {
    @Test
    fun recognizesCommonExtensions() {
        assertEquals(PrivateFileCategory.AUDIO, PrivateFileTypeDetector.fromName("voice.OPUS"))
        assertEquals(PrivateFileCategory.IMAGE, PrivateFileTypeDetector.fromName("photo.heic"))
        assertEquals(PrivateFileCategory.VIDEO, PrivateFileTypeDetector.fromName("clip.mkv"))
        assertEquals(PrivateFileCategory.DOCUMENT, PrivateFileTypeDetector.fromName("notes.pdf"))
        assertEquals(PrivateFileCategory.ARCHIVE, PrivateFileTypeDetector.fromName("bundle.zip"))
    }

    @Test
    fun detectsExtensionlessTelegramMediaByHeader() {
        assertEquals(
            PrivateFileCategory.AUDIO,
            PrivateFileTypeDetector.detect("document_123", "OggSxxxxOpusHead".toByteArray())
        )
        assertEquals(
            PrivateFileCategory.IMAGE,
            PrivateFileTypeDetector.detect(
                "cached_blob",
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            )
        )
        val mp4Header = byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray()
        assertEquals(
            PrivateFileCategory.VIDEO,
            PrivateFileTypeDetector.detect("video_cache", mp4Header)
        )
    }

    @Test
    fun unknownFilesAreKeptAsOther() {
        assertEquals(
            PrivateFileCategory.OTHER,
            PrivateFileTypeDetector.detect("no_extension", byteArrayOf(1, 2, 3, 4))
        )
    }
}
