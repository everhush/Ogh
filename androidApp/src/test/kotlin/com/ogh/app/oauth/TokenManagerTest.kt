package com.ogh.app.oauth

import com.ogh.app.data.ProviderChoice
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.UnconfirmedRevocation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TokenManagerTest {

    private val youtube = StreamingProvider.YOUTUBE
    private val twitch = StreamingProvider.TWITCH

    /** Review thread 5069106984: the whole state, sign-in ID included, is on disk once saved. */
    @Test
    fun savedSignIn_isDurableAndSurvivesRestart() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val account = ProviderAccount(youtube, "access", "refresh", 1L, "Channel", "UC1")

        assertTrue(tokens.saveNewSignIn(account))

        assertEquals(account, tokens.getAccount(youtube))
        assertEquals(account, tokenManager(disk.restarted()).getAccount(youtube))
        assertEquals(setOf("provider_state_YOUTUBE"), disk.restarted().keys())
    }

    /**
     * Review thread 5069106984: Android applies a failed commit in memory and the next commit
     * writes it. A failed write leaves the previous state, also once a later write of another
     * provider commits, and also when it throws.
     */
    @Test
    fun failedWrite_leavesThePreviousStateEvenWhenALaterCommitWritesMemory() = runTest {
        for (mode in listOf("fails", "fails twice", "throws")) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val earlier = ProviderAccount(twitch, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(earlier))

            when (mode) {
                "fails" -> disk.commitsToFail = 1
                "fails twice" -> disk.commitsToFail = 2
                "throws" -> disk.writesToThrow = 1
            }
            assertFalse(tokens.saveNewSignIn(ProviderAccount(twitch, "a2", "r2", 1L)), mode)
            assertEquals(earlier, tokens.getAccount(twitch), mode)
            assertTrue(tokens.pendingRemovalsOf(twitch).isEmpty(), mode)

            val other = ProviderAccount(youtube, "y1", "yr1", 1L)
            assertTrue(tokens.saveNewSignIn(other), mode)
            val restarted = tokenManager(disk.restarted())
            assertEquals(earlier, restarted.getAccount(twitch), mode)
            assertTrue(restarted.pendingRemovalsOf(twitch).isEmpty(), mode)
            assertEquals(other, restarted.getAccount(youtube), mode)
        }
    }

    /**
     * Review threads 5078426431 and 5078426444: when a write fails and writing the previous state
     * back throws, either state may reach disk. The state that is safe either way is published
     * and written with the next commit: no account unless both agree, and every sign-in of either
     * kept as a pending removal, so nothing unrevoked is dropped and nothing uncertain is used.
     */
    @Test
    fun failedWriteWhoseRestoreThrows_publishesTheStateSafeEitherWay() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val earlier = ProviderAccount(provider, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(earlier))

            disk.commitsToFail = 1
            disk.beforeCommit = { disk.beforeCommit = null; disk.writesToThrow = 1 }
            val signIn = ProviderAccount(provider, "a2", "r2", 1L)
            assertFalse(tokens.saveNewSignIn(signIn))

            val expected = setOf(PendingRemoval(earlier.signInId, earlier), PendingRemoval(signIn.signInId, signIn))
            assertNull(tokens.getAccount(provider))
            assertEquals(expected, tokens.pendingRemovalsOf(provider).toSet())
            assertTrue(tokens.hasUncertainState)

            val other = StreamingProvider.entries.first { it != provider }
            assertTrue(tokens.saveNewSignIn(ProviderAccount(other, "o", "or", 1L)))
            assertFalse(tokens.hasUncertainState)
            val restartedDisk = disk.restarted()
            val restarted = tokenManager(restartedDisk)
            assertNull(restarted.getAccount(provider))
            assertEquals(expected, restarted.pendingRemovalsOf(provider).toSet())

            assertTrue(restarted.removeIfSameSignIn(provider, signIn.signInId))
            assertTrue(restarted.removeIfSameSignIn(provider, earlier.signInId))
            assertTrue(tokenManager(restartedDisk.restarted()).pendingRemovalsOf(provider).isEmpty())
        }
    }

    /**
     * A new sign-in replaces the account in one commit; the earlier account, which nobody revoked,
     * stays a pending removal holding its tokens until it is disconnected, and its switch no
     * longer applies.
     */
    @Test
    fun replacement_keepsTheEarlierAccountAsAPendingRemoval() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(twitch, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))
        tokens.destinationSwitches().setEnabled(twitch, earlier.signInId, false)

        val next = ProviderAccount(twitch, "a2", "r2", 1L)
        assertTrue(tokens.saveNewSignIn(next))

        assertEquals(next, tokens.getAccount(twitch))
        assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), tokens.pendingRemovalsOf(twitch))
        assertTrue(tokens.destinationSwitches().loadEnabled().isEmpty())
        val restarted = tokenManager(disk.restarted())
        assertEquals(next, restarted.getAccount(twitch))
        assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), restarted.pendingRemovalsOf(twitch))
    }

    /** A sign-in superseded before its commit is never stored. */
    @Test
    fun supersededSignIn_isNeverStored() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(youtube, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))

        assertFalse(tokens.saveNewSignIn(ProviderAccount(youtube, "a2", "r2", 1L)) { false })

        assertEquals(earlier, tokens.getAccount(youtube))
        assertTrue(tokens.pendingRemovalsOf(youtube).isEmpty())
        assertEquals(earlier, tokenManager(disk.restarted()).getAccount(youtube))
    }

    /** Review architecture finding: a late refresh must not overwrite a newer sign-in. */
    @Test
    fun lateRefreshOfReplacedSignIn_isRejected() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val old = ProviderAccount(twitch, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(old))
        val newer = ProviderAccount(twitch, "a2", "r2", 1L)
        assertTrue(tokens.saveNewSignIn(newer))

        assertFalse(tokens.replaceIfSameSignIn(old.copy(accessToken = "a1-refreshed", refreshToken = "r1-rotated")))
        assertEquals(newer, tokens.getAccount(twitch))
        assertEquals(old, tokens.tokensToRevoke(twitch, old.signInId))

        val refreshed = newer.copy(accessToken = "a2-refreshed", refreshToken = "r2-rotated", expiresAtMs = 2L)
        assertTrue(tokens.replaceIfSameSignIn(refreshed))
        assertEquals(refreshed, tokenManager(disk.restarted()).getAccount(twitch))
    }

    @Test
    fun removal_isDurableAndKeepsANewerSignIn() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val old = ProviderAccount(youtube, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(old))
        val newer = ProviderAccount(youtube, "a2", "r2", 1L)
        assertTrue(tokens.saveNewSignIn(newer))

        assertTrue(tokens.removeIfSameSignIn(youtube, old.signInId))
        assertEquals(newer, tokens.getAccount(youtube))
        assertTrue(tokens.removeIfSameSignIn(youtube, newer.signInId))
        assertNull(tokens.getAccount(youtube))
        assertTrue(tokenManager(disk.restarted()).stateOf(youtube).signIns.isEmpty())
        // Nothing of an unknown sign-in is stored once no account is.
        assertTrue(tokens.removeIfSameSignIn(youtube, "unknown"))
    }

    /** A removal is reported only once it is on disk, so the caller keeps the saved switch otherwise. */
    @Test
    fun removalThatCannotBeCommitted_isNotReportedAsDone() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val account = ProviderAccount(youtube, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(account))
        tokens.destinationSwitches().setEnabled(youtube, account.signInId, false)

        disk.commitsToFail = 2
        assertFalse(tokens.removeIfSameSignIn(youtube, account.signInId))
        assertEquals(account, tokens.getAccount(youtube))
        assertEquals(account, tokenManager(disk.restarted()).getAccount(youtube))
        assertEquals(ProviderChoice(account.signInId, false), tokens.destinationSwitches().loadEnabled()[youtube])

        assertTrue(tokens.removeIfSameSignIn(youtube, account.signInId))
        assertNull(tokens.getAccount(youtube))
        assertTrue(tokens.destinationSwitches().loadEnabled().isEmpty())
        assertNull(tokenManager(disk.restarted()).getAccount(youtube))
    }

    /**
     * Review thread 5078426431: finishing an earlier sign-in's removal changes only that sign-in.
     * When its write fails, also twice, the account stays the account in this process and after
     * a restart, and the earlier sign-in stays retryable. It never removes the account itself.
     */
    @Test
    fun earlierSignInRemoval_neverTouchesTheAccount() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val earlier = ProviderAccount(provider, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(earlier))
            val account = ProviderAccount(provider, "a2", "r2", 1L)
            assertTrue(tokens.saveNewSignIn(account))

            disk.commitsToFail = 2
            assertFalse(tokens.forgetRevokedPending(provider, earlier.signInId))
            assertEquals(account, tokens.getAccount(provider))
            assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), tokens.pendingRemovalsOf(provider))
            val restarted = tokenManager(disk.restarted())
            assertEquals(account, restarted.getAccount(provider))
            assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), restarted.pendingRemovalsOf(provider))

            assertFalse(tokens.forgetRevokedPending(provider, account.signInId))
            assertNull(tokens.pendingTokensToRevoke(provider, account.signInId))
            assertTrue(tokens.forgetRevokedPending(provider, earlier.signInId))
            assertEquals(account, tokens.getAccount(provider))
            val clean = tokenManager(disk.restarted())
            assertEquals(account, clean.getAccount(provider))
            assertTrue(clean.pendingRemovalsOf(provider).isEmpty())
        }
    }

    /**
     * Review thread 5078426454: a stored state that cannot be read is kept as it is, its provider
     * lists an unreadable unfinished removal, and nothing overwrites it; once it can be read
     * again, everything in it is back.
     */
    @Test
    fun unreadableState_isKeptListedAndNeverOverwritten() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val earlier = ProviderAccount(provider, "a1", "r1", 1L)
            val account = ProviderAccount(provider, "a2", "r2", 1L)
            tokenManager(disk).let {
                assertTrue(it.saveNewSignIn(earlier))
                assertTrue(it.saveNewSignIn(account))
            }
            val restartedDisk = disk.restarted().also { it.unreadable += "provider_state_${provider.name}" }
            val tokens = tokenManager(restartedDisk)

            assertFalse(tokens.accountsLoadedSuccessfully)
            assertNull(tokens.getAccount(provider))
            assertEquals(
                listOf(PendingRemoval(TokenManager.UNREADABLE_SIGN_IN_ID, null, unreadable = true)),
                tokens.pendingRemovalsOf(provider),
            )
            assertFalse(tokens.saveNewSignIn(ProviderAccount(provider, "a3", "r3", 1L)))
            assertFalse(tokens.removeIfSameSignIn(provider, TokenManager.UNREADABLE_SIGN_IN_ID))
            assertFailsWith<IOException> { tokens.destinationSwitches().loadEnabled() }
            assertFalse(tokens.readPendingAgain(provider, TokenManager.UNREADABLE_SIGN_IN_ID))
            val other = StreamingProvider.entries.first { it != provider }
            assertTrue(tokens.saveNewSignIn(ProviderAccount(other, "o", "or", 1L)))

            assertEquals(account, tokenManager(restartedDisk.restarted()).getAccount(provider))
            restartedDisk.unreadable.clear()
            assertTrue(tokens.readPendingAgain(provider, TokenManager.UNREADABLE_SIGN_IN_ID))
            assertEquals(account, tokens.getAccount(provider))
            assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), tokens.pendingRemovalsOf(provider))
        }
    }

    /**
     * Review thread 5074887500: renewed tokens are stored before they are revoked; when they
     * cannot be stored, they are reported as not kept, so they are never revoked, and the stored
     * tokens are as they were.
     */
    @Test
    fun renewedTokens_areStoredBeforeRevocationOrReportedNotKept() = runTest {
        for (replaced in listOf(false, true)) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val stored = ProviderAccount(twitch, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(stored))
            if (replaced) assertTrue(tokens.saveNewSignIn(ProviderAccount(twitch, "b1", "s1", 1L)))
            val rotated = stored.copy(accessToken = "a1-new", refreshToken = "r1-new", expiresAtMs = 2L)

            disk.commitsToFail = 1
            assertFalse(tokens.retainRotatedTokens(rotated))
            assertEquals(stored, tokens.tokensToRevoke(twitch, stored.signInId))

            assertTrue(tokens.retainRotatedTokens(rotated))
            assertEquals(rotated, tokens.tokensToRevoke(twitch, stored.signInId))
            assertEquals(rotated, tokenManager(disk.restarted()).tokensToRevoke(twitch, stored.signInId))
            assertEquals(replaced, tokens.getAccount(twitch) != rotated)
        }
    }

    /**
     * Review threads 5074887500 and 5073734133: before a revocation exchanges a refresh token,
     * that is stored with the sign-in. Until renewed tokens of it are stored, also after a failed
     * save of them and a restart, a rejected refresh token does not count as revoked; the mark
     * goes once renewed tokens are stored, or becomes an unconfirmed revocation.
     */
    @Test
    fun renewalMark_survivesRestartUntilRenewedTokensAreStored() = runTest {
        for (replaced in listOf(false, true)) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val stored = ProviderAccount(twitch, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(stored))
            if (replaced) assertTrue(tokens.saveNewSignIn(ProviderAccount(twitch, "b1", "s1", 1L)))
            assertFalse(tokens.renewalUnconfirmed(twitch, stored.signInId))

            assertTrue(tokens.beginRenewal(stored))
            assertTrue(tokens.renewalUnconfirmed(twitch, stored.signInId))
            disk.commitsToFail = 1
            assertFalse(tokens.keepRotatedTokens(stored.copy(accessToken = "a1-new", refreshToken = "r1-new")))

            val crashed = tokenManager(disk.restarted())
            assertEquals(stored, crashed.tokensToRevoke(twitch, stored.signInId))
            assertTrue(crashed.renewalUnconfirmed(twitch, stored.signInId))
            assertTrue(crashed.markRevocationUnconfirmed(twitch, stored.signInId))
            assertFalse(crashed.renewalUnconfirmed(twitch, stored.signInId))
            assertTrue(crashed.revocationUnconfirmed(twitch, stored.signInId))

            val renewed = stored.copy(accessToken = "a1-next", refreshToken = "r1-next")
            assertTrue(tokens.keepRotatedTokens(renewed))
            assertFalse(tokens.renewalUnconfirmed(twitch, stored.signInId))
            assertFalse(tokenManager(disk.restarted()).renewalUnconfirmed(twitch, stored.signInId))
        }
    }

    /** A new sign-in's switch starts on; a switch applies only to its sign-in and goes with it. */
    @Test
    fun switch_appliesOnlyToItsSignInAndGoesWithIt() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val switches = tokens.destinationSwitches()
        val account = ProviderAccount(youtube, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(account))

        switches.setEnabled(youtube, account.signInId, false)
        assertEquals(mapOf(youtube to ProviderChoice(account.signInId, false)), switches.loadEnabled())
        assertFailsWith<IOException> { switches.setEnabled(youtube, "another", true) }
        assertEquals(ProviderChoice(account.signInId, false), tokenManager(disk.restarted()).destinationSwitches().loadEnabled()[youtube])

        disk.commitsToFail = 1
        assertFailsWith<IOException> { switches.setEnabled(youtube, account.signInId, true) }
        assertEquals(ProviderChoice(account.signInId, false), switches.loadEnabled()[youtube])

        assertTrue(tokens.removeIfSameSignIn(youtube, account.signInId))
        assertTrue(switches.loadEnabled().isEmpty())
        switches.clearEnabled(youtube)
        assertTrue(tokenManager(disk.restarted()).destinationSwitches().loadEnabled().isEmpty())
    }

    /**
     * Earlier versions stored the account and each unfinished sign-in in separate values. They are
     * converted into one state, as the account and pending removals, and removed with the next
     * commit; an account without a sign-in ID gets the legacy one.
     */
    @Test
    fun legacyValues_migrateIntoOneState() = runTest {
        val disk = FakeTokenStorage()
        disk.writeAll(
            mapOf(
                "TWITCH_access_token" to "a1",
                "TWITCH_refresh_token" to "r1",
                "TWITCH_expires_at" to "5",
                "TWITCH_user_name" to "User",
                "TWITCH_channel_id" to "C1",
                "pending_p1_TWITCH_access_token" to "p-access",
                "pending_p1_TWITCH_refresh_token" to "p-refresh",
                "pending_TWITCH_sign_in_ids" to "p1",
                "YOUTUBE_access_token" to "y1",
                "YOUTUBE_sign_in_id" to "s-yt",
            ),
        )
        val tokens = tokenManager(disk.restarted())

        val account = ProviderAccount(twitch, "a1", "r1", 5L, "User", "C1", signInId = "legacy")
        val pending = ProviderAccount(twitch, "p-access", "p-refresh", 0L, signInId = "p1")
        assertEquals(account, tokens.getAccount(twitch))
        assertEquals(listOf(PendingRemoval("p1", pending)), tokens.pendingRemovalsOf(twitch))
        assertEquals("s-yt", tokens.getAccount(youtube)?.signInId)

        val migrated = disk.restarted()
        val written = tokenManager(migrated)
        assertTrue(written.saveNewSignIn(ProviderAccount(twitch, "a2", "r2", 1L)))
        assertTrue(written.replaceIfSameSignIn(written.getAccount(youtube)!!.copy(accessToken = "y2")))
        assertEquals(setOf("provider_state_TWITCH", "provider_state_YOUTUBE"), migrated.restarted().keys())
        val after = tokenManager(migrated.restarted())
        assertEquals(listOf("p1", "legacy"), after.pendingRemovalsOf(twitch).map { it.signInId })
    }

    /**
     * Review architecture finding (b762838, minor): an account an older build stored after
     * running in place of this one is taken as a new sign-in, so the switch saved for the
     * account this build stored never applies to it, and that account stays revocable.
     */
    @Test
    fun accountAnOlderBuildStored_isANewSignIn() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val stored = ProviderAccount(youtube, "a1", "r1", 1L, "Channel", "UC1")
        assertTrue(tokens.saveNewSignIn(stored))
        tokens.destinationSwitches().setEnabled(youtube, stored.signInId, false)

        val olderBuild = disk.restarted()
        olderBuild.writeAll(mapOf("YOUTUBE_access_token" to "other-access", "YOUTUBE_channel_id" to "UC2"))

        val upgraded = tokenManager(olderBuild.restarted())
        val account = upgraded.getAccount(youtube)
        assertEquals("other-access", account?.accessToken)
        assertNotEquals(stored.signInId, account?.signInId)
        assertTrue(upgraded.destinationSwitches().loadEnabled().isEmpty())
        assertEquals(listOf(PendingRemoval(stored.signInId, stored)), upgraded.pendingRemovalsOf(youtube))
    }

    /**
     * Review thread 5074887500 (CodeRabbit, 2026-12-29): an unconfirmed revocation is stored
     * before the user is told, so process death before the warning shows loses nothing. It stays
     * across restarts, for the account and for an earlier sign-in beside a newer account; while it
     * is there the sign-in is never removed, a failed acknowledgement keeps it, and only an
     * acknowledgement lets the next removal finish. A mark that could not be stored leaves the
     * renewal mark, so the next revocation fails closed again.
     */
    @Test
    fun unconfirmedRevocation_staysStoredUntilAcknowledged() = runTest {
        for (replaced in listOf(false, true)) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val stored = ProviderAccount(twitch, "a1", "r1", 1L, channelId = "c1")
            assertTrue(tokens.saveNewSignIn(stored))
            val newer = ProviderAccount(twitch, "b1", "s1", 1L, channelId = "c2")
            if (replaced) assertTrue(tokens.saveNewSignIn(newer))
            assertTrue(tokens.beginRenewal(stored))

            disk.commitsToFail = 1
            assertFalse(tokens.markRevocationUnconfirmed(twitch, stored.signInId))
            assertTrue(tokens.renewalUnconfirmed(twitch, stored.signInId))
            assertTrue(tokenManager(disk.restarted()).renewalUnconfirmed(twitch, stored.signInId))
            assertTrue(tokens.unconfirmedRevocations.value.isEmpty())

            assertTrue(tokens.markRevocationUnconfirmed(twitch, stored.signInId))
            // The process dies before the warning is shown.
            var app = tokenManager(disk.restarted())
            assertTrue(app.revocationUnconfirmed(twitch, stored.signInId), "replaced=$replaced")
            assertFalse(app.renewalUnconfirmed(twitch, stored.signInId))
            assertEquals(setOf(twitch), app.unconfirmedRevocations.value.keys)
            assertFalse(app.removeIfSameSignIn(twitch, stored.signInId))
            assertFalse(app.forgetRevokedPending(twitch, stored.signInId))
            assertEquals(stored, app.tokensToRevoke(twitch, stored.signInId))
            if (replaced) assertEquals(newer, app.getAccount(twitch)) else assertEquals(stored, app.getAccount(twitch))

            val appDisk = disk.restarted()
            app = tokenManager(appDisk)
            appDisk.commitsToFail = 1
            assertFalse(app.acknowledgeUnconfirmedRevocation(twitch, stored.signInId))
            assertEquals(setOf(twitch), app.unconfirmedRevocations.value.keys)
            assertTrue(tokenManager(appDisk.restarted()).revocationUnconfirmed(twitch, stored.signInId))

            assertTrue(app.acknowledgeUnconfirmedRevocation(twitch, stored.signInId))
            assertTrue(app.unconfirmedRevocations.value.isEmpty())
            val acknowledged = tokenManager(appDisk.restarted())
            assertFalse(acknowledged.revocationUnconfirmed(twitch, stored.signInId))
            assertTrue(acknowledged.unconfirmedRevocations.value.isEmpty())
            val removed = if (replaced) {
                acknowledged.forgetRevokedPending(twitch, stored.signInId)
            } else {
                acknowledged.removeIfSameSignIn(twitch, stored.signInId)
            }
            assertTrue(removed, "replaced=$replaced")
            assertEquals(if (replaced) newer else null, acknowledged.getAccount(twitch))
        }
    }

    /**
     * An unconfirmed revocation of an account goes over to a new sign-in of the same channel,
     * which takes the account over, so the warning is not lost with the earlier record.
     */
    @Test
    fun unconfirmedRevocation_goesOverToASameChannelSignIn() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val stored = ProviderAccount(twitch, "a1", "r1", 1L, channelId = "c1")
        assertTrue(tokens.saveNewSignIn(stored))
        assertTrue(tokens.markRevocationUnconfirmed(twitch, stored.signInId))
        val again = ProviderAccount(twitch, "a2", "r2", 1L, channelId = "c1")
        assertTrue(tokens.saveNewSignIn(again))
        assertNull(tokens.tokensToRevoke(twitch, stored.signInId))
        assertTrue(tokenManager(disk.restarted()).revocationUnconfirmed(twitch, again.signInId))
        assertEquals(setOf(twitch), tokens.unconfirmedRevocations.value.keys)
    }

    /**
     * Review thread 5079882116 (CodeRabbit, 2026-12-29): the warning about an unconfirmed
     * revocation names the account of the sign-in it is about, which can be an earlier sign-in
     * beside another connected account, and acknowledging it clears only that sign-in's mark.
     * Two Twitch sign-ins, one marked: acknowledging the other changes nothing, acknowledging the
     * marked one clears it and leaves the account as it was. With two marks, each has its own
     * warning and acknowledging one keeps the other. All of it across restarts.
     */
    @Test
    fun unconfirmedRevocation_isNamedAndAcknowledgedForItsOwnSignInOnly() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(twitch, "a1", "r1", 1L, "first_login", "c1")
        val account = ProviderAccount(twitch, "b1", "s1", 1L, "second_login", "c2")
        assertTrue(tokens.saveNewSignIn(earlier))
        assertTrue(tokens.saveNewSignIn(account))
        assertTrue(tokens.markRevocationUnconfirmed(twitch, earlier.signInId))

        val earlierWarning = UnconfirmedRevocation(twitch, earlier.signInId, "first_login")
        for (app in listOf(tokens, tokenManager(disk.restarted()))) {
            assertEquals(mapOf(twitch to listOf(earlierWarning)), app.unconfirmedRevocations.value)
        }

        // Acknowledging the account's sign-in, which has no mark, leaves the earlier one's.
        assertTrue(tokens.acknowledgeUnconfirmedRevocation(twitch, account.signInId))
        assertTrue(tokens.revocationUnconfirmed(twitch, earlier.signInId))
        assertTrue(tokenManager(disk.restarted()).revocationUnconfirmed(twitch, earlier.signInId))

        assertTrue(tokens.acknowledgeUnconfirmedRevocation(twitch, earlier.signInId))
        for (app in listOf(tokens, tokenManager(disk.restarted()))) {
            assertTrue(app.unconfirmedRevocations.value.isEmpty())
            assertFalse(app.revocationUnconfirmed(twitch, earlier.signInId))
            assertEquals(earlier, app.tokensToRevoke(twitch, earlier.signInId))
            assertEquals(account, app.getAccount(twitch))
        }

        // Two marks: one warning each, oldest first; acknowledging one keeps the other.
        assertTrue(tokens.markRevocationUnconfirmed(twitch, earlier.signInId))
        assertTrue(tokens.markRevocationUnconfirmed(twitch, account.signInId))
        val accountWarning = UnconfirmedRevocation(twitch, account.signInId, "second_login")
        assertEquals(listOf(earlierWarning, accountWarning), tokenManager(disk.restarted()).unconfirmedRevocations.value[twitch])
        assertTrue(tokens.acknowledgeUnconfirmedRevocation(twitch, earlier.signInId))
        for (app in listOf(tokens, tokenManager(disk.restarted()))) {
            assertEquals(mapOf(twitch to listOf(accountWarning)), app.unconfirmedRevocations.value)
            assertFalse(app.revocationUnconfirmed(twitch, earlier.signInId))
            assertTrue(app.revocationUnconfirmed(twitch, account.signInId))
        }
    }

    /**
     * Review thread 5079882095 (CodeRabbit, 2026-12-29): a new sign-in of the same channel lands
     * while the revocation of an earlier sign-in of that channel is in flight, the account or an
     * earlier sign-in beside another account. Its record is not handed over: it stays a pending
     * removal until the outcome is recorded, so an unconfirmed revocation is always stored (and
     * named), and renewed tokens of a confirmed one are kept and then removed. One that lands after
     * an unconfirmed outcome was recorded takes the sign-in over with its warning, as before. A
     * revocation that
     * fails hands it over once it ends, unless renewed tokens of it may be lost, which keeps it
     * failing closed. Both completion orders, every outcome, checked again after restarts. A
     * same-channel sign-in without a revocation in flight is still handed over silently.
     */
    @Test
    fun sameChannelSignIn_duringARevocation_keepsTheRecordUntilItsOutcome() = runTest {
        for (earlierBeside in listOf(false, true)) for (signInFirst in listOf(true, false)) for (outcome in Outcome.entries) {
            val mode = "earlierBeside=$earlierBeside signInFirst=$signInFirst outcome=$outcome"
            val confirmed = outcome == Outcome.CONFIRMED
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val revoking = ProviderAccount(twitch, "a1", "r1", 1L, "streamer", "c1")
            assertTrue(tokens.saveNewSignIn(revoking), mode)
            val other = ProviderAccount(twitch, "b1", "s1", 1L, "someone_else", "c2")
            if (earlierBeside) assertTrue(tokens.saveNewSignIn(other), mode)
            val again = ProviderAccount(twitch, "a2", "r2", 1L, "streamer", "c1")

            // The revocation starts and begins exchanging the refresh token.
            tokens.retireSignIn(revoking.signInId)
            assertTrue(tokens.beginRenewal(revoking), mode)

            suspend fun outcome() {
                if (outcome == Outcome.FAILED || outcome == Outcome.FAILED_RENEWAL_LOST) {
                    if (outcome == Outcome.FAILED) {
                        assertTrue(tokens.keepRotatedTokens(revoking.copy(accessToken = "a1-new", refreshToken = "r1-new")), mode)
                    }
                    assertTrue(tokens.handOverAfterRevocation(twitch, revoking.signInId), mode)
                } else if (confirmed) {
                    val renewed = revoking.copy(accessToken = "a1-new", refreshToken = "r1-new")
                    assertTrue(tokens.keepRotatedTokens(renewed), mode)
                    assertEquals(renewed, tokens.tokensToRevoke(twitch, revoking.signInId), mode)
                    val removed = if (tokens.stateOf(twitch).active == revoking.signInId) {
                        tokens.removeIfSameSignIn(twitch, revoking.signInId)
                    } else {
                        tokens.forgetRevokedPending(twitch, revoking.signInId)
                    }
                    assertTrue(removed, mode)
                } else {
                    assertTrue(tokens.markRevocationUnconfirmed(twitch, revoking.signInId), mode)
                }
                // As Disconnect does once the revocation is over, whatever its outcome.
                tokens.revocationEnded(revoking.signInId)
            }

            if (signInFirst) {
                assertTrue(tokens.saveNewSignIn(again), mode)
                val kept = tokens.stateOf(twitch).record(revoking.signInId)
                assertEquals(SignInStatus.PENDING_REMOVAL, kept?.status, mode)
                assertEquals(revoking, kept?.account, mode)
                assertEquals(revoking, tokenManager(disk.restarted()).pendingTokensToRevoke(twitch, revoking.signInId), mode)
                outcome()
            } else {
                outcome()
                assertTrue(tokens.saveNewSignIn(again), mode)
            }

            for (app in listOf(tokens, tokenManager(disk.restarted()), tokenManager(disk.restarted()))) {
                assertEquals(again, app.getAccount(twitch), mode)
                if (earlierBeside) assertEquals(other, app.tokensToRevoke(twitch, other.signInId), mode)
                if (outcome == Outcome.FAILED || confirmed) {
                    assertNull(app.tokensToRevoke(twitch, revoking.signInId), mode)
                    assertTrue(app.unconfirmedRevocations.value.isEmpty(), mode)
                } else if (outcome == Outcome.FAILED_RENEWAL_LOST) {
                    assertEquals(SignInStatus.PENDING_REMOVAL, app.stateOf(twitch).record(revoking.signInId)?.status, mode)
                    assertTrue(app.renewalUnconfirmed(twitch, revoking.signInId), mode)
                    assertTrue(app.unconfirmedRevocations.value.isEmpty(), mode)
                } else if (signInFirst) {
                    // Landed while it was in flight: the warning stays with its own sign-in.
                    assertEquals(
                        mapOf(twitch to listOf(UnconfirmedRevocation(twitch, revoking.signInId, "streamer"))),
                        app.unconfirmedRevocations.value,
                        mode,
                    )
                    assertTrue(app.revocationUnconfirmed(twitch, revoking.signInId), mode)
                    assertFalse(app.revocationUnconfirmed(twitch, again.signInId), mode)
                    assertFalse(app.forgetRevokedPending(twitch, revoking.signInId), mode)
                } else {
                    // Landed after it was recorded: handed over, and the warning goes with it.
                    assertNull(app.tokensToRevoke(twitch, revoking.signInId), mode)
                    assertEquals(
                        mapOf(twitch to listOf(UnconfirmedRevocation(twitch, again.signInId, "streamer"))),
                        app.unconfirmedRevocations.value,
                        mode,
                    )
                }
            }
        }

        // Without a revocation in flight, a same-channel sign-in still takes the earlier one over.
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val first = ProviderAccount(twitch, "a1", "r1", 1L, "streamer", "c1")
        val second = ProviderAccount(twitch, "a2", "r2", 1L, "streamer", "c1")
        assertTrue(tokens.saveNewSignIn(first))
        assertTrue(tokens.saveNewSignIn(second))
        assertNull(tokens.tokensToRevoke(twitch, first.signInId))
        assertEquals(listOf(second.signInId), tokenManager(disk.restarted()).stateOf(twitch).signIns.map { it.signInId })
    }

    private enum class Outcome { UNCONFIRMED, CONFIRMED, FAILED, FAILED_RENEWAL_LOST }

    /**
     * Review thread 5074887484 (CodeRabbit, 2026-12-29): a Connect registered on another thread
     * after the save's change was reduced and checked, before its final attempt check and commit,
     * waits for that commit and is ordered after it, so the stored sign-in is the one its attempt
     * check allowed. A Connect registered before the save starts supersedes it. Both providers.
     */
    @Test
    fun connectRegisteredInsideASave_waitsUntilItsCommitEnds() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            var attempt = "first"
            val earlier = ProviderAccount(provider, "a0", "r0", 1L, channelId = "c0")
            assertTrue(tokens.saveNewSignIn(earlier))

            var press: Thread? = null
            var pressState: Thread.State? = null
            var committed = false
            tokens.afterChange = {
                tokens.afterChange = {}
                press = Thread { tokens.withTransitionsOrdered { attempt = "second:committed=$committed" } }.apply { start() }
                pressState = awaitBlockedOrDone(press!!)
            }
            disk.beforeCommit = { disk.beforeCommit = null; committed = true }
            val signIn = ProviderAccount(provider, "a1", "r1", 1L, channelId = "c1")
            val saved = tokens.saveNewSignIn(signIn) { attempt == "first" }
            press!!.join(5_000)

            assertEquals(Thread.State.BLOCKED, pressState, "${provider.name}: Connect ran inside the save")
            assertTrue(saved, provider.name)
            assertEquals("second:committed=true", attempt, provider.name)
            assertEquals(signIn, tokens.getAccount(provider))
            assertEquals(signIn, tokenManager(disk.restarted()).getAccount(provider))

            // Registered before the save: superseded, nothing stored.
            tokens.withTransitionsOrdered { attempt = "third" }
            val superseded = ProviderAccount(provider, "a2", "r2", 1L, channelId = "c2")
            assertFalse(tokens.saveNewSignIn(superseded) { attempt == "second:committed=true" })
            assertEquals(signIn, tokenManager(disk.restarted()).getAccount(provider))
        }
    }

    /**
     * Review comment 5079459928 (CodeRabbit, 5c8b834): in X, Y, X again, the first X sign-in is
     * already a pending removal when X signs in again; it is handed over with the account of the
     * same channel too, so Disconnect never revokes it, while Y stays a pending removal.
     */
    @Test
    fun sameChannelPendingSignIn_isHandedOverToo() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val x = ProviderAccount(provider, "x1", "rx1", 1L, channelId = "X")
            val y = ProviderAccount(provider, "y1", "ry1", 1L, channelId = "Y")
            val xAgain = ProviderAccount(provider, "x2", "rx2", 1L, channelId = "X")
            assertTrue(tokens.saveNewSignIn(x))
            assertTrue(tokens.saveNewSignIn(y))
            assertEquals(listOf(PendingRemoval(x.signInId, x)), tokens.pendingRemovalsOf(provider))

            assertTrue(tokens.saveNewSignIn(xAgain))
            assertEquals(xAgain, tokens.getAccount(provider))
            assertEquals(listOf(PendingRemoval(y.signInId, y)), tokens.pendingRemovalsOf(provider))
            val restarted = tokenManager(disk.restarted())
            assertEquals(xAgain, restarted.getAccount(provider))
            assertEquals(listOf(PendingRemoval(y.signInId, y)), restarted.pendingRemovalsOf(provider))
            assertNull(restarted.tokensToRevoke(provider, x.signInId))
        }
    }

    /**
     * Review thread 5078426419 (CodeRabbit, 2026-12-29): once the revocation of a sign-in starts,
     * it is never stored as an account again, while its pending removal is stored and after it is
     * removed.
     */
    @Test
    fun signInWhoseRevocationStarted_isNeverStoredAgain() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val earlier = ProviderAccount(provider, "a1", "r1", 1L, channelId = "c1")
            val account = ProviderAccount(provider, "a2", "r2", 1L, channelId = "c2")
            assertTrue(tokens.saveNewSignIn(earlier))
            assertTrue(tokens.saveNewSignIn(account))

            tokens.retireSignIn(earlier.signInId)
            assertFalse(tokens.saveNewSignIn(earlier))
            assertEquals(account, tokens.getAccount(provider))
            assertTrue(tokens.forgetRevokedPending(provider, earlier.signInId))
            assertFalse(tokens.saveNewSignIn(earlier))
            assertEquals(account, tokens.getAccount(provider))
            assertEquals(account, tokenManager(disk.restarted()).getAccount(provider))
            assertTrue(tokens.pendingRemovalsOf(provider).isEmpty())
        }
    }

    /**
     * The account state lives in a file of its own. Values a released build stored in the shared
     * file move into it with the provider's next commit and are removed from the shared file only
     * after that, so a restart before or between never loses the account. A move whose removal
     * fails is finished by the next commit, and the account it moved is never taken again as a
     * new sign-in. An account an older build stores in the shared file later is a new sign-in.
     */
    @Test
    fun legacyValuesInTheSharedFile_moveOnceWithoutDuplicates() = runTest {
        val shared = FakeTokenStorage()
        shared.writeAll(mapOf("TWITCH_access_token" to "a1", "TWITCH_refresh_token" to "r1", "TWITCH_channel_id" to "C1", "manual_destinations_v1" to "[]"))
        val own = FakeTokenStorage()
        fun open(state: FakeTokenStorage, old: FakeTokenStorage) =
            TokenManager(state, StandardTestDispatcher(testScheduler), SilentTokenLog, old)

        val tokens = open(own, shared)
        val account = assertNotNullAccount(tokens.getAccount(twitch))
        assertEquals("a1", account.accessToken)

        // The state is written to its own file, and removing the values from the shared file fails.
        shared.commitsToFail = 1
        tokens.destinationSwitches().setEnabled(twitch, account.signInId, false)
        assertTrue("provider_state_TWITCH" in own.restarted().keys())
        assertTrue("TWITCH_access_token" in shared.restarted().keys())
        assertTrue("provider_state_TWITCH" !in shared.restarted().keys())

        // Refreshed tokens differ from the values left behind, which still are not a new sign-in.
        val refreshed = account.copy(accessToken = "a1-refreshed")
        shared.commitsToFail = 1
        assertTrue(tokens.replaceIfSameSignIn(refreshed))
        val restarted = open(own.restarted(), shared.restarted())
        assertEquals(refreshed, restarted.getAccount(twitch))
        assertTrue(restarted.pendingRemovalsOf(twitch).isEmpty())
        assertEquals(false, restarted.stateOf(twitch).accountSwitch?.enabled)

        val ownDisk = own.restarted()
        val sharedDisk = shared.restarted()
        val again = open(ownDisk, sharedDisk)
        again.destinationSwitches().setEnabled(twitch, account.signInId, true)
        assertEquals(setOf("manual_destinations_v1"), sharedDisk.restarted().keys())

        // An older build signs in again and stores its account in the shared file.
        sharedDisk.writeAll(mapOf("TWITCH_access_token" to "b1", "TWITCH_channel_id" to "C2"))
        val upgraded = open(ownDisk.restarted(), sharedDisk.restarted())
        assertEquals("b1", upgraded.getAccount(twitch)?.accessToken)
        assertEquals(listOf(account.signInId), upgraded.pendingRemovalsOf(twitch).map { it.signInId })
    }

    /**
     * Review thread 5080381526 (CodeRabbit, 817b7d0): an earlier sign-in's revocation fails while a
     * new sign-in of its channel took the account over, and the handover owed then is not stored,
     * because its write fails or the revocation was cancelled before it, with or without a restart
     * in between. The stored state still owes it: the next Disconnect hands the earlier sign-in
     * over instead of revoking the grant the account shares, and when that write fails too,
     * nothing is handed over or revoked. Both providers.
     */
    @Test
    fun owedHandOver_isAppliedInsteadOfARevocation() = runTest {
        for (provider in StreamingProvider.entries) for (cancelled in listOf(false, true)) for (restart in listOf(false, true)) {
            val mode = "${provider.name} cancelled=$cancelled restart=$restart"
            var disk = FakeTokenStorage(undoFailedCommits = true)
            var tokens = tokenManager(disk)
            val earlier = ProviderAccount(provider, "a1", "r1", 1L, "streamer", "chan-x")
            val other = ProviderAccount(provider, "b1", "s1", 1L, "someone_else", "chan-y")
            val again = ProviderAccount(provider, "a2", "r2", 1L, "streamer", "chan-x")
            assertTrue(tokens.saveNewSignIn(earlier), mode)
            assertTrue(tokens.saveNewSignIn(other), mode)

            // Disconnect of the earlier sign-in starts; the same channel signs in meanwhile.
            tokens.retireSignIn(earlier.signInId)
            assertTrue(tokens.saveNewSignIn(again), mode)
            assertEquals(SignInStatus.PENDING_REMOVAL, tokens.stateOf(provider).record(earlier.signInId)?.status, mode)
            // While its revocation is in flight, nothing hands it over, and a second Disconnect
            // starts no revocation of it either.
            assertEquals(TokenManager.Revocation.AlreadyRunning, tokens.beginRevocation(provider, earlier.signInId, pendingOnly = true), mode)

            if (cancelled) {
                // Cancelled before the handover: only Disconnect's finally block runs.
                tokens.revocationEnded(earlier.signInId)
            } else {
                // The revocation failed and the handover's write fails.
                disk.commitsToFail = 1
                assertFalse(tokens.handOverAfterRevocation(provider, earlier.signInId), mode)
            }
            assertEquals(earlier, tokens.pendingTokensToRevoke(provider, earlier.signInId), mode)
            if (restart) {
                disk = disk.restarted()
                tokens = tokenManager(disk)
                assertEquals(earlier, tokens.pendingTokensToRevoke(provider, earlier.signInId), mode)
            }

            // The next Disconnect: its handover fails to store first, which keeps everything.
            disk.commitsToFail = 1
            assertEquals(TokenManager.Revocation.HandOverNotSaved, tokens.beginRevocation(provider, earlier.signInId, pendingOnly = true), mode)
            assertEquals(earlier, tokens.pendingTokensToRevoke(provider, earlier.signInId), mode)
            assertEquals(earlier, tokenManager(disk.restarted()).pendingTokensToRevoke(provider, earlier.signInId), mode)

            assertEquals(TokenManager.Revocation.HandedOver, tokens.beginRevocation(provider, earlier.signInId, pendingOnly = true), mode)
            for (app in listOf(tokens, tokenManager(disk.restarted()))) {
                assertNull(app.tokensToRevoke(provider, earlier.signInId), mode)
                assertEquals(again, app.getAccount(provider), mode)
                assertEquals(other, app.pendingTokensToRevoke(provider, other.signInId), mode)
            }
            // Another channel's pending removal is never handed over.
            assertEquals(TokenManager.Revocation.Revoke(other), tokens.beginRevocation(provider, other.signInId, pendingOnly = true), mode)
            tokens.revocationEnded(other.signInId)
        }
    }

    /**
     * A second Disconnect of a sign-in whose revocation is in flight, such as finishing an earlier
     * sign-in's removal after a new sign-in of its channel landed, starts nothing: it neither
     * revokes nor removes it, so its record, with the tokens a Twitch revocation renewed, stays for
     * the revocation that runs. Once that ends, Disconnect decides as before. Both providers.
     */
    @Test
    fun beginRevocation_startsNothingWhileARevocationOfTheSignInIsInFlight() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val first = ProviderAccount(provider, "a1", "r1", 1L, "streamer", "chan-x")
            assertTrue(tokens.saveNewSignIn(first), provider.name)
            assertEquals(TokenManager.Revocation.Revoke(first), tokens.beginRevocation(provider, first.signInId, pendingOnly = false), provider.name)
            val kept = if (provider == twitch) {
                // The revocation renewed the consumed tokens and kept them.
                assertTrue(tokens.beginRenewal(first), provider.name)
                first.copy(accessToken = "a1-new", refreshToken = "r1-new").also {
                    assertTrue(tokens.keepRotatedTokens(it), provider.name)
                }
            } else {
                first
            }
            val second = ProviderAccount(provider, "a2", "r2", 1L, "streamer", "chan-x")
            assertTrue(tokens.saveNewSignIn(second), provider.name)
            assertEquals(SignInStatus.PENDING_REMOVAL, tokens.stateOf(provider).record(first.signInId)?.status, provider.name)

            for (pendingOnly in listOf(true, false)) {
                assertEquals(TokenManager.Revocation.AlreadyRunning, tokens.beginRevocation(provider, first.signInId, pendingOnly), provider.name)
            }
            for (app in listOf(tokens, tokenManager(disk.restarted()))) {
                assertEquals(kept, app.pendingTokensToRevoke(provider, first.signInId), provider.name)
                assertEquals(second, app.getAccount(provider), provider.name)
            }

            // The revocation fails and hands the sign-in over to the new one of its channel.
            assertTrue(tokens.handOverAfterRevocation(provider, first.signInId), provider.name)
            assertNull(tokens.tokensToRevoke(provider, first.signInId), provider.name)
            assertEquals(TokenManager.Revocation.NothingToRevoke, tokens.beginRevocation(provider, first.signInId, pendingOnly = true), provider.name)
            assertEquals(second, tokens.getAccount(provider), provider.name)
        }
    }

    /**
     * Review thread 5080381526: the guards stay. A same-channel pending removal whose revocation is
     * unconfirmed keeps its warning, and one whose refresh token a revocation began exchanging
     * keeps failing closed; neither is handed over before a revocation.
     */
    @Test
    fun owedHandOver_keepsUnconfirmedAndRenewalGuards() = runTest {
        for (unconfirmed in listOf(false, true)) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val earlier = ProviderAccount(twitch, "a1", "r1", 1L, "streamer", "chan-x")
            assertTrue(tokens.saveNewSignIn(earlier))
            tokens.retireSignIn(earlier.signInId)
            assertTrue(tokens.beginRenewal(earlier))
            if (unconfirmed) assertTrue(tokens.markRevocationUnconfirmed(twitch, earlier.signInId))
            assertTrue(tokens.saveNewSignIn(ProviderAccount(twitch, "a2", "r2", 1L, "streamer", "chan-x")))
            tokens.revocationEnded(earlier.signInId)
            for (app in listOf(tokens, tokenManager(disk.restarted()))) {
                val expected = if (unconfirmed) TokenManager.Revocation.Unconfirmed(earlier) else TokenManager.Revocation.Revoke(earlier)
                assertEquals(expected, app.beginRevocation(twitch, earlier.signInId, pendingOnly = true), "unconfirmed=$unconfirmed")
                app.revocationEnded(earlier.signInId)
                assertEquals(earlier, app.pendingTokensToRevoke(twitch, earlier.signInId), "unconfirmed=$unconfirmed")
                assertEquals(unconfirmed, app.revocationUnconfirmed(twitch, earlier.signInId), "unconfirmed=$unconfirmed")
                assertEquals(!unconfirmed, app.renewalUnconfirmed(twitch, earlier.signInId), "unconfirmed=$unconfirmed")
            }
        }
    }

    /**
     * Review thread 5080381529 (CodeRabbit, 817b7d0): the account a released build stored in the
     * shared file, with no channel, is moved into the state's own file, and the first commit fails
     * and is undone in memory, as Android storage does. The restore writes the move's fingerprint
     * back with the earlier state, so a restart has one account and no duplicate pending removal
     * of the same tokens. Both providers.
     */
    @Test
    fun failedCommitDuringTheLegacyMove_restartsWithOneAccount() = runTest {
        for (provider in StreamingProvider.entries) {
            val p = provider.name
            val shared = FakeTokenStorage(undoFailedCommits = true)
            shared.writeAll(mapOf("${p}_access_token" to "a1", "${p}_refresh_token" to "r1", "manual_destinations_v1" to "[]"))
            val own = FakeTokenStorage(undoFailedCommits = true)
            fun open(state: FakeTokenStorage, old: FakeTokenStorage) =
                TokenManager(state, StandardTestDispatcher(testScheduler), SilentTokenLog, old)

            val tokens = open(own, shared.restarted())
            val account = assertNotNullAccount(tokens.getAccount(provider))
            own.commitsToFail = 1
            assertFailsWith<IOException>(p) { tokens.destinationSwitches().setEnabled(provider, account.signInId, false) }

            for (restarted in listOf(open(own.restarted(), shared.restarted()), open(own.restarted().restarted(), shared.restarted()))) {
                val state = restarted.stateOf(provider)
                assertEquals(1, state.signIns.size, "$p ${state.signIns}")
                assertEquals("a1", restarted.getAccount(provider)?.accessToken, p)
                assertTrue(restarted.pendingRemovalsOf(provider).isEmpty(), p)
            }
            // Once a commit succeeds, the moved values go and a restart still has the one account.
            val ownDisk = own.restarted()
            val sharedDisk = shared.restarted()
            val again = open(ownDisk, sharedDisk)
            again.destinationSwitches().setEnabled(provider, assertNotNullAccount(again.getAccount(provider)).signInId, true)
            val last = open(ownDisk.restarted(), sharedDisk.restarted())
            assertEquals(1, last.stateOf(provider).signIns.size, p)
            assertEquals(true, last.stateOf(provider).accountSwitch?.enabled, p)
        }
    }

    /**
     * Found by the model test while checking review thread 5080381529: a state holding values
     * moved from the shared file whose write is uncertain (the commit failed and its restore
     * threw) is written by the next commit of the other provider, together with the move's
     * fingerprint, so a restart does not move the same account in a second time.
     */
    @Test
    fun uncertainMovedState_writtenByAnotherProvidersCommit_keepsItsFingerprint() = runTest {
        for (provider in StreamingProvider.entries) {
            val p = provider.name
            val otherProvider = StreamingProvider.entries.first { it != provider }
            val shared = FakeTokenStorage(undoFailedCommits = true)
            shared.writeAll(mapOf("${p}_access_token" to "a1", "${p}_refresh_token" to "r1"))
            val own = FakeTokenStorage(undoFailedCommits = true)
            fun open(state: FakeTokenStorage, old: FakeTokenStorage) =
                TokenManager(state, StandardTestDispatcher(testScheduler), SilentTokenLog, old)

            val tokens = open(own, shared.restarted())
            val account = assertNotNullAccount(tokens.getAccount(provider))
            own.commitsToFail = 1
            own.beforeCommit = { own.beforeCommit = null; own.writesToThrow = 1 }
            assertFailsWith<IOException>(p) { tokens.destinationSwitches().setEnabled(provider, account.signInId, true) }
            assertTrue(tokens.hasUncertainState, p)

            assertTrue(tokens.saveNewSignIn(ProviderAccount(otherProvider, "o1", "or1", 1L, channelId = "c-other")), p)
            assertFalse(tokens.hasUncertainState, p)
            val restarted = open(own.restarted(), shared.restarted())
            assertEquals(1, restarted.stateOf(provider).signIns.size, "$p ${restarted.stateOf(provider).signIns}")
            assertEquals("a1", restarted.getAccount(provider)?.accessToken, p)
            assertTrue(restarted.pendingRemovalsOf(provider).isEmpty(), p)
        }
    }

    /**
     * Review thread 5080875523 (CodeRabbit, ee1286b): a sign-in that commits on another thread
     * right after a Disconnect selected the tokens to revoke, before the revocation was recorded
     * as started, waits until it is recorded and is ordered after it. So it never takes over the
     * sign-in being revoked, whose tokens may share its grant: that record stays a pending removal
     * until the outcome, and a failed revocation then hands it over only to a sign-in of its own
     * channel. The account's Disconnect and an earlier sign-in's, the same channel and another
     * one, both outcomes, checked again after a restart. Both providers.
     */
    @Test
    fun signInCommittingAtTheSelection_isOrderedAfterTheRevocationStarts() = runTest {
        for (provider in StreamingProvider.entries) for (earlier in listOf(false, true)) for (sameChannel in listOf(true, false)) for (revoked in listOf(true, false)) {
            val mode = "${provider.name} earlier=$earlier sameChannel=$sameChannel revoked=$revoked"
            val disk = FakeTokenStorage()
            val tokens = TokenManager(disk, Dispatchers.Unconfined, SilentTokenLog)
            val target = ProviderAccount(provider, "a1", "r1", 1L, "streamer", "chan-x")
            assertTrue(tokens.saveNewSignIn(target), mode)
            val other = ProviderAccount(provider, "b1", "s1", 1L, "someone_else", "chan-o")
            if (earlier) assertTrue(tokens.saveNewSignIn(other), mode)
            val again = ProviderAccount(provider, "a2", "r2", 1L, "streamer", if (sameChannel) "chan-x" else "chan-y")

            var signIn: Thread? = null
            var signInState: Thread.State? = null
            var saved = false
            tokens.afterRevocationSelected = { _, _ ->
                tokens.afterRevocationSelected = { _, _ -> }
                signIn = Thread { saved = runBlocking { tokens.saveNewSignIn(again) } }.apply { start() }
                signInState = awaitBlockedOrDone(signIn!!)
            }
            val started = tokens.beginRevocation(provider, target.signInId, pendingOnly = earlier)
            signIn!!.join(5_000)

            assertEquals(TokenManager.Revocation.Revoke(target), started, mode)
            assertTrue(saved, mode)
            for (app in listOf(tokens, tokenManager(disk.restarted()))) {
                assertEquals(again, app.getAccount(provider), mode)
                // The tokens being revoked are never those of a sign-in already taken over.
                val record = app.stateOf(provider).record(target.signInId)
                assertEquals(target, record?.account, "$mode: revoking a sign-in the new sign-in already took over")
                assertEquals(SignInStatus.PENDING_REMOVAL, record?.status, mode)
            }
            assertEquals(Thread.State.BLOCKED, signInState, "$mode: a sign-in committed between the selection and the start of the revocation")

            if (revoked) {
                assertTrue(tokens.forgetRevokedPending(provider, target.signInId), mode)
            } else {
                assertTrue(tokens.handOverAfterRevocation(provider, target.signInId), mode)
            }
            tokens.revocationEnded(target.signInId)
            for (app in listOf(tokens, tokenManager(disk.restarted()))) {
                assertEquals(again, app.getAccount(provider), mode)
                if (revoked || sameChannel) {
                    assertNull(app.tokensToRevoke(provider, target.signInId), mode)
                } else {
                    assertEquals(target, app.pendingTokensToRevoke(provider, target.signInId), mode)
                }
                if (earlier) assertEquals(other, app.pendingTokensToRevoke(provider, other.signInId), mode)
            }
        }
    }

    /**
     * Review thread 5080875523: what [TokenManager.beginRevocation] starts when nothing may be
     * revoked. A same-channel sign-in that committed before it took the sign-in over, so nothing
     * is revoked; a sign-in that is not stored, or, for an earlier sign-in's removal, is the
     * account, starts nothing; an unconfirmed revocation starts nothing until acknowledged. None
     * of these records a revocation as started, so a later sign-in of that channel still takes the
     * sign-in over. Both providers.
     */
    @Test
    fun beginRevocation_startsNothingWhenNothingMayBeRevoked() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val first = ProviderAccount(provider, "a1", "r1", 1L, "streamer", "chan-x")
            val second = ProviderAccount(provider, "a2", "r2", 1L, "streamer", "chan-x")
            assertTrue(tokens.saveNewSignIn(first))
            // Committed before the Disconnect's step: taken over, nothing to revoke.
            assertTrue(tokens.saveNewSignIn(second))
            for (pendingOnly in listOf(false, true)) {
                assertEquals(TokenManager.Revocation.NothingToRevoke, tokens.beginRevocation(provider, first.signInId, pendingOnly), provider.name)
                assertEquals(TokenManager.Revocation.NothingToRevoke, tokens.beginRevocation(provider, "never-stored", pendingOnly), provider.name)
            }
            // An earlier sign-in's removal never revokes the account.
            assertEquals(TokenManager.Revocation.NothingToRevoke, tokens.beginRevocation(provider, second.signInId, pendingOnly = true), provider.name)
            val third = ProviderAccount(provider, "a3", "r3", 1L, "streamer", "chan-x")
            assertTrue(tokens.saveNewSignIn(third))
            assertNull(tokens.tokensToRevoke(provider, second.signInId), provider.name)
            assertEquals(listOf(third.signInId), tokenManager(disk.restarted()).stateOf(provider).signIns.map { it.signInId })
        }

        // An unconfirmed revocation starts nothing until it is acknowledged, also after a restart.
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val marked = ProviderAccount(twitch, "a1", "r1", 1L, "streamer", "chan-x")
        assertTrue(tokens.saveNewSignIn(marked))
        assertEquals(TokenManager.Revocation.Revoke(marked), tokens.beginRevocation(twitch, marked.signInId, pendingOnly = false))
        assertTrue(tokens.beginRenewal(marked))
        assertTrue(tokens.markRevocationUnconfirmed(twitch, marked.signInId))
        tokens.revocationEnded(marked.signInId)
        for (app in listOf(tokens, tokenManager(disk.restarted()))) {
            assertEquals(TokenManager.Revocation.Unconfirmed(marked), app.beginRevocation(twitch, marked.signInId, pendingOnly = false))
            assertEquals(TokenManager.Revocation.Unconfirmed(marked), app.beginRevocation(twitch, marked.signInId, pendingOnly = true))
        }
        assertTrue(tokens.acknowledgeUnconfirmedRevocation(twitch, marked.signInId))
        assertEquals(TokenManager.Revocation.Revoke(marked), tokens.beginRevocation(twitch, marked.signInId, pendingOnly = false))
    }

    /**
     * Review thread 5080875523: a retry revokes the tokens stored for the sign-in when it starts,
     * such as the renewed ones a failed Twitch revocation kept, in this process and after a
     * restart. A restart forgets that a revocation was in flight, so a new sign-in of the channel
     * takes the sign-in over again.
     */
    @Test
    fun beginRevocation_retriesWithTheTokensStoredWhenItStarts() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val account = ProviderAccount(twitch, "a1", "r1", 1L, "streamer", "chan-x")
        assertTrue(tokens.saveNewSignIn(account))
        assertEquals(TokenManager.Revocation.Revoke(account), tokens.beginRevocation(twitch, account.signInId, pendingOnly = false))
        assertTrue(tokens.beginRenewal(account))
        val renewed = account.copy(accessToken = "a1-new", refreshToken = "r1-new")
        assertTrue(tokens.keepRotatedTokens(renewed))
        // The revocation of the renewed tokens fails.
        assertTrue(tokens.handOverAfterRevocation(twitch, account.signInId))
        tokens.revocationEnded(account.signInId)
        assertEquals(TokenManager.Revocation.Revoke(renewed), tokens.beginRevocation(twitch, account.signInId, pendingOnly = false))
        tokens.revocationEnded(account.signInId)

        val restarted = tokenManager(disk.restarted())
        assertEquals(TokenManager.Revocation.Revoke(renewed), restarted.beginRevocation(twitch, account.signInId, pendingOnly = false))
        val fresh = tokenManager(disk.restarted())
        val again = ProviderAccount(twitch, "a2", "r2", 1L, "streamer", "chan-x")
        assertTrue(fresh.saveNewSignIn(again))
        assertNull(fresh.tokensToRevoke(twitch, account.signInId))
        assertEquals(TokenManager.Revocation.NothingToRevoke, fresh.beginRevocation(twitch, account.signInId, pendingOnly = true))
    }

    /**
     * Review thread 5080875523: when the coroutine that starts a revocation is cancelled as the
     * step that records it returns, the revocation is recorded as ended before the cancellation
     * is rethrown, so nothing stays in flight that no revocation will end: a later sign-in of the
     * channel still takes the sign-in over. Both providers.
     */
    @Test
    fun revocationCancelledAsItStarts_isNotLeftInFlight() = runTest {
        for (provider in StreamingProvider.entries) {
            val tokens = TokenManager(FakeTokenStorage(), Dispatchers.Unconfined, SilentTokenLog)
            val account = ProviderAccount(provider, "a1", "r1", 1L, "streamer", "chan-x")
            assertTrue(tokens.saveNewSignIn(account))
            var result: Result<TokenManager.Revocation>? = null
            val disconnect = launch(start = CoroutineStart.LAZY) {
                result = runCatching { tokens.beginRevocation(provider, account.signInId, pendingOnly = false) }
            }
            tokens.afterRevocationSelected = { _, _ -> disconnect.cancel() }
            disconnect.start()
            advanceUntilIdle()
            tokens.afterRevocationSelected = { _, _ -> }

            assertTrue(result!!.exceptionOrNull() is CancellationException, "${provider.name}: $result")
            val again = ProviderAccount(provider, "a2", "r2", 1L, "streamer", "chan-x")
            assertTrue(tokens.saveNewSignIn(again))
            assertNull(tokens.tokensToRevoke(provider, account.signInId), provider.name)
        }
    }

    private fun assertNotNullAccount(account: ProviderAccount?): ProviderAccount {
        assertTrue(account != null)
        return account!!
    }

    private fun TestScope.tokenManager(disk: FakeTokenStorage) =
        TokenManager(disk, StandardTestDispatcher(testScheduler), SilentTokenLog)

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
