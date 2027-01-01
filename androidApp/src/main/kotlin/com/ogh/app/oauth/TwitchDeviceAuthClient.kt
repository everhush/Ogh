package com.ogh.app.oauth

import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import kotlinx.coroutines.delay
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Implements Twitch's Device Code Flow for native public clients. */
class TwitchDeviceAuthClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val identityBaseUrl: String = "https://id.twitch.tv/oauth2",
    private val helixBaseUrl: String = "https://api.twitch.tv/helix",
) {

    /** Resolves the authenticated broadcaster's private RTMP endpoint. */
    fun getStreamEndpoint(clientId: String, account: ProviderAccount): String {
        require(account.provider == StreamingProvider.TWITCH) { "A Twitch account is required" }
        require(account.channelId.isNotBlank()) { "Twitch channel ID is missing; reconnect the account" }

        val json = executeJson(
            Request.Builder()
                .url("$helixBaseUrl/streams/key?broadcaster_id=${account.channelId}")
                .header("Authorization", "Bearer ${account.accessToken}")
                .header("Client-Id", clientId)
                .get()
                .build(),
        )
        val keys = json.getJSONArray("data")
        if (keys.length() == 0) throw TwitchAuthException("Twitch did not return a stream key")
        return "rtmp://live.twitch.tv/app/${keys.getJSONObject(0).getString("stream_key")}"
    }

    /** Exchanges a public-client refresh token and returns the rotated token pair. */
    fun refreshAccount(clientId: String, account: ProviderAccount): ProviderAccount {
        require(account.provider == StreamingProvider.TWITCH) { "A Twitch account is required" }
        val refreshToken = account.refreshToken
            ?: throw TwitchAuthException("Reconnect Twitch to renew access")
        val result = requestRefresh(clientId, refreshToken)
        if (result.code !in 200..299) {
            throw TwitchAuthException("Reconnect Twitch to renew access")
        }
        return account.copy(
            accessToken = result.json.getString("access_token"),
            refreshToken = result.json.getString("refresh_token"),
            expiresAtMs = nowMs() + result.json.getLong("expires_in") * 1_000,
        )
    }

    /**
     * Revokes the Twitch grant of [account] before its local copy is removed.
     *
     * Needed for #37: Disconnect clears the saved switch only once access is really removed, so
     * this must tell a removed grant apart from one it could not confirm.
     *
     * Twitch answers 400 "Invalid token" for an access token it no longer accepts, such as an
     * expired one or one revoked by an earlier attempt. Its refresh token can still be live, so it
     * is exchanged and the new access token revoked; when Twitch rejects the refresh token too, no
     * grant is left and the account counts as revoked. Other failures throw.
     *
     * Twitch refresh tokens are single-use, so the exchange consumes the stored one. It starts only
     * once [beginRenewal] has recorded that it is about to. The rotated tokens are handed to
     * [keepRotated] before the new access token is revoked, so a revocation that fails can be
     * retried with them. When [keepRotated] reports that nobody keeps them, the new access token
     * is not revoked and this throws, since a failure then would leave a live grant with no tokens
     * to retry with. When [renewalMayBeLost], an earlier exchange of this sign-in may have issued
     * tokens that were lost before they were saved, so a rejected refresh token does not show
     * that the grant is gone: this throws [TwitchRevocationUnconfirmedException] instead.
     */
    suspend fun revokeAccount(
        clientId: String,
        account: ProviderAccount,
        beginRenewal: suspend (ProviderAccount) -> Boolean = { true },
        renewalMayBeLost: Boolean = false,
        keepRotated: suspend (ProviderAccount) -> Boolean = { true },
    ) {
        val first = requestRevoke(clientId, account.accessToken)
        if (first.code in 200..299) return
        if (!first.hasMessage(400, "Invalid token")) throw TwitchAuthException("Could not revoke Twitch access")
        val refreshToken = account.refreshToken ?: return
        if (!beginRenewal(account)) throw TwitchAuthException("Could not record the Twitch renewal")
        val refreshed = requestRefresh(clientId, refreshToken)
        if (refreshed.hasMessage(400, "Invalid refresh token")) {
            if (renewalMayBeLost) throw TwitchRevocationUnconfirmedException()
            return
        }
        if (refreshed.code !in 200..299) throw TwitchAuthException("Could not revoke Twitch access")
        val rotated = account.copy(
            accessToken = refreshed.json.getString("access_token"),
            refreshToken = refreshed.json.optString("refresh_token").ifEmpty { null },
            expiresAtMs = nowMs() + refreshed.json.optLong("expires_in") * 1_000,
        )
        if (!keepRotated(rotated)) throw TwitchAuthException("Could not keep the renewed Twitch tokens")
        if (requestRevoke(clientId, rotated.accessToken).code !in 200..299) {
            throw TwitchAuthException("Could not revoke Twitch access")
        }
    }

    private fun requestRevoke(clientId: String, accessToken: String): TwitchResponse {
        val body = FormBody.Builder()
            .add("client_id", clientId)
            .add("token", accessToken)
            .build()
        return execute(Request.Builder().url("$identityBaseUrl/revoke").post(body).build())
    }

    private fun requestRefresh(clientId: String, refreshToken: String): TwitchResponse {
        val body = FormBody.Builder()
            .add("client_id", clientId)
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .build()
        return execute(Request.Builder().url("$identityBaseUrl/token").post(body).build())
    }

    /** Starts device authorization and returns the code the user must approve. */
    fun requestDeviceAuthorization(clientId: String): TwitchDeviceAuthorization {
        val body = FormBody.Builder()
            .add("client_id", clientId)
            .add("scopes", SCOPES.joinToString(" "))
            .build()
        val json = executeJson(
            Request.Builder()
                .url("$identityBaseUrl/device")
                .post(body)
                .build(),
        )
        return TwitchDeviceAuthorization(
            deviceCode = json.getString("device_code"),
            userCode = json.getString("user_code"),
            verificationUri = json.getString("verification_uri"),
            expiresInSeconds = json.getLong("expires_in"),
            intervalSeconds = json.optLong("interval", DEFAULT_POLL_INTERVAL_SECONDS),
        )
    }

    /** Polls until the user approves, then returns the connected Twitch account. */
    suspend fun awaitAccount(
        clientId: String,
        authorization: TwitchDeviceAuthorization,
    ): ProviderAccount {
        val deadline = nowMs() + authorization.expiresInSeconds * 1_000
        var currentInterval = authorization.intervalSeconds
        while (nowMs() < deadline) {
            delay(currentInterval * 1_000)
            val token = try {
                requestToken(clientId, authorization.deviceCode) ?: continue
            } catch (e: TwitchSlowDownException) {
                currentInterval += 5
                continue
            }
            val user = requestCurrentUser(clientId, token.accessToken)
            return ProviderAccount(
                provider = StreamingProvider.TWITCH,
                accessToken = token.accessToken,
                refreshToken = token.refreshToken,
                expiresAtMs = nowMs() + token.expiresInSeconds * 1_000,
                userName = user.displayName,
                channelId = user.id,
            )
        }
        throw TwitchAuthException("Twitch authorization expired")
    }

    private fun requestToken(clientId: String, deviceCode: String): TwitchToken? {
        val body = FormBody.Builder()
            .add("client_id", clientId)
            .add("scopes", SCOPES.joinToString(" "))
            .add("device_code", deviceCode)
            .add("grant_type", DEVICE_GRANT_TYPE)
            .build()
        val request = Request.Builder()
            .url("$identityBaseUrl/token")
            .post(body)
            .build()
        val result = execute(request)
        if (result.code == 400) {
            when (result.json.optString("message")) {
                "authorization_pending" -> return null
                "slow_down" -> throw TwitchSlowDownException()
                "access_denied" -> throw TwitchAuthException("Authorization was denied")
                "expired_token" -> throw TwitchAuthException("Device code expired")
            }
        }
        if (result.code !in 200..299) throw apiException(result)
        return TwitchToken(
            accessToken = result.json.getString("access_token"),
            refreshToken = result.json.getString("refresh_token"),
            expiresInSeconds = result.json.getLong("expires_in"),
        )
    }

    private fun requestCurrentUser(clientId: String, accessToken: String): TwitchUser {
        val json = executeJson(
            Request.Builder()
                .url("$helixBaseUrl/users")
                .header("Authorization", "Bearer $accessToken")
                .header("Client-Id", clientId)
                .get()
                .build(),
        )
        val users = json.getJSONArray("data")
        if (users.length() == 0) throw TwitchAuthException("Twitch account was not returned")
        val user = users.getJSONObject(0)
        return TwitchUser(
            id = user.getString("id"),
            displayName = user.getString("display_name"),
        )
    }

    private fun executeJson(request: Request): JSONObject {
        val result = execute(request)
        if (result.code !in 200..299) throw apiException(result)
        return result.json
    }

    private fun execute(request: Request): TwitchResponse =
        httpClient.newCall(request).execute().use { response ->
            val json = try {
                JSONObject(response.body.string().ifBlank { "{}" })
            } catch (e: org.json.JSONException) {
                JSONObject()
            }
            TwitchResponse(
                code = response.code,
                json = json,
            )
        }

    private fun apiException(response: TwitchResponse): TwitchAuthException {
        val message = response.json.optString("message").ifBlank { "HTTP ${response.code}" }
        return TwitchAuthException("Twitch authentication failed: $message")
    }

    private companion object {
        const val DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
        const val DEFAULT_POLL_INTERVAL_SECONDS = 5L
        val SCOPES = listOf("channel:read:stream_key")
    }
}

/** Values returned when Twitch Device Code Flow starts. */
data class TwitchDeviceAuthorization(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSeconds: Long,
    val intervalSeconds: Long,
)

private data class TwitchToken(
    val accessToken: String,
    val refreshToken: String,
    val expiresInSeconds: Long,
)

private data class TwitchUser(val id: String, val displayName: String)

private data class TwitchResponse(val code: Int, val json: JSONObject) {
    fun hasMessage(status: Int, message: String): Boolean =
        code == status && json.optString("message").equals(message, ignoreCase = true)
}

/** A classified Twitch authorization failure safe to display to the user. */
open class TwitchAuthException(message: String) : Exception(message)

/**
 * Twitch rejected a refresh token that an earlier exchange may already have used, so Ogh cannot
 * tell whether the grant is gone.
 */
class TwitchRevocationUnconfirmedException : TwitchAuthException("Twitch could not confirm the revocation")

private class TwitchSlowDownException : Exception()
