package com.example.tagger.privatefiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PrivatePathPolicyTest {
    @Test
    fun allowsOnlyAndroidDataAndDescendants() {
        assertEquals(PrivatePathPolicy.ROOT, PrivatePathPolicy.requireAllowed(PrivatePathPolicy.ROOT))
        assertEquals(
            "${PrivatePathPolicy.ROOT}/org.telegram.messenger/files",
            PrivatePathPolicy.requireAllowed("${PrivatePathPolicy.ROOT}//org.telegram.messenger/./files")
        )
    }

    @Test
    fun rejectsEscapesAndSiblingPrefixes() {
        assertThrows(IllegalArgumentException::class.java) {
            PrivatePathPolicy.requireAllowed("${PrivatePathPolicy.ROOT}/../media")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrivatePathPolicy.requireAllowed("${PrivatePathPolicy.ROOT}2/package")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrivatePathPolicy.child(PrivatePathPolicy.ROOT, "../secret")
        }
    }

    @Test
    fun parentStopsAtPolicyRoot() {
        assertNull(PrivatePathPolicy.parent(PrivatePathPolicy.ROOT))
        assertEquals(
            PrivatePathPolicy.ROOT,
            PrivatePathPolicy.parent("${PrivatePathPolicy.ROOT}/org.telegram.messenger")
        )
    }
}
