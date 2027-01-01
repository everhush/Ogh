package com.ogh.app

import com.ogh.app.data.ProviderChoice
import com.ogh.app.data.ProviderDestinationSettings
import com.ogh.app.oauth.FakeTokenStorage
import com.ogh.app.oauth.PendingRemoval
import com.ogh.app.oauth.SilentTokenLog
import com.ogh.app.oauth.TokenManager
import com.ogh.app.oauth.TwitchAuthException
import com.ogh.app.oauth.TwitchDeviceAuthClient
import com.ogh.app.oauth.TwitchDeviceAuthorization
import com.ogh.app.oauth.TwitchRevocationUnconfirmedException
import com.ogh.app.viewmodel.StreamViewModel
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.UnconfirmedRevocation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs Connect, sign-in completion, switch changes, Disconnect and Go Live preparation the way
 * MainActivity wires them, against the real [TokenManager] on storage with Android's
 * memory-first commit semantics ([FakeTokenStorage]). Network work is gated with
 * [CompletableDeferred]s so each interleaving is fixed, and every test checks the stored account,
 * the destination list and what a restarted process reads, not only the messages.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProviderConnectionFlowTest {

    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** Review thread 5072507397: Disconnect supersedes a sign-in whose Connect came before it. */
    @Test
    fun lateSignIn_cannotReconnectAfterADisconnectThatFollowedItsConnect() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val stored = app.signIn(provider)
            app.toggle(provider)
            val late = CompletableDeferred<ProviderAccount>()
            app.connect(provider) { late.await() }
            advanceUntilIdle()

            app.disconnect(provider)
            advanceUntilIdle()
            late.complete(account(provider))
            advanceUntilIdle()

            assertEquals(listOf(stored), app.revoked)
            assertNull(app.tokens.getAccount(provider))
            assertNull(app.row(provider))
            assertNull(app.settings.saved[provider])
            assertNull(app.restarted().tokens.getAccount(provider))
            assertEquals(listOf("Disconnected from ${provider.displayName}"), app.messagesSince(stored))
        }
    }

    /**
     * Review thread 5070736052: a sign-in whose Connect was superseded by a newer Connect never
     * replaces the newer sign-in or overrides the switch the user set for it, whether it finishes
     * late with an account or with an error.
     */
    @Test
    fun lateSignIn_cannotReplaceANewerSignInOrItsSwitch() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (lateFails in listOf(false, true)) {
                val app = App()
                val late = CompletableDeferred<ProviderAccount>()
                app.connect(provider) { late.await() }
                val newer = app.signIn(provider)
                app.toggle(provider)
                advanceUntilIdle()
                assertEquals(ProviderChoice(newer.signInId, false), app.settings.saved[provider])

                if (lateFails) late.completeExceptionally(IOException("late failure")) else late.complete(account(provider))
                advanceUntilIdle()

                assertEquals(newer, app.tokens.getAccount(provider))
                assertFalse(app.row(provider)!!.enabled)
                assertEquals(ProviderChoice(newer.signInId, false), app.settings.saved[provider])
                assertEquals(listOf("Connected to ${provider.displayName}"), app.messages)
                val restarted = app.restarted()
                assertEquals(newer, restarted.tokens.getAccount(provider))
                assertFalse(restarted.row(provider)!!.enabled)
            }
        }
    }

    /**
     * A Connect pressed while an earlier sign-in is being saved supersedes it up to the final
     * attempt check, made under the store's lock right before the one commit that saves it; one
     * pressed while that commit runs is ordered after it, and its sign-in replaces it when it
     * completes.
     */
    @Test
    fun connectPressedDuringSave_supersedesItUntilTheFinalCheck() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (withEarlier in listOf(true, false)) {
                val app = App()
                val earlier = if (withEarlier) app.signIn(provider).also { app.toggle(provider) } else null
                val reported = app.messages.size
                var newerAttempt: String? = null
                val signIn = account(provider)
                app.vm.completeProviderSignIn(provider, app.vm.beginProviderSignIn(provider), { signIn }) { account, isCurrent ->
                    // Pressed after the view model's check, before the store's final one.
                    newerAttempt = app.vm.beginProviderSignIn(provider)
                    app.tokens.saveNewSignIn(account, isCurrent)
                }
                advanceUntilIdle()

                val newerId = assertNotNull(newerAttempt)
                assertEquals(earlier, app.tokens.getAccount(provider))
                assertTrue(app.tokens.pendingRemovalsOf(provider).isEmpty())
                assertEquals(earlier, app.restarted().tokens.getAccount(provider))
                if (earlier == null) assertNull(app.row(provider)) else assertFalse(app.row(provider)!!.enabled)
                assertEquals(reported, app.messages.size)

                val newer = account(provider)
                app.vm.completeProviderSignIn(provider, newerId, { newer }, app.tokens::saveNewSignIn)
                advanceUntilIdle()
                assertEquals(newer, app.tokens.getAccount(provider))
                assertTrue(app.row(provider)!!.enabled)
                assertEquals("Connected to ${provider.displayName}", app.messages.last())
                assertEquals(newer, app.restarted().tokens.getAccount(provider))

                // Pressed while the commit runs: the sign-in is saved, and the newer one replaces it.
                var duringCommit: String? = null
                app.disk.beforeCommit = {
                    app.disk.beforeCommit = null
                    duringCommit = app.vm.beginProviderSignIn(provider)
                }
                val saved = account(provider)
                app.connect(provider) { saved }
                advanceUntilIdle()
                assertEquals(saved, app.tokens.getAccount(provider))
                val latest = account(provider)
                app.vm.completeProviderSignIn(provider, assertNotNull(duringCommit), { latest }, app.tokens::saveNewSignIn)
                advanceUntilIdle()
                assertEquals(latest, app.tokens.getAccount(provider))
                assertEquals(latest, app.restarted().tokens.getAccount(provider))
            }
        }
    }

    /**
     * Maintainer question (PR comment 8147550140): a disconnect whose revocation finishes after Go
     * Live started removes the account and its switch but leaves the session's destination list
     * alone; the row goes once the session ends.
     */
    @Test
    fun disconnectFinishingDuringASession_leavesTheSessionListAlone() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App(manual = listOf(manualDestination()))
            app.signIn(provider)
            app.toggle(provider)
            val revocation = CompletableDeferred<Boolean>()
            app.revocation = revocation
            app.disconnect(provider)
            advanceUntilIdle()

            assertNull(app.vm.validateForStreaming())
            assertTrue(app.vm.beginPreparing())
            app.vm.onConnectionSuccess()
            val sessionList = app.vm.destinationRepository.destinations.value
            revocation.complete(true)
            advanceUntilIdle()

            assertNull(app.tokens.getAccount(provider))
            assertNull(app.restarted().tokens.getAccount(provider))
            assertNull(app.settings.saved[provider])
            assertEquals("Disconnected from ${provider.displayName}", app.messages.last())
            assertEquals(sessionList, app.vm.destinationRepository.destinations.value)

            app.vm.stopStreaming()
            advanceUntilIdle()
            assertNull(app.row(provider))
            assertEquals(listOf("manual"), app.vm.destinationRepository.destinations.value.map { it.id })
        }
    }

    /**
     * A sign-in that replaces the account being disconnected keeps its credentials, its
     * destination and its own switch; the old disconnect neither deletes nor overwrites it, and the
     * old sign-in's switch never applies to it.
     */
    @Test
    fun replacementDuringDisconnect_keepsTheReplacement() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val old = app.signIn(provider)
            app.toggle(provider)
            val revocation = CompletableDeferred<Boolean>()
            app.revocation = revocation
            app.disconnect(provider)
            advanceUntilIdle()

            val replacement = app.signIn(provider)
            assertTrue(app.row(provider)!!.enabled)
            revocation.complete(true)
            advanceUntilIdle()

            assertEquals(listOf(old), app.revoked)
            assertEquals(replacement, app.tokens.getAccount(provider))
            assertTrue(app.row(provider)!!.enabled)
            assertEquals(
                "${provider.displayName} was connected again during disconnection. The new connection was kept.",
                app.messages.last(),
            )
            val restarted = app.restarted()
            assertEquals(replacement, restarted.tokens.getAccount(provider))
            assertTrue(restarted.row(provider)!!.enabled)
            // The old sign-in's Off is removed on startup instead of applying to the replacement.
            assertNull(restarted.settings.saved[provider])

            restarted.toggle(provider)
            assertEquals(ProviderChoice(replacement.signInId, false), restarted.settings.saved[provider])
            assertFalse(restarted.restarted().row(provider)!!.enabled)
        }
    }

    /** A provider revocation in flight never holds the lock that Go Live checks. */
    @Test
    fun pendingRevocation_doesNotHoldUpGoLiveForOtherDestinations() = flowTest {
        val app = App(manual = listOf(manualDestination()))
        val youtube = app.signIn(StreamingProvider.YOUTUBE)
        val twitch = app.signIn(StreamingProvider.TWITCH)
        app.toggle(StreamingProvider.YOUTUBE)
        val revocation = CompletableDeferred<Boolean>()
        app.revocation = revocation
        app.disconnect(StreamingProvider.YOUTUBE)
        advanceUntilIdle()
        assertEquals(listOf(youtube), app.revoked)

        assertNull(app.vm.validateForStreaming())
        assertTrue(app.vm.beginPreparing())
        app.vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/key"),
            mapOf(StreamingProvider.TWITCH to twitch.signInId),
        )
        assertEquals(
            listOf("rtmp://example.com/live/manual-key", "rtmp://live.twitch.tv/app/key"),
            app.vm.enabledStreamEndpoints(),
        )
        app.vm.startPreparedStream()
        // The sign-in check passed; only the missing capture service (no Android here) stops it.
        assertEquals("Service not available", app.vm.statusMessage.value)

        app.vm.preparationFailed("stopped", isError = false)
        revocation.complete(true)
        advanceUntilIdle()
        assertNull(app.tokens.getAccount(StreamingProvider.YOUTUBE))
        assertNull(app.row(StreamingProvider.YOUTUBE))
        assertEquals(twitch, app.tokens.getAccount(StreamingProvider.TWITCH))

        // An enabled provider that is being revoked does hold up Go Live, and only until it ends.
        val enabled = App(manual = listOf(manualDestination()))
        enabled.signIn(StreamingProvider.TWITCH)
        val slow = CompletableDeferred<Boolean>()
        enabled.revocation = slow
        enabled.disconnect(StreamingProvider.TWITCH)
        advanceUntilIdle()
        assertEquals("Wait for Twitch to finish disconnecting.", enabled.vm.validateForStreaming())
        slow.complete(false)
        advanceUntilIdle()
        assertNull(enabled.vm.validateForStreaming())
        assertTrue(enabled.row(StreamingProvider.TWITCH)!!.enabled)
    }

    /**
     * Review thread 5072507416: when a removal cannot be committed, the stored state stays as it
     * was, in this process and after a restart: the account, its destination and its switch stay,
     * and Disconnect can be retried once storage recovers.
     */
    @Test
    fun uncommittedRemoval_keepsTheAccountAndIsRetried() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val stored = app.signIn(provider)
            app.toggle(provider)

            // The removal and the write that restores the state in memory both fail.
            app.disk.commitsToFail = 2
            app.disconnect(provider)
            advanceUntilIdle()

            assertEquals("Could not remove the ${provider.displayName} account. Try again.", app.messages.last())
            assertEquals(stored, app.tokens.getAccount(provider))
            assertFalse(app.row(provider)!!.enabled)
            assertEquals(ProviderChoice(stored.signInId, false), app.settings.saved[provider])
            val beforeRecovery = app.restarted()
            assertEquals(stored, beforeRecovery.tokens.getAccount(provider))
            assertFalse(beforeRecovery.row(provider)!!.enabled)

            app.disconnect(provider)
            advanceUntilIdle()

            assertEquals(listOf(stored, stored), app.revoked)
            assertEquals("Disconnected from ${provider.displayName}", app.messages.last())
            assertNull(app.tokens.getAccount(provider))
            assertNull(app.settings.saved[provider])
            val restarted = app.restarted()
            assertNull(restarted.tokens.getAccount(provider))
            assertNull(restarted.row(provider))
        }
    }

    /**
     * Known gap (a226ed8): a replacement whose save fails, also when writing the previous state
     * back fails, leaves the earlier account, its destination and its switch as they were.
     */
    @Test
    fun failedReplacementSave_keepsTheEarlierAccount() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (failedCommits in listOf(1, 2)) {
                val app = App()
                val earlier = app.signIn(provider)
                app.toggle(provider)

                app.disk.commitsToFail = failedCommits
                app.signIn(provider, expectStored = false)

                assertEquals("Secure account storage is unavailable", app.messages.last())
                assertEquals(earlier, app.tokens.getAccount(provider))
                assertTrue(app.tokens.pendingRemovalsOf(provider).isEmpty())
                assertFalse(app.row(provider)!!.enabled)
                assertEquals(ProviderChoice(earlier.signInId, false), app.settings.saved[provider])
                val restarted = app.restarted()
                assertEquals(earlier, restarted.tokens.getAccount(provider))
                assertFalse(restarted.row(provider)!!.enabled)
            }
        }
    }

    /** Cancellation is rethrown and never reported, and leaves nothing half done. */
    @Test
    fun cancelledSignInAndDisconnect_reportNothingAndStayRetryable() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val cancelled = app.connect(provider) { throw CancellationException("cancelled") }
            advanceUntilIdle()
            assertTrue(cancelled.isCancelled)
            assertNull(app.tokens.getAccount(provider))
            assertTrue(app.messages.isEmpty())

            val stored = app.signIn(provider)
            app.revokeError = CancellationException("cancelled")
            val disconnect = assertNotNull(app.disconnect(provider))
            advanceUntilIdle()
            assertTrue(disconnect.isCancelled)
            assertEquals(stored, app.tokens.getAccount(provider))
            assertTrue(app.row(provider)!!.enabled)
            assertEquals(listOf("Connected to ${provider.displayName}"), app.messages)

            app.revokeError = null
            app.disconnect(provider)
            advanceUntilIdle()
            assertNull(app.tokens.getAccount(provider))
            assertEquals("Disconnected from ${provider.displayName}", app.messages.last())
        }
    }

    /**
     * A switch goes with its sign-in, and switches that could not be read never carry into a new
     * connection.
     */
    @Test
    fun staleOrUnreadableSwitches_doNotCarryIntoANewConnection() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            app.signIn(provider)
            app.toggle(provider)
            app.disconnect(provider)
            advanceUntilIdle()
            assertNull(app.tokens.getAccount(provider))
            assertNull(app.settings.saved[provider])

            app.signIn(provider)
            assertTrue(app.row(provider)!!.enabled)
            val restarted = app.restarted()
            assertTrue(restarted.row(provider)!!.enabled)
            assertNull(restarted.settings.saved[provider])

            // Unreadable switches keep every restored provider off, but a new sign-in starts on.
            restarted.toggle(provider)
            val unreadable = restarted.restarted(failReads = true)
            assertFalse(unreadable.row(provider)!!.enabled)
            unreadable.signIn(provider)
            assertTrue(unreadable.row(provider)!!.enabled)
        }
    }

    /**
     * A successful switch save clears its own save error, and Activity recreation during a session
     * keeps the session's list despite a read error.
     */
    @Test
    fun saveErrorsAndRecreation_keepTheRightState() = flowTest {
        val app = App()
        app.signIn(StreamingProvider.YOUTUBE)
        app.signIn(StreamingProvider.TWITCH)
        app.settings.failWrites = true
        app.toggle(StreamingProvider.YOUTUBE)
        assertEquals("Could not save the YouTube destination setting.", app.vm.statusMessage.value)
        app.settings.failWrites = false
        app.toggle(StreamingProvider.YOUTUBE)
        assertEquals("Ready to stream", app.vm.statusMessage.value)


        assertTrue(app.vm.beginPreparing())
        app.vm.onConnectionSuccess()
        val sessionList = app.vm.destinationRepository.destinations.value
        app.settings.failReads = true
        app.vm.restoreDestinations(emptyList(), app.tokens.accountsLoadedSuccessfully)
        assertEquals(StreamState.STREAMING, app.vm.streamState.value)
        assertEquals(sessionList, app.vm.destinationRepository.destinations.value)
        assertEquals("Live", app.vm.statusMessage.value)
    }

    /**
     * Review thread 5073734128: a new sign-in is stored in one commit or not at all. A process
     * that dies before that commit restarts with the earlier account, its switch and nothing
     * pending; one that dies after it restarts with the new account, and the earlier account of
     * another channel as a pending removal that Disconnect revokes first, leaving the account.
     */
    @Test
    fun interruptedSave_restartsWithOneWholeState() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (crashAfter in listOf(false, true)) {
                val app = App()
                val earlier = app.signIn(provider)
                app.toggle(provider)
                var crashed: FakeTokenStorage? = null
                app.disk.beforeCommit = {
                    app.disk.beforeCommit = null
                    if (!crashAfter) crashed = app.disk.restarted()
                }
                val signIn = account(provider)
                app.connect(provider) { signIn }
                advanceUntilIdle()

                val restarted = App(crashed ?: app.disk.restarted())
                if (!crashAfter) {
                    assertEquals(earlier, restarted.tokens.getAccount(provider))
                    assertFalse(restarted.row(provider)!!.enabled)
                    assertTrue(restarted.tokens.pendingRemovalsOf(provider).isEmpty())
                    continue
                }
                assertEquals(signIn, restarted.tokens.getAccount(provider))
                assertTrue(restarted.row(provider)!!.enabled)
                assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), restarted.tokens.pendingRemovalsOf(provider))

                restarted.disconnect(provider)
                advanceUntilIdle()
                assertEquals(listOf(earlier), restarted.revoked)
                assertEquals("Finished removing an earlier ${provider.displayName} sign-in", restarted.messages.last())
                assertEquals(signIn, restarted.tokens.getAccount(provider))
                assertTrue(restarted.row(provider)!!.enabled)
                restarted.disconnect(provider)
                advanceUntilIdle()
                assertEquals(listOf(earlier, signIn), restarted.revoked)
                assertNull(restarted.tokens.getAccount(provider))
                val clean = restarted.restarted()
                assertNull(clean.tokens.getAccount(provider))
                assertTrue(clean.tokens.pendingRemovalsOf(provider).isEmpty())
            }
        }
    }

    /**
     * Review architecture finding (b762838, major) and thread 5078426419: a Disconnect pressed
     * while a new sign-in is being saved chooses what to remove when it is pressed, from what is
     * stored then, which never includes the sign-in being saved. It never revokes or removes that
     * sign-in, which stays the account with its destination, also after a restart.
     */
    @Test
    fun disconnectDuringAnInFlightSave_neverRemovesTheSignInBeingSaved() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (earlierKind in listOf("none", "another channel", "same channel")) {
                val app = App()
                val earlier = if (earlierKind == "none") null else app.signIn(provider).also { app.toggle(provider) }
                val signIn = account(provider).let { if (earlierKind == "same channel") it.copy(channelId = earlier!!.channelId) else it }
                var pressed = false
                var disconnect: Job? = null
                app.disk.beforeCommit = {
                    app.disk.beforeCommit = null
                    pressed = true
                    disconnect = app.disconnect(provider)
                }
                app.connect(provider) { signIn }
                advanceUntilIdle()

                assertTrue(pressed, earlierKind)
                assertEquals(signIn, app.tokens.getAccount(provider), earlierKind)
                assertTrue(app.row(provider)!!.enabled, earlierKind)
                assertFalse(signIn in app.revoked, earlierKind)
                assertTrue(app.tokens.pendingRemovalsOf(provider).isEmpty(), earlierKind)
                when (earlierKind) {
                    "none" -> assertNull(disconnect)
                    else -> {
                        // The earlier account, handed over or left pending, is what it revoked.
                        assertEquals(if (earlierKind == "same channel") emptyList() else listOf(earlier!!), app.revoked)
                        assertTrue(
                            "${provider.displayName} was connected again during disconnection. The new connection was kept." in app.messages,
                            earlierKind,
                        )
                    }
                }
                val restarted = app.restarted()
                assertEquals(signIn, restarted.tokens.getAccount(provider), earlierKind)
                assertTrue(restarted.row(provider)!!.enabled, earlierKind)
                assertTrue(restarted.tokens.pendingRemovalsOf(provider).isEmpty(), earlierKind)
            }
        }
    }

    /**
     * Review thread 5078426419: while an earlier sign-in's removal runs, Go Live is held for its
     * provider only when the sign-in being removed is the account, and the removal then never
     * removes it; while it is not the account, Go Live is not held.
     */
    @Test
    fun earlierRemoval_holdsGoLiveOnlyWhileTheSignInItRemovesIsTheAccount() = flowTest {
        val provider = StreamingProvider.YOUTUBE
        val app = App()
        val account = app.signIn(provider)
        var stored: String? = account.signInId
        app.vm.attachAccounts { if (it == provider) stored else null }
        val revocation = CompletableDeferred<Boolean>()
        var forgot = false
        assertNotNull(app.vm.finishPendingRemoval(provider, "earlier", revoke = { revocation.await() }, forget = { forgot = true; true }))
        advanceUntilIdle()

        assertNull(app.vm.validateForStreaming())
        stored = "earlier"
        assertEquals("Wait for YouTube to finish disconnecting.", app.vm.validateForStreaming())
        revocation.complete(true)
        advanceUntilIdle()

        assertFalse(forgot)
        assertEquals("Could not remove the earlier YouTube sign-in. Try again.", app.messages.last())
        assertNull(app.vm.validateForStreaming())
    }

    /**
     * Review thread 5078426454: a provider whose stored state cannot be read shows an unfinished
     * removal and is never written; Disconnect reads it again, and once it can be read everything
     * in it is back and can be removed.
     */
    @Test
    fun unreadableState_staysAnUnfinishedRemovalUntilItCanBeRead() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val earlier = app.signIn(provider)
            val account = app.signIn(provider)
            val disk = app.disk.restarted().also { it.unreadable += "provider_state_${provider.name}" }
            val restarted = App(disk)
            assertNull(restarted.tokens.getAccount(provider))
            assertNull(restarted.row(provider))
            assertTrue(provider in restarted.tokens.pendingRemovals.value)

            restarted.disconnect(provider)
            advanceUntilIdle()
            assertEquals("Could not read the stored ${provider.displayName} sign-ins. Try again.", restarted.messages.last())
            assertTrue(restarted.revoked.isEmpty())
            assertEquals(account, App(disk.restarted()).tokens.getAccount(provider))

            disk.unreadable.clear()
            restarted.disconnect(provider)
            advanceUntilIdle()
            assertEquals("Read the stored ${provider.displayName} sign-ins again. Disconnect what is left.", restarted.messages.last())
            assertEquals(account, restarted.tokens.getAccount(provider))
            assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), restarted.tokens.pendingRemovalsOf(provider))

            restarted.disconnect(provider)
            advanceUntilIdle()
            assertEquals(listOf(earlier), restarted.revoked)
            assertEquals("Finished removing an earlier ${provider.displayName} sign-in", restarted.messages.last())
            assertEquals(account, restarted.tokens.getAccount(provider))
        }
    }

    /**
     * Review comment 5079459925 (CodeRabbit, 5c8b834): an account whose stored state could not be
     * read at startup gets its destination back once Disconnect reads it again, following the
     * switch saved for its sign-in, without a restart. Both providers, switch on and off.
     */
    @Test
    fun recoveredAccount_getsItsDestinationBackWithItsSwitch() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (off in listOf(true, false)) {
                val app = App(manual = listOf(manualDestination()))
                val account = app.signIn(provider)
                if (off) app.toggle(provider)
                val disk = app.disk.restarted().also { it.unreadable += "provider_state_${provider.name}" }
                val restarted = App(disk, manual = listOf(manualDestination()))
                assertNull(restarted.row(provider))

                disk.unreadable.clear()
                restarted.disconnect(provider)
                advanceUntilIdle()
                assertEquals(
                    "Read the stored ${provider.displayName} sign-ins again. Disconnect what is left.",
                    restarted.messages.last(),
                )
                assertEquals(account, restarted.tokens.getAccount(provider))
                val row = assertNotNull(restarted.row(provider), "${provider.name} off=$off")
                assertEquals(!off, row.enabled, "${provider.name} off=$off")
                restarted.toggle(provider)
                assertEquals(off, restarted.row(provider)!!.enabled)
                assertEquals(off, restarted.restarted().row(provider)!!.enabled)
            }
        }
    }

    /**
     * Review thread 5073734113: Connect stays available while a Twitch device code is requested,
     * so a code returned for a Connect that a later Connect or a disconnect superseded, which
     * could never complete, is not opened or shown, and its failure is not reported. The current
     * attempt's code is shown.
     */
    @Test
    fun lateTwitchDeviceCode_fromASupersededConnectIsNotShown() = flowTest {
        val provider = StreamingProvider.TWITCH
        for (supersededBy in listOf("connect", "disconnect")) {
            for (fails in listOf(false, true)) {
                val app = App()
                app.signIn(provider)
                val shown = mutableListOf<String>()
                val failures = mutableListOf<String>()
                val late = CompletableDeferred<TwitchDeviceAuthorization>()
                val first = app.vm.beginProviderSignIn(provider)
                val request = async {
                    requestTwitchDeviceCode(
                        isCurrent = { app.vm.isCurrentSignIn(provider, first) },
                        request = { late.await() },
                        present = { shown += it.userCode },
                        reportFailure = { failures += it },
                    )
                }
                advanceUntilIdle()

                if (supersededBy == "connect") app.vm.beginProviderSignIn(provider) else app.disconnect(provider)
                advanceUntilIdle()
                if (fails) late.completeExceptionally(IOException("late failure")) else late.complete(deviceCode("LATE"))

                assertNull(request.await())
                assertEquals(emptyList(), shown)
                assertEquals(emptyList(), failures)
            }
        }

        // The current attempt shows its code, or reports its failure.
        val app = App()
        val shown = mutableListOf<String>()
        val failures = mutableListOf<String>()
        val attempt = app.vm.beginProviderSignIn(provider)
        val code = deviceCode("CURRENT")
        assertEquals(
            code,
            requestTwitchDeviceCode({ app.vm.isCurrentSignIn(provider, attempt) }, { code }, { shown += it.userCode }, { failures += it }),
        )
        assertNull(
            requestTwitchDeviceCode({ app.vm.isCurrentSignIn(provider, attempt) }, { throw IOException("offline") }, { shown += it.userCode }, { failures += it }),
        )
        assertEquals(listOf("CURRENT"), shown)
        assertEquals(listOf("offline"), failures)
    }

    /**
     * Review thread 5073734121: when the wait for the capture service is cancelled, such as when
     * the Activity is destroyed, preparation returns to idle with no error so Go Live can be
     * pressed again, and the cancellation is rethrown. A wait that already started the stream is
     * left alone.
     */
    @Test
    fun cancelledServiceWait_returnsPreparationToIdleAndRethrows() = flowTest {
        val app = App(manual = listOf(manualDestination()))
        assertTrue(app.vm.beginPreparing())
        var started = false
        var thrown: Throwable? = null
        val wait = launch {
            try {
                startWhenServiceReady(app.vm, serviceReady = { false }, attempts = 30, pollMs = 100) { started = true }
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        advanceTimeBy(250)
        assertEquals(StreamState.PREPARING, app.vm.streamState.value)

        wait.cancel()
        advanceUntilIdle()

        assertTrue(thrown is CancellationException)
        assertTrue(wait.isCancelled)
        assertFalse(started)
        assertEquals(StreamState.IDLE, app.vm.streamState.value)
        assertEquals("Stream preparation was interrupted. Go Live again.", app.vm.statusMessage.value)
        assertTrue(app.vm.beginPreparing())

        // Once the stream started, a later cancellation does not reset it.
        var ready = false
        val live = launch {
            startWhenServiceReady(app.vm, serviceReady = { ready }, attempts = 30, pollMs = 100) {
                app.vm.onConnectionSuccess()
            }
            awaitCancellation()
        }
        advanceTimeBy(150)
        ready = true
        advanceTimeBy(150)
        assertEquals(StreamState.STREAMING, app.vm.streamState.value)
        live.cancel()
        advanceUntilIdle()
        assertEquals(StreamState.STREAMING, app.vm.streamState.value)

        // A service that never starts is still a failure for the caller to report.
        app.vm.stopStreaming()
        advanceUntilIdle()
        assertTrue(app.vm.beginPreparing())
        val result = async { startWhenServiceReady(app.vm, { false }, attempts = 3, pollMs = 100) { started = true } }
        advanceUntilIdle()
        assertFalse(result.await())
        assertFalse(started)
    }

    /**
     * Review thread 5074887445: when the wait for the capture service is cancelled, the service
     * started for that preparation is stopped too, so its foreground notification does not stay.
     * A wait that started the stream, or that gave up, leaves stopping to its caller.
     */
    @Test
    fun cancelledServiceWait_stopsTheServiceItStarted() = flowTest {
        val app = App(manual = listOf(manualDestination()))
        assertTrue(app.vm.beginPreparing())
        var stopped = 0
        val wait = launch {
            startWhenServiceReady(app.vm, { false }, attempts = 30, pollMs = 100, onCancelled = { stopped += 1 }) {}
        }
        advanceTimeBy(250)
        assertEquals(0, stopped)

        wait.cancel()
        advanceUntilIdle()

        assertEquals(1, stopped)
        assertEquals(StreamState.IDLE, app.vm.streamState.value)
        assertTrue(app.vm.beginPreparing())
        val started = async {
            startWhenServiceReady(app.vm, { true }, attempts = 3, pollMs = 100, onCancelled = { stopped += 1 }) {}
        }
        val gaveUp = async {
            startWhenServiceReady(app.vm, { false }, attempts = 3, pollMs = 100, onCancelled = { stopped += 1 }) {}
        }
        advanceUntilIdle()
        assertTrue(started.await())
        assertFalse(gaveUp.await())
        assertEquals(1, stopped)
    }

    /**
     * Review thread 5074887510: cancelling endpoint resolution while it waits for a YouTube token
     * refresh ends the wait at once, returns preparation to idle with no error and rethrows the
     * cancellation; the refresh's late answer is ignored. A refresh that answers still returns
     * its tokens or its failure.
     */
    @Test
    fun cancelledYouTubeRefreshWait_returnsPreparationToIdleAndRethrows() = flowTest {
        val app = App(manual = listOf(manualDestination()))
        assertTrue(app.vm.beginPreparing())
        val stale = account(StreamingProvider.YOUTUBE)
        var lateAnswer: ((String, Long) -> Unit)? = null
        var thrown: Throwable? = null
        val resolving = launch {
            try {
                resolveForGoLive(app.vm) {
                    awaitYouTubeRefresh(stale) { _, onSuccess, _ -> lateAnswer = onSuccess }
                }
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        advanceUntilIdle()
        assertNotNull(lateAnswer)
        assertEquals(StreamState.PREPARING, app.vm.streamState.value)

        resolving.cancel()
        advanceUntilIdle()
        val endedOnCancel = resolving.isCompleted
        val stateOnCancel = app.vm.streamState.value
        // Answers a wait that cancellation could not end, so the test finishes either way.
        lateAnswer!!("late-access", 9L)
        advanceUntilIdle()

        assertTrue(endedOnCancel)
        assertEquals(StreamState.IDLE, stateOnCancel)
        assertTrue(thrown is CancellationException)
        assertEquals("Stream preparation was interrupted. Go Live again.", app.vm.statusMessage.value)
        assertTrue(app.vm.beginPreparing())
        val refreshed = async {
            resolveForGoLive(app.vm) { awaitYouTubeRefresh(stale) { _, onSuccess, _ -> onSuccess("fresh", 5L) } }
        }
        val failed = async {
            resolveForGoLive(app.vm) { awaitYouTubeRefresh(stale) { _, _, onError -> onError("expired") } }
        }
        advanceUntilIdle()
        assertEquals(stale.copy(accessToken = "fresh", expiresAtMs = 5L), refreshed.await().getOrThrow())
        assertEquals("expired", failed.await().exceptionOrNull()?.message)
    }

    /**
     * Review threads 5074887500 and 5073734133: Disconnect renews a rejected Twitch access token
     * and the save of the renewed tokens fails, so they are never revoked: nobody could retry with
     * them. The exchange was recorded first, so the next attempt, in the same process or right
     * after a restart, does not count Twitch rejecting the consumed refresh token as revoked: it
     * fails closed and tells the user to remove Ogh in Twitch's settings, once, and the Disconnect
     * after that finishes.
     */
    @Test
    fun failedSaveOfRenewedTwitchTokens_isNotRevokedAndFailsClosed() = flowTest {
        val provider = StreamingProvider.TWITCH
        for (restart in listOf(false, true)) {
            val server = MockWebServer().apply { start() }
            try {
                val app = App(twitch = twitchClient(server))
                val stored = app.signIn(provider)
                app.toggle(provider)
                server.enqueue(twitchJson(INVALID_TOKEN, 400))
                server.enqueue(twitchJson(REFRESHED_TOKEN, 200))
                // The save of the renewed tokens fails, and so does writing the state back.
                app.onKeep = { app.disk.commitsToFail = 2 }

                app.disconnect(provider)
                advanceUntilIdle()
                app.onKeep = null

                assertEquals("Could not revoke Twitch access. Check your connection and try again.", app.messages.last())
                assertEquals(
                    listOf(revokeBody(stored.accessToken), refreshBody(stored.refreshToken!!)),
                    List(2) { server.takeRequest().body.readUtf8() },
                )
                assertEquals(2, server.requestCount)
                assertEquals(stored, app.tokens.getAccount(provider))
                assertNotNull(app.row(provider))
                assertTrue(app.tokens.renewalUnconfirmed(provider, stored.signInId))

                val retrying = if (restart) app.restarted() else app
                assertEquals(stored, retrying.tokens.getAccount(provider))
                server.enqueue(twitchJson(INVALID_TOKEN, 400))
                server.enqueue(twitchJson(INVALID_REFRESH_TOKEN, 400))
                retrying.disconnect(provider)
                advanceUntilIdle()

                assertEquals(revocationUnconfirmedMessage(stored), retrying.messages.last())
                assertEquals(stored, retrying.tokens.getAccount(provider))
                assertFalse(retrying.row(provider)!!.enabled)
                assertEquals(ProviderChoice(stored.signInId, false), retrying.settings.saved[provider])
                repeat(2) { server.takeRequest() }
                assertEquals(setOf(provider), retrying.tokens.unconfirmedRevocations.value.keys)
                assertTrue(retrying.tokens.acknowledgeUnconfirmedRevocation(provider, stored.signInId))

                server.enqueue(twitchJson(INVALID_TOKEN, 400))
                server.enqueue(twitchJson(INVALID_REFRESH_TOKEN, 400))
                retrying.disconnect(provider)
                advanceUntilIdle()

                assertEquals("Disconnected from Twitch", retrying.messages.last())
                assertNull(retrying.tokens.getAccount(provider))
                assertTrue(retrying.tokens.pendingRemovals.value.isEmpty())
                assertNull(retrying.row(provider))
                assertNull(retrying.settings.saved[provider])
                val clean = retrying.restarted()
                assertNull(clean.tokens.getAccount(provider))
                assertTrue(clean.tokens.pendingRemovals.value.isEmpty())
            } finally {
                server.shutdown()
            }
        }
    }

    /**
     * Review architecture finding (f04c659, major): a new Twitch sign-in replaces the account
     * while its Disconnect renews the rejected tokens. The renewed tokens are kept as a pending
     * removal of their own, never written over the replacement, and when revoking them fails,
     * the next Disconnect revokes them, before and after a restart, while the replacement keeps
     * its account and destination. When that revocation succeeds, nothing of the old sign-in is
     * left.
     */
    @Test
    fun renewedTokensOfATwitchSignInReplacedDuringDisconnect_areRevokedWithoutTheReplacement() = flowTest {
        val provider = StreamingProvider.TWITCH
        for (mode in listOf("retry", "retry after restart", "revoked")) {
            val server = MockWebServer().apply { start() }
            try {
                val app = App(twitch = twitchClient(server))
                val earlier = app.signIn(provider)
                val kept = CompletableDeferred<Unit>()
                app.beforeKeep = kept
                server.enqueue(twitchJson(INVALID_TOKEN, 400))
                server.enqueue(twitchJson(REFRESHED_TOKEN, 200))
                server.enqueue(MockResponse().setResponseCode(if (mode == "revoked") 200 else 503))
                app.disconnect(provider)
                advanceUntilIdle()

                val replacement = app.signIn(provider)
                kept.complete(Unit)
                advanceUntilIdle()
                app.beforeKeep = null

                val renewed = earlier.copy(
                    accessToken = "new-access-token",
                    refreshToken = "new-refresh-token",
                    expiresAtMs = 1_000L + 3_600_000L,
                )
                repeat(3) { server.takeRequest() }
                assertEquals(replacement, app.tokens.getAccount(provider), mode)
                assertTrue(app.row(provider)!!.enabled, mode)
                if (mode == "revoked") {
                    assertEquals(
                        "Twitch was connected again during disconnection. The new connection was kept.",
                        app.messages.last(),
                    )
                    assertTrue(app.tokens.pendingRemovals.value.isEmpty(), mode)
                    assertTrue(app.restarted().tokens.pendingRemovals.value.isEmpty(), mode)
                    continue
                }
                assertEquals(listOf(PendingRemoval(earlier.signInId, renewed)), app.tokens.pendingRemovalsOf(provider), mode)

                val retrying = if (mode == "retry after restart") app.restarted() else app
                assertEquals(listOf(PendingRemoval(earlier.signInId, renewed)), retrying.tokens.pendingRemovalsOf(provider), mode)
                server.enqueue(MockResponse().setResponseCode(200))
                retrying.disconnect(provider)
                advanceUntilIdle()

                assertEquals(revokeBody("new-access-token"), server.takeRequest().body.readUtf8(), mode)
                assertEquals("Finished removing an earlier Twitch sign-in", retrying.messages.last(), mode)
                assertEquals(replacement, retrying.tokens.getAccount(provider), mode)
                assertTrue(retrying.row(provider)!!.enabled, mode)
                assertTrue(retrying.tokens.pendingRemovals.value.isEmpty(), mode)
                val clean = retrying.restarted()
                assertEquals(replacement, clean.tokens.getAccount(provider), mode)
                assertTrue(clean.row(provider)!!.enabled, mode)
                assertTrue(clean.tokens.pendingRemovals.value.isEmpty(), mode)
            } finally {
                server.shutdown()
            }
        }
    }

    /**
     * Review thread 5074887500 (CodeRabbit, 2026-12-29): Twitch could not confirm a revocation
     * after the renewed tokens of an exchange were lost. That is stored before the user is told, so
     * a process that dies before the warning shows comes back with it, as the account or as an
     * earlier sign-in beside a newer account. Until the user acknowledges it, Disconnect reports
     * it again without calling Twitch and never reports success or removes anything; once
     * acknowledged, the next Disconnect finishes. A mark that could not be stored is reported as
     * such (review thread 5079882095: never ignored), and leaves the renewal mark, so the next
     * Disconnect fails closed again.
     */
    @Test
    fun unconfirmedTwitchRevocation_staysShownAcrossRestartUntilAcknowledged() = flowTest {
        val provider = StreamingProvider.TWITCH
        for (mode in listOf("account", "earlier sign-in", "mark not stored")) {
            val server = MockWebServer().apply { start() }
            try {
                val app = App(twitch = twitchClient(server))
                val stored = app.signIn(provider)
                // An exchange whose renewed tokens were lost, as by process death after it.
                assertTrue(app.tokens.beginRenewal(stored))
                val newer = if (mode == "earlier sign-in") app.signIn(provider) else null

                server.enqueue(twitchJson(INVALID_TOKEN, 400))
                server.enqueue(twitchJson(INVALID_REFRESH_TOKEN, 400))
                if (mode == "mark not stored") app.disk.commitsToFail = 1
                app.disconnect(provider)
                advanceUntilIdle()
                app.disk.commitsToFail = 0
                repeat(2) { server.takeRequest() }
                // A mark that could not be stored is reported as such, and nothing is removed.
                val expected = if (mode == "mark not stored") revocationUnconfirmedNotSavedMessage(stored) else revocationUnconfirmedMessage(stored)
                assertEquals(expected, app.messages.last(), mode)
                assertFalse(app.messages.any { it.startsWith("Disconnected from") || it.startsWith("Finished removing") }, mode)

                // The process dies right after the revocation, before the warning is shown.
                val restarted = app.restarted()
                assertEquals(newer ?: stored, restarted.tokens.getAccount(provider), mode)
                assertEquals(stored, restarted.tokens.tokensToRevoke(provider, stored.signInId), mode)
                if (mode == "mark not stored") {
                    assertTrue(restarted.tokens.unconfirmedRevocations.value.isEmpty(), mode)
                    assertTrue(restarted.tokens.renewalUnconfirmed(provider, stored.signInId), mode)
                    server.enqueue(twitchJson(INVALID_TOKEN, 400))
                    server.enqueue(twitchJson(INVALID_REFRESH_TOKEN, 400))
                    restarted.disconnect(provider)
                    advanceUntilIdle()
                    repeat(2) { server.takeRequest() }
                    assertEquals(revocationUnconfirmedMessage(stored), restarted.messages.last(), mode)
                }
                assertEquals(setOf(provider), restarted.tokens.unconfirmedRevocations.value.keys, mode)
                assertEquals(setOf(provider), restarted.restarted().tokens.unconfirmedRevocations.value.keys, mode)

                // Disconnect does not finish while it is shown, and does not call Twitch.
                val requests = server.requestCount
                restarted.disconnect(provider)
                advanceUntilIdle()
                assertEquals(requests, server.requestCount, mode)
                assertEquals(revocationUnconfirmedMessage(stored), restarted.messages.last(), mode)
                assertFalse(restarted.messages.any { it.startsWith("Disconnected from") || it.startsWith("Finished removing") }, mode)
                assertEquals(stored, restarted.tokens.tokensToRevoke(provider, stored.signInId), mode)
                assertEquals(newer ?: stored, restarted.tokens.getAccount(provider), mode)
                assertNotNull(restarted.row(provider), mode)

                assertTrue(restarted.tokens.acknowledgeUnconfirmedRevocation(provider, stored.signInId), mode)
                assertTrue(restarted.restarted().tokens.unconfirmedRevocations.value.isEmpty(), mode)
                server.enqueue(twitchJson(INVALID_TOKEN, 400))
                server.enqueue(twitchJson(INVALID_REFRESH_TOKEN, 400))
                restarted.disconnect(provider)
                advanceUntilIdle()
                repeat(2) { server.takeRequest() }
                if (newer != null) {
                    assertEquals("Finished removing an earlier Twitch sign-in", restarted.messages.last(), mode)
                    assertEquals(newer, restarted.tokens.getAccount(provider), mode)
                    assertTrue(restarted.row(provider)!!.enabled, mode)
                } else {
                    assertEquals("Disconnected from Twitch", restarted.messages.last(), mode)
                    assertNull(restarted.tokens.getAccount(provider), mode)
                    assertNull(restarted.row(provider), mode)
                }
                assertNull(restarted.tokens.tokensToRevoke(provider, stored.signInId), mode)
                assertNull(restarted.restarted().tokens.tokensToRevoke(provider, stored.signInId), mode)
            } finally {
                server.shutdown()
            }
        }
    }

    /**
     * Review thread 5079882095 (CodeRabbit, 2026-12-29): an earlier Twitch sign-in is being
     * disconnected beside another connected account, and a new sign-in of the earlier sign-in's
     * channel completes before or after that revocation finishes. When Twitch cannot confirm the
     * revocation and the new sign-in completed while it was in flight, the warning is stored for
     * that sign-in, named by its account, and shown again after a restart, beside the new account;
     * once acknowledged, the next Disconnect hands it over to the new account without calling
     * Twitch (review thread 5080381526), which could end the grant they share. When the new
     * sign-in completed after the outcome was recorded, it takes the earlier sign-in over with its
     * warning, as before. When the revocation succeeds, its renewed tokens are kept, revoked,
     * and nothing of the earlier sign-in is left. The new account and its destination stay.
     */
    @Test
    fun sameChannelSignInDuringATwitchRevocation_keepsItsOutcome() = flowTest {
        val provider = StreamingProvider.TWITCH
        for (signInFirst in listOf(true, false)) for (confirmed in listOf(false, true)) for (restart in listOf(false, true)) {
            val mode = "signInFirst=$signInFirst confirmed=$confirmed restart=$restart"
            val server = MockWebServer().apply { start() }
            try {
                var app = App(twitch = twitchClient(server))
                val earlier = ProviderAccount(provider, "earlier-access", "earlier-refresh", Long.MAX_VALUE, "streamer", "chan-x")
                app.connect(provider) { earlier }
                advanceUntilIdle()
                val other = app.signIn(provider)
                assertEquals(listOf(earlier.signInId), app.tokens.pendingRemovalsOf(provider).map { it.signInId }, mode)
                val again = ProviderAccount(provider, "again-access", "again-refresh", Long.MAX_VALUE, "streamer", "chan-x")
                if (!confirmed) {
                    // An earlier exchange of the earlier sign-in lost its renewed tokens.
                    assertTrue(app.tokens.beginRenewal(earlier), mode)
                }

                server.enqueue(twitchJson(INVALID_TOKEN, 400))
                if (confirmed) {
                    server.enqueue(twitchJson(REFRESHED_TOKEN, 200))
                    server.enqueue(MockResponse().setResponseCode(200))
                } else {
                    server.enqueue(twitchJson(INVALID_REFRESH_TOKEN, 400))
                }
                val connecting = app
                if (signInFirst) {
                    connecting.onBeginRenewal = {
                        connecting.onBeginRenewal = null
                        connecting.connect(provider) { again }.join()
                    }
                }
                app.disconnect(provider)
                advanceUntilIdle()
                if (!signInFirst) {
                    app.connect(provider) { again }
                    advanceUntilIdle()
                }
                repeat(if (confirmed) 3 else 2) { server.takeRequest() }
                assertEquals(again, app.tokens.getAccount(provider), mode)

                if (confirmed) {
                    assertEquals("Finished removing an earlier Twitch sign-in", app.messages.last { !it.startsWith("Connected to") }, mode)
                } else {
                    assertEquals(revocationUnconfirmedMessage(earlier), app.messages.last { !it.startsWith("Connected to") }, mode)
                }
                if (restart) app = app.restarted()

                assertEquals(again, app.tokens.getAccount(provider), mode)
                assertTrue(app.row(provider)!!.enabled, mode)
                assertEquals(other, app.tokens.tokensToRevoke(provider, other.signInId), mode)
                if (confirmed) {
                    assertNull(app.tokens.tokensToRevoke(provider, earlier.signInId), mode)
                    assertTrue(app.tokens.unconfirmedRevocations.value.isEmpty(), mode)
                    continue
                }
                if (!signInFirst) {
                    // The new sign-in landed once the outcome was recorded: it took the earlier
                    // sign-in over, with its warning, which still names the account.
                    val handedOver = UnconfirmedRevocation(provider, again.signInId, "streamer")
                    assertNull(app.tokens.tokensToRevoke(provider, earlier.signInId), mode)
                    assertEquals(mapOf(provider to listOf(handedOver)), app.tokens.unconfirmedRevocations.value, mode)
                    assertEquals(mapOf(provider to listOf(handedOver)), app.restarted().tokens.unconfirmedRevocations.value, mode)
                    assertTrue(app.tokens.acknowledgeUnconfirmedRevocation(provider, again.signInId), mode)
                    assertTrue(app.restarted().tokens.unconfirmedRevocations.value.isEmpty(), mode)
                    continue
                }
                val warning = UnconfirmedRevocation(provider, earlier.signInId, "streamer")
                assertEquals(mapOf(provider to listOf(warning)), app.tokens.unconfirmedRevocations.value, mode)
                assertEquals(mapOf(provider to listOf(warning)), app.restarted().tokens.unconfirmedRevocations.value, mode)
                assertEquals(earlier, app.tokens.tokensToRevoke(provider, earlier.signInId), mode)

                assertTrue(app.tokens.acknowledgeUnconfirmedRevocation(provider, earlier.signInId), mode)
                // Acknowledged, it is a pending removal of the connected account's channel, so the
                // next Disconnect hands it over to that account without calling Twitch, which
                // could end the grant they share (review thread 5080381526).
                val requests = server.requestCount
                app.disconnect(provider)
                advanceUntilIdle()
                assertEquals(requests, server.requestCount, mode)
                assertEquals("Finished removing an earlier Twitch sign-in", app.messages.last(), mode)
                assertEquals(again, app.tokens.getAccount(provider), mode)
                assertTrue(app.row(provider)!!.enabled, mode)
                assertNull(app.restarted().tokens.tokensToRevoke(provider, earlier.signInId), mode)
            } finally {
                server.shutdown()
            }
        }
    }

    /**
     * A Twitch Disconnect renews the rejected tokens of the account and keeps them, a new sign-in
     * of its channel lands, and Disconnect is pressed again before the renewed tokens are revoked.
     * That second Disconnect, which finishes the earlier sign-in's removal beside the new account,
     * says the removal is still in progress, makes no request and removes nothing, so the renewed
     * tokens stay stored for the revocation in flight. Once that revokes them, nothing of the
     * earlier sign-in is left, and the new account and its destination stay.
     */
    @Test
    fun secondDisconnectDuringATwitchRevocation_keepsTheRenewedTokensUntilItEnds() = flowTest {
        val provider = StreamingProvider.TWITCH
        val server = MockWebServer().apply { start() }
        try {
            val app = App(twitch = twitchClient(server))
            val earlier = ProviderAccount(provider, "earlier-access", "earlier-refresh", Long.MAX_VALUE, "streamer", "chan-x")
            app.connect(provider) { earlier }
            advanceUntilIdle()
            assertEquals(earlier, app.tokens.getAccount(provider))
            val again = ProviderAccount(provider, "again-access", "again-refresh", Long.MAX_VALUE, "streamer", "chan-x")
            val renewed = earlier.copy(
                accessToken = "new-access-token",
                refreshToken = "new-refresh-token",
                expiresAtMs = 1_000L + 3_600_000L,
            )
            server.enqueue(twitchJson(INVALID_TOKEN, 400))
            server.enqueue(twitchJson(REFRESHED_TOKEN, 200))
            server.enqueue(MockResponse().setResponseCode(200))
            // Not used unless a second revocation is made.
            server.enqueue(MockResponse().setResponseCode(200))

            var requestsAtSecond = -1
            var storedAtSecond: ProviderAccount? = null
            app.afterKeep = {
                app.afterKeep = null
                app.connect(provider) { again }.join()
                val requests = server.requestCount
                assertNotNull(app.disconnect(provider)).join()
                requestsAtSecond = server.requestCount - requests
                storedAtSecond = app.tokens.pendingTokensToRevoke(provider, earlier.signInId)
            }
            app.disconnect(provider)
            advanceUntilIdle()

            assertEquals(0, requestsAtSecond)
            assertEquals(renewed, storedAtSecond)
            assertEquals(
                listOf(
                    "Removing this Twitch sign-in is still in progress.",
                    "Twitch was connected again during disconnection. The new connection was kept.",
                ),
                app.messages.takeLast(2),
            )
            assertFalse(app.messages.any { it.startsWith("Disconnected from") || it.startsWith("Finished removing") })
            assertEquals(
                listOf(revokeBody(earlier.accessToken), refreshBody(earlier.refreshToken!!), revokeBody("new-access-token")),
                List(3) { server.takeRequest().body.readUtf8() },
            )
            assertEquals(3, server.requestCount)
            for (now in listOf(app, app.restarted())) {
                assertEquals(again, now.tokens.getAccount(provider))
                assertTrue(now.row(provider)!!.enabled)
                assertNull(now.tokens.tokensToRevoke(provider, earlier.signInId))
                assertTrue(now.tokens.pendingRemovals.value.isEmpty())
            }
        } finally {
            server.shutdown()
        }
    }

    /**
     * Review thread 5080381526 (CodeRabbit, 817b7d0): an earlier sign-in is being disconnected
     * beside another connected account, and a new sign-in of its channel completes while that
     * revocation is in flight. The revocation then fails and the handover owed to the new sign-in
     * is not stored, because its write fails or because the Disconnect is cancelled before it, with
     * or without a restart in between. The next Disconnect hands the earlier sign-in over instead
     * of revoking it, so no revocation request is made for the grant the new account shares; when
     * that write fails too, it revokes nothing, keeps everything and says so. The new account,
     * its destination and the other pending removal stay. Both providers.
     */
    @Test
    fun owedHandOverAfterAFailedOrCancelledRevocation_isRetriedInsteadOfRevoking() = flowTest {
        for (provider in StreamingProvider.entries) for (cancelled in listOf(false, true)) for (restart in listOf(false, true)) {
            val mode = "${provider.name} cancelled=$cancelled restart=$restart"
            var app = App()
            val earlier = ProviderAccount(provider, "earlier-access", "earlier-refresh", Long.MAX_VALUE, "streamer", "chan-x")
            app.connect(provider) { earlier }
            advanceUntilIdle()
            val other = app.signIn(provider)
            assertEquals(listOf(earlier.signInId), app.tokens.pendingRemovalsOf(provider).map { it.signInId }, mode)

            val gate = CompletableDeferred<Boolean>()
            app.revocation = gate
            val disconnecting = assertNotNull(app.disconnect(provider), mode)
            advanceUntilIdle()
            assertEquals(listOf(earlier), app.revoked, mode)
            val again = ProviderAccount(provider, "again-access", "again-refresh", Long.MAX_VALUE, "streamer", "chan-x")
            app.connect(provider) { again }
            advanceUntilIdle()
            assertEquals(again, app.tokens.getAccount(provider), mode)
            assertEquals(earlier, app.tokens.pendingTokensToRevoke(provider, earlier.signInId), mode)

            if (cancelled) {
                disconnecting.cancel()
            } else {
                // The revocation fails, and storing the handover fails.
                app.disk.commitsToFail = 1
                gate.complete(false)
            }
            advanceUntilIdle()
            assertEquals(earlier, app.tokens.pendingTokensToRevoke(provider, earlier.signInId), mode)
            if (restart) app = app.restarted()
            assertEquals(again, app.tokens.getAccount(provider), mode)
            assertEquals(earlier, app.tokens.pendingTokensToRevoke(provider, earlier.signInId), mode)

            // The next Disconnect would revoke successfully; its handover's write fails first.
            app.revoked.clear()
            app.revocation = null
            app.disk.commitsToFail = 1
            app.disconnect(provider)
            advanceUntilIdle()
            assertTrue(app.revoked.isEmpty(), "$mode revoked ${app.revoked}")
            assertEquals(handOverNotSavedMessage(provider), app.messages.last(), mode)
            assertEquals(earlier, app.tokens.pendingTokensToRevoke(provider, earlier.signInId), mode)
            assertEquals(earlier, app.restarted().tokens.pendingTokensToRevoke(provider, earlier.signInId), mode)

            app.disconnect(provider)
            advanceUntilIdle()
            assertTrue(app.revoked.isEmpty(), "$mode revoked ${app.revoked}")
            assertEquals("Finished removing an earlier ${provider.displayName} sign-in", app.messages.last(), mode)
            for (now in listOf(app, app.restarted())) {
                assertNull(now.tokens.tokensToRevoke(provider, earlier.signInId), mode)
                assertEquals(again, now.tokens.getAccount(provider), mode)
                assertTrue(now.row(provider)!!.enabled, mode)
                assertEquals(other, now.tokens.pendingTokensToRevoke(provider, other.signInId), mode)
            }
        }
    }

    /**
     * Review thread 5080875523 (CodeRabbit, ee1286b): Disconnect of the account, or of an earlier
     * sign-in beside another account, selects the tokens to revoke, and a sign-in of the same
     * channel commits on another thread right then, before the revocation is recorded as started.
     * That commit waits and is ordered after it, so the sign-in being revoked is still stored when
     * its revocation request is made, never already handed over to the new account whose grant its
     * tokens may share; its outcome is then recorded for it: removed once revoked, handed over
     * when the revocation fails. The new account stays, also after a restart. Both providers.
     */
    @Test
    fun sameChannelSignInAtTheRevocationStart_neverTakesOverTheSignInBeingRevoked() = flowTest {
        for (provider in StreamingProvider.entries) for (earlier in listOf(false, true)) for (revokes in listOf(true, false)) {
            val mode = "${provider.name} earlier=$earlier revokes=$revokes"
            val app = App(ioDispatcher = Dispatchers.Unconfined)
            val target = ProviderAccount(provider, "target-access", "target-refresh", Long.MAX_VALUE, "streamer", "chan-x")
            app.connect(provider) { target }
            advanceUntilIdle()
            val other = if (earlier) app.signIn(provider) else null
            val again = ProviderAccount(provider, "again-access", "again-refresh", Long.MAX_VALUE, "streamer", "chan-x")

            var signIn: Thread? = null
            var signInState: Thread.State? = null
            app.tokens.afterRevocationSelected = { _, selected ->
                if (selected == target.signInId) {
                    app.tokens.afterRevocationSelected = { _, _ -> }
                    // The new sign-in's commit, as it runs off the main thread.
                    signIn = Thread { runBlocking { app.tokens.saveNewSignIn(again) } }.apply { start() }
                    signInState = awaitBlockedOrDone(signIn!!)
                }
            }
            val gate = CompletableDeferred<Boolean>()
            app.revocation = gate
            var storedAtRevocation: ProviderAccount? = null
            val disconnect = startProviderDisconnect(app.vm, app.tokens, provider) { account ->
                app.revoked += account
                storedAtRevocation = app.tokens.stateOf(provider).record(account.signInId)?.account
                gate.await()
            }
            assertNotNull(disconnect, mode)
            advanceUntilIdle()
            signIn!!.join(5_000)

            assertEquals(listOf(target), app.revoked, mode)
            assertEquals(target, storedAtRevocation, "$mode: revoked a sign-in already handed over to the new account")
            assertEquals(Thread.State.BLOCKED, signInState, "$mode: a sign-in committed between the selection and the start of the revocation")
            assertEquals(again, app.tokens.getAccount(provider), mode)

            gate.complete(revokes)
            advanceUntilIdle()
            val expected = when {
                !revokes -> "Could not revoke ${provider.displayName} access. Check your connection and try again."
                earlier -> "Finished removing an earlier ${provider.displayName} sign-in"
                else -> "${provider.displayName} was connected again during disconnection. The new connection was kept."
            }
            assertEquals(expected, app.messages.last(), mode)
            for (now in listOf(app, app.restarted())) {
                assertEquals(again, now.tokens.getAccount(provider), mode)
                // Removed once revoked; handed over to the new sign-in of its channel otherwise.
                assertNull(now.tokens.tokensToRevoke(provider, target.signInId), mode)
                if (other != null) assertEquals(other, now.tokens.pendingTokensToRevoke(provider, other.signInId), mode)
            }
            assertTrue(app.restarted().row(provider)!!.enabled, mode)
        }
    }

    /**
     * Review thread 5074887484 (CodeRabbit, 2026-12-29): a Connect pressed on another thread after
     * a save's change was reduced and checked, before its final attempt check and commit, waits
     * for the commit, so it is ordered after it: the saved sign-in is stored and shown, and the
     * newer sign-in replaces it when it completes. Both providers, with and without an account.
     */
    @Test
    fun connectPressedAfterReduceBeforeCommit_isOrderedAfterTheCommit() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (withEarlier in listOf(true, false)) {
                val app = App()
                if (withEarlier) app.signIn(provider)
                var newerAttempt: String? = null
                var pressState: Thread.State? = null
                var press: Thread? = null
                val saved = account(provider)
                app.tokens.afterChange = {
                    app.tokens.afterChange = {}
                    press = Thread { newerAttempt = app.vm.beginProviderSignIn(provider) }.apply { start() }
                    pressState = awaitBlockedOrDone(press!!)
                }
                app.connect(provider) { saved }
                advanceUntilIdle()
                app.tokens.afterChange = {}
                press!!.join(5_000)

                assertEquals(Thread.State.BLOCKED, pressState, "${provider.name}: Connect ran between reduce and commit")
                val newerId = assertNotNull(newerAttempt)
                assertTrue(app.vm.isCurrentSignIn(provider, newerId))
                assertEquals(saved, app.tokens.getAccount(provider))
                assertEquals(saved, app.restarted().tokens.getAccount(provider))

                val newer = account(provider)
                app.vm.completeProviderSignIn(provider, newerId, { newer }, app.tokens::saveNewSignIn)
                advanceUntilIdle()
                assertEquals(newer, app.tokens.getAccount(provider))
                assertTrue(app.row(provider)!!.enabled)
                assertEquals("Connected to ${provider.displayName}", app.messages.last())
                assertEquals(newer, app.restarted().tokens.getAccount(provider))
            }
        }
    }

    /**
     * Review thread 5078426419 (CodeRabbit, 2026-12-29): while an earlier sign-in's removal is
     * finished beside the account, that sign-in is never accepted as the account again, during its
     * revocation or after it, and Go Live is not held for the account it leaves alone. Both
     * providers.
     */
    @Test
    fun earlierRemoval_neverAcceptsTheSignInItRevokes() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val earlier = app.signIn(provider)
            val account = app.signIn(provider)
            assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), app.tokens.pendingRemovalsOf(provider))
            val revocation = CompletableDeferred<Boolean>()
            app.revocation = revocation
            assertNotNull(app.disconnect(provider))
            app.revocation = null
            advanceUntilIdle()

            // A late save of the earlier sign-in during its revocation.
            app.connect(provider) { earlier }
            advanceUntilIdle()
            assertEquals(account, app.tokens.getAccount(provider))
            assertNull(app.vm.validateForStreaming())

            revocation.complete(true)
            advanceUntilIdle()
            assertEquals("Finished removing an earlier ${provider.displayName} sign-in", app.messages.last())
            assertTrue(app.tokens.pendingRemovalsOf(provider).isEmpty())

            // And after it.
            app.connect(provider) { earlier }
            advanceUntilIdle()
            assertEquals(account, app.tokens.getAccount(provider))
            assertEquals(account, app.restarted().tokens.getAccount(provider))
            assertTrue(app.row(provider)!!.enabled)
            assertNull(app.vm.validateForStreaming())
        }
    }

    /**
     * Model-based test of the whole flow as MainActivity wires it, for both providers: each seed
     * runs a random sequence of Connects whose sign-in completes at once, late or with an error,
     * Disconnects whose revocation finishes later or fails, switch changes, Go Live and stop,
     * restarts, and failed storage commits. After every step it checks that the session's
     * destination list never changes while a session runs (invariant 4), that a destination is
     * shown, and used by Go Live, only for a provider whose sign-in is the account (2), that a
     * restored destination follows only its own sign-in's switch (5), and that a restart shows the
     * same accounts (6). [TokenStoreModelTest] checks the stored state itself.
     */
    @Test
    fun randomInterleavings_keepTheFlowInvariants() = flowTest {
        for (seed in 0 until FLOW_SEEDS) {
            val random = kotlin.random.Random(seed)
            var app = App(manual = listOf(manualDestination()))
            val lateSignIns = mutableListOf<Pair<StreamingProvider, CompletableDeferred<ProviderAccount>>>()
            val revocations = mutableListOf<Pair<StreamingProvider, CompletableDeferred<Boolean>>>()
            var sessionList: List<Destination>? = null
            val trace = mutableListOf<String>()
            fun fail(message: String): Nothing =
                throw AssertionError("seed $seed: $message\n" + trace.takeLast(12).joinToString("\n"))

            repeat(FLOW_STEPS) { step ->
                val provider = StreamingProvider.entries[random.nextInt(2)]
                val locked = app.vm.streamState.value.locksConfiguration
                if (random.nextInt(8) == 0) app.disk.commitsToFail = 1 + random.nextInt(2)
                when (random.nextInt(10)) {
                    0, 1 -> {
                        trace += "$step connect ${provider.name}"
                        when (random.nextInt(3)) {
                            0 -> app.signIn(provider, expectStored = false)
                            1 -> CompletableDeferred<ProviderAccount>().also { late ->
                                lateSignIns += provider to late
                                app.connect(provider) { late.await() }
                            }
                            else -> app.connect(provider) { throw IOException("denied") }
                        }
                    }
                    2 -> lateSignIns.removeFirstOrNull()?.let { (p, late) ->
                        trace += "$step late sign-in ${p.name}"
                        if (random.nextBoolean()) late.complete(account(p)) else late.completeExceptionally(IOException("late"))
                    }
                    3 -> if (revocations.none { it.first == provider }) {
                        if (provider == StreamingProvider.TWITCH && random.nextInt(4) == 0) {
                            // Twitch could not confirm the revocation.
                            app.revokeError = TwitchRevocationUnconfirmedException()
                            if (app.disconnect(provider) != null) trace += "$step disconnect ${provider.name} unconfirmed"
                            app.revokeError = null
                        } else {
                            val revocation = CompletableDeferred<Boolean>()
                            app.revocation = revocation
                            if (app.disconnect(provider) != null) {
                                revocations += provider to revocation
                                trace += "$step disconnect ${provider.name}"
                            }
                            app.revocation = null
                        }
                    }
                    4 -> revocations.removeFirstOrNull()?.let { (p, revocation) ->
                        trace += "$step revocation ${p.name} done"
                        revocation.complete(random.nextInt(4) != 0)
                    }
                    5 -> if (!locked && app.row(provider) != null) {
                        trace += "$step toggle ${provider.name}"
                        app.toggle(provider)
                    }
                    6 -> if (!locked && app.vm.validateForStreaming() == null && app.vm.beginPreparing()) {
                        trace += "$step go live"
                        for (p in StreamingProvider.entries) {
                            if (app.row(p)?.enabled == true) {
                                // Go Live takes the credentials of the sign-in the destination showed.
                                val account = app.tokens.getAccount(p) ?: fail("${p.name} enabled without an account")
                                runCatching { app.vm.accountForPreparation(p, account) }
                                    .onFailure { fail("${p.name} account is not the one its destination showed") }
                            }
                        }
                        app.vm.onConnectionSuccess()
                        sessionList = app.vm.destinationRepository.destinations.value
                    }
                    9 -> if (provider in app.tokens.unconfirmedRevocations.value && random.nextBoolean()) {
                        val marks = app.tokens.unconfirmedRevocations.value.getValue(provider)
                        val acknowledged = marks[random.nextInt(marks.size)]
                        trace += "$step acknowledge ${provider.name} ${acknowledged.signInId}"
                        app.scope.launch { app.tokens.acknowledgeUnconfirmedRevocation(provider, acknowledged.signInId) }
                    } else {
                        trace += "$step idle"
                    }
                    7 -> if (locked) {
                        trace += "$step stop"
                        app.vm.stopStreaming()
                        sessionList = null
                    }
                    8 -> if (!locked) {
                        trace += "$step restart"
                        val before = StreamingProvider.entries.associateWith { app.tokens.getAccount(it) }
                        val unconfirmedBefore = app.tokens.unconfirmedRevocations.value
                        app.disk.commitsToFail = 0
                        app = app.restarted()
                        lateSignIns.clear()
                        revocations.clear()
                        if (app.tokens.unconfirmedRevocations.value != unconfirmedBefore) fail("unconfirmed revocations lost on restart")
                        for (p in StreamingProvider.entries) {
                            if (app.tokens.getAccount(p) != before[p]) fail("${p.name} restarted with another account")
                            val row = app.row(p)
                            if ((row != null) != (before[p] != null)) fail("${p.name} destination after restart")
                            val switch = app.tokens.stateOf(p).accountSwitch
                            if (row != null && row.enabled != (switch?.enabled ?: true)) fail("${p.name} restored switch")
                        }
                    }
                    else -> trace += "$step idle"
                }
                val unconfirmed = app.tokens.unconfirmedRevocations.value
                val reported = app.messages.size
                advanceUntilIdle()
                app.disk.commitsToFail = 0
                // No Disconnect finishes for a provider whose unconfirmed revocation was shown.
                for (p in unconfirmed.keys) {
                    val finished = app.messages.drop(reported).any {
                        it == "Disconnected from ${p.displayName}" || it == "Finished removing an earlier ${p.displayName} sign-in"
                    }
                    if (finished && p in app.tokens.unconfirmedRevocations.value) fail("${p.name} disconnect finished while unconfirmed")
                }

                val session = sessionList
                if (app.vm.streamState.value.locksConfiguration) {
                    if (session != null && app.vm.destinationRepository.destinations.value != session) {
                        fail("the session's destination list changed")
                    }
                } else {
                    for (p in StreamingProvider.entries) {
                        val disconnecting = revocations.any { it.first == p }
                        if (!disconnecting && app.row(p) != null && app.tokens.getAccount(p) == null) {
                            fail("${p.name} destination shown without an account")
                        }
                    }
                }
            }
            // Finish what is left, so no work outlives the seed.
            lateSignIns.forEach { it.second.cancel() }
            revocations.forEach { it.second.complete(false) }
            advanceUntilIdle()
        }
    }

    private fun twitchClient(server: MockWebServer): TwitchDeviceAuthClient {
        val baseUrl = server.url("/").toString().removeSuffix("/")
        return TwitchDeviceAuthClient(nowMs = { 1_000L }, identityBaseUrl = baseUrl, helixBaseUrl = baseUrl)
    }

    private fun twitchJson(body: String, code: Int) = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun revokeBody(accessToken: String) = "client_id=$TWITCH_CLIENT_ID&token=$accessToken"

    private fun refreshBody(refreshToken: String) =
        "client_id=$TWITCH_CLIENT_ID&grant_type=refresh_token&refresh_token=$refreshToken"

    private fun deviceCode(userCode: String) = TwitchDeviceAuthorization(
        deviceCode = "device-$userCode",
        userCode = userCode,
        verificationUri = "https://www.twitch.tv/activate",
        expiresInSeconds = 1800,
        intervalSeconds = 0,
    )

    private fun flowTest(body: suspend TestScope.() -> Unit) = runTest(scheduler) { body() }

    private var lastAccount = 0

    private fun account(provider: StreamingProvider): ProviderAccount {
        val n = ++lastAccount
        return ProviderAccount(provider, "access-$n", "refresh-$n", Long.MAX_VALUE, "user-$n", "channel-$n")
    }

    private fun manualDestination() = Destination(
        id = "manual",
        name = "Manual",
        rtmpUrl = "rtmp://example.com/live",
        streamKey = "manual-key",
    )

    /**
     * One process: the account store, the view model and the switch settings, wired as
     * MainActivity wires them. [restarted] is a new process reading only what reached disk.
     */
    private inner class App(
        val disk: FakeTokenStorage = FakeTokenStorage(),
        val manual: List<Destination> = emptyList(),
        /** Revokes Twitch sign-ins over HTTP as MainActivity does, instead of the gated stand-in. */
        val twitch: TwitchDeviceAuthClient? = null,
        failReads: Boolean = false,
        /** Where the store's writes run; [Dispatchers.Unconfined] lets another thread write. */
        ioDispatcher: CoroutineDispatcher = StandardTestDispatcher(scheduler),
    ) {
        val tokens = TokenManager(disk, ioDispatcher, SilentTokenLog)
        val settings = FlowSettings(tokens).also { it.failReads = failReads }
        val vm = StreamViewModel(providerSettings = settings).apply {
            attachAccounts { tokens.getAccount(it)?.signInId }
            orderSignInAttempts { tokens.withTransitionsOrdered(it) }
        }
        val messages = mutableListOf<String>()
        val revoked = mutableListOf<ProviderAccount>()
        var revocation: CompletableDeferred<Boolean>? = null
        var revokeError: Throwable? = null
        /** Holds a Twitch revocation after its refresh renewed the tokens, before they are kept. */
        var beforeKeep: CompletableDeferred<Unit>? = null
        /** Runs right before renewed Twitch tokens are kept. */
        var onKeep: (() -> Unit)? = null
        /** Runs once renewed Twitch tokens were kept, before they are revoked. */
        var afterKeep: (suspend () -> Unit)? = null
        /** Runs once a Twitch revocation recorded that it exchanges the refresh token, before it does. */
        var onBeginRenewal: (suspend () -> Unit)? = null

        val scope = CoroutineScope(StandardTestDispatcher(scheduler) + SupervisorJob())

        init {
            scope.launch { vm.destinationMessages.collect { messages += it } }
            scope.launch { vm.restoreDestinations(manual, tokens.accountsLoadedSuccessfully) }
            scheduler.advanceUntilIdle()
        }

        /** Presses Connect, then hands the sign-in result to the view model. */
        fun connect(provider: StreamingProvider, resolve: suspend () -> ProviderAccount): Job =
            vm.completeProviderSignIn(
                provider,
                vm.beginProviderSignIn(provider),
                resolveAccount = { resolve() },
                saveAccount = tokens::saveNewSignIn,
            )

        /** Connects a new sign-in of [provider] and waits for it. */
        fun signIn(provider: StreamingProvider, expectStored: Boolean = true): ProviderAccount {
            val account = account(provider)
            connect(provider) { account }
            scheduler.advanceUntilIdle()
            if (expectStored) assertEquals(account, tokens.getAccount(provider))
            return account
        }

        /** Presses Disconnect, revoking as MainActivity does; [revocation], as set now, gates it. */
        fun disconnect(provider: StreamingProvider): Job? {
            val gate = revocation
            val error = revokeError
            return startProviderDisconnect(vm, tokens, provider) { account ->
                revoked += account
                val client = twitch
                if (client != null && provider == StreamingProvider.TWITCH) {
                    try {
                        client.revokeAccount(
                            TWITCH_CLIENT_ID,
                            account,
                            keepRotated = { rotated ->
                                beforeKeep?.await()
                                onKeep?.invoke()
                                tokens.retainRotatedTokens(rotated).also { afterKeep?.invoke() }
                            },
                            beginRenewal = { renewing ->
                                tokens.beginRenewal(renewing).also { onBeginRenewal?.invoke() }
                            },
                            renewalMayBeLost = tokens.renewalUnconfirmed(account.provider, account.signInId),
                        )
                        true
                    } catch (e: TwitchRevocationUnconfirmedException) {
                        throw e
                    } catch (_: TwitchAuthException) {
                        false
                    }
                } else {
                    error?.let { throw it }
                    gate?.await() ?: true
                }
            }
        }

        fun toggle(provider: StreamingProvider) {
            vm.toggleDestination(assertNotNull(row(provider)).id)
            scheduler.advanceUntilIdle()
        }

        fun row(provider: StreamingProvider): Destination? =
            vm.destinationRepository.destinations.value.firstOrNull {
                it.type == when (provider) {
                    StreamingProvider.YOUTUBE -> DestinationType.YOUTUBE_OAUTH
                    StreamingProvider.TWITCH -> DestinationType.TWITCH_OAUTH
                }
            }

        /** Messages after the sign-in of [account] reported its connection. */
        fun messagesSince(account: ProviderAccount): List<String> =
            messages.drop(messages.indexOf("Connected to ${account.provider.displayName}") + 1)

        fun restarted(failReads: Boolean = false) = App(
            disk = disk.restarted(),
            manual = manual,
            twitch = twitch,
            failReads = failReads,
        )
    }

    /**
     * The destination switches as MainActivity wires them, stored in each provider's account
     * state; [saved] is what is stored. Reads and switch writes can be made to fail.
     */
    private class FlowSettings(private val tokens: TokenManager) : ProviderDestinationSettings {
        private val switches = tokens.destinationSwitches()
        var failReads = false
        var failWrites = false

        val saved: Map<StreamingProvider, ProviderChoice>
            get() = StreamingProvider.entries.mapNotNull { provider ->
                tokens.stateOf(provider).switch?.let { provider to ProviderChoice(it.signInId, it.enabled) }
            }.toMap()

        override suspend fun loadEnabled(): Map<StreamingProvider, ProviderChoice> {
            if (failReads) throw IOException("Test read error")
            return switches.loadEnabled()
        }

        override suspend fun setEnabled(provider: StreamingProvider, signInId: String, enabled: Boolean) {
            if (failWrites) throw IOException("Test write error")
            switches.setEnabled(provider, signInId, enabled)
        }

        override suspend fun clearEnabled(provider: StreamingProvider) = switches.clearEnabled(provider)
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

    private companion object {
        const val FLOW_SEEDS = 60
        const val FLOW_STEPS = 40
        const val TWITCH_CLIENT_ID = "public-client"
        const val INVALID_TOKEN = """{"status":400,"message":"Invalid token"}"""
        const val INVALID_REFRESH_TOKEN = """{"status":400,"message":"Invalid refresh token"}"""
        const val REFRESHED_TOKEN =
            """{"access_token":"new-access-token","expires_in":3600,"refresh_token":"new-refresh-token"}"""
    }
}
