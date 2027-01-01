package com.ogh.app.oauth

import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.random.Random
import kotlin.test.fail

/**
 * Model-based test of the account store. Each seed runs a random sequence, for both providers,
 * of sign-ins (current or superseded, with a Connect registered on another thread inside the save's
 * transition), refreshes, switch changes, Disconnects whose revocation runs while other steps
 * interleave (with Twitch token renewal, and revocations Twitch could not confirm), acknowledged
 * warnings, restarts, unreadable states, upgrades from a released build whose account is in the
 * shared file, the destination list writing the shared file at any point (also while a commit of
 * the account state fails), and storage failures injected into any write: a failed
 * commit, two failed commits, a thrown write, and a failed commit whose restore throws. After
 * every step it checks the invariants:
 *
 * 1. At most one sign-in per provider is the account, and it is the newest successful sign-in,
 *    unless it was removed since, or a write whose result is unknown made it a pending removal.
 * 2. A sign-in that is not the account is never published as one.
 * 3. Every sign-in that reached disk is still stored, as the account or a pending removal, until
 *    a removal of it is confirmed or a new sign-in of the same channel took it over; nothing is
 *    silently dropped.
 * 5. A switch is only ever bound to the account's sign-in.
 * 6. A restart from what is on disk publishes the same state.
 *
 * and that finishing a Disconnect touches only the sign-in it captured when it was pressed, whose
 * record stays, also when a sign-in of its channel lands while it is in flight, until its outcome
 * is recorded; that the warning of an unconfirmed revocation is acknowledged one sign-in at a
 * time; that a
 * Connect never registers inside a transition, so a stored sign-in's attempt was current when its
 * commit ended; that a sign-in whose refresh token was exchanged and whose renewed tokens were never
 * stored fails closed until they are, and an unconfirmed revocation stays stored, across restarts
 * and failed writes, and is never removed, until acknowledged.
 * Invariant 4, the session's destination list, is checked by the view model's model test.
 * A failing seed is reproduced by running [runSeed] with it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TokenStoreModelTest {

    @Test
    fun randomSequences_keepTheInvariants() = runTest {
        for (seed in 0 until SEEDS) runSeed(seed.toLong(), STEPS)
    }

    /** Seeds kept from earlier failures, run on every build. */
    @Test
    fun regressionSeeds_keepTheInvariants() = runTest {
        for (seed in REGRESSION_SEEDS) runSeed(seed, STEPS)
    }

    private class Removal(
        val provider: StreamingProvider,
        val target: RemovalTarget,
        val revokes: Boolean,
        /** The revocation already began exchanging the refresh token when other steps interleave. */
        val began: Boolean,
    )

    private suspend fun TestScope.runSeed(seed: Long, steps: Int) {
        val random = Random(seed)
        // Android storage puts a failed write's previous values back in memory; the memory-first
        // storage leaves them for the next commit. Both are run.
        val undo = random.nextBoolean()
        var disk = FakeTokenStorage(undoFailedCommits = undo)
        // The shared file: values a released build stored, and the destination list's writes.
        var shared = FakeTokenStorage(undoFailedCommits = undo)
        val upgradedFrom = if (random.nextBoolean()) StreamingProvider.entries[random.nextInt(2)] else null
        if (upgradedFrom != null) {
            val p = upgradedFrom.name
            // A released build's account may have no channel stored.
            val channel = if (random.nextBoolean()) mapOf("${p}_channel_id" to "legacy-c") else emptyMap()
            shared.writeAll(mapOf("${p}_access_token" to "legacy-a", "${p}_refresh_token" to "legacy-r") + channel)
            shared = shared.restarted()
        }
        var tokens = store(disk, shared)
        val latest = mutableMapOf<StreamingProvider, String?>()
        // Upgraded from a released build: its account is the account.
        upgradedFrom?.let { latest[it] = tokens.stateOf(it).active }
        val mayHaveLostAccount = mutableSetOf<StreamingProvider>()
        val everStored = mutableMapOf<String, StreamingProvider>()
        val removed = mutableSetOf<String>()
        val inFlight = mutableListOf<Removal>()
        /** Sign-ins whose refresh token was exchanged and whose renewed tokens are not stored. */
        val failClosed = mutableSetOf<String>()
        /** Sign-ins whose unconfirmed revocation was stored and not acknowledged. */
        val marked = mutableSetOf<String>()
        /** Sign-ins whose revocation is in flight ([TokenManager.beginRevocation] until it ends). */
        val revoking = mutableSetOf<String>()
        var unreadableSteps = 0
        var counter = 0
        val trace = mutableListOf<String>()

        fun check(condition: Boolean, message: () -> String) {
            if (!condition) fail("seed $seed: ${message()}\n" + trace.takeLast(15).joinToString("\n"))
        }

        /** The destination list writes the shared file, which commits all of its memory. */
        fun externalWrite() {
            shared.writeAll(mapOf("manual_destinations_v1" to "[${counter}]"))
        }

        fun injectFailure() {
            if (random.nextInt(4) == 0) {
                // The destination list writes while a commit of the account state runs.
                val failing = disk
                val inner = failing.beforeCommit
                failing.beforeCommit = { failing.beforeCommit = inner; externalWrite(); inner?.invoke() }
            }
            // Removing moved values from the shared file can fail too.
            if (random.nextInt(6) == 0) shared.commitsToFail = 1
            when (random.nextInt(20)) {
                0 -> disk.commitsToFail = 1
                1 -> disk.commitsToFail = 2
                2 -> disk.writesToThrow = 1
                3 -> {
                    disk.commitsToFail = 1
                    val failing = disk
                    failing.beforeCommit = { failing.beforeCommit = null; failing.writesToThrow = 1 }
                }
            }
        }

        fun clearFailures() {
            shared.commitsToFail = 0
            disk.commitsToFail = 0
            disk.writesToThrow = 0
            disk.beforeCommit = null
        }

        fun account(provider: StreamingProvider): ProviderAccount {
            counter += 1
            return ProviderAccount(provider, "access-$counter", "refresh-$counter", counter.toLong(), "user-$counter")
        }

        repeat(steps) { step ->
            val provider = StreamingProvider.entries[random.nextInt(2)]
            val before = StreamingProvider.entries.associateWith { tokens.stateOf(it) }
            when (val action = random.nextInt(100)) {
                in 0..24 -> {
                    // Sometimes the same channel as a stored sign-in, the account or a pending
                    // removal, signs in again, which hands every sign-in of that channel over.
                    val stored = tokens.stateOf(provider).signIns
                    val sameChannel = stored.takeIf { it.isNotEmpty() && random.nextInt(4) == 0 }
                        ?.let { it[random.nextInt(it.size)].account }
                    val signIn = account(provider).copy(channelId = sameChannel?.channelId ?: "channel-$counter")
                    val current = random.nextInt(6) != 0
                    var pressed = false
                    var press: Thread? = null
                    var pressState: Thread.State? = null
                    var pressSawStored = false
                    // Sometimes a Connect is registered on another thread inside the transition:
                    // after the change is reduced and checked, or as the commit starts.
                    val pressAt = random.nextInt(6)
                    val pressNow: () -> Unit = {
                        press = Thread {
                            tokens.withTransitionsOrdered {
                                pressed = true
                                pressSawStored = tokens.stateOf(provider).active == signIn.signInId
                            }
                        }.apply { start() }
                        pressState = awaitBlockedOrDone(press!!)
                    }
                    injectFailure()
                    when (pressAt) {
                        0 -> tokens.afterChange = { tokens.afterChange = {}; pressNow() }
                        1 -> {
                            val failing = disk
                            val inner = failing.beforeCommit
                            failing.beforeCommit = { failing.beforeCommit = inner; pressNow(); inner?.invoke() }
                        }
                    }
                    val saved = tokens.saveNewSignIn(signIn) { current && !pressed }
                    tokens.afterChange = {}
                    clearFailures()
                    press?.join(5_000)
                    trace += "$step sign in ${provider.name} ${signIn.signInId} current=$current press=$pressAt saved=$saved"
                    check(!saved || current) { "a superseded sign-in was stored" }
                    if (press != null) {
                        check(pressState == Thread.State.BLOCKED) { "a Connect registered inside a transition" }
                        check(!saved || pressSawStored) { "a sign-in was stored after a Connect registered" }
                    }
                    if (saved) {
                        // A same-channel account is handed over to the new sign-in, with its
                        // unconfirmed revocation, unless its revocation is in flight: started in
                        // this process, or its refresh token was being exchanged.
                        val handedOver = stored.filter {
                            sameChannel != null && isSameChannel(it.account, signIn) &&
                                !it.renewalStarted && it.signInId !in revoking
                        }
                        removed += handedOver.map { it.signInId }
                        if (handedOver.any { marked.remove(it.signInId) }) marked += signIn.signInId
                        handedOver.forEach { failClosed -= it.signInId }
                        latest[provider] = signIn.signInId
                        mayHaveLostAccount -= provider
                    }
                }
                in 25..34 -> {
                    val active = tokens.getAccount(provider)
                    if (active != null) {
                        injectFailure()
                        val refreshed = active.copy(accessToken = "${active.accessToken}+", expiresAtMs = active.expiresAtMs + 1)
                        val saved = tokens.replaceIfSameSignIn(refreshed)
                        clearFailures()
                        // Refreshed tokens are stored, so nothing renewed is lost any more.
                        if (saved) failClosed -= active.signInId
                        trace += "$step refresh ${provider.name} saved=$saved"
                    }
                }
                in 35..44 -> {
                    val active = tokens.getAccount(provider)
                    if (active != null) {
                        injectFailure()
                        val enabled = random.nextBoolean()
                        val saved = runCatching { tokens.destinationSwitches().setEnabled(provider, active.signInId, enabled) }
                        clearFailures()
                        trace += "$step switch ${provider.name} $enabled saved=${saved.isSuccess}"
                    }
                }
                in 45..59 -> {
                    // Disconnect pressed: the sign-in to remove is captured now.
                    val target = removalTarget(tokens.stateOf(provider))
                    if (target != null && inFlight.none { it.provider == provider }) {
                        val id = target.signInId
                        val owed = awaitsHandOver(tokens.stateOf(provider), id)
                        // Sometimes a sign-in commits on another thread right after the tokens to
                        // revoke are selected, before the revocation is recorded as started: of
                        // the captured sign-in's channel, or of another one.
                        val signInAtSelection = random.nextInt(3) == 0
                        var selectedIn: ProviderState? = null
                        var concurrent: ProviderAccount? = null
                        var concurrentSaved = false
                        var concurrentState: Thread.State? = null
                        var concurrentThread: Thread? = null
                        var concurrentError: Throwable? = null
                        tokens.afterRevocationSelected = { p, selected ->
                            tokens.afterRevocationSelected = { _, _ -> }
                            val state = tokens.stateOf(p)
                            selectedIn = state
                            if (signInAtSelection && selected == id) {
                                val channel = target.tokens.channelId.takeIf { it.isNotEmpty() && random.nextInt(4) != 0 }
                                val signIn = account(p).copy(channelId = channel ?: "channel-$counter")
                                concurrent = signIn
                                concurrentThread = Thread {
                                    try {
                                        concurrentSaved = runBlocking { tokens.saveNewSignIn(signIn) }
                                    } catch (e: Throwable) {
                                        concurrentError = e
                                    }
                                }.apply { start() }
                                concurrentState = awaitBlockedOrDone(concurrentThread!!)
                            }
                        }
                        injectFailure()
                        val started = tokens.beginRevocation(provider, id, pendingOnly = target.earlier)
                        tokens.afterRevocationSelected = { _, _ -> }
                        concurrentThread?.join(5_000)
                        clearFailures()
                        concurrentError?.let { throw it }
                        trace += "$step disconnect ${provider.name} $id earlier=${target.earlier} owed=$owed $started" +
                            (concurrent?.let { " + sign-in ${it.signInId} at selection saved=$concurrentSaved" } ?: "")
                        val handOver = started == TokenManager.Revocation.HandedOver || started == TokenManager.Revocation.HandOverNotSaved
                        // A pending removal of the account's channel is handed over, not revoked.
                        check(handOver == owed) { "handover of $id owed=$owed: $started" }
                        when (started) {
                            TokenManager.Revocation.HandedOver -> {
                                check(tokens.stateOf(provider).record(id) == null) { "$id not handed over" }
                                removed += id
                                failClosed -= id
                            }
                            TokenManager.Revocation.HandOverNotSaved -> if (!tokens.hasUncertainState) {
                                check(tokens.stateOf(provider).record(id) != null) { "$id dropped by a failed handover" }
                            }
                            is TokenManager.Revocation.Unconfirmed ->
                                check(started.account == target.tokens && tokens.stateOf(provider).record(id)?.revocationUnconfirmed == true) {
                                    "$id reported unconfirmed without its mark"
                                }
                            TokenManager.Revocation.NothingToRevoke -> check(tokens.stateOf(provider).record(id) == null) {
                                "$id stored but nothing to revoke"
                            }
                            TokenManager.Revocation.AlreadyRunning -> check(id in revoking) {
                                "$id reported in flight while no revocation of it is"
                            }
                            is TokenManager.Revocation.Revoke -> {
                                val selected = checkNotNull(selectedIn) { "$id revoked without a selection" }
                                // The tokens revoked are the captured sign-in's own, selected while it
                                // did not share the account's grant.
                                check(started.tokens == selected.record(id)?.account) { "revoking tokens of $id that are not stored for it" }
                                check(!awaitsHandOver(selected, id)) { "revoking $id, which shares the account's grant" }
                                revoking += id
                            }
                        }
                        // The sign-in that committed at the selection: ordered after the
                        // revocation was recorded as started, so it never took the record over.
                        concurrent?.let { signIn ->
                            if (concurrentSaved) {
                                val before = checkNotNull(selectedIn)
                                val handedOver = before.signIns.filter {
                                    isSameChannel(it.account, signIn) && !it.renewalStarted && it.signInId !in revoking
                                }
                                removed += handedOver.map { it.signInId }
                                if (handedOver.any { marked.remove(it.signInId) }) marked += signIn.signInId
                                handedOver.forEach { failClosed -= it.signInId }
                                latest[provider] = signIn.signInId
                                mayHaveLostAccount -= provider
                            }
                            // A failed write whose result is unknown can only have made the account
                            // unknown; a later commit in this step makes that state durable.
                            if (tokens.hasUncertainState) mayHaveLostAccount += provider
                            // Revoked tokens never belong to a sign-in already handed over to the
                            // account of its channel: its record stays until the outcome.
                            if (started is TokenManager.Revocation.Revoke && !tokens.hasUncertainState) {
                                check(tokens.stateOf(provider).record(id)?.account == started.tokens) {
                                    "revoking $id, which ${signIn.signInId} of its channel took over before its revocation started"
                                }
                            }
                            check(concurrentState == Thread.State.BLOCKED) {
                                "a sign-in committed between the selection and the start of revoking $id"
                            }
                        }
                        if (started is TokenManager.Revocation.Revoke) {
                            // Sometimes the revocation already exchanges the Twitch refresh token,
                            // so sign-ins of its channel can land while it is in flight.
                            val began = provider == StreamingProvider.TWITCH && random.nextInt(3) == 0 &&
                                tokens.beginRenewal(started.tokens)
                            if (began) failClosed += id
                            inFlight += Removal(provider, target.copy(tokens = started.tokens), revokes = random.nextInt(4) != 0, began = began)
                            trace += "$step revoking ${provider.name} $id began=$began"
                        }
                    }
                }
                in 60..79 -> {
                    // A revocation finishes, possibly after other steps ran.
                    val removal = inFlight.firstOrNull { it.provider == provider }
                    if (removal != null) {
                        inFlight -= removal
                        val id = removal.target.signInId
                        val stateBefore = tokens.stateOf(provider)
                        var revoked = removal.revokes
                        var unconfirmed = false
                        // A refresh of the account stored meanwhile consumed the refresh token the
                        // exchange would use, and left nothing renewed to lose.
                        val stillExchanging = removal.began && tokens.stateOf(provider).record(id)?.renewalStarted == true
                        if (stillExchanging || (!removal.began && provider == StreamingProvider.TWITCH && random.nextBoolean())) {
                            // The access token was rejected: the refresh token is exchanged first.
                            val began = removal.began || run {
                                injectFailure()
                                tokens.beginRenewal(removal.target.tokens).also { clearFailures() }
                            }
                            if (!began) {
                                revoked = false
                            } else if (random.nextInt(3) == 0) {
                                // The exchange's renewed tokens are lost, as by process death,
                                // and Twitch rejects the refresh token: not confirmed.
                                failClosed += id
                                val failing = random.nextBoolean()
                                if (failing) injectFailure()
                                val stored = tokens.markRevocationUnconfirmed(provider, id)
                                clearFailures()
                                // Its record is always there to mark, also when a sign-in of its
                                // channel landed while it was in flight.
                                if (!failing && "provider_state_${provider.name}" !in disk.unreadable) {
                                    check(stored) { "unconfirmed revocation of $id could not be marked" }
                                }
                                if (stored) marked += id
                                revoked = false
                                unconfirmed = true
                                trace += "$step ${provider.name} $id revocation unconfirmed, stored=$stored"
                            } else {
                                failClosed += id
                                val renewed = account(provider).copy(signInId = id)
                                injectFailure()
                                val kept = tokens.retainRotatedTokens(renewed)
                                clearFailures()
                                if (!kept) revoked = false
                                if (kept) failClosed -= id
                                // Kept means stored, so a failed revocation can be retried with them.
                                if (kept) {
                                    check(tokens.tokensToRevoke(provider, id) == renewed) { "renewed tokens of $id not kept" }
                                    if (!tokens.hasUncertainState) {
                                        check(store(disk.restarted(), shared.restarted()).tokensToRevoke(provider, id) == renewed) {
                                            "renewed tokens of $id not on disk"
                                        }
                                    }
                                }
                                trace += "$step renew ${provider.name} $id kept=$kept"
                            }
                        }
                        val done = if (!revoked) {
                            if (!unconfirmed) {
                                // Ended without removing it: a same-channel sign-in that took the
                                // account over meanwhile takes it over now, unless renewed tokens
                                // of it may be lost.
                                val now = tokens.stateOf(provider)
                                val record = now.record(id)
                                val account = now.account
                                val expected = record != null && record.status == SignInStatus.PENDING_REMOVAL &&
                                    !record.renewalStarted && !record.revocationUnconfirmed &&
                                    account != null && isSameChannel(record.account, account)
                                // Sometimes the revocation is cancelled before the handover runs;
                                // the next Disconnect then owes it (checked above).
                                val cancelled = random.nextInt(4) == 0
                                injectFailure()
                                val handed = !cancelled && tokens.handOverAfterRevocation(provider, id)
                                clearFailures()
                                val gone = tokens.stateOf(provider).record(id) == null
                                if (handed && !tokens.hasUncertainState) {
                                    check(gone == expected) { "revocation of $id ended: handed over $gone, expected $expected" }
                                }
                                if (gone && record != null) removed += id
                                trace += "$step ${provider.name} $id revocation ended, cancelled=$cancelled handed over=$gone"
                            }
                            false
                        } else {
                            injectFailure()
                            val result = if (removal.target.earlier) {
                                tokens.forgetRevokedPending(provider, id)
                            } else {
                                tokens.removeIfSameSignIn(provider, id)
                            }
                            clearFailures()
                            result
                        }
                        tokens.revocationEnded(id)
                        revoking -= id
                        trace += "$step finish removal ${provider.name} $id revoked=$revoked done=$done"
                        check(!done || id !in marked) { "unconfirmed revocation of $id removed before acknowledged" }
                        if (done) {
                            removed += id
                            if (latest[provider] == id) latest[provider] = null
                        }
                        // Only the captured sign-in is touched.
                        val stateAfter = tokens.stateOf(provider)
                        if (!tokens.hasUncertainState) {
                            for (record in stateBefore.signIns.filter { it.signInId != id }) {
                                check(stateAfter.record(record.signInId)?.signInId == record.signInId) {
                                    "removing $id touched ${record.signInId}"
                                }
                            }
                            if (removal.target.earlier || stateBefore.active != id) {
                                check(stateAfter.active == stateBefore.active) { "removing $id changed the account" }
                            }
                        }
                    }
                }
                in 80..83 -> {
                    // The user acknowledges the warning about an unconfirmed revocation.
                    // Only that sign-in's warning clears; the others stay (checked below).
                    val unconfirmed = tokens.stateOf(provider).unconfirmedRevocations.map { it.signInId }
                    if (unconfirmed.isNotEmpty()) {
                        val acknowledging = unconfirmed[random.nextInt(unconfirmed.size)]
                        injectFailure()
                        val done = tokens.acknowledgeUnconfirmedRevocation(provider, acknowledging)
                        clearFailures()
                        trace += "$step acknowledge ${provider.name} $acknowledging of $unconfirmed done=$done"
                        if (done) {
                            marked -= acknowledging
                            failClosed -= acknowledging
                        }
                    }
                }
                in 84..89 -> {
                    trace += "$step restart"
                    inFlight.clear()
                    revoking.clear()
                    if (tokens.hasUncertainState) {
                        // Either state may be on disk; the account can only have become unknown.
                        mayHaveLostAccount += StreamingProvider.entries
                    }
                    disk = disk.restarted()
                    shared = shared.restarted()
                    if (unreadableSteps == 0 && random.nextInt(5) == 0) {
                        disk.unreadable += "provider_state_${provider.name}"
                        unreadableSteps = 1 + random.nextInt(6)
                        trace += "$step ${provider.name} state unreadable"
                    }
                    tokens = store(disk, shared)
                }
                else -> {
                    if (unreadableSteps > 0) {
                        unreadableSteps -= 1
                        if (unreadableSteps == 0) {
                            disk.unreadable.clear()
                            for (p in StreamingProvider.entries) {
                                check(tokens.readPendingAgain(p, TokenManager.UNREADABLE_SIGN_IN_ID)) { "state stayed unreadable" }
                            }
                            trace += "$step state readable again"
                        }
                    }
                    trace += "$step idle (action $action)"
                }
            }
            if (tokens.hasUncertainState) mayHaveLostAccount += StreamingProvider.entries.filter { tokens.stateOf(it) != before[it] }

            val unreadable = disk.unreadable.isNotEmpty()
            // What is stored, read as a restarted process would once it can be read.
            if (random.nextInt(5) == 0) externalWrite()
            val readable = store(disk.restarted(), shared.restarted())
            for (p in StreamingProvider.entries) {
                val state = tokens.stateOf(p)
                // 1
                check(state.isConsistent()) { "inconsistent ${p.name} state $state" }
                if (!unreadable || "provider_state_${p.name}" !in disk.unreadable) {
                    if (p in mayHaveLostAccount) {
                        check(state.active == null || state.active == latest[p]) { "${p.name} account ${state.active}, newest ${latest[p]}" }
                    } else {
                        check(state.active == latest[p]) { "${p.name} account ${state.active}, newest ${latest[p]}" }
                    }
                }
                // 2
                check(tokens.getAccount(p) == state.account) { "${p.name} published account differs from its state" }
                if (!unreadable) {
                    check(tokens.pendingRemovalsOf(p).map { it.signInId } == state.pendingRemovals.map { it.signInId }) {
                        "${p.name} published pending removals differ from its state"
                    }
                }
                check(tokens.pendingRemovalsOf(p).none { it.signInId == state.active }) { "${p.name} account listed as pending" }
                // 5
                check(state.switch == null || state.switch.signInId == state.active) { "${p.name} switch bound to ${state.switch}" }
                // Renewals and unconfirmed revocations fail closed until stored or acknowledged.
                if (!unreadable || "provider_state_${p.name}" !in disk.unreadable) {
                    for (record in state.signIns) {
                        if (record.signInId in failClosed) {
                            check(record.renewalStarted || record.revocationUnconfirmed) { "${record.signInId} no longer fails closed" }
                        }
                        if (record.signInId in marked) {
                            check(record.revocationUnconfirmed) { "unconfirmed revocation of ${record.signInId} lost" }
                            if (!tokens.hasUncertainState && !unreadable) {
                                check(readable.stateOf(p).record(record.signInId)?.revocationUnconfirmed == true) {
                                    "unconfirmed revocation of ${record.signInId} not on disk"
                                }
                            }
                        }
                    }
                    check((p in tokens.unconfirmedRevocations.value) == state.unconfirmedRevocations.isNotEmpty()) {
                        "${p.name} published unconfirmed revocations differ from its state"
                    }
                }
            }
            // A sign-in whose revocation is in flight keeps its record until its outcome is
            // recorded, whatever lands meanwhile.
            for (removal in inFlight) {
                val p = removal.provider
                if ("provider_state_${p.name}" in disk.unreadable) continue
                check(tokens.stateOf(p).record(removal.target.signInId) != null) {
                    "${removal.target.signInId} of ${p.name} dropped while its revocation was in flight"
                }
            }
            // 3
            for ((id, p) in everStored) {
                check(id in removed || readable.stateOf(p).record(id) != null || tokens.stateOf(p).record(id) != null) {
                    "sign-in $id of ${p.name} was dropped"
                }
            }
            if (!tokens.hasUncertainState) {
                for (p in StreamingProvider.entries) {
                    readable.stateOf(p).signIns.forEach { everStored[it.signInId] = p }
                }
                // 6
                if (!unreadable) {
                    for (p in StreamingProvider.entries) {
                        check(readable.stateOf(p) == tokens.stateOf(p)) { "${p.name} restarts as ${readable.stateOf(p)}, was ${tokens.stateOf(p)}" }
                    }
                }
            }
        }
    }

    private fun TestScope.store(disk: FakeTokenStorage, shared: FakeTokenStorage) =
        TokenManager(disk, Dispatchers.Unconfined, SilentTokenLog, shared)

    private companion object {
        const val SEEDS = 400
        const val STEPS = 80
        val REGRESSION_SEEDS = longArrayOf(363L)
    }

    /** Waits until [thread] blocks on a monitor or ends, and returns which. */
    private fun awaitBlockedOrDone(thread: Thread): Thread.State {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            val state = thread.state
            if (state == Thread.State.BLOCKED || state == Thread.State.TERMINATED) return state
            Thread.sleep(1)
        }
        return thread.state
    }
}
