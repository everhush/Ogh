package com.ogh.shared.domain

/**
 * A sign-in of [provider] whose revocation the provider could not confirm, shown until the user
 * acknowledges it. It names the account of that sign-in, [accountName], which can be an earlier
 * sign-in beside another connected account, so the user removes Ogh from the right one.
 */
data class UnconfirmedRevocation(
    val provider: StreamingProvider,
    val signInId: String,
    val accountName: String,
) {
    /** How the account is named; a sign-in without a stored name still gets a label. */
    val accountLabel: String
        get() = accountName.ifBlank { "an unnamed ${provider.displayName} account" }

    /** What the user has to do in the provider's settings. */
    val instruction: String
        get() = "${provider.displayName} could not confirm that Ogh's access to $accountLabel was removed. " +
            "Remove Ogh under Connections in the ${provider.displayName} settings of $accountLabel."

    /** What the user confirms by acknowledging it. */
    val acknowledgement: String
        get() = "I removed Ogh from $accountLabel"

    companion object {
        /** The account name a sign-in of [account] is shown with. */
        fun of(account: ProviderAccount): UnconfirmedRevocation =
            UnconfirmedRevocation(account.provider, account.signInId, account.userName.ifBlank { account.channelId })
    }
}
