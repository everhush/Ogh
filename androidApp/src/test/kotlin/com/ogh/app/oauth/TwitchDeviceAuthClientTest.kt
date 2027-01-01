package com.ogh.app.oauth

import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TwitchDeviceAuthClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: TwitchDeviceAuthClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val baseUrl = server.url("/").toString().removeSuffix("/")
        client = TwitchDeviceAuthClient(
            nowMs = { 1_000L },
            identityBaseUrl = baseUrl,
            helixBaseUrl = baseUrl,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun getStreamEndpoint_usesAuthenticatedBroadcasterAndNeverReturnsKeySeparately() {
        server.enqueue(
            MockResponse().setBody("""{"data":[{"stream_key":"live_private_key"}]}"""),
        )
        val account = ProviderAccount(
            provider = StreamingProvider.TWITCH,
            accessToken = "access-token",
            refreshToken = "refresh-token",
            expiresAtMs = Long.MAX_VALUE,
            channelId = "1234",
        )

        val endpoint = client.getStreamEndpoint("client-id", account)

        assertEquals("rtmp://live.twitch.tv/app/live_private_key", endpoint)
        val request = server.takeRequest()
        assertEquals("/streams/key?broadcaster_id=1234", request.path)
        assertEquals("Bearer access-token", request.getHeader("Authorization"))
        assertEquals("client-id", request.getHeader("Client-Id"))
    }

    @Test
    fun deviceFlow_returnsConnectedAccount() = runBlocking {
        server.enqueue(jsonResponse(DEVICE_RESPONSE))
        server.enqueue(jsonResponse(TOKEN_RESPONSE))
        server.enqueue(jsonResponse(USER_RESPONSE))

        val authorization = client.requestDeviceAuthorization("public-client")
        val account = client.awaitAccount("public-client", authorization)

        assertEquals("Streamer", account.userName)
        assertEquals("42", account.channelId)
        assertEquals("access-token", account.accessToken)
        assertEquals("refresh-token", account.refreshToken)
        assertEquals(3_601_000L, account.expiresAtMs)
        assertEquals(
            "https://www.twitch.tv/activate?public=true&device-code=ABCDEFGH",
            authorization.verificationUri,
        )
        assertEquals(
            "client_id=public-client&scopes=channel%3Aread%3Astream_key",
            server.takeRequest().body.readUtf8(),
        )
    }

    @Test
    fun refreshAccount_rotatesPublicClientTokensWithoutASecret() {
        server.enqueue(
            jsonResponse(
                TOKEN_RESPONSE.replace("access-token", "new-access")
                    .replace("refresh-token", "new-refresh"),
            ),
        )

        val refreshed = client.refreshAccount("public-client", twitchAccount())

        assertEquals("new-access", refreshed.accessToken)
        assertEquals("new-refresh", refreshed.refreshToken)
        assertEquals(3_601_000L, refreshed.expiresAtMs)
        val body = server.takeRequest().body.readUtf8()
        assertEquals(
            "client_id=public-client&grant_type=refresh_token&refresh_token=refresh-token",
            body,
        )
        assertFalse("client_secret" in body)
    }

    @Test
    fun revoke_usesClientIdAndTokenWithoutASecret() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(200))

        client.revokeAccount("public-client", twitchAccount())

        val request = server.takeRequest()
        assertEquals("/revoke", request.path)
        val body = request.body.readUtf8()
        assertEquals("client_id=public-client&token=access-token", body)
        assertFalse("client_secret" in body)
        assertEquals(1, server.requestCount)
    }

    /** An expired access token is renewed so the grant behind its refresh token is revoked too. */
    @Test
    fun revoke_renewsAnInvalidAccessTokenAndRevokesTheNewOne() = runBlocking<Unit> {
        server.enqueue(jsonResponse(INVALID_TOKEN).setResponseCode(400))
        server.enqueue(jsonResponse(REFRESHED_TOKEN))
        server.enqueue(MockResponse().setResponseCode(200))

        client.revokeAccount("public-client", twitchAccount())

        assertEquals("client_id=public-client&token=access-token", server.takeRequest().body.readUtf8())
        val refresh = server.takeRequest()
        assertEquals("/token", refresh.path)
        assertEquals(
            "client_id=public-client&grant_type=refresh_token&refresh_token=refresh-token",
            refresh.body.readUtf8(),
        )
        assertEquals("client_id=public-client&token=new-access-token", server.takeRequest().body.readUtf8())
    }

    /**
     * A retried disconnect, or one after a restart that reloaded an account whose revocation
     * succeeded, finds both tokens rejected: nothing is left to revoke, so removal can go ahead.
     */
    @Test
    fun revoke_treatsRejectedAccessAndRefreshTokensAsRevoked() = runBlocking<Unit> {
        server.enqueue(jsonResponse(INVALID_TOKEN).setResponseCode(400))
        server.enqueue(jsonResponse(INVALID_REFRESH_TOKEN).setResponseCode(400))

        client.revokeAccount("public-client", twitchAccount())

        assertEquals(2, server.requestCount)
    }

    @Test
    fun revoke_otherFailuresStillFail() = runBlocking<Unit> {
        server.enqueue(jsonResponse("""{"status":404,"message":"client does not exist"}""").setResponseCode(404))
        assertFailsWith<TwitchAuthException> { client.revokeAccount("public-client", twitchAccount()) }

        server.enqueue(jsonResponse(INVALID_TOKEN).setResponseCode(400))
        server.enqueue(MockResponse().setResponseCode(503))
        assertFailsWith<TwitchAuthException> { client.revokeAccount("public-client", twitchAccount()) }

        server.enqueue(jsonResponse(INVALID_TOKEN).setResponseCode(400))
        server.enqueue(jsonResponse(REFRESHED_TOKEN))
        server.enqueue(MockResponse().setResponseCode(500))
        assertFailsWith<TwitchAuthException> { client.revokeAccount("public-client", twitchAccount()) }
    }

    /**
     * Review thread 5073734133: Twitch refresh tokens are single-use. When the refresh made to
     * revoke succeeds but revoking its new access token fails, the rotated tokens are already
     * saved for the same sign-in, on disk too, so the retry revokes them instead of finding the
     * consumed refresh token rejected and reporting success.
     */
    @Test
    fun revoke_savesRotatedTokensBeforeRevokingSoAFailedRevocationCanBeRetried() = runBlocking<Unit> {
        val disk = FakeTokenStorage()
        val tokens = TokenManager(disk, Dispatchers.Unconfined, SilentTokenLog)
        val stored = twitchAccount()
        assertTrue(tokens.saveNewSignIn(stored))
        server.enqueue(jsonResponse(INVALID_TOKEN).setResponseCode(400))
        server.enqueue(jsonResponse(REFRESHED_TOKEN))
        server.enqueue(MockResponse().setResponseCode(503))

        assertFailsWith<TwitchAuthException> {
            client.revokeAccount("public-client", stored) { tokens.keepRotatedTokens(it) }
        }

        val rotated = stored.copy(
            accessToken = "new-access-token",
            refreshToken = "new-refresh-token",
            expiresAtMs = 1_000L + 3_600_000L,
        )
        assertEquals(rotated, tokens.getAccount(StreamingProvider.TWITCH))
        assertEquals(rotated, TokenManager(disk.restarted(), Dispatchers.Unconfined, SilentTokenLog)
            .getAccount(StreamingProvider.TWITCH))
        repeat(3) { server.takeRequest() }

        // The retry, as Disconnect makes it, reads the stored account and revokes the new token.
        server.enqueue(MockResponse().setResponseCode(200))
        client.revokeAccount("public-client", assertNotNull(tokens.getAccount(StreamingProvider.TWITCH))) {
            tokens.keepRotatedTokens(it)
        }
        assertEquals("client_id=public-client&token=new-access-token", server.takeRequest().body.readUtf8())
        assertEquals(4, server.requestCount)
    }

    /**
     * Review thread 5074887500: when nobody keeps the renewed tokens, the new access token is not
     * revoked, since a revocation failing then would leave a live grant with no tokens left to
     * retry with. The attempt fails instead, so Disconnect reports it and can be retried.
     */
    @Test
    fun revoke_neverRevokesRenewedTokensThatAreNotKept() = runBlocking<Unit> {
        server.enqueue(jsonResponse(INVALID_TOKEN).setResponseCode(400))
        server.enqueue(jsonResponse(REFRESHED_TOKEN))
        server.enqueue(MockResponse().setResponseCode(200))
        var offered: ProviderAccount? = null

        assertFailsWith<TwitchAuthException> {
            client.revokeAccount("public-client", twitchAccount()) {
                offered = it
                false
            }
        }

        assertEquals("new-access-token", offered?.accessToken)
        assertEquals("client_id=public-client&token=access-token", server.takeRequest().body.readUtf8())
        assertEquals(
            "client_id=public-client&grant_type=refresh_token&refresh_token=refresh-token",
            server.takeRequest().body.readUtf8(),
        )
        assertEquals(2, server.requestCount)
    }

    /**
     * Review threads 5074887500 and 5073734133: the refresh token, which the exchange consumes, is
     * exchanged only once that was recorded, so a restart knows renewed tokens may be lost.
     */
    @Test
    fun revoke_neverExchangesTheRefreshTokenBeforeRecordingIt() = runBlocking<Unit> {
        server.enqueue(jsonResponse(INVALID_TOKEN).setResponseCode(400))

        assertFailsWith<TwitchAuthException> {
            client.revokeAccount("public-client", twitchAccount(), beginRenewal = { false })
        }

        assertEquals("client_id=public-client&token=access-token", server.takeRequest().body.readUtf8())
        assertEquals(1, server.requestCount)
    }

    /**
     * Review threads 5074887500 and 5073734133: after an exchange whose renewed tokens were lost,
     * Twitch rejecting the consumed refresh token does not show the grant is gone, so the
     * revocation fails closed instead of counting as done. Without such an exchange it counts
     * as revoked.
     */
    @Test
    fun revoke_rejectedRefreshTokenAfterALostRenewal_isNotConfirmed() = runBlocking<Unit> {
        server.enqueue(jsonResponse(INVALID_TOKEN).setResponseCode(400))
        server.enqueue(jsonResponse(INVALID_REFRESH_TOKEN).setResponseCode(400))
        assertFailsWith<TwitchRevocationUnconfirmedException> {
            client.revokeAccount("public-client", twitchAccount(), renewalMayBeLost = true)
        }

        server.enqueue(jsonResponse(INVALID_TOKEN).setResponseCode(400))
        server.enqueue(jsonResponse(INVALID_REFRESH_TOKEN).setResponseCode(400))
        client.revokeAccount("public-client", twitchAccount(), renewalMayBeLost = false)
        assertEquals(4, server.requestCount)
    }

    private fun twitchAccount() = ProviderAccount(
        provider = StreamingProvider.TWITCH,
        accessToken = "access-token",
        refreshToken = "refresh-token",
        expiresAtMs = 0,
        channelId = "42",
    )

    private fun jsonResponse(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private companion object {
        const val DEVICE_RESPONSE = """
            {
              "device_code": "device-code",
              "expires_in": 1800,
              "interval": 0,
              "user_code": "ABCDEFGH",
              "verification_uri": "https://www.twitch.tv/activate?public=true&device-code=ABCDEFGH"
            }
        """
        const val TOKEN_RESPONSE = """
            {
              "access_token": "access-token",
              "expires_in": 3600,
              "refresh_token": "refresh-token",
              "token_type": "bearer"
            }
        """
        const val INVALID_TOKEN = """{"status":400,"message":"Invalid token"}"""
        const val INVALID_REFRESH_TOKEN = """{"status":400,"message":"Invalid refresh token"}"""
        const val REFRESHED_TOKEN = """
            {"access_token":"new-access-token","expires_in":3600,"refresh_token":"new-refresh-token"}
        """
        const val USER_RESPONSE = """
            {"data":[{"id":"42","display_name":"Streamer"}]}
        """
    }
}
