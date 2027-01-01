package com.ogh.app

import com.ogh.app.data.AppSettingsStore
import com.ogh.app.viewmodel.StreamViewModel
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.PrivacyStatus
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.RecordingState
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test
import kotlin.test.assertEquals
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
    fun enabledManualDestinations_returnsEveryEnabledManualTarget() {
        val vm = StreamViewModel()
        vm.addDestination("Primary", "rtmp://one.example/live", "key1")
        vm.addDestination("Backup", "rtmps://two.example/live", "key2")
        vm.addDestination("Disabled", "rtmp://three.example/live", "key3")
        vm.toggleDestination(vm.destinationRepository.destinations.value.last().id)
        vm.addProviderDestination(StreamingProvider.TWITCH)

        assertEquals(
            listOf("Primary", "Backup"),
            vm.enabledManualDestinations().map { it.name },
        )
    }

    @Test
    fun enabledStreamEndpoints_combinesManualAndResolvedProviderTargets() {
        val vm = StreamViewModel()
        vm.addDestination("Manual", "rtmp://one.example/live", "key1")
        vm.addProviderDestination(StreamingProvider.TWITCH)
        vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/user-key"),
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
    fun enabledStreamEndpoints_excludesDisabledProviderTarget() {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.TWITCH)
        val twitch = vm.destinationRepository.destinations.value.single()
        vm.toggleDestination(twitch.id)
        vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/user-key"),
        )

        assertTrue(vm.enabledStreamEndpoints().isEmpty())
    }

    @Test
    fun preparingSession_rejectsDestinationAndSettingsChanges() {
        val vm = StreamViewModel()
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
        vm.toggleDestination(destination.id)
        vm.removeDestination(destination.id)
        vm.addProviderDestination(StreamingProvider.YOUTUBE)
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
    fun providerAccount_hasExactlyOneToggleableDestination() {
        val vm = StreamViewModel()

        vm.addProviderDestination(StreamingProvider.YOUTUBE)
        vm.addProviderDestination(StreamingProvider.YOUTUBE)

        assertEquals(1, vm.destinationRepository.count())
        val destination = vm.destinationRepository.destinations.value.single()
        vm.toggleDestination(destination.id)
        assertFalse(vm.destinationRepository.getById(destination.id)!!.enabled)
    }

    @Test
    fun disconnectProvider_removesItsDestinationOnly() {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.YOUTUBE)
        vm.addProviderDestination(StreamingProvider.TWITCH)

        vm.removeProviderDestination(StreamingProvider.YOUTUBE)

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

    // --- Local Recording & Independent State ---

    @Test
    fun zeroDestinations_allowsRecordingWhileBlockingGoLive() {
        val vm = StreamViewModel()
        assertNotNull(vm.validateForStreaming())
        assertNull(vm.validateForRecording())
        assertTrue(vm.beginRecordingPreparing())
        assertEquals(RecordingState.PREPARING, vm.recordingState.value)
        assertEquals(StreamState.IDLE, vm.streamState.value)
    }

    @Test
    fun activeRecording_locksConfigurationWithRecordingMessage() {
        val vm = StreamViewModel(monotonicTimeMs = { 1_000L })
        vm.addDestination("Primary", "rtmps://example.com/live", "key")
        val destination = vm.destinationRepository.destinations.value.single()
        val originalVideo = vm.videoSettings.value

        vm.onRecordingStarted(startedElapsedMs = 1_000L)

        assertTrue(vm.isConfigurationLocked)
        assertEquals(
            "Stop recording to change setup.",
            vm.addDestination("Other", "rtmps://other.example/live", "key"),
        )
        vm.updateVideoSettings(originalVideo.copy(fps = 60))
        vm.toggleDestination(destination.id)

        assertEquals(originalVideo, vm.videoSettings.value)
        assertEquals(listOf(destination), vm.destinationRepository.destinations.value)
    }

    @Test
    fun recordFirst_allowsBeginPreparingForGoLive() {
        val vm = StreamViewModel(monotonicTimeMs = { 1_000L })
        vm.addDestination("Primary", "rtmps://example.com/live", "key")
        vm.onRecordingStarted(startedElapsedMs = 1_000L)

        assertTrue(vm.beginPreparing())
        assertEquals(StreamState.PREPARING, vm.streamState.value)
        assertEquals(RecordingState.RECORDING, vm.recordingState.value)
    }

    @Test
    fun stopStreaming_whileRecordingActive_keepsRecordingStateAndTimerAlive() {
        val vm = StreamViewModel(monotonicTimeMs = { 1_000L })
        vm.onRecordingStarted(startedElapsedMs = 1_000L)
        vm.onConnectionSuccess()

        vm.stopStreaming()

        assertEquals(StreamState.STOPPED, vm.streamState.value)
        assertEquals(RecordingState.RECORDING, vm.recordingState.value)
    }

    @Test
    fun stopRecording_whileStreamingActive_keepsStreamStateAlive() {
        val vm = StreamViewModel(monotonicTimeMs = { 1_000L })
        vm.onConnectionSuccess()
        vm.onRecordingStarted(startedElapsedMs = 1_000L)

        vm.onRecordingStopped(saved = true, message = "Saved Ogh_test.mp4")

        assertEquals(StreamState.STREAMING, vm.streamState.value)
        assertEquals(RecordingState.STOPPED, vm.recordingState.value)
        assertEquals("Saved Ogh_test.mp4", vm.recordingStatusMessage.value)
    }

    @Test
    fun videoOnlyRecording_rejectsEnablingAudioMidRecording() {
        val vm = StreamViewModel(monotonicTimeMs = { 1_000L })
        vm.onRecordingStarted(startedElapsedMs = 1_000L)

        assertFalse(
            vm.canUpdateLiveAudio(
                AudioSettings(enableMicrophone = true, enableSystemAudio = false),
                sdkInt = 34,
            ),
        )
        assertFalse(
            vm.canUpdateLiveAudio(
                AudioSettings(enableMicrophone = false, enableSystemAudio = true),
                sdkInt = 34,
            ),
        )
        assertTrue(
            vm.canUpdateLiveAudio(
                AudioSettings(enableMicrophone = false, enableSystemAudio = false),
                sdkInt = 34,
            ),
        )
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun recordingTimer_usesInjectedMonotonicClock() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            var nowMs = 10_000L
            val vm = StreamViewModel(monotonicTimeMs = { nowMs })

            vm.onRecordingStarted(startedElapsedMs = 10_000L)
            assertEquals(0L, vm.recordingElapsedSeconds.value)

            nowMs = 13_500L
            advanceTimeBy(1_050L)
            runCurrent()
            assertEquals(3L, vm.recordingElapsedSeconds.value)

            vm.onRecordingStopped(saved = true, message = "Saved")
            assertEquals(0L, vm.recordingElapsedSeconds.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun syncFromService_restoresConcurrentSessionAndVideoPausedState() {
        val nowMs = 25_000L
        val vm = StreamViewModel(monotonicTimeMs = { nowMs })
        val snapshot = ScreenCaptureService.SessionSnapshot(
            isStreaming = true,
            isRecording = true,
            recordingState = RecordingState.RECORDING,
            recordingStartedElapsedMs = 20_000L,
            recordingStatusMessage = null,
            recordingHasAudioTrack = true,
            isVideoPaused = true,
            selectedVideoSource = VideoSource.BACK_CAMERA,
            micEnabled = true,
            systemAudioEnabled = false,
            streamStartedElapsedMs = 18_000L,
        )

        vm.syncFromService(snapshot)

        assertEquals(StreamState.PAUSED, vm.streamState.value)
        assertEquals(RecordingState.RECORDING, vm.recordingState.value)
        assertTrue(vm.isVideoPaused.value)
        assertEquals(5L, vm.recordingElapsedSeconds.value)
        assertTrue(
            vm.canUpdateLiveAudio(
                AudioSettings(enableMicrophone = true, enableSystemAudio = false),
                sdkInt = 34,
            ),
        )
    }

    @Test
    fun disconnectDuringActiveRecording_preservesVideoPausedFlag() {
        val vm = StreamViewModel(monotonicTimeMs = { 2_000L })
        vm.syncFromService(
            ScreenCaptureService.SessionSnapshot(
                isStreaming = true,
                isRecording = true,
                recordingState = RecordingState.RECORDING,
                recordingStartedElapsedMs = 1_000L,
                recordingStatusMessage = null,
                recordingHasAudioTrack = false,
                isVideoPaused = true,
                selectedVideoSource = VideoSource.SCREEN,
                micEnabled = false,
                systemAudioEnabled = false,
                streamStartedElapsedMs = 500L,
            ),
        )

        vm.onDisconnect()

        assertEquals(StreamState.STOPPED, vm.streamState.value)
        assertEquals(RecordingState.RECORDING, vm.recordingState.value)
        assertTrue(vm.isVideoPaused.value)
    }

    @Test
    fun continuesRecordingStart_acceptsOnlyPreparingState() {
        assertTrue(continuesRecordingStart(RecordingState.PREPARING))
        RecordingState.entries
            .filterNot { it == RecordingState.PREPARING }
            .forEach { state -> assertFalse(continuesRecordingStart(state), state.name) }
    }

    @Test
    fun stopLocalRecording_whileStreamingActive_entersSavingAndKeepsStreamLive() {
        val vm = StreamViewModel(monotonicTimeMs = { 1_000L })
        vm.addDestination("Primary", "rtmps://example.com/live", "key")
        vm.onConnectionSuccess()
        vm.onRecordingStarted(startedElapsedMs = 1_000L)

        vm.stopLocalRecording()

        assertEquals(StreamState.STREAMING, vm.streamState.value)
        assertEquals(RecordingState.SAVING, vm.recordingState.value)
        assertEquals("Saving recording…", vm.recordingStatusMessage.value)
        assertFalse(vm.beginPreparing())
        assertEquals("Wait for recording to finish saving", vm.validateForStreaming())

        vm.onRecordingStopped(saved = true, message = "Saved Ogh_test.mp4")

        assertEquals(StreamState.STREAMING, vm.streamState.value)
        assertEquals(RecordingState.STOPPED, vm.recordingState.value)
        assertEquals("Saved Ogh_test.mp4", vm.recordingStatusMessage.value)
    }

    @Test
    fun needsLegacyStoragePermission_onlyDefaultFolderBelowApi29() {
        assertTrue(needsLegacyStoragePermission(folderUri = null, sdkInt = 28))
        assertTrue(needsLegacyStoragePermission(folderUri = "", sdkInt = 24))
        assertFalse(needsLegacyStoragePermission(folderUri = null, sdkInt = 29))
        assertFalse(needsLegacyStoragePermission(folderUri = "content://tree/custom", sdkInt = 24))
    }

    @Test
    fun syncFromService_preservesClientOwnedRecordingPreparingState() {
        val vm = StreamViewModel()
        assertTrue(vm.beginRecordingPreparing())

        val idleSnapshot = ScreenCaptureService.SessionSnapshot(
            isStreaming = false,
            isRecording = false,
            recordingState = RecordingState.IDLE,
            recordingStartedElapsedMs = 0L,
            recordingStatusMessage = null,
            recordingHasAudioTrack = false,
            isVideoPaused = false,
            selectedVideoSource = VideoSource.SCREEN,
            micEnabled = true,
            systemAudioEnabled = false,
            streamStartedElapsedMs = 0L,
        )

        vm.syncFromService(idleSnapshot)

        assertEquals(RecordingState.PREPARING, vm.recordingState.value)
    }

    @Test
    fun terminalRtmpCallbacks_retainDestinationFailureStatusesUntilNextAttempt() {
        val vm = StreamViewModel()
        val listener = vm.destinationStatusListenerFor(listOf("a", "b"))
        listener(0, DestinationConnectionStatus.LIVE)
        listener(1, DestinationConnectionStatus.FAILED)

        vm.onConnectionFailed("All destinations failed to connect")
        assertEquals(
            mapOf(
                "a" to DestinationConnectionStatus.LIVE,
                "b" to DestinationConnectionStatus.FAILED,
            ),
            vm.destinationStatuses.value,
        )

        vm.onDisconnect()
        assertEquals(2, vm.destinationStatuses.value.size)

        vm.onAuthError()
        assertEquals(2, vm.destinationStatuses.value.size)

        vm.stopStreaming()
        assertTrue(vm.destinationStatuses.value.isEmpty())
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun updateRecordingFolderUri_awaitsDurablePersistenceAndReportsFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val store = DelayedFirstSaveStore()
            val vm = StreamViewModel(store)
            advanceUntilIdle()

            val firstSaved = vm.updateRecordingFolderUri("content://tree/a")
            assertTrue(firstSaved)
            assertEquals("content://tree/a", store.persisted.videoSettings.recordingFolderUri)
            assertEquals("content://tree/a", vm.videoSettings.value.recordingFolderUri)

            store.failNextSave = true
            val failedSave = vm.updateRecordingFolderUri("content://tree/b")
            assertFalse(failedSave)
            assertEquals("content://tree/a", store.persisted.videoSettings.recordingFolderUri)
            assertEquals("content://tree/a", vm.videoSettings.value.recordingFolderUri)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun goLiveValidationAndPreparation_succeedWhileRecordingContinuesAfterRtmpStopOrFailure() {
        val vm = StreamViewModel(monotonicTimeMs = { 1_000L })
        vm.addDestination("Primary", "rtmps://example.com/live", "key")
        vm.onConnectionSuccess()
        vm.onRecordingStarted(startedElapsedMs = 1_000L)

        // User stops RTMP while recording remains active.
        vm.stopStreaming()
        assertEquals(StreamState.STOPPED, vm.streamState.value)
        assertEquals(RecordingState.RECORDING, vm.recordingState.value)

        // Restarting Go Live succeeds without stopping recording.
        assertNull(vm.validateForStreaming())
        assertTrue(vm.beginPreparing())
        assertEquals(StreamState.PREPARING, vm.streamState.value)
        assertEquals(RecordingState.RECORDING, vm.recordingState.value)

        // Terminal RTMP failure while recording still allows retrying Go Live.
        vm.onConnectionFailed("All destinations failed to connect")
        assertEquals(StreamState.ERROR, vm.streamState.value)
        assertEquals(RecordingState.RECORDING, vm.recordingState.value)
        assertNull(vm.validateForStreaming())
        assertTrue(vm.beginPreparing())
        assertEquals(StreamState.PREPARING, vm.streamState.value)
    }

    @Test
    fun startPreparedStream_clearsProviderEndpointsAndLocksWhenServiceMissing() {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.TWITCH)
        vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/secret-key"),
        )
        assertTrue(vm.beginPreparing())

        vm.startPreparedStream()

        assertEquals(StreamState.ERROR, vm.streamState.value)
        assertEquals("Service not available", vm.statusMessage.value)
        assertFalse(vm.streamState.value.locksConfiguration)
        assertTrue(vm.enabledStreamEndpoints().isEmpty())
        assertTrue(vm.beginPreparing())
    }

    @Test
    fun preparedServiceStartup_recoversWhenServiceStartThrows() = runTest {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.TWITCH)
        assertTrue(vm.beginPreparing())
        var stopCalls = 0
        var readyCalls = 0

        runPreparedServiceStartup(
            resolveEndpoints = {
                mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/secret-key")
            },
            onEndpointsResolved = vm::setProviderEndpoints,
            startService = { error("Foreground service blocked") },
            stopService = { stopCalls += 1 },
            isServiceReady = { true },
            onServiceReady = { readyCalls += 1 },
            onPreparationFailed = { message, isError ->
                vm.preparationFailed(message, isError = isError)
            },
            delayStep = {},
            maxAttempts = 3,
        )

        assertEquals(StreamState.ERROR, vm.streamState.value)
        assertEquals("Foreground service blocked", vm.statusMessage.value)
        assertFalse(vm.streamState.value.locksConfiguration)
        assertTrue(vm.enabledStreamEndpoints().isEmpty())
        assertEquals(0, stopCalls)
        assertEquals(0, readyCalls)
        assertTrue(vm.beginPreparing())
    }

    @Test
    fun preparedServiceStartup_stopsServiceAndRecoversOnTimeout() = runTest {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.YOUTUBE)
        assertTrue(vm.beginPreparing())
        var stopCalls = 0
        var readyCalls = 0
        var delayCalls = 0

        runPreparedServiceStartup(
            resolveEndpoints = {
                mapOf(DestinationType.YOUTUBE_OAUTH to "rtmps://a.rtmps.youtube.com/live2/secret-key")
            },
            onEndpointsResolved = vm::setProviderEndpoints,
            startService = {},
            stopService = { stopCalls += 1 },
            isServiceReady = { false },
            onServiceReady = { readyCalls += 1 },
            onPreparationFailed = { message, isError ->
                vm.preparationFailed(message, isError = isError)
            },
            delayStep = { delayCalls += 1 },
            maxAttempts = 3,
        )

        assertEquals(StreamState.ERROR, vm.streamState.value)
        assertEquals("Failed to start streaming service", vm.statusMessage.value)
        assertTrue(vm.enabledStreamEndpoints().isEmpty())
        assertEquals(1, stopCalls)
        assertEquals(3, delayCalls)
        assertEquals(0, readyCalls)
        assertTrue(vm.beginPreparing())
    }

    @Test
    fun preparedServiceStartup_stopsServiceAndRecoversOnCancellation() = runTest {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.TWITCH)
        assertTrue(vm.beginPreparing())
        var stopCalls = 0
        val startedWaiting = CompletableDeferred<Unit>()
        var cancelledAsExpected = false

        val job = launch {
            try {
                runPreparedServiceStartup(
                    resolveEndpoints = {
                        mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/secret-key")
                    },
                    onEndpointsResolved = vm::setProviderEndpoints,
                    startService = {},
                    stopService = { stopCalls += 1 },
                    isServiceReady = { false },
                    onServiceReady = {},
                    onPreparationFailed = { message, isError ->
                        vm.preparationFailed(message, isError = isError)
                    },
                    delayStep = {
                        startedWaiting.complete(Unit)
                        delay(1_000)
                    },
                    maxAttempts = 5,
                )
            } catch (cancelled: CancellationException) {
                cancelledAsExpected = true
                throw cancelled
            }
        }

        startedWaiting.await()
        job.cancel()
        job.join()

        assertTrue(cancelledAsExpected)
        assertEquals(1, stopCalls)
        assertEquals(StreamState.IDLE, vm.streamState.value)
        assertEquals("Streaming preparation was cancelled", vm.statusMessage.value)
        assertTrue(vm.enabledStreamEndpoints().isEmpty())
        assertTrue(vm.beginPreparing())
    }

    @Test
    fun preparedServiceStartup_handsOffOnceServiceBecomesReady() = runTest {
        val vm = StreamViewModel()
        assertTrue(vm.beginPreparing())
        var checks = 0
        var stopCalls = 0
        var readyCalls = 0

        runPreparedServiceStartup(
            resolveEndpoints = { emptyMap() },
            onEndpointsResolved = vm::setProviderEndpoints,
            startService = {},
            stopService = { stopCalls += 1 },
            isServiceReady = {
                checks += 1
                checks >= 3
            },
            onServiceReady = { readyCalls += 1 },
            onPreparationFailed = { message, isError ->
                vm.preparationFailed(message, isError = isError)
            },
            delayStep = {},
            maxAttempts = 5,
        )

        assertEquals(1, readyCalls)
        assertEquals(0, stopCalls)
        assertEquals(StreamState.PREPARING, vm.streamState.value)
    }

    @Test
    fun preparedServiceStartup_stopsServiceAndRecoversWhenOnServiceReadyThrows() = runTest {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.TWITCH)
        assertTrue(vm.beginPreparing())
        var stopCalls = 0

        runPreparedServiceStartup(
            resolveEndpoints = {
                mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/secret-key")
            },
            onEndpointsResolved = vm::setProviderEndpoints,
            startService = {},
            stopService = { stopCalls += 1 },
            isServiceReady = { true },
            onServiceReady = { error("Foreground promotion failed") },
            onPreparationFailed = { message, isError ->
                vm.preparationFailed(message, isError = isError)
            },
            delayStep = {},
            maxAttempts = 3,
        )

        assertEquals(StreamState.ERROR, vm.streamState.value)
        assertEquals("Foreground promotion failed", vm.statusMessage.value)
        assertFalse(vm.streamState.value.locksConfiguration)
        assertTrue(vm.enabledStreamEndpoints().isEmpty())
        assertEquals(1, stopCalls)
        assertTrue(vm.beginPreparing())
    }

    @Test
    fun preparedServiceStartup_stopsServiceAndRecoversWhenOnServiceReadyCancels() = runTest {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.YOUTUBE)
        assertTrue(vm.beginPreparing())
        var stopCalls = 0
        var cancelledAsExpected = false

        try {
            runPreparedServiceStartup(
                resolveEndpoints = {
                    mapOf(DestinationType.YOUTUBE_OAUTH to "rtmps://a.rtmps.youtube.com/live2/secret-key")
                },
                onEndpointsResolved = vm::setProviderEndpoints,
                startService = {},
                stopService = { stopCalls += 1 },
                isServiceReady = { true },
                onServiceReady = { throw CancellationException("Cancelled during handoff") },
                onPreparationFailed = { message, isError ->
                    vm.preparationFailed(message, isError = isError)
                },
                delayStep = {},
                maxAttempts = 3,
            )
        } catch (_: CancellationException) {
            cancelledAsExpected = true
        }

        assertTrue(cancelledAsExpected)
        assertEquals(1, stopCalls)
        assertEquals(StreamState.IDLE, vm.streamState.value)
        assertEquals("Streaming preparation was cancelled", vm.statusMessage.value)
        assertFalse(vm.streamState.value.locksConfiguration)
        assertTrue(vm.enabledStreamEndpoints().isEmpty())
        assertTrue(vm.beginPreparing())
    }

    @Test
    fun preparedServiceStartup_forRecording_recoversOnTimeout() = runTest {
        val vm = StreamViewModel()
        assertTrue(vm.beginRecordingPreparing())
        var stopCalls = 0

        runPreparedServiceStartup(
            resolveEndpoints = { emptyMap() },
            onEndpointsResolved = {},
            startService = {},
            stopService = { stopCalls += 1 },
            isServiceReady = { false },
            onServiceReady = {},
            onPreparationFailed = { message, isError ->
                vm.recordingPreparationFailed(message, isError = isError)
            },
            delayStep = {},
            maxAttempts = 2,
            failureMessage = "Failed to start recording service",
            cancelledMessage = "Recording preparation was cancelled",
        )

        assertEquals(1, stopCalls)
        assertEquals(RecordingState.ERROR, vm.recordingState.value)
        assertEquals("Failed to start recording service", vm.recordingStatusMessage.value)
        assertTrue(vm.beginRecordingPreparing())
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun beginRecordingPreparing_rejectsWhileRecordingFolderSaveIsInFlight() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val store = DelayedFirstSaveStore()
            val vm = StreamViewModel(store)
            advanceUntilIdle()

            val saveJob = launch {
                assertTrue(vm.updateRecordingFolderUri("content://tree/pending"))
            }
            runCurrent()

            assertNotNull(vm.validateForRecording())
            assertFalse(vm.beginRecordingPreparing())

            advanceTimeBy(150L)
            saveJob.join()

            assertNull(vm.validateForRecording())
            assertTrue(vm.beginRecordingPreparing())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun recordingStopAndError_preserveVideoPausedWhileGoLiveIsPreparing() {
        val vm = StreamViewModel(monotonicTimeMs = { 2_000L })
        vm.syncFromService(
            ScreenCaptureService.SessionSnapshot(
                isStreaming = true,
                isRecording = true,
                recordingState = RecordingState.RECORDING,
                recordingStartedElapsedMs = 1_000L,
                recordingStatusMessage = null,
                recordingHasAudioTrack = false,
                isVideoPaused = true,
                selectedVideoSource = VideoSource.SCREEN,
                micEnabled = false,
                systemAudioEnabled = false,
                streamStartedElapsedMs = 500L,
            ),
        )

        vm.onConnectionStarted("rtmps://example.com/live")
        assertEquals(StreamState.PREPARING, vm.streamState.value)

        vm.onRecordingStopped(saved = true, message = "Saved")
        assertTrue(vm.isVideoPaused.value)

        vm.onRecordingError("Storage warning", partialSaved = true)
        assertTrue(vm.isVideoPaused.value)

        vm.onConnectionSuccess()
        assertEquals(StreamState.PAUSED, vm.streamState.value)
        assertTrue(vm.isVideoPaused.value)
    }
}

private class DelayedFirstSaveStore : AppSettingsStore {
    var saveCount = 0
    var failNextSave = false
    var persisted = AppSettings()

    override suspend fun load(): AppSettings = AppSettings()

    override suspend fun save(settings: AppSettings) {
        saveCount += 1
        if (saveCount == 1) delay(100)
        if (failNextSave) {
            failNextSave = false
            error("disk full")
        }
        persisted = settings
    }
}
