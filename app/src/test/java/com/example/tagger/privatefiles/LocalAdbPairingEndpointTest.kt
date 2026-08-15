package com.example.tagger.privatefiles

import com.example.tagger.ui.privatefiles.resolvePairingEndpoint
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalAdbPairingEndpointTest {
    @Test
    fun manualPairingAlwaysUsesLoopback() {
        assertEquals(
            LocalAdbEndpoint("127.0.0.1", 40065),
            resolvePairingEndpoint(discovered = null, manuallyEnteredPort = 40065)
        )
    }

    @Test
    fun discoveredAddressIsUsedOnlyForItsMatchingPort() {
        val discovered = LocalAdbEndpoint("172.19.0.1", 40065)

        assertEquals(discovered, resolvePairingEndpoint(discovered, 40065))
        assertEquals(
            LocalAdbEndpoint("127.0.0.1", 41733),
            resolvePairingEndpoint(discovered, 41733)
        )
    }
}
