package com.tianshangfei.mobileuse

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayClientTest {
    @Test
    fun registrationUrlUsesHttpOnTheSamePrivateRelayRoute() {
        assertTrue(
            RelayClient.registrationUrl("wss://relay.example/private") ==
                "https://relay.example/private/api/mobile/devices/register",
        )
    }

    @Test
    fun storedKeyWithForbiddenHandshakeRequiresAuthorization() {
        assertTrue(RelayClient.requiresAuthorization(403, null, hasStoredKey = true))
    }

    @Test
    fun firstRegistrationAndOrdinaryDisconnectKeepRetrying() {
        assertFalse(RelayClient.requiresAuthorization(403, null, hasStoredKey = false))
        assertFalse(RelayClient.requiresAuthorization(503, null, hasStoredKey = true))
    }

    @Test
    fun relayAuthorizationCloseReasonsRequireAuthorization() {
        assertTrue(RelayClient.requiresAuthorization(null, "target_expired", hasStoredKey = true))
        assertTrue(RelayClient.requiresAuthorization(null, "invalid_device_key", hasStoredKey = true))
    }
}
