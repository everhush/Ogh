package com.ogh.app.oauth

import android.content.Context
import android.util.Log
import com.ogh.app.data.ProviderChoice
import com.ogh.app.data.ProviderDestinationSettings
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.UnconfirmedRevocation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest

/**
 * Owns everything stored for the streaming providers: their accounts, the sign-ins whose removal
 * is not finished, and each provider's destination switch.
 *
 * Tokens are encrypted with AES-GCM using a non-exportable Android Keystore key.
 * Storage initialization and decryption fail closed; tokens are never stored in plaintext.
 *
 * Each provider's state is one [ProviderState], stored as one value. One instance serves the
 * whole process ([get]), and every change is one transition: under one lock, [reduce] the state,
 * write the whole new value in one commit off the main thread, and publish it only once it is on
 * disk. Network work never runs under the lock; each operation names the sign-in it captured.
 * Sign-in attempts are registered under the same lock ([withTransitionsOrdered]), so a Connect is
 * ordered strictly before or after each transition.
 */
class TokenManager internal constructor(
    private val storage: TokenStorage?,
    private val ioDispatcher: CoroutineDispatcher,
    private val log: TokenLog,
    /**
     * Where earlier versions stored their values, read once to move them into [storage] and then
     * removed. When it is another file than [storage], only removals are ever written to it, and
     * only after the state they moved is on disk in [storage]; when it is [storage] itself, they
     * are removed in the same commit.
     */
    private val legacy: TokenStorage? = storage,
) {

    companion object {
        private const val TAG = "TokenManager"
        private const val STATE_PREFIX = "provider_state_"

        /** The sign-in ID a provider whose stored state cannot be read is listed under. */
        const val UNREADABLE_SIGN_IN_ID = "unreadable"

        @Volatile
        private var instance: TokenManager? = null

        /**
         * The process-wide token store, shared by every Activity and callback. Each provider's
         * state is kept in a preferences file of its own that nothing else writes, so no other
         * writer, such as the destination list, can ever store a value whose commit failed.
         */
        fun get(context: Context): TokenManager = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                val shared = openStorage(app, null)
                TokenManager(openStorage(app, AndroidKeystoreTokenStorage.STATE_PREFERENCES_NAME), Dispatchers.IO, AndroidTokenLog, shared)
            }.also { instance = it }
        }

        private fun openStorage(context: Context, name: String?): TokenStorage? =
            runCatching { if (name == null) AndroidKeystoreTokenStorage(context) else AndroidKeystoreTokenStorage(context, name) }
                .onFailure { Log.e(TAG, "Secure token storage is unavailable", it) }
                .getOrNull()

        private fun stateKey(provider: StreamingProvider) = "$STATE_PREFIX${provider.name}"

        /** Fingerprint of the earlier values a provider's state was moved from (see [loadProvider]). */
        private fun movedKey(provider: StreamingProvider) = "legacy_moved_${provider.name}"
    }

    /**
     * Guards [states], [unreadable], [uncertain], [legacyLeft], [retired] and the stored values
     * together, and orders sign-in attempts with transitions ([withTransitionsOrdered]).
     */
    private val lock = Any()

    /** Sign-ins whose revocation started in this process ([retireSignIn]); never stored again. */
    private val retired = mutableSetOf<String>()

    /**
     * Sign-ins whose revocation is in flight ([retireSignIn] until [revocationEnded]): a new
     * sign-in of their channel leaves their record until the outcome is recorded.
     */
    private val revoking = mutableSetOf<String>()

    /**
     * Runs in each transition after its change is reduced and checked, before its final check and
     * commit, with the lock held. Lets tests act inside that window.
     */
    @Volatile
    internal var afterChange: (StreamingProvider) -> Unit = {}

    /**
     * Runs in [beginRevocation] after it selected the tokens to revoke, before it records that the
     * revocation started, with the lock held. Lets tests act inside that window.
     */
    @Volatile
    internal var afterRevocationSelected: (StreamingProvider, String) -> Unit = { _, _ -> }

    /** A partial read must not be interpreted as evidence of disconnection. */
    var accountsLoadedSuccessfully: Boolean = storage != null
        private set

    private val states = MutableStateFlow(StreamingProvider.entries.associateWith { ProviderState(it) })

    /** Providers whose stored state could not be read; it is kept as it is and never written. */
    private val unreadable = mutableSetOf<StreamingProvider>()

    /**
     * States whose last write may or may not have reached disk, held as the state that is safe
     * either way ([uncertainOf]) and written with the next successful commit.
     */
    private val uncertain = mutableMapOf<StreamingProvider, ProviderState>()

    /** Names an earlier version stored, removed with the provider's next commit. */
    private val legacyLeft = mutableMapOf<StreamingProvider, List<String>>()

    /** Fingerprints of earlier values moved into a provider's state, written with its next commit. */
    private val movedFrom = mutableMapOf<StreamingProvider, String>()

    private val _accounts = MutableStateFlow<Map<StreamingProvider, ProviderAccount>>(emptyMap())
    val accounts: StateFlow<Map<StreamingProvider, ProviderAccount>> = _accounts.asStateFlow()

    private val _pendingRemovals = MutableStateFlow<Map<StreamingProvider, List<PendingRemoval>>>(emptyMap())

    private val _unconfirmedRevocations =
        MutableStateFlow<Map<StreamingProvider, List<UnconfirmedRevocation>>>(emptyMap())

    /**
     * For each provider, every sign-in whose revocation the provider could not confirm, oldest
     * first, each named by its own account; a provider without any is absent. Stored, so each is
     * shown again after a restart, until the user acknowledges that one
     * ([acknowledgeUnconfirmedRevocation]); until then no Disconnect of that sign-in finishes.
     */
    val unconfirmedRevocations: StateFlow<Map<StreamingProvider, List<UnconfirmedRevocation>>> =
        _unconfirmedRevocations.asStateFlow()

    /**
     * For each provider, the sign-ins whose removal is not finished (see [PendingRemoval]),
     * oldest first; a provider without any is absent. None is a usable account. One can exist
     * beside a stored account of the same provider, such as the account a new sign-in replaced.
     * A provider whose stored state cannot be read is listed with one unreadable entry.
     */
    val pendingRemovals: StateFlow<Map<StreamingProvider, List<PendingRemoval>>> = _pendingRemovals.asStateFlow()

    init {
        loadAll()
    }

    /** Whether a state whose last write may or may not be on disk waits for the next commit. */
    internal val hasUncertainState: Boolean get() = synchronized(lock) { uncertain.isNotEmpty() }

    /** The stored state of [provider], as published. */
    fun stateOf(provider: StreamingProvider): ProviderState = states.value.getValue(provider)

    /**
     * Runs [block] under the lock every transition holds from its change to the end of its
     * commit, so it runs strictly before or after each transition, never inside one. Sign-in
     * attempts are registered through this, so a Connect is ordered against [saveNewSignIn]'s final
     * check and commit; it waits for a transition already running to finish, including the
     * writes that recover from a failed commit.
     */
    fun <T> withTransitionsOrdered(block: () -> T): T = synchronized(lock, block)

    /**
     * Stores a new sign-in as the account of its provider while [isCurrent] holds. [isCurrent] is
     * the last step before the one commit that stores it, under the lock that Connect takes to
     * register an attempt ([withTransitionsOrdered]): a Connect registered before that check
     * supersedes the sign-in, and one pressed later waits until the commit ends and is ordered
     * after it. The account it replaces becomes a pending removal holding its tokens. A sign-in
     * of the same channel whose revocation started ([retireSignIn]) stays a pending removal until
     * that revocation's outcome is recorded (see [ProviderEvent.SignedIn]). A sign-in
     * already stored, or whose revocation started, is not stored again. Returns
     * false when it was superseded or could not be stored, which leaves the stored state as it was.
     */
    suspend fun saveNewSignIn(account: ProviderAccount, isCurrent: () -> Boolean = { true }): Boolean =
        transition(
            account.provider,
            finalCheck = { isCurrent() && account.signInId !in retired },
        ) { state -> reduce(state, ProviderEvent.SignedIn(account, revoking = revoking.toSet())) } &&
            stateOf(account.provider).active == account.signInId

    /**
     * Records that a revocation of the sign-in [signInId] starts, so it is never stored again as
     * an account in this process, even after its record is removed, and a new sign-in of its
     * channel does not take its record over while its outcome is not recorded. Disconnect does
     * this through [beginRevocation], in the same locked step that selects the tokens it revokes.
     */
    internal fun retireSignIn(signInId: String) {
        synchronized(lock) { markRevoking(signInId) }
    }

    /** Called with [lock] held. */
    private fun markRevoking(signInId: String) {
        retired += signInId
        revoking += signInId
    }

    /**
     * The revocation of the sign-in [signInId] ended, whatever its outcome; it is no longer in
     * flight. Its outcome is recorded first: removal, an unconfirmed mark, or, when it ended
     * without either, [handOverAfterRevocation].
     */
    fun revocationEnded(signInId: String) {
        synchronized(lock) { revoking -= signInId }
    }

    /**
     * The revocation of the pending removal [signInId] ended without removing it. When a newer
     * sign-in of its channel took the account over while it was in flight, it is handed over to
     * that sign-in now (see [ProviderEvent.RevocationEnded]). Returns false when that could not be
     * stored, which leaves it a pending removal; the handover is then still owed, and
     * [beginRevocation] applies it on the next Disconnect instead of revoking it.
     */
    suspend fun handOverAfterRevocation(provider: StreamingProvider, signInId: String): Boolean {
        revocationEnded(signInId)
        return transition(provider) { reduce(it, ProviderEvent.RevocationEnded(signInId)) }
    }

    /**
     * Starts a Disconnect's revocation of the sign-in [signInId] of [provider]: decides what it
     * does and, when that is a revocation, selects the tokens it revokes and records that it
     * started ([retireSignIn]), all in one transition under the lock that every sign-in commit
     * holds, so no sign-in of its channel can commit between the decision, the selection and the
     * record. A sign-in committed before this has already taken the record over, or finds it
     * revoking after it. With [pendingOnly], only a pending removal is revoked, never the account.
     *
     * - [Revocation.NothingToRevoke]: nothing of [signInId] is stored (with [pendingOnly]: not as a
     *   pending removal), such as one a newer sign-in of its channel took over.
     * - [Revocation.HandedOver] / [Revocation.HandOverNotSaved]: it is a pending removal that a
     *   newer sign-in of its channel took the account over from ([awaitsHandOver]), with no
     *   revocation of it in flight, so it shares that account's grant and is handed over to it
     *   instead of revoked; when that could not be stored, it must not be revoked either.
     * - [Revocation.Unconfirmed]: its revocation is unconfirmed and not acknowledged; nothing starts.
     * - [Revocation.AlreadyRunning]: a revocation of [signInId] is in flight; nothing starts and
     *   nothing is removed.
     * - [Revocation.Revoke]: revoke [Revocation.Revoke.tokens], then record the outcome and call
     *   [revocationEnded], also when it fails or is cancelled.
     *
     * Network work never runs here. Should the caller be cancelled as this returns a
     * [Revocation.Revoke], its revocation is recorded as ended before the cancellation is rethrown.
     */
    suspend fun beginRevocation(provider: StreamingProvider, signInId: String, pendingOnly: Boolean): Revocation {
        var owed = false
        var started: Revocation = Revocation.NothingToRevoke
        try {
            transition(
                provider,
                whileLocked = { stored ->
                    started = when {
                        !owed -> selectForRevocation(provider, signInId, pendingOnly)
                        stored && stateOf(provider).record(signInId) == null -> Revocation.HandedOver
                        else -> Revocation.HandOverNotSaved
                    }
                },
            ) { state ->
                owed = signInId !in revoking && awaitsHandOver(state, signInId)
                if (owed) reduce(state, ProviderEvent.RevocationEnded(signInId)) else null
            }
        } catch (e: CancellationException) {
            if (started is Revocation.Revoke) revocationEnded(signInId)
            throw e
        }
        return started
    }

    /** The revocation [beginRevocation] starts when no handover is owed. Called with [lock] held. */
    private fun selectForRevocation(provider: StreamingProvider, signInId: String, pendingOnly: Boolean): Revocation {
        if (signInId in revoking) return Revocation.AlreadyRunning
        val record = stateOf(provider).record(signInId) ?: return Revocation.NothingToRevoke
        if (record.revocationUnconfirmed) return Revocation.Unconfirmed(record.account)
        if (pendingOnly && record.status != SignInStatus.PENDING_REMOVAL) return Revocation.NothingToRevoke
        afterRevocationSelected(provider, signInId)
        markRevoking(signInId)
        return Revocation.Revoke(record.account)
    }

    /** What [beginRevocation] started. */
    sealed interface Revocation {
        data object NothingToRevoke : Revocation
        data object HandedOver : Revocation
        data object HandOverNotSaved : Revocation
        data object AlreadyRunning : Revocation
        data class Unconfirmed(val account: ProviderAccount) : Revocation
        data class Revoke(val tokens: ProviderAccount) : Revocation
    }

    /**
     * Saves refreshed tokens of [updated] only while its sign-in is still the stored one, so a
     * refresh that finishes after a newer sign-in never overwrites it.
     */
    suspend fun replaceIfSameSignIn(updated: ProviderAccount): Boolean =
        transition(updated.provider) { state ->
            if (state.active != updated.signInId) null else reduce(state, ProviderEvent.Refreshed(updated))
        }

    /**
     * Records that a revocation is about to exchange the refresh token of [account]'s sign-in,
     * which consumes it. Returns false when that could not be stored, nothing of that sign-in is
     * stored, or its revocation is unconfirmed ([markRevocationUnconfirmed]), so the exchange must
     * not start.
     */
    suspend fun beginRenewal(account: ProviderAccount): Boolean =
        transition(account.provider) { state ->
            state.record(account.signInId)?.takeUnless { it.revocationUnconfirmed }
                ?.let { reduce(state, ProviderEvent.RenewalStarted(account.signInId)) }
        }

    /**
     * Stores [rotated], tokens a refresh made while revoking issued in place of its sign-in's
     * consumed ones, before they are revoked, so a revocation that fails can be retried with them.
     * Returns false when they could not be stored or nothing of that sign-in is stored any more;
     * they must then not be revoked, since a failure would leave nobody holding them.
     */
    suspend fun keepRotatedTokens(rotated: ProviderAccount): Boolean =
        transition(rotated.provider) { state ->
            state.record(rotated.signInId)?.let { reduce(state, ProviderEvent.Renewed(rotated)) }
        }

    /** Whether [rotated] is stored for its sign-in's retry (see [keepRotatedTokens]). */
    suspend fun retainRotatedTokens(rotated: ProviderAccount): Boolean = keepRotatedTokens(rotated)

    /**
     * Whether a revocation began exchanging the refresh token of the sign-in [signInId] (see
     * [beginRenewal]) and its renewed tokens were never stored, so they may exist and be lost. A
     * refresh token the provider rejects then does not show that the grant is gone.
     */
    fun renewalUnconfirmed(provider: StreamingProvider, signInId: String): Boolean =
        stateOf(provider).record(signInId)?.renewalStarted == true

    /**
     * Stores that the provider could not confirm the revocation of the sign-in [signInId] after
     * its renewed tokens were lost. The mark [beginRenewal] left is replaced by it, and it stays,
     * also across restarts, until [acknowledgeUnconfirmedRevocation]. Returns false when it could
     * not be stored; the caller must then fail closed. A sign-in whose revocation is in flight is
     * never taken over by a new sign-in of its channel, so its record is there to mark.
     */
    suspend fun markRevocationUnconfirmed(provider: StreamingProvider, signInId: String): Boolean =
        transition(provider) { state ->
            state.record(signInId)?.let { reduce(state, ProviderEvent.RevocationUnconfirmed(signInId)) }
        }

    /** Whether the revocation of the sign-in [signInId] is unconfirmed and not acknowledged. */
    fun revocationUnconfirmed(provider: StreamingProvider, signInId: String): Boolean =
        stateOf(provider).record(signInId)?.revocationUnconfirmed == true

    /**
     * The user acknowledged the warning that the revocation of the sign-in [signInId] could not be
     * confirmed: clears that sign-in's mark only, so the next Disconnect of it can finish. Marks of
     * other sign-ins of [provider] stay. Returns false when that could not be stored, which keeps
     * the warning; true when it is cleared, also when it already was.
     */
    suspend fun acknowledgeUnconfirmedRevocation(provider: StreamingProvider, signInId: String): Boolean =
        transition(provider) { state ->
            if (state.record(signInId)?.revocationUnconfirmed != true) {
                state
            } else {
                reduce(state, ProviderEvent.RevocationAcknowledged(signInId))
            }
        }

    /**
     * Reads the stored state of [provider] again while it cannot be read. Returns false while it
     * still cannot be read; true once it is readable, also when it already was.
     */
    suspend fun readPendingAgain(provider: StreamingProvider, @Suppress("UNUSED_PARAMETER") signInId: String): Boolean {
        val store = storage ?: return false
        return withContext(ioDispatcher) {
            synchronized(lock) {
                provider !in unreadable || loadProvider(store, provider, legacyNamesNow())
            }
        }
    }

    /**
     * The tokens that revoke the sign-in [signInId] of [provider], whatever its status. Null when
     * nothing of that sign-in is stored.
     */
    fun tokensToRevoke(provider: StreamingProvider, signInId: String): ProviderAccount? =
        stateOf(provider).record(signInId)?.account

    /**
     * The tokens of [signInId] only while it is a pending removal, never the account's: what
     * finishing an earlier sign-in's removal may revoke.
     */
    fun pendingTokensToRevoke(provider: StreamingProvider, signInId: String): ProviderAccount? =
        stateOf(provider).record(signInId)?.takeIf { it.status == SignInStatus.PENDING_REMOVAL }?.account

    /**
     * Removes the sign-in [signInId] of [provider], the account or a pending removal, with its
     * switch, and returns true once that is on disk. Returns false while another sign-in is the
     * account and nothing of [signInId] is stored, or when the removal could not be stored.
     */
    suspend fun removeIfSameSignIn(provider: StreamingProvider, signInId: String): Boolean {
        val state = stateOf(provider)
        if (state.record(signInId) == null) return state.active == null && provider !in unreadableNow()
        return transition(provider) { reduce(it, ProviderEvent.Removed(signInId)) } &&
            stateOf(provider).record(signInId) == null
    }

    /**
     * Removes the pending removal [signInId], once revoked, and returns true once nothing of it is
     * stored. Never removes the account: returns false while [signInId] is the account's sign-in,
     * so finishing an earlier sign-in's removal never removes the current connection.
     */
    suspend fun forgetRevokedPending(provider: StreamingProvider, signInId: String): Boolean {
        val state = stateOf(provider)
        if (state.active == signInId) return false
        if (state.record(signInId) == null) return true
        return transition(provider) { reduce(it, ProviderEvent.Removed(signInId, keepAccount = true)) } &&
            stateOf(provider).record(signInId) == null
    }

    /** Removes the account of [provider], whatever sign-in it is. */
    suspend fun removeAccount(provider: StreamingProvider): Boolean {
        val active = stateOf(provider).active ?: return true
        return removeIfSameSignIn(provider, active)
    }

    fun getAccount(provider: StreamingProvider): ProviderAccount? = _accounts.value[provider]

    /** The oldest pending removal of [provider] (see [pendingRemovals]). */
    fun pendingRemoval(provider: StreamingProvider): PendingRemoval? = pendingRemovalsOf(provider).firstOrNull()

    /** Every pending removal of [provider], oldest first. */
    fun pendingRemovalsOf(provider: StreamingProvider): List<PendingRemoval> =
        _pendingRemovals.value[provider].orEmpty()

    /** The destination switches, stored in each provider's state with the sign-in they apply to. */
    fun destinationSwitches(): ProviderDestinationSettings = DestinationSwitches()

    private fun unreadableNow(): Set<StreamingProvider> = synchronized(lock) { unreadable.toSet() }

    /**
     * One transition of [provider]: under the lock, [change] the published state (null when it
     * does not apply) and check the result; then, as the last step before the one commit that
     * stores it, [finalCheck]; then commit, and publish the result once it is on disk. Nothing
     * else runs between [finalCheck] and the commit, and anything ordered through
     * [withTransitionsOrdered] runs before the change or after the commit. Returns true when the
     * change was stored or there was nothing to change; false when [finalCheck] failed.
     */
    private suspend fun transition(
        provider: StreamingProvider,
        finalCheck: () -> Boolean = { true },
        whileLocked: (stored: Boolean) -> Unit = {},
        change: (ProviderState) -> ProviderState?,
    ): Boolean {
        val store = storage ?: return false
        return withContext(ioDispatcher) {
            synchronized(lock) { transitionLocked(store, provider, finalCheck, change).also(whileLocked) }
        }
    }

    /** The body of [transition]. Called with [lock] held. */
    private fun transitionLocked(
        store: TokenStorage,
        provider: StreamingProvider,
        finalCheck: () -> Boolean,
        change: (ProviderState) -> ProviderState?,
    ): Boolean {
        if (provider in unreadable) return false
        val before = stateOf(provider)
        val after = change(before) ?: return false
        val unchanged = after == before && provider !in uncertain && provider !in legacyLeft
        if (!unchanged) check(after.isConsistent()) { "Inconsistent ${provider.displayName} state" }
        val values = if (unchanged) null else runCatching { encodeWrite(provider, after) }
        afterChange(provider)
        if (!finalCheck()) return false
        if (values == null) return true
        return runCatching { commit(store, provider, before, after, values.getOrThrow()) }
            .onFailure { log.error("Failed to update secure account storage", it) }
            .getOrDefault(false)
    }

    /** Every value a commit of [after] writes (see [commit]). Called with [lock] held. */
    private fun encodeWrite(provider: StreamingProvider, after: ProviderState): Map<String, String?> =
        pendingWrites() + legacyRemovals(provider) + movedFrom[provider]?.let { mapOf(movedKey(provider) to it) }.orEmpty() +
            (stateKey(provider) to ProviderStateCodec.encode(after))

    /**
     * Writes [values], which store [after] in place of [before], together with every uncertain
     * state and the removal of names an earlier version left. Called with [lock] held.
     *
     * Android applies an edit in memory before writing it, and keeps it there when the commit
     * fails, so a later commit of any value would write it. After a failed commit, [before] is
     * written back, which restores the value in memory even when that commit fails too, so the
     * stored value stays [before]. Only when writing it back throws may [after] still reach disk;
     * the state that is safe either way is then published and written with the next commit.
     * Throws, changing nothing, when encryption fails.
     */
    private fun commit(
        store: TokenStorage,
        provider: StreamingProvider,
        before: ProviderState,
        after: ProviderState,
        values: Map<String, String?>,
    ): Boolean {
        if (store.writeAll(values)) {
            uncertain.clear()
            movedFrom.remove(provider)
            if (legacy === storage) legacyLeft.remove(provider) else removeLegacyLeft(provider)
            publish(provider, after)
            return true
        }
        // The fingerprint of moved values was part of the failed write, and a failed write is
        // undone in memory; written back with [before], so a restart never moves them again.
        val restoredValues = mapOf(stateKey(provider) to ProviderStateCodec.encode(before)) +
            movedFrom[provider]?.let { mapOf(movedKey(provider) to it) }.orEmpty()
        val restored = runCatching { store.writeAll(restoredValues) }
        if (restored.isFailure) {
            log.error("Failed to restore the ${provider.displayName} account state", restored.exceptionOrNull()!!)
            val safe = uncertainOf(before, after)
            uncertain[provider] = safe
            publish(provider, safe)
        }
        return false
    }

    /**
     * Every uncertain state, each with the fingerprint of values moved into it, since a state
     * holding moved values must never reach disk without it (see [loadProvider]).
     */
    private fun pendingWrites(): Map<String, String?> =
        uncertain.entries.fold(emptyMap()) { values, (provider, state) ->
            values + (stateKey(provider) to ProviderStateCodec.encode(state)) +
                movedFrom[provider]?.let { mapOf(movedKey(provider) to it) }.orEmpty()
        }

    private fun legacyRemovals(provider: StreamingProvider): Map<String, String?> =
        if (legacy !== storage) emptyMap() else legacyLeft[provider].orEmpty().associateWith { null }

    /**
     * Removes what an earlier version left in the separate [legacy] file once the state that
     * replaced it is on disk; kept for the next commit when that fails. Called with [lock] held.
     */
    private fun removeLegacyLeft(provider: StreamingProvider) {
        val names = legacyLeft[provider] ?: return
        val removed = runCatching { legacy?.removeAll(names) == true }
            .onFailure { log.error("Failed to remove values an earlier version stored", it) }
            .getOrDefault(false)
        if (removed) legacyLeft.remove(provider)
    }

    /** Called with [lock] held, or during construction. */
    private fun publish(provider: StreamingProvider, state: ProviderState) {
        states.value = states.value + (provider to state)
        val all = states.value
        _accounts.value = all.mapNotNull { (p, s) -> s.account?.let { p to it } }.toMap()
        _pendingRemovals.value = StreamingProvider.entries.mapNotNull { p ->
            val entries = if (p in unreadable) {
                listOf(PendingRemoval(UNREADABLE_SIGN_IN_ID, null, unreadable = true))
            } else {
                all.getValue(p).pendingRemovals.map { PendingRemoval(it.signInId, it.account) }
            }
            entries.takeIf { it.isNotEmpty() }?.let { p to it }
        }.toMap()
        _unconfirmedRevocations.value = StreamingProvider.entries
            .filter { p -> p !in unreadable }
            .mapNotNull { p ->
                all.getValue(p).unconfirmedRevocations.map { UnconfirmedRevocation.of(it.account) }
                    .takeIf { it.isNotEmpty() }?.let { p to it }
            }
            .toMap()
    }

    /**
     * Loads every provider's state. Values an earlier version stored are converted into it and
     * removed with the next commit; when a state is already stored, an account an earlier version
     * stored beside it, such as one signed in after running an older build, is taken as a new
     * sign-in, so nothing saved for another sign-in applies to it. A state that cannot be read is
     * kept as it is, and its provider shows an unfinished removal until it can be read.
     */
    private fun loadAll() {
        val store = storage ?: return
        val names = legacyNamesNow()
        for (provider in StreamingProvider.entries) {
            if (!loadProvider(store, provider, names)) accountsLoadedSuccessfully = false
        }
        log.info("Loaded ${_accounts.value.size} connected accounts")
    }

    private fun legacyNamesNow(): Set<String> = legacy?.let(::listNames).orEmpty()

    private fun listNames(store: TokenStorage): Set<String> =
        runCatching { store.names() }
            .onFailure { log.error("Failed to list stored account values", it) }
            .getOrDefault(emptySet())

    /** Loads the state of [provider] (see [loadAll]); returns false when it cannot be read. */
    private fun loadProvider(store: TokenStorage, provider: StreamingProvider, names: Set<String>): Boolean {
        val loaded = runCatching {
            val old = legacy?.takeIf { it !== store }
            // A state an earlier version of this build kept in the shared file moves here once.
            val movedKey = stateKey(provider).takeIf { old != null && it in names }
            val stored = (store.read(stateKey(provider)) ?: movedKey?.let { old!!.read(it) })
                ?.let { ProviderStateCodec.decode(provider, it) }
            val legacyKeys = legacyNames(provider, names)
            val left = legacyKeys + listOfNotNull(movedKey)
            if (left.isEmpty()) return@runCatching stored
            legacyLeft[provider] = left
            if (legacyKeys.isEmpty()) return@runCatching stored
            val read: (String) -> String? = { (old ?: store).read(it) }
            if (old != null) {
                // Values left in the shared file by a move whose removal did not finish are the
                // ones its fingerprint names; they are only removed. Others an older build wrote
                // since are taken in below.
                val fingerprint = fingerprintOf(legacyKeys, read)
                if (stored != null && store.read(movedKey(provider)) == fingerprint) return@runCatching stored
                movedFrom[provider] = fingerprint
            }
            val migrated = migrateLegacy(provider, names, read)
            if (stored == null || migrated == null) stored ?: migrated else adoptLegacy(stored, migrated)
        }
        loaded.onFailure {
            unreadable += provider
            legacyLeft.remove(provider)
            movedFrom.remove(provider)
            log.error("Failed to decrypt the ${provider.displayName} account state", it)
        }
        if (loaded.isSuccess) unreadable -= provider
        publish(provider, loaded.getOrNull() ?: ProviderState(provider))
        return loaded.isSuccess
    }

    /**
     * [legacy] was stored by an earlier version beside [stored]: its account is a new sign-in
     * with an ID of its own, and its pending sign-ins are pending removals.
     */
    private fun adoptLegacy(stored: ProviderState, legacy: ProviderState): ProviderState {
        var state = stored
        for (record in legacy.signIns) {
            // The same ID on every start until the next commit stores it.
            val account = record.account.copy(signInId = adoptedSignInId(record.account))
            state = if (record.status == SignInStatus.ACTIVE) {
                reduce(state, ProviderEvent.SignedIn(account))
            } else {
                state.copy(signIns = listOf(SignInRecord(account, SignInStatus.PENDING_REMOVAL)) + state.signIns)
            }
        }
        return state
    }

    private fun fingerprintOf(names: List<String>, read: (String) -> String?): String =
        MessageDigest.getInstance("SHA-256")
            .digest(names.sorted().joinToString("\n") { "$it=${read(it)}" }.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun adoptedSignInId(account: ProviderAccount): String =
        "adopted-" + MessageDigest.getInstance("SHA-256")
            .digest("${account.signInId}\n${account.accessToken}".toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }

    /** [ProviderDestinationSettings] stored in each provider's state. */
    private inner class DestinationSwitches : ProviderDestinationSettings {
        override suspend fun loadEnabled(): Map<StreamingProvider, ProviderChoice> {
            if (unreadableNow().isNotEmpty()) throw IOException("A provider's stored state cannot be read")
            return StreamingProvider.entries.mapNotNull { provider ->
                stateOf(provider).switch?.let { provider to ProviderChoice(it.signInId, it.enabled) }
            }.toMap()
        }

        override suspend fun setEnabled(provider: StreamingProvider, signInId: String, enabled: Boolean) {
            val saved = transition(provider) { state ->
                if (state.active != signInId) null else reduce(state, ProviderEvent.SwitchSet(signInId, enabled))
            }
            if (!saved) throw IOException("Could not save the ${provider.displayName} switch")
        }

        override suspend fun clearEnabled(provider: StreamingProvider) {
            if (!transition(provider) { reduce(it, ProviderEvent.StaleSwitchCleared) }) {
                throw IOException("Could not clear the ${provider.displayName} switch")
            }
        }
    }
}

/**
 * A sign-in whose removal is not finished: nobody revoked [accountToRevoke] yet, or it was
 * revoked and its removal could not be stored. Disconnecting it revokes those tokens and finishes
 * the removal. When [unreadable], its provider's stored state could not be read; it is kept as it
 * is and read again when disconnected.
 */
data class PendingRemoval(
    val signInId: String,
    val accountToRevoke: ProviderAccount?,
    val unreadable: Boolean = false,
)

/** Logging seam so the token store can run in plain JVM tests. */
internal interface TokenLog {
    fun info(message: String)
    fun error(message: String, error: Throwable)
}

private object AndroidTokenLog : TokenLog {
    override fun info(message: String) {
        Log.i("TokenManager", message)
    }

    override fun error(message: String, error: Throwable) {
        Log.e("TokenManager", message, error)
    }
}
