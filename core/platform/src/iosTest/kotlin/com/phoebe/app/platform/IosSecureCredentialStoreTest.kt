package com.phoebe.app.platform

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * Round-trip test against the real simulator Keychain. Uses a test-only service name
 * so real stored credentials under "com.phoebe.listenbrainz" are never touched.
 *
 * An unsigned Gradle test host cannot get the keychain entitlement, so the write may
 * fail with errSecMissingEntitlement (-25291); that is environmental and skips the
 * round trip. Any other OSStatus, in particular errSecParam (-50), fails the test.
 */
class IosSecureCredentialStoreTest {
    private val store = IosSecureCredentialStore(service = "com.phoebe.listenbrainz.iosTest")

    @Test
    fun writeReadDeleteRoundTrip() = runBlocking {
        val token = "phoebe-ios-test-token-${kotlin.time.Clock.System.now().toEpochMilliseconds()}"
        store.delete(SecureCredentialKey.ListenBrainzUserToken)
        try {
            store.write(SecureCredentialKey.ListenBrainzUserToken, token)
        } catch (error: IllegalStateException) {
            skipOrFail(error)
            return@runBlocking
        }
        assertEquals(token, store.read(SecureCredentialKey.ListenBrainzUserToken))

        store.delete(SecureCredentialKey.ListenBrainzUserToken)
        assertNull(store.read(SecureCredentialKey.ListenBrainzUserToken))
    }

    @Test
    fun overwriteKeepsLatestValue() = runBlocking {
        val first = "phoebe-ios-test-first-${kotlin.time.Clock.System.now().toEpochMilliseconds()}"
        val second = "phoebe-ios-test-second-${kotlin.time.Clock.System.now().toEpochMilliseconds()}"
        store.delete(SecureCredentialKey.ListenBrainzUserToken)
        try {
            try {
                store.write(SecureCredentialKey.ListenBrainzUserToken, first)
                store.write(SecureCredentialKey.ListenBrainzUserToken, second)
            } catch (error: IllegalStateException) {
                skipOrFail(error)
                return@runBlocking
            }
            assertEquals(second, store.read(SecureCredentialKey.ListenBrainzUserToken))
        } finally {
            store.delete(SecureCredentialKey.ListenBrainzUserToken)
        }
        assertNull(store.read(SecureCredentialKey.ListenBrainzUserToken))
    }

    /**
     * Returns when the failure is the environmental errSecMissingEntitlement (-25291);
     * fails the test with the original message for any other OSStatus (in particular
     * errSecParam -50, the regression pinned here).
     */
    private fun skipOrFail(error: IllegalStateException) {
        val message = error.message ?: ""
        if (message.contains("OSStatus -25291")) {
            println("SKIPPED keychain round trip: test host has no keychain entitlement (OSStatus -25291)")
            return
        }
        fail("Keychain write failed with an unexpected status: $message")
    }
}
