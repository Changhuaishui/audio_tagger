package com.example.tagger.shizuku

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class TelegramPathPolicyTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun resolve_keepsPathInsideRoot() {
        val root = temporaryFolder.newFolder("telegram")
        val resolved = TelegramPathPolicy.resolve(root, "Audio/song.mp3")

        assertEquals(root.resolve("Audio/song.mp3").canonicalFile, resolved)
    }

    @Test(expected = IllegalArgumentException::class)
    fun resolve_rejectsAbsolutePath() {
        val root = temporaryFolder.newFolder("telegram")
        TelegramPathPolicy.resolve(root, "/etc/passwd")
    }

    @Test(expected = IllegalArgumentException::class)
    fun resolve_rejectsParentTraversal() {
        val root = temporaryFolder.newFolder("telegram")
        TelegramPathPolicy.resolve(root, "../outside.mp3")
    }

    @Test(expected = IllegalArgumentException::class)
    fun resolve_rejectsSymlinkEscape() {
        val root = temporaryFolder.newFolder("telegram")
        val outside = temporaryFolder.newFolder("outside")
        Files.createSymbolicLink(root.resolve("escaped").toPath(), outside.toPath())

        TelegramPathPolicy.resolve(root, "escaped/secret.mp3")
    }

    @Test(expected = IllegalArgumentException::class)
    fun requireSafeLeafName_rejectsDirectorySeparators() {
        TelegramPathPolicy.requireSafeLeafName("Audio/song.mp3")
    }

    @Test
    fun relativePath_returnsPortableRelativePath() {
        val root = temporaryFolder.newFolder("telegram")
        val file = root.resolve("Audio/Artist/song.flac")

        assertEquals("Audio/Artist/song.flac", TelegramPathPolicy.relativePath(root, file))
    }

    @Test(expected = IllegalArgumentException::class)
    fun relativePath_rejectsFileOutsideRoot() {
        val root = temporaryFolder.newFolder("telegram")
        val outside = temporaryFolder.newFile("outside.mp3")

        TelegramPathPolicy.relativePath(root, outside)
    }
}
