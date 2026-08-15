package com.example.tagger.privatefiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RestrictedAdbSourceDeleterTest {
    @Test
    fun shellQuoteKeepsMetacharactersInsideExactPathArgument() {
        val path = "${PrivatePathPolicy.ROOT}/pkg/a'; touch /sdcard/unsafe; '.jpg"
        val quoted = RestrictedAdbSourceDeleter.shellQuote(path)

        assertEquals(
            "'/storage/emulated/0/Android/data/pkg/a'\"'\"'; touch /sdcard/unsafe; '\"'\"'.jpg'",
            quoted
        )
        assertTrue(RestrictedAdbSourceDeleter.buildDeleteCommand(path, "MARK").startsWith("rm -- $quoted;"))
    }

    @Test
    fun parsesOnlyTheExpectedExitMarker() {
        assertEquals(
            0,
            RestrictedAdbSourceDeleter.parseExitCode("ignored\nTOKEN:0\n", "TOKEN")
        )
    }
}
