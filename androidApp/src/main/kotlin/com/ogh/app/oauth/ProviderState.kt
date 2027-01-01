package com.ogh.app.oauth

import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import java.net.URLDecoder
import java.net.URLEncoder

/** What a stored sign-in of a provider is. */
enum class SignInStatus {
    /** The provider's account: usable, shown as connected, used by Go Live. */
    ACTIVE,

    /**
     * Not usable. Its tokens were never revoked, or it was revoked and only its record is left;
     * Disconnect revokes and removes it. Every sign-in that is not the account is this.
     */
    PENDING_REMOVAL,
}

/**
 * One stored sign-in. [renewalStarted] records that a revocation began exchanging its refresh
 * token for renewed tokens that are not stored yet (see [ProviderEvent.RenewalStarted]).
 * [revocationUnconfirmed] records that the provider could not confirm its revocation after such
 * renewed tokens were lost; it stays until the user acknowledges the warning about it, and while
 * it is set the sign-in is never removed (see [ProviderEvent.RevocationUnconfirmed]).
 */
data class SignInRecord(
    val account: ProviderAccount,
    val status: SignInStatus,
    val renewalStarted: Boolean = false,
    val revocationUnconfirmed: Boolean = false,
) {
    val signInId: String get() = account.signInId
}

/** The destination switch, saved for the sign-in it was set for and applying only to it. */
data class SwitchChoice(val signInId: String, val enabled: Boolean)

/**
 * Everything stored for one provider, written as one value in one commit, so every stored state
 * is one of these and consistent by construction: at most one [SignInStatus.ACTIVE] sign-in, which
 * is [active]; every other sign-in [SignInStatus.PENDING_REMOVAL]; and a switch bound to a sign-in.
 * [signIns] is oldest first.
 */
data class ProviderState(
    val provider: StreamingProvider,
    val active: String? = null,
    val signIns: List<SignInRecord> = emptyList(),
    val switch: SwitchChoice? = null,
) {
    val account: ProviderAccount? get() = active?.let { id -> record(id)?.account }

    /** Sign-ins whose revocation the provider could not confirm, until the user acknowledges it. */
    val unconfirmedRevocations: List<SignInRecord> get() = signIns.filter { it.revocationUnconfirmed }

    /** Sign-ins whose removal is not finished, oldest first. */
    val pendingRemovals: List<SignInRecord> get() = signIns.filter { it.status == SignInStatus.PENDING_REMOVAL }

    /** The switch, only while it is bound to the account's sign-in. */
    val accountSwitch: SwitchChoice? get() = switch?.takeIf { it.signInId == active }

    fun record(signInId: String): SignInRecord? = signIns.firstOrNull { it.signInId == signInId }

    /** Whether this state keeps the rules every stored state keeps. */
    fun isConsistent(): Boolean {
        val ids = signIns.map { it.signInId }
        val activeRecords = signIns.filter { it.status == SignInStatus.ACTIVE }
        return ids.size == ids.toSet().size &&
            signIns.all { it.account.provider == provider } &&
            signIns.none { it.renewalStarted && it.revocationUnconfirmed } &&
            when (active) {
                null -> activeRecords.isEmpty()
                else -> activeRecords.map { it.signInId } == listOf(active)
            }
    }
}

/** A change to a provider's stored state. Each is applied by [reduce] and stored in one commit. */
sealed interface ProviderEvent {
    /**
     * A new sign-in, whose Connect is still the current attempt, becomes the account, and the
     * earlier account's switch no longer applies. An earlier account of another channel, which
     * nobody revoked, becomes a pending removal. Every earlier sign-in of the same channel, the
     * account or a pending removal, is handed over to the new sign-in and removed: they belong to
     * one grant, which revoking an earlier one could end for the new one too (see
     * [isSameChannel]); an unconfirmed revocation of one goes over to the new sign-in, so it stays
     * until acknowledged. Only a same-channel sign-in whose revocation is in flight is not handed
     * over: one in [revoking], whose revocation is still running in this process, or one whose
     * refresh token a revocation began exchanging ([SignInRecord.renewalStarted], stored, so it
     * holds after a restart). It stays a pending removal until the outcome of that revocation is
     * recorded, so an unconfirmed revocation always finds it. A sign-in that is already stored,
     * such as a pending removal being revoked, is never accepted again.
     */
    data class SignedIn(val account: ProviderAccount, val revoking: Set<String> = emptySet()) : ProviderEvent

    /** Refreshed tokens of the account; ignored unless their sign-in is still the account. */
    data class Refreshed(val account: ProviderAccount) : ProviderEvent

    /** The switch set for the sign-in [signInId]; ignored unless it is the account. */
    data class SwitchSet(val signInId: String, val enabled: Boolean) : ProviderEvent

    /** Removes a switch that is not bound to the account, which never applies. */
    data object StaleSwitchCleared : ProviderEvent

    /** A revocation is about to exchange the refresh token of [signInId]. */
    data class RenewalStarted(val signInId: String) : ProviderEvent

    /**
     * Renewed tokens a revocation obtained for [account]'s sign-in, replacing the consumed ones,
     * whatever that sign-in's status; ignored when nothing of it is stored any more.
     */
    data class Renewed(val account: ProviderAccount) : ProviderEvent

    /**
     * The provider could not confirm the revocation of [signInId] after renewed tokens of it were
     * lost: kept until [RevocationAcknowledged], and never removed before.
     */
    data class RevocationUnconfirmed(val signInId: String) : ProviderEvent

    /**
     * The user acknowledged the warning that the revocation of [signInId] is not confirmed, so the
     * next Disconnect may finish it.
     */
    data class RevocationAcknowledged(val signInId: String) : ProviderEvent

    /**
     * The revocation of the pending removal [signInId] ended without removing it, or a Disconnect
     * of it is about to revoke it. Should a newer sign-in of its channel have taken the account
     * over, it is handed over now, as [SignedIn] would have done without a revocation in flight
     * (see [awaitsHandOver]). Ignored while it is the account, while its revocation is
     * unconfirmed, while it holds the mark of an exchange whose renewed tokens may be lost, or
     * when the account is of another channel. A handover whose write failed, or that never ran
     * because its revocation was cancelled, is therefore still owed by the stored state itself,
     * and the next Disconnect applies it instead of revoking the grant the account shares.
     */
    data class RevocationEnded(val signInId: String) : ProviderEvent

    /**
     * The sign-in [signInId] was revoked, or found revoked: it is removed with its switch. When
     * [keepAccount] is set it is removed only while it is not the account. Ignored while its
     * revocation is unconfirmed (see [RevocationUnconfirmed]).
     */
    data class Removed(val signInId: String, val keepAccount: Boolean = false) : ProviderEvent
}

/**
 * Applies [event] to [state] and returns the new state, or [state] itself when the event does not
 * apply. Pure: no storage, no network, no clock. Every result is consistent when [state] is, and
 * an event names the sign-in it is about, so it changes nothing of any other sign-in except that a
 * new sign-in demotes the earlier account to a pending removal.
 */
fun reduce(state: ProviderState, event: ProviderEvent): ProviderState = when (event) {
    is ProviderEvent.SignedIn -> {
        val account = event.account
        if (account.provider != state.provider || state.record(account.signInId) != null) {
            state
        } else {
            val handedOver = state.signIns.filter {
                isSameChannel(it.account, account) && !it.renewalStarted && it.signInId !in event.revoking
            }
            val unconfirmed = handedOver.any { it.revocationUnconfirmed }
            state.copy(
                active = account.signInId,
                signIns = state.signIns.filter { it !in handedOver }
                    .map { it.copy(status = SignInStatus.PENDING_REMOVAL) } +
                    SignInRecord(account, SignInStatus.ACTIVE, revocationUnconfirmed = unconfirmed),
                // A new sign-in starts on; an earlier sign-in's choice is not inherited.
                switch = null,
            )
        }
    }
    is ProviderEvent.Refreshed -> {
        val account = event.account
        if (account.signInId != state.active) state else state.replaceTokens(account, renewalStarted = false)
    }
    is ProviderEvent.SwitchSet ->
        if (event.signInId != state.active) state else state.copy(switch = SwitchChoice(event.signInId, event.enabled))
    ProviderEvent.StaleSwitchCleared ->
        if (state.switch == null || state.switch.signInId == state.active) state else state.copy(switch = null)
    is ProviderEvent.RenewalStarted ->
        state.updateRecord(event.signInId) { if (it.revocationUnconfirmed) it else it.copy(renewalStarted = true) }
    is ProviderEvent.Renewed -> {
        val account = event.account
        if (state.record(account.signInId) == null) state else state.replaceTokens(account, renewalStarted = false)
    }
    is ProviderEvent.RevocationUnconfirmed ->
        state.updateRecord(event.signInId) { it.copy(renewalStarted = false, revocationUnconfirmed = true) }
    is ProviderEvent.RevocationAcknowledged ->
        state.updateRecord(event.signInId) { it.copy(renewalStarted = false, revocationUnconfirmed = false) }
    is ProviderEvent.RevocationEnded ->
        if (!awaitsHandOver(state, event.signInId)) {
            state
        } else {
            state.copy(signIns = state.signIns.filter { it.signInId != event.signInId })
        }
    is ProviderEvent.Removed -> {
        val id = event.signInId
        val record = state.record(id)
        if (record == null || record.revocationUnconfirmed || (event.keepAccount && id == state.active)) {
            state
        } else {
            state.copy(
                active = state.active.takeUnless { it == id },
                signIns = state.signIns.filter { it.signInId != id },
                switch = state.switch.takeUnless { it?.signInId == id },
            )
        }
    }
}

/**
 * Whether the pending removal [signInId] belongs to the grant of the account, a newer sign-in of
 * its channel, and holds nothing that must stay: no unconfirmed revocation and no mark of an
 * exchange whose renewed tokens may be lost. Such a sign-in is handed over to the account
 * ([ProviderEvent.RevocationEnded]) and never revoked, since revoking it could end the account's
 * grant too. Whether its revocation is in flight is not stored, so callers check that themselves.
 */
fun awaitsHandOver(state: ProviderState, signInId: String): Boolean {
    val record = state.record(signInId) ?: return false
    val account = state.account ?: return false
    return record.status == SignInStatus.PENDING_REMOVAL && !record.renewalStarted &&
        !record.revocationUnconfirmed && isSameChannel(record.account, account)
}

/**
 * Whether [earlier] and [later] are sign-ins of the same channel, so of one grant of the same
 * user to Ogh. Unknown channels are never the same.
 */
fun isSameChannel(earlier: ProviderAccount, later: ProviderAccount): Boolean =
    earlier.provider == later.provider && earlier.channelId.isNotEmpty() && earlier.channelId == later.channelId

private fun ProviderState.updateRecord(signInId: String, change: (SignInRecord) -> SignInRecord): ProviderState =
    if (record(signInId) == null) this else copy(signIns = signIns.map { if (it.signInId == signInId) change(it) else it })

private fun ProviderState.replaceTokens(account: ProviderAccount, renewalStarted: Boolean): ProviderState =
    updateRecord(account.signInId) { it.copy(account = account, renewalStarted = renewalStarted) }

/** What a Disconnect pressed now removes, chosen once, when it is pressed. */
data class RemovalTarget(
    val signInId: String,
    /** The tokens that revoke it, as stored when Disconnect was pressed. */
    val tokens: ProviderAccount,
    /** True when it is an earlier sign-in beside the account, which is left alone. */
    val earlier: Boolean,
)

/**
 * The sign-in a Disconnect pressed in [state] removes: the oldest pending removal while there is
 * one, otherwise the account. Only that sign-in is touched by the removal.
 */
fun removalTarget(state: ProviderState): RemovalTarget? {
    val pending = state.pendingRemovals.firstOrNull()
    val record = pending ?: state.active?.let(state::record) ?: return null
    return RemovalTarget(record.signInId, record.account, earlier = pending != null && state.active != null)
}

/**
 * When a write's result is unknown, the stored state is either [before] or [after]. The state that
 * is safe whichever it is: every sign-in of either kept; the account kept only when both agree on
 * it, everything else a pending removal; renewals that either started, and revocations either
 * left unconfirmed, kept (an unconfirmed one taking the place of a renewal); and the switch kept
 * only when both agree, otherwise off for the account.
 */
fun uncertainOf(before: ProviderState, after: ProviderState): ProviderState {
    val active = before.active.takeIf { it == after.active }
    val ids = (before.signIns + after.signIns).map { it.signInId }.distinct()
    val signIns = ids.map { id ->
        val old = before.record(id)
        val new = after.record(id)
        val newest = (new ?: old)!!
        val unconfirmed = (old?.revocationUnconfirmed ?: false) || (new?.revocationUnconfirmed ?: false)
        newest.copy(
            status = if (id == active) SignInStatus.ACTIVE else SignInStatus.PENDING_REMOVAL,
            renewalStarted = !unconfirmed && ((old?.renewalStarted ?: false) || (new?.renewalStarted ?: false)),
            revocationUnconfirmed = unconfirmed,
        )
    }
    val switch = when {
        active == null -> null
        before.switch == after.switch -> before.switch
        else -> SwitchChoice(active, enabled = false)
    }
    return ProviderState(before.provider, active, signIns, switch)
}

/** Writes and reads a [ProviderState] as the one stored value of its provider. */
object ProviderStateCodec {
    private const val VERSION = "1"
    private const val NULL = "~"

    fun encode(state: ProviderState): String = buildString {
        appendLine("v=$VERSION")
        appendLine("active=${field(state.active)}")
        state.switch?.let { appendLine("switch=${field(it.signInId)},${if (it.enabled) 1 else 0}") }
        for (record in state.signIns) {
            val a = record.account
            val fields = listOf(
                record.status.name,
                when {
                    record.revocationUnconfirmed -> "2"
                    record.renewalStarted -> "1"
                    else -> "0"
                },
                field(a.signInId),
                field(a.accessToken),
                field(a.refreshToken),
                a.expiresAtMs.toString(),
                field(a.userName),
                field(a.channelId),
            )
            appendLine("signin=${fields.joinToString("|")}")
        }
    }

    /** Throws when [value] is not a stored state of [provider]. */
    fun decode(provider: StreamingProvider, value: String): ProviderState {
        var version: String? = null
        var active: String? = null
        var switch: SwitchChoice? = null
        val signIns = mutableListOf<SignInRecord>()
        for (line in value.lines().filter { it.isNotEmpty() }) {
            val (name, rest) = line.split('=', limit = 2).also { require(it.size == 2) { "Malformed state" } }
            when (name) {
                "v" -> version = rest
                "active" -> active = unfield(rest)
                "switch" -> {
                    val (id, enabled) = rest.split(',').also { require(it.size == 2) { "Malformed switch" } }
                    switch = SwitchChoice(requireNotNull(unfield(id)), enabled == "1")
                }
                "signin" -> {
                    val f = rest.split('|')
                    require(f.size == 8) { "Malformed sign-in" }
                    val account = ProviderAccount(
                        provider = provider,
                        accessToken = requireNotNull(unfield(f[3])),
                        refreshToken = unfield(f[4]),
                        expiresAtMs = f[5].toLong(),
                        userName = unfield(f[6]).orEmpty(),
                        channelId = unfield(f[7]).orEmpty(),
                        signInId = requireNotNull(unfield(f[2])),
                    )
                    require(f[1] in setOf("0", "1", "2")) { "Malformed revocation mark" }
                    signIns += SignInRecord(account, SignInStatus.valueOf(f[0]), f[1] == "1", f[1] == "2")
                }
                else -> error("Unknown field")
            }
        }
        require(version == VERSION) { "Unknown state version" }
        return ProviderState(provider, active, signIns, switch)
            .also { require(it.isConsistent()) { "Inconsistent state" } }
    }

    private fun field(value: String?): String = value?.let { URLEncoder.encode(it, "UTF-8") } ?: NULL

    private fun unfield(value: String): String? = if (value == NULL) null else URLDecoder.decode(value, "UTF-8")
}

/**
 * Converts what earlier versions stored for [provider] into one state: the account record, as
 * the account, and every pending record of a sign-in, as a pending removal holding its tokens.
 * [read] returns a stored value by name and throws when it cannot be decrypted; [names] lists the
 * stored names. A record that cannot be read throws, so nothing unrevoked is dropped. Returns null
 * when nothing was stored.
 */
fun migrateLegacy(
    provider: StreamingProvider,
    names: Set<String>,
    read: (String) -> String?,
): ProviderState? {
    val p = provider.name
    fun record(prefix: String, signInId: String?): ProviderAccount? {
        val access = read("${prefix}${p}_access_token") ?: return null
        return ProviderAccount(
            provider = provider,
            accessToken = access,
            refreshToken = read("${prefix}${p}_refresh_token"),
            expiresAtMs = read("${prefix}${p}_expires_at")?.toLongOrNull() ?: 0,
            userName = read("${prefix}${p}_user_name").orEmpty(),
            channelId = read("${prefix}${p}_channel_id").orEmpty(),
            signInId = signInId ?: read("${prefix}${p}_sign_in_id") ?: LEGACY_SIGN_IN_ID,
        )
    }
    val account = record("", null)
    val suffix = "_${p}_access_token"
    val pendingIds = names.filter { it.startsWith(LEGACY_PENDING_PREFIX) && it.endsWith(suffix) }
        .map { it.removePrefix(LEGACY_PENDING_PREFIX).removeSuffix(suffix) }
        .filter { it != account?.signInId }
        .sorted()
    val pending = pendingIds.mapNotNull { id -> record("$LEGACY_PENDING_PREFIX${id}_", id) }
    if (account == null && pending.isEmpty() && legacyNames(provider, names).isEmpty()) return null
    return ProviderState(
        provider = provider,
        active = account?.signInId,
        signIns = pending.map { SignInRecord(it, SignInStatus.PENDING_REMOVAL) } +
            listOfNotNull(account?.let { SignInRecord(it, SignInStatus.ACTIVE) }),
    )
}

/** Every name earlier versions stored for [provider], removed once its state is migrated. */
fun legacyNames(provider: StreamingProvider, names: Set<String>): List<String> {
    val p = provider.name
    return names.filter { name ->
        name.startsWith("${p}_") ||
            (name.startsWith(LEGACY_PENDING_PREFIX) && name.contains("_${p}_")) ||
            name == "${LEGACY_PENDING_PREFIX}${p}_sign_in_ids"
    }
}

internal const val LEGACY_SIGN_IN_ID = "legacy"
private const val LEGACY_PENDING_PREFIX = "pending_"
