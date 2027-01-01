package com.ogh.app.data

import com.ogh.shared.domain.StreamingProvider

/**
 * A saved provider switch and the sign-in it was set for, as
 * [com.ogh.shared.domain.ProviderAccount.signInId].
 */
data class ProviderChoice(val signInId: String, val enabled: Boolean)

/**
 * The provider destination switches, each saved with the sign-in it applies to. Stored with each
 * provider's account state (see [com.ogh.app.oauth.TokenManager.destinationSwitches]), so a switch
 * and the sign-in it belongs to always change in one write. Failures throw [java.io.IOException].
 */
interface ProviderDestinationSettings {
    /** Absent keys represent providers without a saved choice. */
    suspend fun loadEnabled(): Map<StreamingProvider, ProviderChoice>
    /** Saves the switch of [signInId], only while it is the provider's account. */
    suspend fun setEnabled(provider: StreamingProvider, signInId: String, enabled: Boolean)
    /** Removes a saved switch that no longer applies to the provider's account. */
    suspend fun clearEnabled(provider: StreamingProvider)
}
