package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionPairingTest {
    private val deviceId = "123e4567-e89b-12d3-a456-426614174000"

    private fun auth(
        store: InMemoryTrustedDeviceStore = InMemoryTrustedDeviceStore(
            randomBytes = { ByteArray(32) { it.toByte() } }
        ),
        pairing: PairingCode = PairingCode(code = "123456")
    ): Pair<CompanionAuth, InMemoryTrustedDeviceStore> =
        CompanionAuth(pairing, store) { 1_700_000_000_000L } to store

    private fun headers(vararg pairs: Pair<String, String>): Map<String, String> =
        mapOf(*pairs)

    @Test
    fun originIsRejectedEvenWithValidCode() {
        val (auth, _) = auth()
        val decision = auth.evaluate(
            headers(
                "origin" to "https://example.com",
                CompanionPairing.CODE_HEADER to "123456",
                CompanionPairing.DEVICE_HEADER to deviceId
            )
        )
        assertEquals(CompanionAuthOutcome.ORIGIN_FORBIDDEN, decision.outcome)
        assertEquals(403, decision.httpStatus)
        assertFalse(decision.allowed)
    }

    @Test
    fun missingCredentialsRequirePairingWithoutBurningAttempts() {
        var now = 0L
        val pairing = PairingCode(code = "123456", maxAttempts = 5, lockoutMs = 60_000) { now }
        val (auth, _) = auth(pairing = pairing)
        // Old desktop without headers: pairing_required, and repeating it
        // never locks the real code out.
        repeat(10) {
            val decision = auth.evaluate(emptyMap())
            assertEquals(CompanionAuthOutcome.REQUIRED, decision.outcome)
            assertEquals(401, decision.httpStatus)
            assertEquals("pairing_required", decision.reason)
        }
        assertEquals(
            CompanionAuthOutcome.CODE_OK,
            auth.evaluate(headers(CompanionPairing.CODE_HEADER to "123456")).outcome
        )
    }

    @Test
    fun wrongCodeIsDistinguished() {
        val (auth, _) = auth()
        val decision = auth.evaluate(
            headers(
                CompanionPairing.CODE_HEADER to "000000",
                CompanionPairing.DEVICE_HEADER to deviceId
            )
        )
        assertEquals(CompanionAuthOutcome.WRONG_CODE, decision.outcome)
        assertEquals(401, decision.httpStatus)
        assertEquals("pairing_wrong_code", decision.reason)
    }

    @Test
    fun lockoutAfterFiveWrongAttempts() {
        var now = 0L
        val pairing = PairingCode(code = "123456", maxAttempts = 5, lockoutMs = 60_000) { now }
        val (auth, _) = auth(pairing = pairing)
        repeat(5) {
            assertEquals(
                CompanionAuthOutcome.WRONG_CODE,
                auth.evaluate(headers(CompanionPairing.CODE_HEADER to "000000")).outcome
            )
        }
        val locked = auth.evaluate(headers(CompanionPairing.CODE_HEADER to "123456"))
        assertEquals(CompanionAuthOutcome.LOCKED, locked.outcome)
        assertEquals(429, locked.httpStatus)
        assertEquals("pairing_locked", locked.reason)
        now = 60_001
        assertEquals(
            CompanionAuthOutcome.CODE_OK,
            auth.evaluate(headers(CompanionPairing.CODE_HEADER to "123456")).outcome
        )
    }

    @Test
    fun codeOkIssuesTokenAndStoresOnlyItsHash() {
        val (auth, store) = auth()
        val decision = auth.evaluate(
            headers(
                CompanionPairing.CODE_HEADER to "123456",
                CompanionPairing.DEVICE_HEADER to deviceId,
                CompanionPairing.DEVICE_NAME_HEADER to "Francesco-PC"
            )
        )
        assertEquals(CompanionAuthOutcome.CODE_OK, decision.outcome)
        val token = auth.issueTrustedToken(decision)!!
        // 32 random bytes, unpadded base64url.
        assertEquals(43, token.length)
        assertTrue(token.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        val stored = store.devices().single()
        assertEquals(deviceId, stored.deviceId)
        assertEquals("Francesco-PC", stored.deviceName)
        assertEquals(1_700_000_000_000L, stored.pairedAtMs)
        assertEquals(CompanionPairing.tokenHashHex(token), stored.tokenHashHex)
        assertNotEquals(token, stored.tokenHashHex)
        assertFalse(store.serialize().contains(token))
        // Type-22 packet: [22][token UTF-8].
        val packet = CompanionPairing.trustedTokenPacket(token)
        assertEquals(22, packet[0].toInt())
        assertEquals(token, String(packet, 1, packet.size - 1, Charsets.UTF_8))
    }

    @Test
    fun tokenOkIssuesNoNewToken() {
        val (auth, store) = auth()
        val token = store.issueToken(deviceId, "PC", 1L)
        val decision = auth.evaluate(
            headers(
                CompanionPairing.TOKEN_HEADER to token,
                CompanionPairing.DEVICE_HEADER to deviceId
            )
        )
        assertEquals(CompanionAuthOutcome.TOKEN_OK, decision.outcome)
        assertTrue(decision.allowed)
        assertNull(auth.issueTrustedToken(decision))
        // A token is bound to its device id.
        assertEquals(
            CompanionAuthOutcome.REQUIRED,
            auth.evaluate(
                headers(
                    CompanionPairing.TOKEN_HEADER to token,
                    CompanionPairing.DEVICE_HEADER to "another-device"
                )
            ).outcome
        )
    }

    @Test
    fun revokedTokenIsRejected() {
        val (auth, store) = auth()
        val token = store.issueToken(deviceId, "PC", 1L)
        store.revokeAll()
        assertTrue(store.devices().isEmpty())
        val decision = auth.evaluate(
            headers(
                CompanionPairing.TOKEN_HEADER to token,
                CompanionPairing.DEVICE_HEADER to deviceId
            )
        )
        assertEquals(CompanionAuthOutcome.REQUIRED, decision.outcome)
        assertEquals(401, decision.httpStatus)
        // Re-pairing with the code still works after a revoke.
        assertEquals(
            CompanionAuthOutcome.CODE_OK,
            auth.evaluate(
                headers(
                    CompanionPairing.CODE_HEADER to "123456",
                    CompanionPairing.DEVICE_HEADER to deviceId
                )
            ).outcome
        )
    }

    @Test
    fun wifiLegacyCodeHeaderStillWorks() {
        val (auth, store) = auth()
        // Old Wi-Fi desktop: X-Pairing-Code only, no device id. It connects
        // as before and is issued no token.
        val decision = auth.evaluate(
            headers(CompanionPairing.LEGACY_CODE_HEADER to "123456")
        )
        assertEquals(CompanionAuthOutcome.CODE_OK, decision.outcome)
        assertNull(auth.issueTrustedToken(decision))
        assertTrue(store.devices().isEmpty())
        // Token auth is accepted on the same endpoint (Wi-Fi included).
        val token = store.issueToken(deviceId, "PC", 1L)
        assertEquals(
            CompanionAuthOutcome.TOKEN_OK,
            auth.evaluate(
                headers(
                    CompanionPairing.TOKEN_HEADER to token,
                    CompanionPairing.DEVICE_HEADER to deviceId
                )
            ).outcome
        )
    }

    @Test
    fun storedDevicesSurviveSerializationRoundTrip() {
        val store = InMemoryTrustedDeviceStore(randomBytes = { ByteArray(32) { 7 } })
        val token = store.issueToken(deviceId, "PC\twith\ttabs\nand lines", 42L)
        val restored = InMemoryTrustedDeviceStore.deserialize(store.serialize())
        assertTrue(restored.verifyToken(deviceId, token))
        assertEquals(42L, restored.devices().single().pairedAtMs)
        // Malformed persisted data is ignored, never trusted.
        assertTrue(
            InMemoryTrustedDeviceStore.deserialize("garbage\n\t\t\t").devices().isEmpty()
        )
    }
}
