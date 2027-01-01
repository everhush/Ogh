package com.ogh.app

import com.ogh.app.data.AppSettingsStore
import com.ogh.app.data.ProviderChoice
import com.ogh.app.data.ProviderDestinationSettings
import com.ogh.app.viewmodel.StreamViewModel
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.PrivacyStatus
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.io.IOException
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class StreamViewModelTest {

    @Test
    fun initialState_isIdle() {
        val vm = StreamViewModel()
        assertEquals(StreamState.IDLE, vm.streamState.value)
    }

    @Test
    fun initialStatusMessage_isReady() {
        val vm = StreamViewModel()
        assertEquals("Ready to stream", vm.statusMessage.value)
    }

    @Test
    fun initialDestinations_isEmpty() {
        val vm = StreamViewModel()
        assertTrue(vm.destinationRepository.destinations.value.isEmpty())
    }

    // --- Destination Management ---

    @Test
    fun addDestination_validInputs_succeeds() {
        val vm = StreamViewModel()
        val error = vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "test-key")
        assertNull(error)
        assertEquals(1, vm.destinationRepository.count())
    }

    @Test
    fun addDestination_invalidUrl_returnsError() {
        val vm = StreamViewModel()
        val error = vm.addDestination("YouTube", "http://invalid", "test-key")
        assertNotNull(error)
        assertEquals(0, vm.destinationRepository.count())
    }

    @Test
    fun addDestination_emptyName_returnsError() {
        val vm = StreamViewModel()
        val error = vm.addDestination("", "rtmp://test.com/live", "test-key")
        assertNotNull(error)
    }

    @Test
    fun addDestination_emptyKey_returnsError() {
        val vm = StreamViewModel()
        val error = vm.addDestination("Test", "rtmp://test.com/live", "")
        assertNotNull(error)
    }

    @Test
    fun removeDestination_removesCorrectly() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        vm.addDestination("Twitch", "rtmp://live.twitch.tv/app", "key2")
        assertEquals(2, vm.destinationRepository.count())

        val firstId = vm.destinationRepository.destinations.value.first().id
        vm.removeDestination(firstId)
        assertEquals(1, vm.destinationRepository.count())
    }

    @Test
    fun toggleDestination_togglesEnabledState() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        val id = vm.destinationRepository.destinations.value.first().id

        assertTrue(vm.destinationRepository.getById(id)!!.enabled)
        vm.toggleDestination(id)
        assertFalse(vm.destinationRepository.getById(id)!!.enabled)
        vm.toggleDestination(id)
        assertTrue(vm.destinationRepository.getById(id)!!.enabled)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerChoices_surviveRestartAndRecreationAndExcludeDisabledEndpoints() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts().apply {
                signIn(StreamingProvider.YOUTUBE)
                signIn(StreamingProvider.TWITCH)
            }
            val initial = StreamViewModel(providerSettings = store).withAccounts(accounts)
            initial.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = initial.destinationRepository.destinations.value.single()
            initial.restoreDestinations(listOf(manual))
            val youtube = initial.destinationRepository.destinations.value.single { it.type == DestinationType.YOUTUBE_OAUTH }
            initial.toggleDestination(youtube.id)
            runCurrent()
            initial.restoreDestinations(listOf(manual))
            assertFalse(initial.destinationRepository.getById(youtube.id)!!.enabled)

            val restarted = StreamViewModel(providerSettings = store).withAccounts(accounts)
            restarted.restoreDestinations(listOf(manual))
            restarted.setProviderEndpoints(
                mapOf(
                    DestinationType.YOUTUBE_OAUTH to "rtmps://youtube.example/live/fake",
                    DestinationType.TWITCH_OAUTH to "rtmps://twitch.example/live/fake",
                ),
                accounts.signIns.toMap(),
            )
            assertEquals(
                listOf("rtmps://example.com/live/fake-key", "rtmps://twitch.example/live/fake"),
                restarted.enabledStreamEndpoints(),
            )
            restarted.toggleDestination(youtube.id)
            runCurrent()

            val reenabled = StreamViewModel(providerSettings = store).withAccounts(accounts)
            reenabled.restoreDestinations(listOf(manual))
            assertTrue(reenabled.destinationRepository.getById(youtube.id)!!.enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerChoices_disconnectResetsOnlyThatProvider() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            val youtube = StreamingProvider.YOUTUBE
            val twitch = StreamingProvider.TWITCH
            accounts.signIn(youtube)
            val twitchSignIn = accounts.signIn(twitch)
            vm.restoreDestinations(emptyList())
            vm.destinationRepository.destinations.value.forEach { vm.toggleDestination(it.id) }
            runCurrent()

            vm.removeProviderDestination(twitch, twitchSignIn, forgetAccount = { accounts.remove(twitch) })
            vm.restoreDestinations(emptyList())
            assertEquals(listOf(DestinationType.YOUTUBE_OAUTH), vm.destinationRepository.destinations.value.map { it.type })
            assertTrue(vm.addProviderDestination(twitch, accounts.signIn(twitch)))
            assertEquals(
                listOf(DestinationType.TWITCH_OAUTH),
                vm.destinationRepository.getEnabledDestinations().map { it.type },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerChoices_disableAndDisconnectFailuresAreRetryable() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            val youtube = StreamingProvider.YOUTUBE
            val twitch = StreamingProvider.TWITCH
            val youtubeSignIn = accounts.signIn(youtube)
            store.setEnabled(twitch, accounts.signIn(twitch), false)
            vm.restoreDestinations(emptyList())
            val destination = vm.destinationRepository.destinations.value.single { it.type == DestinationType.YOUTUBE_OAUTH }

            store.failWrites = true
            vm.toggleDestination(destination.id)
            runCurrent()
            assertTrue(vm.destinationRepository.getById(destination.id)!!.enabled)
            assertNull(store.enabled(youtube))
            assertTrue(vm.destinationMessages.first().contains("Could not save"))
            assertTrue(vm.statusMessage.value.orEmpty().contains("Could not save"))

            var disconnectCalls = 0
            val disconnect: suspend () -> Boolean = { disconnectCalls++; true }
            store.failWrites = false
            vm.toggleDestination(destination.id)
            runCurrent()
            assertFalse(vm.removeProviderDestination(youtube, youtubeSignIn, revoke = {
                // A restart during revocation must not turn the provider on.
                assertEquals(false, store.enabled(youtube))
                false
            }))
            assertEquals(
                "Could not revoke YouTube access. Check your connection and try again.",
                vm.destinationMessages.first(),
            )
            assertEquals(false, store.enabled(youtube))
            assertFalse(vm.destinationRepository.getById(destination.id)!!.enabled)
            store.failWrites = true
            assertTrue(
                vm.removeProviderDestination(youtube, youtubeSignIn, disconnect, forgetAccount = { accounts.remove(youtube) }),
            )
            assertTrue(vm.destinationMessages.first().contains("could not clear"))
            assertEquals(false, store.enabled(youtube))
            store.failWrites = false
            val restarted = StreamViewModel(providerSettings = store).withAccounts(accounts)
            // A partial account read must not erase the absent provider's switch.
            restarted.restoreDestinations(emptyList(), accountsLoadedSuccessfully = false)
            assertFalse(restarted.destinationRepository.destinations.value.single().enabled)
            assertEquals(false, store.enabled(youtube))
            StreamViewModel(providerSettings = store).withAccounts(accounts).restoreDestinations(emptyList())
            assertNull(store.enabled(youtube))
            assertEquals(1, disconnectCalls)
            assertEquals(DestinationType.TWITCH_OAUTH, vm.destinationRepository.destinations.value.single().type)
            assertEquals(false, store.enabled(twitch))
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerChoices_readOrEnableWriteFailureKeepsProviderOff() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings(fail = true)
            val accounts = FakeAccounts()
            val signIn = accounts.signIn(StreamingProvider.YOUTUBE)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val destination = vm.destinationRepository.destinations.value.single()
            assertFalse(destination.enabled)

            vm.toggleDestination(destination.id)
            runCurrent()
            assertFalse(vm.destinationRepository.destinations.value.single().enabled)
            assertTrue(vm.statusMessage.value.startsWith("Could not save"))
            var disconnected = false
            assertTrue(vm.removeProviderDestination(StreamingProvider.YOUTUBE, signIn, revoke = {
                disconnected = true
                true
            }))
            assertTrue(disconnected)
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerRevocation_blocksGoLiveOnlyWhenThatProviderIsEnabled() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val youtubeSignIn = accounts.signIn(StreamingProvider.YOUTUBE)
            accounts.signIn(StreamingProvider.TWITCH)
            store.setEnabled(StreamingProvider.YOUTUBE, youtubeSignIn, false)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = vm.destinationRepository.destinations.value.single()
            vm.restoreDestinations(listOf(manual))
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    youtubeSignIn,
                    revoke = { revocation.await() },
                    forgetAccount = { accounts.remove(StreamingProvider.YOUTUBE) },
                )
            }
            runCurrent()

            // YouTube is off, so the manual and Twitch targets can go live while it is revoked.
            assertNull(vm.validateForStreaming())
            val twitch = vm.destinationRepository.destinations.value.single { it.type == DestinationType.TWITCH_OAUTH }
            vm.toggleDestination(twitch.id)
            runCurrent()
            assertFalse(vm.destinationRepository.getById(twitch.id)!!.enabled)

            revocation.complete(true)
            assertTrue(disconnect.await())
            assertTrue(vm.destinationRepository.destinations.value.none { it.type == DestinationType.YOUTUBE_OAUTH })

            val enabledRevocation = CompletableDeferred<Boolean>()
            val next = accounts.signIn(StreamingProvider.YOUTUBE)
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, next))
            val second = async {
                vm.removeProviderDestination(StreamingProvider.YOUTUBE, next, revoke = { enabledRevocation.await() })
            }
            runCurrent()
            assertEquals("Wait for YouTube to finish disconnecting.", vm.validateForStreaming())
            enabledRevocation.complete(false)
            assertFalse(second.await())
            assertNull(vm.validateForStreaming())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerRevocation_keepsAccountThatReplacedItMeanwhile() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val old = accounts.signIn(StreamingProvider.TWITCH)
            store.setEnabled(StreamingProvider.TWITCH, old, false)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            var forgotten = false
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(
                    StreamingProvider.TWITCH,
                    old,
                    revoke = { revocation.await() },
                    forgetAccount = {
                        forgotten = true
                        true
                    },
                )
            }
            runCurrent()

            val replacement = accounts.signIn(StreamingProvider.TWITCH)
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, replacement))
            revocation.complete(true)

            assertFalse(disconnect.await())
            assertFalse(forgotten)
            val destination = vm.destinationRepository.destinations.value.single()
            assertEquals(DestinationType.TWITCH_OAUTH, destination.type)
            assertTrue(destination.enabled)
            val restarted = StreamViewModel(providerSettings = store).withAccounts(accounts)
            restarted.restoreDestinations(emptyList())
            assertTrue(restarted.destinationRepository.destinations.value.single().enabled)

            // A connection whose account was removed while it waited is not reported as connected.
            assertTrue(
                vm.removeProviderDestination(
                    StreamingProvider.TWITCH,
                    replacement,
                    forgetAccount = { accounts.remove(StreamingProvider.TWITCH) },
                ),
            )
            assertFalse(vm.addProviderDestination(StreamingProvider.TWITCH, replacement))
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerReplacement_lateChannelLookupStartsOnAndStaleLookupIsDropped() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val old = accounts.signIn(StreamingProvider.YOUTUBE)
            store.setEnabled(StreamingProvider.YOUTUBE, old, false)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(StreamingProvider.YOUTUBE, old, revoke = { revocation.await() })
            }
            runCurrent()

            // A new account is stored during revocation; its channel lookup is still running.
            val replacement = accounts.signIn(StreamingProvider.YOUTUBE)
            val channelLookup = CompletableDeferred<Unit>()
            val connect = async {
                channelLookup.await()
                vm.addProviderDestination(StreamingProvider.YOUTUBE, replacement)
            }
            runCurrent()

            // Revocation finishes first and keeps the replacement account with the old row.
            revocation.complete(true)
            assertFalse(disconnect.await())
            runCurrent()
            assertFalse(vm.destinationRepository.destinations.value.single().enabled)

            // The late lookup must not inherit the old account's disabled switch.
            channelLookup.complete(Unit)
            assertTrue(connect.await())
            assertTrue(vm.destinationRepository.destinations.value.single().enabled)

            // A lookup superseded by a newer sign-in changes nothing.
            val youtube = vm.destinationRepository.destinations.value.single()
            vm.toggleDestination(youtube.id)
            runCurrent()
            val superseded = replacement
            accounts.signIn(StreamingProvider.YOUTUBE)
            assertFalse(vm.addProviderDestination(StreamingProvider.YOUTUBE, superseded))
            assertFalse(vm.destinationRepository.getById(youtube.id)!!.enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerReplacement_switchChangedBeforeLateLookupKeepsUsersChoice() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val old = accounts.signIn(StreamingProvider.YOUTUBE)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(StreamingProvider.YOUTUBE, old, revoke = { revocation.await() })
            }
            runCurrent()
            val replacement = accounts.signIn(StreamingProvider.YOUTUBE)
            revocation.complete(true)
            assertFalse(disconnect.await())

            // The user switches the kept destination off before the lookup finishes.
            val youtube = vm.destinationRepository.destinations.value.single()
            vm.toggleDestination(youtube.id)
            runCurrent()
            assertEquals(ProviderChoice(replacement, false), store.saved[StreamingProvider.YOUTUBE])
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, replacement))
            assertFalse(vm.destinationRepository.getById(youtube.id)!!.enabled)

            val restarted = StreamViewModel(providerSettings = store).withAccounts(accounts)
            restarted.restoreDestinations(emptyList())
            assertFalse(restarted.destinationRepository.destinations.value.single().enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerReconnect_afterFailedClearStartsOn() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val old = accounts.signIn(StreamingProvider.YOUTUBE)
            store.setEnabled(StreamingProvider.YOUTUBE, old, false)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            store.failWrites = true
            assertTrue(
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    old,
                    forgetAccount = { accounts.remove(StreamingProvider.YOUTUBE) },
                ),
            )
            assertEquals(false, store.enabled(StreamingProvider.YOUTUBE))

            store.failWrites = false
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, accounts.signIn(StreamingProvider.YOUTUBE)))
            assertTrue(vm.destinationRepository.destinations.value.single().enabled)

            val restarted = StreamViewModel(providerSettings = store).withAccounts(accounts)
            restarted.restoreDestinations(emptyList())
            assertTrue(restarted.destinationRepository.destinations.value.single().enabled)
            // The earlier sign-in's switch never applies again, so startup removes it.
            assertNull(store.saved[StreamingProvider.YOUTUBE])
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSwitch_successfulRetryClearsItsSaveError() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts().apply { signIn(StreamingProvider.YOUTUBE) }
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val destination = vm.destinationRepository.destinations.value.single()

            store.failWrites = true
            vm.toggleDestination(destination.id)
            runCurrent()
            assertEquals("Could not save the YouTube destination setting.", vm.statusMessage.value)

            store.failWrites = false
            vm.toggleDestination(destination.id)
            runCurrent()
            assertFalse(vm.destinationRepository.getById(destination.id)!!.enabled)
            assertEquals("Ready to stream", vm.statusMessage.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun restoreDestinations_duringSessionKeepsTheSessionsList() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts().apply { signIn(StreamingProvider.YOUTUBE) }
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            assertTrue(vm.beginPreparing())

            store.failReads = true
            vm.restoreDestinations(emptyList())

            assertTrue(vm.destinationRepository.destinations.value.single().enabled)
            assertEquals("Preparing stream…", vm.statusMessage.value)

            // The same once the session is live: recreation keeps the list and the live status.
            vm.onConnectionSuccess()
            val liveList = vm.destinationRepository.destinations.value
            vm.restoreDestinations(emptyList())

            assertEquals(StreamState.STREAMING, vm.streamState.value)
            assertEquals(liveList, vm.destinationRepository.destinations.value)
            assertTrue(vm.destinationRepository.destinations.value.single().enabled)
            assertEquals("Live", vm.statusMessage.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSwitch_successfulSaveClearsRestoreReadError() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            store.failReads = true
            val accounts = FakeAccounts().apply {
                signIn(StreamingProvider.YOUTUBE)
                signIn(StreamingProvider.TWITCH)
            }
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val loadError = "Could not load provider destination settings. Provider destinations are off."
            assertEquals(loadError, vm.statusMessage.value)
            store.failReads = false
            val youtube = vm.destinationRepository.destinations.value.single { it.type == DestinationType.YOUTUBE_OAUTH }
            val twitch = vm.destinationRepository.destinations.value.single { it.type == DestinationType.TWITCH_OAUTH }

            // A failed save must not keep the read error to restore after a later success.
            store.failWrites = true
            vm.toggleDestination(youtube.id)
            runCurrent()
            assertEquals("Could not save the YouTube destination setting.", vm.statusMessage.value)
            store.failWrites = false
            vm.toggleDestination(youtube.id)
            runCurrent()
            assertTrue(vm.destinationRepository.getById(youtube.id)!!.enabled)
            assertEquals("Ready to stream", vm.statusMessage.value)

            // A first successful save also clears it.
            val twitchOnly = FakeAccounts().apply { signIns[StreamingProvider.TWITCH] = accounts.signIns.getValue(StreamingProvider.TWITCH) }
            val restarted = StreamViewModel(providerSettings = FakeProviderSettings().apply { failReads = true })
                .withAccounts(twitchOnly)
            restarted.restoreDestinations(emptyList())
            assertEquals(loadError, restarted.statusMessage.value)
            restarted.toggleDestination(twitch.id)
            runCurrent()
            assertTrue(restarted.destinationRepository.getById(twitch.id)!!.enabled)
            assertEquals("Ready to stream", restarted.statusMessage.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerConnection_repeatedResultKeepsChoiceAndNewSignInStartsOn() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            val first = accounts.signIn(StreamingProvider.TWITCH)
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, first))
            val twitch = vm.destinationRepository.destinations.value.single()
            vm.toggleDestination(twitch.id)
            runCurrent()
            assertFalse(vm.destinationRepository.getById(twitch.id)!!.enabled)

            // The same sign-in reported again keeps the user's later choice.
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, first))
            assertFalse(vm.destinationRepository.getById(twitch.id)!!.enabled)
            assertTrue(vm.enabledStreamEndpoints().isEmpty())

            // A new sign-in does not inherit it.
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, accounts.signIn(StreamingProvider.TWITCH)))
            assertTrue(vm.destinationRepository.getById(twitch.id)!!.enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerConnection_duringSessionShowsAfterSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val old = accounts.signIn(StreamingProvider.YOUTUBE)
            store.setEnabled(StreamingProvider.YOUTUBE, old, false)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = vm.destinationRepository.destinations.value.single()
            vm.restoreDestinations(listOf(manual))
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(StreamingProvider.YOUTUBE, old, revoke = { revocation.await() })
            }
            runCurrent()

            // YouTube is off, so a manual-only stream starts while it is revoked.
            assertNull(vm.validateForStreaming())
            assertTrue(vm.beginPreparing())
            val sessionList = vm.destinationRepository.destinations.value
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, accounts.signIn(StreamingProvider.YOUTUBE)))
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, accounts.signIn(StreamingProvider.TWITCH)))
            assertEquals(sessionList, vm.destinationRepository.destinations.value)

            revocation.complete(true)
            assertFalse(disconnect.await())
            runCurrent()
            assertEquals(sessionList, vm.destinationRepository.destinations.value)

            vm.preparationFailed("Stopped", isError = false)
            runCurrent()
            val enabled = vm.destinationRepository.getEnabledDestinations().map { it.type }.toSet()
            assertEquals(
                setOf(DestinationType.RTMP_MANUAL, DestinationType.YOUTUBE_OAUTH, DestinationType.TWITCH_OAUTH),
                enabled,
            )

            val restarted = StreamViewModel(providerSettings = store).withAccounts(accounts)
            restarted.restoreDestinations(listOf(manual))
            assertEquals(enabled, restarted.destinationRepository.getEnabledDestinations().map { it.type }.toSet())
        } finally {
            Dispatchers.resetMain()
        }
    }

    // --- Streaming Validation ---

    @Test
    fun validateForStreaming_noDestinations_returnsError() {
        val vm = StreamViewModel()
        assertNotNull(vm.validateForStreaming())
    }

    @Test
    fun validateForStreaming_withEnabledDestination_returnsNull() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        assertNull(vm.validateForStreaming())
    }

    @Test
    fun validateForStreaming_allDisabled_returnsError() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        val id = vm.destinationRepository.destinations.value.first().id
        vm.toggleDestination(id)
        assertNotNull(vm.validateForStreaming())
    }

    @Test
    fun enabledManualDestinations_returnsEveryEnabledManualTarget() = runTest {
        val vm = StreamViewModel()
        vm.addDestination("Primary", "rtmp://one.example/live", "key1")
        vm.addDestination("Backup", "rtmps://two.example/live", "key2")
        vm.addDestination("Disabled", "rtmp://three.example/live", "key3")
        vm.toggleDestination(vm.destinationRepository.destinations.value.last().id)
        val accounts = FakeAccounts()
        vm.withAccounts(accounts).addProviderDestination(StreamingProvider.TWITCH, accounts.signIn(StreamingProvider.TWITCH))

        assertEquals(
            listOf("Primary", "Backup"),
            vm.enabledManualDestinations().map { it.name },
        )
    }

    @Test
    fun enabledStreamEndpoints_combinesManualAndResolvedProviderTargets() = runTest {
        val vm = StreamViewModel()
        vm.addDestination("Manual", "rtmp://one.example/live", "key1")
        val accounts = FakeAccounts()
        vm.withAccounts(accounts).addProviderDestination(StreamingProvider.TWITCH, accounts.signIn(StreamingProvider.TWITCH))
        vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/user-key"),
            accounts.signIns.toMap(),
        )

        assertEquals(
            listOf(
                "rtmp://one.example/live/key1",
                "rtmp://live.twitch.tv/app/user-key",
            ),
            vm.enabledStreamEndpoints(),
        )
    }

    @Test
    fun enabledStreamEndpoints_excludesDisabledProviderTarget() = runTest {
        val vm = StreamViewModel()
        val accounts = FakeAccounts()
        vm.withAccounts(accounts).addProviderDestination(StreamingProvider.TWITCH, accounts.signIn(StreamingProvider.TWITCH))
        val twitch = vm.destinationRepository.destinations.value.single()
        vm.toggleDestination(twitch.id)
        vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/user-key"),
            accounts.signIns.toMap(),
        )

        assertTrue(vm.enabledStreamEndpoints().isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerReplacement_failedSwitchSaveStillStartsReplacementOn() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val old = accounts.signIn(StreamingProvider.YOUTUBE)
            store.setEnabled(StreamingProvider.YOUTUBE, old, false)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(StreamingProvider.YOUTUBE, old, revoke = { revocation.await() })
            }
            runCurrent()
            val replacement = accounts.signIn(StreamingProvider.YOUTUBE)
            revocation.complete(true)
            assertFalse(disconnect.await())
            runCurrent()

            // The user's attempt to switch the row on fails to save, so it never takes effect.
            val youtube = vm.destinationRepository.destinations.value.single()
            store.failWrites = true
            vm.toggleDestination(youtube.id)
            runCurrent()
            assertFalse(vm.destinationRepository.getById(youtube.id)!!.enabled)

            // The replacement's late lookup still starts it on.
            store.failWrites = false
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, replacement))
            assertTrue(vm.destinationRepository.getById(youtube.id)!!.enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerConnection_deferredDuringSessionIsDroppedWhenItsAccountIsRemoved() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = vm.destinationRepository.destinations.value.single()
            vm.restoreDestinations(listOf(manual))
            assertTrue(vm.beginPreparing())
            val sessionList = vm.destinationRepository.destinations.value

            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, accounts.signIn(StreamingProvider.YOUTUBE)))
            assertEquals(sessionList, vm.destinationRepository.destinations.value)

            // The account is removed before the session ends.
            accounts.remove(StreamingProvider.YOUTUBE)
            vm.preparationFailed("Stopped", isError = false)
            runCurrent()
            assertEquals(listOf(manual), vm.destinationRepository.destinations.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Review thread 5068797983: a queued connection must not survive Activity recreation. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerConnection_deferredDuringSessionIsDroppedAfterRecreationAndAccountRemoval() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val vm = StreamViewModel(providerSettings = FakeProviderSettings())
            val firstActivity = FakeAccounts()
            vm.withAccounts(firstActivity)
            vm.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = vm.destinationRepository.destinations.value.single()
            vm.restoreDestinations(listOf(manual))
            assertTrue(vm.beginPreparing())
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, firstActivity.signIn(StreamingProvider.YOUTUBE)))

            // The Activity is recreated and attaches its account store; the old one is never updated again.
            val recreated = FakeAccounts().apply { signIns.putAll(firstActivity.signIns) }
            vm.withAccounts(recreated)
            // The account is removed through the recreated Activity before the session ends.
            recreated.remove(StreamingProvider.YOUTUBE)

            vm.preparationFailed("Stopped", isError = false)
            runCurrent()
            assertEquals(listOf(manual), vm.destinationRepository.destinations.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun restoreDestinations_onRecreationKeepsSwitchesDespiteReadError() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts().apply {
                signIn(StreamingProvider.YOUTUBE)
                signIn(StreamingProvider.TWITCH)
            }
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val twitch = vm.destinationRepository.destinations.value.single { it.type == DestinationType.TWITCH_OAUTH }
            vm.toggleDestination(twitch.id)
            runCurrent()
            val before = vm.destinationRepository.destinations.value

            // Activity recreation outside a session while preferences cannot be read.
            store.failReads = true
            vm.restoreDestinations(emptyList())
            assertEquals(before, vm.destinationRepository.destinations.value)
            assertEquals("Ready to stream", vm.statusMessage.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Review architecture finding: a later sign-in during a session replaces the queued one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerConnection_secondSignInDuringSessionReplacesQueuedConnection() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = vm.destinationRepository.destinations.value.single()
            vm.restoreDestinations(listOf(manual))
            assertTrue(vm.beginPreparing())

            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, accounts.signIn(StreamingProvider.TWITCH)))
            val second = accounts.signIn(StreamingProvider.TWITCH)
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, second))

            vm.preparationFailed("Stopped", isError = false)
            runCurrent()
            val twitch = vm.destinationRepository.destinations.value.single { it.type == DestinationType.TWITCH_OAUTH }
            assertTrue(twitch.enabled)
            // The row belongs to the second sign-in, so its switch is saved for that sign-in.
            vm.toggleDestination(twitch.id)
            runCurrent()
            assertEquals(ProviderChoice(second, false), store.saved[StreamingProvider.TWITCH])
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun providerAccount_sameSignInSurvivesChannelDetailsAndTokenRefreshOrRotation() {
        val account = ProviderAccount(StreamingProvider.TWITCH, "access", "refresh", 1L)
        val enriched = account.copy(userName = "Channel", channelId = "UC123")
        val refreshed = enriched.copy(accessToken = "access-2", expiresAtMs = 2L)
        val rotated = refreshed.copy(refreshToken = "refresh-2")
        val replacement = ProviderAccount(StreamingProvider.TWITCH, "access", "refresh", 1L)

        assertTrue(account.isSameSignIn(enriched))
        assertTrue(account.isSameSignIn(refreshed))
        assertTrue(account.isSameSignIn(rotated))
        assertFalse(account.isSameSignIn(replacement))
        assertFalse(account.isSameSignIn(null))
        assertFalse(account.isSameSignIn(account.copy(provider = StreamingProvider.YOUTUBE)))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerDisconnect_duringChannelLookupRetiresThatConnection() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            // The account is stored and offered for disconnection before its channel lookup ends.
            val signIn = accounts.signIn(StreamingProvider.YOUTUBE)
            var forgotten = false
            assertTrue(
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    signIn,
                    forgetAccount = {
                        forgotten = true
                        accounts.remove(StreamingProvider.YOUTUBE)
                    },
                ),
            )
            assertTrue(forgotten)

            // The revoked sign-in's late lookup must not publish its destination.
            assertFalse(vm.addProviderDestination(StreamingProvider.YOUTUBE, signIn))
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())
            assertNull(store.saved[StreamingProvider.YOUTUBE])

            // A later sign-in connects normally.
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, accounts.signIn(StreamingProvider.YOUTUBE)))
            assertTrue(vm.destinationRepository.destinations.value.single().enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review threads 5068797970 and 5068797980: a stored replacement whose connection was
     * interrupted, by process death during its channel lookup or otherwise, starts on after
     * restart even though an earlier account's switch was left off.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSignIn_interruptedReplacementStartsOnAfterRestart() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val old = accounts.signIn(StreamingProvider.YOUTUBE)
            store.setEnabled(StreamingProvider.YOUTUBE, old, false)
            // An earlier, disconnected Twitch account's switch could not be cleared.
            store.setEnabled(StreamingProvider.TWITCH, "disconnected-sign-in", false)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList(), accountsLoadedSuccessfully = false)
            val revocation = CompletableDeferred<Boolean>()
            async {
                vm.removeProviderDestination(StreamingProvider.YOUTUBE, old, revoke = { revocation.await() })
            }
            runCurrent()

            // Both replacements are stored, then the process dies before either adds its destination.
            accounts.signIn(StreamingProvider.YOUTUBE)
            accounts.signIn(StreamingProvider.TWITCH)
            val persisted = store.copy()
            val restarted = StreamViewModel(providerSettings = persisted).withAccounts(accounts.copy())
            restarted.restoreDestinations(emptyList())
            val enabled = restarted.destinationRepository.destinations.value.associate { it.type to it.enabled }
            assertEquals(true, enabled[DestinationType.YOUTUBE_OAUTH])
            assertEquals(true, enabled[DestinationType.TWITCH_OAUTH])
            revocation.complete(false)
            runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review thread 5068797976 and the matching architecture finding: the old account's Off
     * choice stays saved while it is stored, across a failed or cancelled revocation and process
     * death, whatever sign-in is in progress.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSignIn_duringRevocationKeepsTheStoredAccountsChoice() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val old = accounts.signIn(StreamingProvider.YOUTUBE)
            store.setEnabled(StreamingProvider.YOUTUBE, old, false)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())

            // A sign-in is still exchanging its tokens when revocation is cancelled.
            val cancelled = async {
                vm.removeProviderDestination(StreamingProvider.YOUTUBE, old, revoke = { CompletableDeferred<Boolean>().await() })
            }
            runCurrent()
            val processDeath = StreamViewModel(providerSettings = store.copy()).withAccounts(accounts.copy())
            processDeath.restoreDestinations(emptyList())
            assertFalse(processDeath.destinationRepository.destinations.value.single().enabled)
            cancelled.cancel()
            runCurrent()
            assertEquals(ProviderChoice(old, false), store.saved[StreamingProvider.YOUTUBE])

            // A failed revocation also keeps it.
            assertFalse(vm.removeProviderDestination(StreamingProvider.YOUTUBE, old, revoke = { false }))
            assertFalse(vm.destinationRepository.destinations.value.single().enabled)
            val restarted = StreamViewModel(providerSettings = store.copy()).withAccounts(accounts.copy())
            restarted.restoreDestinations(emptyList())
            assertFalse(restarted.destinationRepository.destinations.value.single().enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review thread 5069106983: sign-in completion belongs to the view model, so it finishes and
     * reports its result after the Activity that started it is destroyed.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSignIn_completesAndReportsAfterTheActivityIsGone() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val accounts = FakeAccounts()
            val vm = StreamViewModel(providerSettings = FakeProviderSettings()).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val approval = CompletableDeferred<ProviderAccount>()
            val activityScope = CoroutineScope(coroutineContext + Job())

            activityScope.launch {
                vm.completeProviderSignIn(
                    StreamingProvider.TWITCH,
                    attemptId = vm.beginProviderSignIn(StreamingProvider.TWITCH),
                    resolveAccount = { approval.await() },
                    saveAccount = { account, _ -> accounts.signIns[account.provider] = account.signInId; true },
                )
            }
            runCurrent()
            activityScope.cancel()
            val account = ProviderAccount(StreamingProvider.TWITCH, "access", "refresh", 1L, "streamer")
            approval.complete(account)
            advanceUntilIdle()

            assertEquals(account.signInId, accounts.signIns[StreamingProvider.TWITCH])
            assertTrue(vm.destinationRepository.destinations.value.single().enabled)
            assertEquals("Connected to Twitch", vm.destinationMessages.first())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSignIn_failureIsReportedAfterTheActivityIsGone() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val accounts = FakeAccounts()
            val vm = StreamViewModel(providerSettings = FakeProviderSettings()).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val lookup = CompletableDeferred<ProviderAccount>()
            val activityScope = CoroutineScope(coroutineContext + Job())

            activityScope.launch {
                vm.completeProviderSignIn(
                    StreamingProvider.YOUTUBE,
                    attemptId = vm.beginProviderSignIn(StreamingProvider.YOUTUBE),
                    resolveAccount = { lookup.await() },
                    saveAccount = { _, _ -> error("A failed lookup stores nothing") },
                )
            }
            runCurrent()
            activityScope.cancel()
            lookup.completeExceptionally(IOException("Could not load the YouTube channel"))
            advanceUntilIdle()

            assertNull(accounts.signIns[StreamingProvider.YOUTUBE])
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())
            assertEquals("Could not load the YouTube channel", vm.destinationMessages.first())

            vm.completeProviderSignIn(
                StreamingProvider.YOUTUBE,
                attemptId = vm.beginProviderSignIn(StreamingProvider.YOUTUBE),
                resolveAccount = { ProviderAccount(StreamingProvider.YOUTUBE, "access", "refresh", 1L) },
                saveAccount = { _, _ -> false },
            )
            advanceUntilIdle()
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())
            assertEquals("Secure account storage is unavailable", vm.destinationMessages.first())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerDisconnect_finishesAfterTheActivityIsGone() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val signIn = accounts.signIn(StreamingProvider.YOUTUBE)
            store.setEnabled(StreamingProvider.YOUTUBE, signIn, false)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val revocation = CompletableDeferred<Boolean>()
            val activityScope = CoroutineScope(coroutineContext + Job())

            activityScope.launch {
                vm.disconnectProvider(
                    StreamingProvider.YOUTUBE,
                    signIn,
                    revoke = { revocation.await() },
                    forgetAccount = { accounts.remove(StreamingProvider.YOUTUBE) },
                )
            }
            runCurrent()
            activityScope.cancel()
            revocation.complete(true)
            advanceUntilIdle()

            assertNull(accounts.signIns[StreamingProvider.YOUTUBE])
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())
            assertNull(store.saved[StreamingProvider.YOUTUBE])
            assertEquals("Disconnected from YouTube", vm.destinationMessages.first())
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review thread 5070736052: a YouTube channel lookup that finishes after a newer sign-in
     * completed must not replace that sign-in or turn its destination back on.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSignIn_supersededCompletionIsNotSaved() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val saved = mutableListOf<ProviderAccount>()
            val save: suspend (ProviderAccount, () -> Boolean) -> Boolean = { account, _ ->
                saved += account
                accounts.signIns[account.provider] = account.signInId
                true
            }
            val lookupA = CompletableDeferred<ProviderAccount>()
            vm.completeProviderSignIn(
                StreamingProvider.YOUTUBE,
                attemptId = vm.beginProviderSignIn(StreamingProvider.YOUTUBE),
                resolveAccount = { lookupA.await() },
                saveAccount = save,
            )
            runCurrent()

            val accountB = ProviderAccount(StreamingProvider.YOUTUBE, "access-b", "refresh-b", 1L, "B")
            vm.completeProviderSignIn(
                StreamingProvider.YOUTUBE,
                attemptId = vm.beginProviderSignIn(StreamingProvider.YOUTUBE),
                resolveAccount = { accountB },
                saveAccount = save,
            )
            advanceUntilIdle()
            val row = vm.destinationRepository.destinations.value.single()
            vm.toggleDestination(row.id)
            advanceUntilIdle()

            lookupA.complete(ProviderAccount(StreamingProvider.YOUTUBE, "access-a", "refresh-a", 1L, "A"))
            advanceUntilIdle()

            assertEquals(listOf(accountB), saved)
            assertEquals(accountB.signInId, accounts.signIns[StreamingProvider.YOUTUBE])
            assertFalse(vm.destinationRepository.destinations.value.single().enabled)
            assertEquals(ProviderChoice(accountB.signInId, false), store.saved[StreamingProvider.YOUTUBE])
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review thread 5070736052: a newer sign-in or a disconnect makes a pending attempt stale, so
     * it neither saves nor runs its failure cleanup; the current attempt still does.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSignIn_newerSignInOrDisconnectSupersedesPendingAttempt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val stored = accounts.signIn(StreamingProvider.YOUTUBE)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())

            // A disconnect started after the attempt makes its late success stale.
            val lookup = CompletableDeferred<ProviderAccount>()
            vm.completeProviderSignIn(
                StreamingProvider.YOUTUBE,
                attemptId = vm.beginProviderSignIn(StreamingProvider.YOUTUBE),
                resolveAccount = { lookup.await() },
                saveAccount = { _, _ -> error("A superseded attempt saves nothing") },
            )
            runCurrent()
            assertTrue(
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    stored,
                    forgetAccount = { accounts.remove(StreamingProvider.YOUTUBE) },
                ),
            )
            assertEquals("Disconnected from YouTube", vm.destinationMessages.first())
            lookup.complete(ProviderAccount(StreamingProvider.YOUTUBE, "access", "refresh", 1L))
            advanceUntilIdle()
            assertNull(accounts.signIns[StreamingProvider.YOUTUBE])
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())

            // A newer sign-in makes an earlier failing attempt stale: no cleanup, no message.
            val failing = CompletableDeferred<Unit>()
            var earlierWasCurrent: Boolean? = null
            vm.completeProviderSignIn(
                StreamingProvider.YOUTUBE,
                attemptId = vm.beginProviderSignIn(StreamingProvider.YOUTUBE),
                resolveAccount = { isCurrent ->
                    failing.await()
                    earlierWasCurrent = isCurrent()
                    throw IOException("Earlier lookup failed")
                },
                saveAccount = { _, _ -> error("A failed lookup stores nothing") },
            )
            runCurrent()
            val newer = CompletableDeferred<Unit>()
            var newerWasCurrent: Boolean? = null
            vm.completeProviderSignIn(
                StreamingProvider.YOUTUBE,
                attemptId = vm.beginProviderSignIn(StreamingProvider.YOUTUBE),
                resolveAccount = { isCurrent ->
                    newer.await()
                    newerWasCurrent = isCurrent()
                    throw IOException("Could not load the YouTube channel")
                },
                saveAccount = { _, _ -> error("A failed lookup stores nothing") },
            )
            runCurrent()
            failing.complete(Unit)
            advanceUntilIdle()
            newer.complete(Unit)
            advanceUntilIdle()

            assertEquals(false, earlierWasCurrent)
            assertEquals(true, newerWasCurrent)
            assertEquals("Could not load the YouTube channel", vm.destinationMessages.first())
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review thread 5070736041: when storage drops an account, its row is removed once the
     * session no longer locks the list, and the session's list is kept until then.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerAccountDroppedByStorage_rowIsRemovedOnceTheSessionEnds() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts().apply { signIn(StreamingProvider.YOUTUBE) }
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = vm.destinationRepository.destinations.value.single()
            vm.restoreDestinations(listOf(manual))
            assertTrue(vm.beginPreparing())
            val sessionList = vm.destinationRepository.destinations.value

            accounts.remove(StreamingProvider.YOUTUBE)
            vm.dropDestinationsWithoutAccount()
            assertEquals(sessionList, vm.destinationRepository.destinations.value)

            vm.preparationFailed("Reconnect YouTube before going live")
            vm.dropDestinationsWithoutAccount()
            assertEquals(listOf(manual), vm.destinationRepository.destinations.value)
            assertNull(vm.validateForStreaming())
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Review thread 5070736041: a row whose account is gone can still be switched off. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerRowWithoutAccount_canBeSwitchedOff() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts().apply { signIn(StreamingProvider.TWITCH) }
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val row = vm.destinationRepository.destinations.value.single()

            accounts.remove(StreamingProvider.TWITCH)
            vm.toggleDestination(row.id)
            runCurrent()

            assertFalse(vm.destinationRepository.getById(row.id)!!.enabled)
            assertNull(store.saved[StreamingProvider.TWITCH])
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review architecture finding (fce51d5): a sign-in that replaces an enabled one while Go Live
     * prepares must not supply that preparation's credentials.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun goLive_usesOnlyTheSignInShownWhenPreparationStarted() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val accounts = FakeAccounts()
            val shown = accounts.signIn(StreamingProvider.TWITCH)
            val vm = StreamViewModel(providerSettings = FakeProviderSettings()).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            assertTrue(vm.beginPreparing())

            val replacement = ProviderAccount(StreamingProvider.TWITCH, "access-b", "refresh-b", 1L)
            accounts.signIns[StreamingProvider.TWITCH] = replacement.signInId
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, replacement.signInId))

            val error = assertFailsWith<IllegalStateException> {
                vm.accountForPreparation(StreamingProvider.TWITCH, replacement)
            }
            assertEquals("Twitch was reconnected while preparing. Go Live again.", error.message)
            val original = ProviderAccount(StreamingProvider.TWITCH, "access-a", "refresh-a", 1L, signInId = shown)
            assertEquals(original, vm.accountForPreparation(StreamingProvider.TWITCH, original))
            assertEquals(
                "Reconnect Twitch before going live",
                assertFailsWith<IllegalStateException> { vm.accountForPreparation(StreamingProvider.TWITCH, null) }.message,
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review thread on MainActivity (77417cb): a sign-in replaced after endpoint resolution must
     * not go live. Capture is handed endpoints only with the sign-ins that produced them, and
     * those must still be the prepared, stored sign-ins; the session list stays as it is.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun goLive_failsWhenAPreparedSignInIsReplacedBeforeCapture() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val accounts = FakeAccounts()
            val prepared = accounts.signIn(StreamingProvider.TWITCH)
            val vm = StreamViewModel(providerSettings = FakeProviderSettings()).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            assertTrue(vm.beginPreparing())
            val sessionList = vm.destinationRepository.destinations.value
            vm.setProviderEndpoints(
                mapOf(DestinationType.TWITCH_OAUTH to "rtmps://twitch.example/live/a"),
                mapOf(StreamingProvider.TWITCH to prepared),
            )
            // A pending approval stores a replacement while the stream key request was in flight.
            val replacement = accounts.signIn(StreamingProvider.TWITCH)
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, replacement))

            vm.startPreparedStream()

            assertEquals(StreamState.ERROR, vm.streamState.value)
            assertEquals("Twitch was reconnected while preparing. Go Live again.", vm.statusMessage.value)
            assertEquals(sessionList, vm.destinationRepository.destinations.value)

            // The replacement is shown once the session ends and is the sign-in Go Live prepares
            // next; endpoints produced by the earlier sign-in are refused the same way.
            runCurrent()
            assertTrue(vm.beginPreparing())
            vm.setProviderEndpoints(
                mapOf(DestinationType.TWITCH_OAUTH to "rtmps://twitch.example/live/a"),
                mapOf(StreamingProvider.TWITCH to prepared),
            )
            vm.startPreparedStream()
            assertEquals("Twitch was reconnected while preparing. Go Live again.", vm.statusMessage.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review architecture finding (77417cb): when the account vanished during revocation without
     * a confirmed removal of that sign-in, disconnection fails and keeps its saved switch.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerDisconnect_keepsSwitchUnlessRemovalOfThatSignInIsConfirmed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val accounts = FakeAccounts()
            val signIn = accounts.signIn(StreamingProvider.YOUTUBE)
            store.setEnabled(StreamingProvider.YOUTUBE, signIn, false)
            val vm = StreamViewModel(providerSettings = store).withAccounts(accounts)
            vm.restoreDestinations(emptyList())

            assertFalse(
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    signIn,
                    // A failed replacement save drops the account from memory during revocation.
                    revoke = { accounts.remove(StreamingProvider.YOUTUBE) },
                    forgetAccount = { false },
                ),
            )
            assertEquals(ProviderChoice(signIn, false), store.saved[StreamingProvider.YOUTUBE])

            // Once removal of that sign-in is confirmed, a retry finishes the disconnect.
            assertTrue(vm.removeProviderDestination(StreamingProvider.YOUTUBE, signIn, forgetAccount = { true }))
            assertNull(store.saved[StreamingProvider.YOUTUBE])
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review thread and architecture finding (77417cb): attempts are ordered by when Connect was
     * pressed, not by when authorization hands them over, and a disconnect retires any attempt
     * started before it. An attempt restored after process death is adopted if nothing newer started.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSignIn_attemptsAreOrderedByConnectNotByHandover() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val accounts = FakeAccounts()
            val stored = accounts.signIn(StreamingProvider.YOUTUBE)
            val vm = StreamViewModel(providerSettings = FakeProviderSettings()).withAccounts(accounts)
            vm.restoreDestinations(emptyList())
            val saved = mutableListOf<ProviderAccount>()
            val save: suspend (ProviderAccount, () -> Boolean) -> Boolean = { account, _ ->
                saved += account
                accounts.signIns[account.provider] = account.signInId
                true
            }

            val first = vm.beginProviderSignIn(StreamingProvider.TWITCH)
            val second = vm.beginProviderSignIn(StreamingProvider.TWITCH)
            val accountB = ProviderAccount(StreamingProvider.TWITCH, "access-b", "refresh-b", 1L)
            vm.completeProviderSignIn(StreamingProvider.TWITCH, second, resolveAccount = { accountB }, saveAccount = save)
            advanceUntilIdle()
            val accountA = ProviderAccount(StreamingProvider.TWITCH, "access-a", "refresh-a", 1L)
            vm.completeProviderSignIn(StreamingProvider.TWITCH, first, resolveAccount = { accountA }, saveAccount = save)
            advanceUntilIdle()
            assertEquals(listOf(accountB), saved)
            assertEquals(accountB.signInId, accounts.signIns[StreamingProvider.TWITCH])

            val pending = vm.beginProviderSignIn(StreamingProvider.YOUTUBE)
            assertTrue(
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    stored,
                    forgetAccount = { accounts.remove(StreamingProvider.YOUTUBE) },
                ),
            )
            vm.completeProviderSignIn(
                StreamingProvider.YOUTUBE,
                pending,
                resolveAccount = { ProviderAccount(StreamingProvider.YOUTUBE, "access", "refresh", 1L) },
                saveAccount = save,
            )
            advanceUntilIdle()
            assertNull(accounts.signIns[StreamingProvider.YOUTUBE])

            val restarted = StreamViewModel(providerSettings = FakeProviderSettings()).withAccounts(accounts)
            restarted.restoreDestinations(emptyList())
            val accountC = ProviderAccount(StreamingProvider.YOUTUBE, "access-c", "refresh-c", 1L)
            restarted.completeProviderSignIn(
                StreamingProvider.YOUTUBE,
                "attempt-from-saved-state",
                resolveAccount = { accountC },
                saveAccount = save,
            )
            advanceUntilIdle()
            assertEquals(accountC.signInId, accounts.signIns[StreamingProvider.YOUTUBE])
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * Review comment outside the diff (77417cb): preparation cut short by cancellation is not
     * reported as a failure, and does not leave the configuration locked.
     */
    @Test
    fun preparationInterrupted_returnsToIdleWithoutAnError() {
        val vm = StreamViewModel()
        vm.addDestination("Manual", "rtmp://example.com/live", "key")
        assertTrue(vm.beginPreparing())

        vm.preparationInterrupted()

        assertEquals(StreamState.IDLE, vm.streamState.value)
        assertFalse(vm.streamState.value.locksConfiguration)
        assertEquals("Stream preparation was interrupted. Go Live again.", vm.statusMessage.value)

        // Only a preparation can be interrupted.
        vm.onConnectionSuccess()
        vm.preparationInterrupted()
        assertEquals(StreamState.STREAMING, vm.streamState.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun preparingSession_rejectsDestinationAndSettingsChanges() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            preparingSessionRejectsChanges()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private suspend fun preparingSessionRejectsChanges() {
        val vm = StreamViewModel()
        val accounts = FakeAccounts()
        vm.withAccounts(accounts)
        vm.addDestination("Primary", "rtmps://example.com/live", "key")
        val destination = vm.destinationRepository.destinations.value.single()
        val originalVideo = vm.videoSettings.value
        val originalAudio = vm.audioSettings.value
        val originalMetadata = vm.streamMetadata.value

        assertTrue(vm.beginPreparing())

        assertEquals(
            "Stop streaming to change setup.",
            vm.addDestination("Other", "rtmps://other.example/live", "key"),
        )
        assertEquals(
            "Stop streaming to change setup.",
            vm.updateDestination(
                destination.id,
                "Changed",
                destination.rtmpUrl,
                destination.streamKey,
                destination.colorHex,
            ),
        )
        assertFalse(
            vm.removeProviderDestination(
                StreamingProvider.YOUTUBE,
                accounts.signIn(StreamingProvider.YOUTUBE),
                revoke = { error("Must stay locked") },
                forgetAccount = { error("Must stay locked") },
            ),
        )
        assertEquals("Stop streaming to change setup.", vm.destinationMessages.first())
        vm.toggleDestination(destination.id)
        vm.removeDestination(destination.id)
        vm.addProviderDestination(StreamingProvider.YOUTUBE, accounts.signIns.getValue(StreamingProvider.YOUTUBE))
        vm.updateVideoSettings(originalVideo.copy(fps = 60))
        vm.toggleMicrophone()
        vm.toggleSystemAudio()
        vm.updateStreamMetadata(originalMetadata.copy(title = "Changed"))

        assertEquals(listOf(destination), vm.destinationRepository.destinations.value)
        assertEquals(originalVideo, vm.videoSettings.value)
        assertEquals(originalAudio, vm.audioSettings.value)
        assertEquals(originalMetadata, vm.streamMetadata.value)
    }

    @Test
    fun audioControls_toggleSourcesIndependently() {
        val vm = StreamViewModel()

        vm.toggleMicrophone()
        assertFalse(vm.audioSettings.value.enableMicrophone)
        assertTrue(vm.audioSettings.value.enableSystemAudio)

        vm.toggleSystemAudio()
        assertFalse(vm.audioSettings.value.enableMicrophone)
        assertFalse(vm.audioSettings.value.enableSystemAudio)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun rapidSettingsChanges_persistLatestSnapshotLast() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val store = DelayedFirstSaveStore()
            val vm = StreamViewModel(store)
            advanceUntilIdle()

            vm.toggleMicrophone()
            runCurrent()
            vm.toggleMicrophone()
            advanceUntilIdle()

            assertEquals(2, store.saveCount)
            assertTrue(store.persisted.audioSettings.enableMicrophone)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun stoppedSession_allowsConfigurationChangesAgain() {
        val vm = StreamViewModel()
        assertTrue(vm.beginPreparing())
        vm.stopStreaming()

        assertNull(vm.addDestination("Primary", "rtmps://example.com/live", "key"))
        assertEquals(1, vm.destinationRepository.count())
    }

    // --- State Changes ---

    @Test
    fun stopStreaming_setsStoppedState() {
        val vm = StreamViewModel()
        vm.stopStreaming()
        assertEquals(StreamState.STOPPED, vm.streamState.value)
        assertEquals("Stream stopped", vm.statusMessage.value)
    }

    @Test
    fun onConnectionSuccess_setsStreamingState() {
        val vm = StreamViewModel()
        vm.onConnectionSuccess()
        assertEquals(StreamState.STREAMING, vm.streamState.value)
    }

    @Test
    fun onConnectionFailed_setsErrorState() {
        val vm = StreamViewModel()
        vm.onConnectionFailed("timeout")
        assertEquals(StreamState.ERROR, vm.streamState.value)
    }

    @Test
    fun onDisconnect_setsStoppedState() {
        val vm = StreamViewModel()
        vm.onDisconnect()
        assertEquals(StreamState.STOPPED, vm.streamState.value)
    }

    @Test
    fun userStop_isNotOverwrittenByDisconnectCallback() {
        val vm = StreamViewModel()

        vm.stopStreaming()
        vm.onDisconnect()

        assertEquals(StreamState.STOPPED, vm.streamState.value)
        assertEquals("Stream stopped", vm.statusMessage.value)
    }

    @Test
    fun onNewBitrate_updatesStats() {
        val vm = StreamViewModel()
        vm.onNewBitrate(5000000L)
        assertEquals(5000000L, vm.streamingStats.value.currentBitrate)
    }

    @Test
    fun startPreparedStream_withoutGoLiveRequest_isIgnored() {
        val vm = StreamViewModel()
        vm.addDestination("Primary", "rtmps://example.com/live", "key")

        vm.startPreparedStream()

        assertEquals(StreamState.IDLE, vm.streamState.value)
        assertEquals("Ready to stream", vm.statusMessage.value)
    }

    @Test
    fun startPreparedStream_duringLiveSession_doesNotRestart() {
        val vm = StreamViewModel()
        vm.onConnectionSuccess()

        vm.startPreparedStream()

        assertEquals(StreamState.STREAMING, vm.streamState.value)
        assertEquals("Live", vm.statusMessage.value)
    }

    @Test
    fun permissionResults_continueGoLiveOnlyWhilePreparing() {
        assertTrue(continuesGoLive(StreamState.PREPARING))
        StreamState.entries
            .filterNot { it == StreamState.PREPARING }
            .forEach { state -> assertFalse(continuesGoLive(state), state.name) }
    }

    @Test
    fun audioPermission_isRequiredForEveryActiveAudioSource() {
        assertFalse(
            requiresRecordAudio(AudioSettings(enableMicrophone = false, enableSystemAudio = false)),
        )
        assertTrue(
            requiresRecordAudio(AudioSettings(enableMicrophone = true, enableSystemAudio = false)),
        )
        assertTrue(
            requiresRecordAudio(AudioSettings(enableMicrophone = false, enableSystemAudio = true)),
        )
        assertTrue(
            requiresRecordAudio(AudioSettings(enableMicrophone = true, enableSystemAudio = true)),
        )
    }

    @Test
    fun mediaProjection_isRequiredOnlyForScreenOrModernPlaybackAudio() {
        val noAudio = AudioSettings(enableMicrophone = false, enableSystemAudio = false)
        val playbackAudio = noAudio.copy(enableSystemAudio = true)

        assertTrue(
            requiresMediaProjection(VideoSettings(source = VideoSource.SCREEN), noAudio, 35),
        )
        assertFalse(
            requiresMediaProjection(VideoSettings(source = VideoSource.BACK_CAMERA), noAudio, 35),
        )
        assertTrue(
            requiresMediaProjection(
                VideoSettings(source = VideoSource.FRONT_CAMERA),
                playbackAudio,
                35,
            ),
        )
        assertFalse(
            requiresMediaProjection(
                VideoSettings(source = VideoSource.FRONT_CAMERA),
                playbackAudio,
                28,
            ),
        )
    }

    @Test
    fun updateStreamMetadata_replacesGlobalMetadata() {
        val vm = StreamViewModel()
        val metadata = StreamMetadata(
            title = "Launch",
            description = "Release stream",
            privacyStatus = PrivacyStatus.UNLISTED,
            latencyMode = LatencyMode.LOW,
        )

        vm.updateStreamMetadata(metadata)

        assertEquals(metadata, vm.streamMetadata.value)
    }

    @Test
    fun providerAccount_hasExactlyOneToggleableDestination() = runTest {
        val vm = StreamViewModel()
        val accounts = FakeAccounts()
        val signIn = accounts.signIn(StreamingProvider.YOUTUBE)
        vm.withAccounts(accounts)

        vm.addProviderDestination(StreamingProvider.YOUTUBE, signIn)
        vm.addProviderDestination(StreamingProvider.YOUTUBE, signIn)

        assertEquals(1, vm.destinationRepository.count())
        val destination = vm.destinationRepository.destinations.value.single()
        vm.toggleDestination(destination.id)
        assertFalse(vm.destinationRepository.getById(destination.id)!!.enabled)
    }

    @Test
    fun disconnectProvider_removesItsDestinationOnly() = runTest {
        val vm = StreamViewModel()
        val accounts = FakeAccounts()
        vm.withAccounts(accounts)
        val youtube = accounts.signIn(StreamingProvider.YOUTUBE)
        vm.addProviderDestination(StreamingProvider.YOUTUBE, youtube)
        vm.addProviderDestination(StreamingProvider.TWITCH, accounts.signIn(StreamingProvider.TWITCH))

        vm.removeProviderDestination(StreamingProvider.YOUTUBE, youtube)

        assertEquals(
            listOf("Twitch"),
            vm.destinationRepository.destinations.value.map { it.name },
        )
    }


    @Test
    fun destinationStatus_lateCallbackAfterSessionCleanupIsIgnored() {
        val vm = StreamViewModel()
        vm.beginPreparing()
        vm.preparationFailed("Encoder failed")

        vm.updateDestinationStatus("dest-1", DestinationConnectionStatus.LIVE)

        assertTrue(vm.destinationStatuses.value.isEmpty())
    }

    @Test
    fun onAuthSuccess_doesNotOverwriteLiveStatusMessage() {
        val vm = StreamViewModel()
        vm.beginPreparing()
        vm.onConnectionSuccess()
        assertEquals("Live", vm.statusMessage.value)

        vm.onAuthSuccess()

        assertEquals(StreamState.STREAMING, vm.streamState.value)
        assertEquals("Live", vm.statusMessage.value)
    }
}

private class DelayedFirstSaveStore : AppSettingsStore {
    var saveCount = 0
    var persisted = AppSettings()

    override suspend fun load(): AppSettings = AppSettings()

    override suspend fun save(settings: AppSettings) {
        saveCount += 1
        if (saveCount == 1) delay(100)
        persisted = settings
    }
}

private class FakeProviderSettings(private val fail: Boolean = false) : ProviderDestinationSettings {
    var failWrites = false
    var failReads = false
    /** What is persisted, read directly by tests. */
    val saved = mutableMapOf<StreamingProvider, ProviderChoice>()

    fun enabled(provider: StreamingProvider): Boolean? = saved[provider]?.enabled

    /** What a new process would read from the same storage. */
    fun copy() = FakeProviderSettings().also { it.saved.putAll(saved) }

    override suspend fun loadEnabled(): Map<StreamingProvider, ProviderChoice> {
        if (fail || failReads) throw IOException("Test read error")
        return saved.toMap()
    }

    override suspend fun setEnabled(provider: StreamingProvider, signInId: String, enabled: Boolean) {
        if (fail || failWrites) throw IOException("Test write error")
        saved[provider] = ProviderChoice(signInId, enabled)
    }

    override suspend fun clearEnabled(provider: StreamingProvider) {
        if (fail || failWrites) throw IOException("Test clear error")
        saved.remove(provider)
    }
}

/** Stands in for the encrypted account store, which keeps one sign-in per provider. */
private class FakeAccounts {
    val signIns = mutableMapOf<StreamingProvider, String>()

    /** Stores a new sign-in of [provider], replacing any earlier one, and returns its ID. */
    fun signIn(provider: StreamingProvider): String = "sign-in-${++lastSignIn}".also { signIns[provider] = it }

    fun remove(provider: StreamingProvider): Boolean = signIns.remove(provider) != null

    /** What a new process would read from the same storage. */
    fun copy() = FakeAccounts().also { it.signIns.putAll(signIns) }

    private companion object {
        var lastSignIn = 0
    }
}

private fun StreamViewModel.withAccounts(accounts: FakeAccounts): StreamViewModel = apply {
    attachAccounts { accounts.signIns[it] }
}
