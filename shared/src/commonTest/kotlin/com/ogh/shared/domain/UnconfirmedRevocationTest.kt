package com.ogh.shared.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Review thread 5079882116 (CodeRabbit, 2026-12-29): the warning about an unconfirmed revocation
 * and its acknowledgement name the account of the sign-in they are about.
 */
class UnconfirmedRevocationTest {

    @Test
    fun warning_namesTheAccountInTheInstructionAndTheAcknowledgement() {
        val earlier = ProviderAccount(StreamingProvider.TWITCH, "a", "r", 1L, userName = "first_login", channelId = "c1")
        val revocation = UnconfirmedRevocation.of(earlier)

        assertEquals(UnconfirmedRevocation(StreamingProvider.TWITCH, earlier.signInId, "first_login"), revocation)
        assertEquals(
            "Twitch could not confirm that Ogh's access to first_login was removed. " +
                "Remove Ogh under Connections in the Twitch settings of first_login.",
            revocation.instruction,
        )
        assertEquals("I removed Ogh from first_login", revocation.acknowledgement)
    }

    @Test
    fun accountWithoutAName_isNamedByItsChannelOrStillLabelled() {
        val byChannel = UnconfirmedRevocation.of(ProviderAccount(StreamingProvider.TWITCH, "a", "r", 1L, channelId = "12345"))
        assertEquals("12345", byChannel.accountLabel)

        val unnamed = UnconfirmedRevocation(StreamingProvider.TWITCH, "id", "")
        assertEquals("an unnamed Twitch account", unnamed.accountLabel)
        assertTrue(unnamed.instruction.contains("an unnamed Twitch account"))
        assertTrue(unnamed.acknowledgement.endsWith("an unnamed Twitch account"))
    }
}
