package com.ogh.app.oauth

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject

/** Revokes a Google OAuth grant without exposing the token in URLs or logs. */
class GoogleTokenRevoker(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val revocationUrl: String = GOOGLE_REVOCATION_URL,
) {
    fun revoke(token: String) {
        require(token.isNotBlank()) { "Cannot revoke a blank token" }

        val request = Request.Builder()
            .url(revocationUrl)
            .post(FormBody.Builder().add("token", token).build())
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(request).execute().use { response ->
            // An already invalid token leaves nothing to revoke, so local cleanup can go ahead.
            // Needed for #37: Disconnect clears the saved switch only once access is really
            // removed, so a token Google already invalidated must count as removed.
            if (response.code == 400 && errorCode(response.body.string()) == INVALID_TOKEN) return
            if (!response.isSuccessful) {
                throw GoogleRevocationException(response.code)
            }
        }
    }

    private fun errorCode(body: String): String? =
        try {
            JSONObject(body).optString("error").ifEmpty { null }
        } catch (_: JSONException) {
            null
        }

    private companion object {
        const val GOOGLE_REVOCATION_URL = "https://oauth2.googleapis.com/revoke"
        const val INVALID_TOKEN = "invalid_token"
    }
}

class GoogleRevocationException(val statusCode: Int) :
    Exception("Google authorization could not be revoked (HTTP $statusCode)")
