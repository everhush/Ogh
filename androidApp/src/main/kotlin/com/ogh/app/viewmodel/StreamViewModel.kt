package com.ogh.app.viewmodel

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ogh.app.LocalRecordingCoordinator
import com.ogh.app.LocalRecordingHandle
import com.ogh.app.LocalRecordingListener
import com.ogh.app.LocalRecordingLibrary
import com.ogh.app.LocalRecordingStorage
import com.ogh.app.ScreenCaptureService
import com.ogh.app.data.AppSettingsStore
import com.ogh.shared.data.DestinationRepository
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.LocalRecordingItem
import com.ogh.shared.domain.LogLevel
import com.ogh.shared.domain.PlannedEndpoint
import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.RecordingState
import com.ogh.shared.domain.StreamEndpointPlanner
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.Subsystems
import com.ogh.shared.domain.VideoDimensions
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.ui.RecordingsUiState
import com.ogh.shared.validation.RtmpValidator
import com.pedro.common.ConnectChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Level
import java.util.logging.Logger

/**
 * ViewModel managing streaming and local recording UI state and service coordination.
 *
 * Bridges the Compose UI layer with the [ScreenCaptureService].
 * Owns all mutable UI state and exposes it as observable [StateFlow]s.
 *
 * Stream state and local recording state are tracked independently so either
 * operation can start or stop while the other continues on the shared pipeline.
 */
class StreamViewModel(
    private val settingsStore: AppSettingsStore? = null,
    private val monotonicTimeMs: () -> Long = { SystemClock.elapsedRealtime() },
) : ViewModel(), ConnectChecker, LocalRecordingListener {

    // --- Destination Management ---
    val destinationRepository = DestinationRepository()

    // --- Stream State ---
    private val _streamState = MutableStateFlow(StreamState.IDLE)
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

    private val _statusMessage = MutableStateFlow("Ready to stream")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _streamingStats = MutableStateFlow(StreamingStats())
    val streamingStats: StateFlow<StreamingStats> = _streamingStats.asStateFlow()

    // --- Local Recording State (independent of streamState) ---
    private val _recordingState = MutableStateFlow(RecordingState.IDLE)
    val recordingState: StateFlow<RecordingState> = _recordingState.asStateFlow()

    private val _recordingStatusMessage = MutableStateFlow<String?>(null)
    val recordingStatusMessage: StateFlow<String?> = _recordingStatusMessage.asStateFlow()

    private val _recordingElapsedSeconds = MutableStateFlow(0L)
    val recordingElapsedSeconds: StateFlow<Long> = _recordingElapsedSeconds.asStateFlow()

    private val _isVideoPaused = MutableStateFlow(false)
    val isVideoPaused: StateFlow<Boolean> = _isVideoPaused.asStateFlow()

    private val _recordingsUiState = MutableStateFlow(RecordingsUiState())
    val recordingsUiState: StateFlow<RecordingsUiState> = _recordingsUiState.asStateFlow()

    private val _isSourceSwitching = MutableStateFlow(false)
    val isSourceSwitching: StateFlow<Boolean> = _isSourceSwitching.asStateFlow()

    /** RTMP state of each destination in the current session, keyed by destination ID. */
    private val _destinationStatuses = MutableStateFlow<Map<String, DestinationConnectionStatus>>(emptyMap())
    val destinationStatuses: StateFlow<Map<String, DestinationConnectionStatus>> =
        _destinationStatuses.asStateFlow()

    // --- Settings ---
    private val _videoSettings = MutableStateFlow(VideoSettings())
    val videoSettings: StateFlow<VideoSettings> = _videoSettings.asStateFlow()

    private val _audioSettings = MutableStateFlow(AudioSettings())
    val audioSettings: StateFlow<AudioSettings> = _audioSettings.asStateFlow()

    private val _streamMetadata = MutableStateFlow(StreamMetadata())
    val streamMetadata: StateFlow<StreamMetadata> = _streamMetadata.asStateFlow()

    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    private var streamStartTimeMs: Long = 0
    private var recordingStartElapsedMs: Long = 0L
    private var recordingTickerJob: Job? = null
    private var recordingHasAudioTrack: Boolean = false
    private var recordingGeneration: Long = 0L
    private var recordingsLoadGeneration: Long = 0L
    private var providerEndpoints: Map<DestinationType, String> = emptyMap()
    private var settingsSnapshot = AppSettings()
    private val settingsSaveMutex = Mutex()
    private val settingsSaveRequests = Channel<Unit>(Channel.CONFLATED)
    @Volatile
    private var recordingFolderSaveInFlight = false
    private var stopRequested = false

    val isConfigurationLocked: Boolean
        get() = RecordingPolicy.locksConfiguration(_streamState.value, _recordingState.value)

    private val isMediaSessionLive: Boolean
        get() = _streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED) ||
            _recordingState.value == RecordingState.RECORDING

    init {
        if (settingsStore == null) {
            _settingsLoaded.value = true
        } else {
            viewModelScope.launch {
                applySettingsSnapshot(settingsStore.load())
                _settingsLoaded.value = true
                while (true) {
                    settingsSaveRequests.receiveCatching().getOrNull() ?: break
                    settingsSaveMutex.withLock {
                        val snapshot = settingsSnapshot
                        try {
                            settingsStore.save(snapshot)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            // Keep ViewModel usable if persistence transiently fails.
                        }
                    }
                }
            }
        }
    }

    // --- Destination CRUD ---

    /** Adds a new destination after validation. Returns error message or null on success. */
    fun addDestination(
        name: String,
        url: String,
        key: String,
        colorHex: String = Destination.DEFAULT_COLOR_HEX,
    ): String? {
        if (isConfigurationLocked) return configurationLockedMessage()
        val error = RtmpValidator.validateDestination(url, key, name)
        if (error != null) return error

        val dest = Destination(
            id = generateId(),
            name = name.trim(),
            rtmpUrl = url.trim(),
            streamKey = key.trim(),
            colorHex = colorHex,
        )
        destinationRepository.addDestination(dest)
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination added: ${dest.name}")
        return null
    }

    /** Updates an existing destination. Returns error message or null on success. */
    fun updateDestination(id: String, name: String, url: String, key: String, colorHex: String): String? {
        if (isConfigurationLocked) return configurationLockedMessage()
        val error = RtmpValidator.validateDestination(url, key, name)
        if (error != null) return error

        val existing = destinationRepository.getById(id) ?: return "Destination not found"
        destinationRepository.updateDestination(
            existing.copy(
                name = name.trim(),
                rtmpUrl = url.trim(),
                streamKey = key.trim(),
                colorHex = colorHex,
            )
        )
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination updated: ${name.trim()}")
        return null
    }

    /** Removes a destination by ID. */
    fun removeDestination(id: String) {
        if (isConfigurationLocked) return
        val dest = destinationRepository.getById(id)
        destinationRepository.removeDestination(id)
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination removed: ${dest?.name ?: id}")
    }

    /** Toggles enabled/disabled state of a destination. */
    fun toggleDestination(id: String) {
        if (isConfigurationLocked) return
        destinationRepository.toggleEnabled(id)
    }

    /** Adds the one destination owned by a newly connected provider account. */
    fun addProviderDestination(provider: StreamingProvider) {
        if (isConfigurationLocked) return
        destinationRepository.addProviderDestination(provider)
    }

    /** Removes a provider destination after its account is disconnected. */
    fun removeProviderDestination(provider: StreamingProvider) {
        if (isConfigurationLocked) return
        destinationRepository.removeProviderDestination(provider)
    }

    // --- Settings Updates ---

    fun updateVideoSettings(settings: VideoSettings) {
        if (isConfigurationLocked) return
        _videoSettings.value = settings
        persistSettings()
    }

    fun updateAudioSettings(settings: AudioSettings) {
        if (isConfigurationLocked) return
        _audioSettings.value = settings
        persistSettings()
    }

    fun toggleMicrophone() {
        val current = _audioSettings.value
        updateAudioSettings(
            current.copy(
                enableMicrophone = !current.enableMicrophone,
            ),
        )
    }

    fun toggleSystemAudio() {
        val current = _audioSettings.value
        updateAudioSettings(
            current.copy(
                enableSystemAudio = !current.enableSystemAudio,
            ),
        )
    }

    /** Returns false when a video-only active recording prevents enabling audio mid-recording. */
    fun canUpdateLiveAudio(settings: AudioSettings, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        val requestsAudio = settings.enableMicrophone ||
            (settings.enableSystemAudio && sdkInt >= Build.VERSION_CODES.Q)
        return !(_recordingState.value.isActive && !recordingHasAudioTrack && requestsAudio)
    }

    fun commitLiveAudioSettings(settings: AudioSettings) {
        if (!isMediaSessionLive) return

        _audioSettings.value = settings
        persistSettings()
    }

    fun reportLiveAudioFailure(message: String) {
        when {
            _streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED) -> {
                _statusMessage.value = message
            }
            _recordingState.value == RecordingState.RECORDING -> {
                _recordingStatusMessage.value = message
            }
        }
    }

    /** Updates global metadata used for every supported provider broadcast. */
    fun updateStreamMetadata(metadata: StreamMetadata) {
        if (isConfigurationLocked) return
        _streamMetadata.value = metadata
        persistSettings()
    }

    /**
     * Persists a custom recording folder URI (or null for default) before committing it
     * in memory, so a failed save preserves the previous durable folder and grant.
     */
    suspend fun updateRecordingFolderUri(uri: String?): Boolean {
        if (isConfigurationLocked) return false
        _settingsLoaded.first { it }
        return settingsSaveMutex.withLock {
            if (isConfigurationLocked) return@withLock false
            recordingFolderSaveInFlight = true
            try {
                val candidateVideo = _videoSettings.value.copy(recordingFolderUri = uri)
                val candidateSnapshot = settingsSnapshot.copy(
                    videoSettings = candidateVideo,
                    audioSettings = _audioSettings.value,
                    streamMetadata = _streamMetadata.value,
                )
                val succeeded = if (settingsStore == null) {
                    true
                } else {
                    try {
                        settingsStore.save(candidateSnapshot)
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        false
                    }
                }
                if (succeeded) {
                    _videoSettings.update { it.copy(recordingFolderUri = uri) }
                    settingsSnapshot = settingsSnapshot.copy(
                        videoSettings = _videoSettings.value,
                        audioSettings = _audioSettings.value,
                        streamMetadata = _streamMetadata.value,
                    )
                }
                succeeded
            } finally {
                recordingFolderSaveInFlight = false
            }
        }
    }

    private fun applySettingsSnapshot(settings: AppSettings) {
        settingsSnapshot = settings
        _videoSettings.value = settings.videoSettings
        _audioSettings.value = settings.audioSettings
        _streamMetadata.value = settings.streamMetadata
    }

    private fun persistSettings() {
        val snapshot = settingsSnapshot.copy(
            videoSettings = _videoSettings.value,
            audioSettings = _audioSettings.value,
            streamMetadata = _streamMetadata.value,
        )
        settingsSnapshot = snapshot
        if (settingsStore != null) {
            settingsSaveRequests.trySend(Unit)
        }
    }

    // --- Streaming ---

    /**
     * Validates that streaming can begin.
     *
     * @return null if valid, or an error message.
     */
    fun validateForStreaming(): String? {
        if (!_settingsLoaded.value) return "Settings are still loading. Try again in a moment."
        val enabled = destinationRepository.getEnabledDestinations()
        if (enabled.isEmpty()) return "No enabled destinations. Add at least one destination."
        if (_recordingState.value == RecordingState.PREPARING) {
            return "Wait for recording to finish preparing"
        }
        if (_recordingState.value == RecordingState.SAVING) {
            return "Wait for recording to finish saving"
        }
        return null
    }

    /** Enters a deterministic busy state before any provider or permission work begins. */
    fun beginPreparing(): Boolean {
        if (_streamState.value.locksConfiguration) return false
        if (_recordingState.value == RecordingState.PREPARING ||
            _recordingState.value == RecordingState.SAVING
        ) {
            return false
        }
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
        _destinationStatuses.value = emptyMap()
        stopRequested = false
        ScreenCaptureService.instance?.setStreamPreparing(true)
        return true
    }

    /** Returns to an actionable state when preparation is cancelled or fails. */
    fun preparationFailed(message: String, isError: Boolean = true) {
        ScreenCaptureService.instance?.setStreamPreparing(false)
        _streamState.value = if (isError) StreamState.ERROR else StreamState.IDLE
        _statusMessage.value = message
        _isSourceSwitching.value = false
        _destinationStatuses.value = emptyMap()
        providerEndpoints = emptyMap()
    }

    /** Supplies short-lived provider ingest endpoints resolved immediately before capture. */
    fun setProviderEndpoints(endpoints: Map<DestinationType, String>) {
        providerEndpoints = endpoints
    }

    /**
     * Called after the user grants screen capture permission.
     * Prepares the service and starts streaming to all enabled destinations.
     *
     * Ignored unless [beginPreparing] accepted a Go Live request, so a stray
     * permission result can never start capture or publishing on its own.
     */
    fun startPreparedStream(resultCode: Int? = null, data: Intent? = null) {
        if (_streamState.value != StreamState.PREPARING) {
            log(Subsystems.STREAMER, LogLevel.WARNING, "Ignored stream start without a Go Live request")
            return
        }
        val service = ScreenCaptureService.instance ?: run {
            preparationFailed("Service not available")
            log(Subsystems.SERVICE, LogLevel.ERROR, "ScreenCaptureService instance is null")
            return
        }

        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
        log(Subsystems.CAPTURE, LogLevel.INFO, "Capture permissions granted; preparing stream")

        service.connectionCallback = this

        val targets = enabledStreamTargets()
        val endpoints = targets.map(PlannedEndpoint::endpoint)
        if (endpoints.isEmpty()) {
            preparationFailed("No stream endpoints are available")
            service.abortPreparation()
            return
        }

        try {
            if (!service.configureDestinations(endpoints.size)) {
                preparationFailed("Wait for recording to finish saving")
                service.abortPreparation()
                return
            }

            val prepared = service.prepareStream(
                resultCode,
                data,
                _videoSettings.value,
                _audioSettings.value,
            )
            if (!prepared) {
                preparationFailed("Failed to prepare capture source")
                log(Subsystems.ENCODER, LogLevel.ERROR, "Failed to prepare stream encoders")
                service.abortPreparation()
                return
            }

            log(
                Subsystems.RTMP,
                LogLevel.INFO,
                "Starting stream to ${endpoints.size} enabled destination(s)",
            )
            streamStartTimeMs = System.currentTimeMillis()

            service.bindDestinationStatusListener(
                destinationStatusListenerFor(targets.map(PlannedEndpoint::destinationId)),
            )

            if (!service.startStreams(endpoints)) {
                streamStartTimeMs = 0
                preparationFailed("Failed to start all stream destinations")
                service.abortPreparation()
            }
        } catch (error: Exception) {
            streamStartTimeMs = 0
            preparationFailed(
                error.message?.takeIf(String::isNotBlank) ?: "Failed to prepare capture source",
            )
            log(Subsystems.SERVICE, LogLevel.ERROR, "Unexpected failure during stream preparation")
            runCatching { service.abortPreparation() }
        }
    }

    // --- Local Recording ---

    /** Validates whether a local recording can begin (0 destinations is allowed). */
    fun validateForRecording(): String? {
        if (!_settingsLoaded.value) return "Settings are still loading. Try again in a moment."
        if (recordingFolderSaveInFlight) return "Saving recording folder. Try again in a moment."
        if (_recordingState.value.isActive) return "Recording is already active"
        return null
    }

    /** Enters a busy state before recording permission or storage checks begin. */
    fun beginRecordingPreparing(): Boolean {
        if (recordingFolderSaveInFlight) return false
        if (_recordingState.value.isActive) return false
        if (_streamState.value == StreamState.PREPARING) return false
        recordingGeneration++
        _recordingState.value = RecordingState.PREPARING
        _recordingStatusMessage.value = "Preparing recording…"
        ScreenCaptureService.instance?.setRecordingPreparing(true)
        return true
    }

    /** Recovers cleanly when recording permission or storage preparation fails/cancels. */
    fun recordingPreparationFailed(message: String, isError: Boolean = true) {
        recordingGeneration++
        stopRecordingTicker()
        _recordingState.value = if (isError) RecordingState.ERROR else RecordingState.IDLE
        _recordingStatusMessage.value = message
        _recordingElapsedSeconds.value = 0L
        recordingHasAudioTrack = false
        ScreenCaptureService.instance?.abortRecordingPreparation()
    }

    /**
     * Opens the local storage handle off the main thread and starts recording on
     * [ScreenCaptureService], reusing the active encoder if RTMP is already live.
     */
    fun startPreparedRecording(
        context: Context,
        resultCode: Int? = null,
        data: Intent? = null,
        windowBounds: VideoDimensions? = null,
    ) {
        if (_recordingState.value != RecordingState.PREPARING) {
            log(Subsystems.CAPTURE, LogLevel.WARNING, "Ignored recording start without a Record request")
            return
        }
        val service = ScreenCaptureService.instance ?: run {
            recordingPreparationFailed("Service not available")
            return
        }

        val appContext = context.applicationContext
        val generation = recordingGeneration
        val video = _videoSettings.value
        val audio = _audioSettings.value
        val folderUri = video.recordingFolderUri
        val destCount = destinationRepository.getEnabledDestinations().size

        viewModelScope.launch {
            val unownedHandle = AtomicReference<LocalRecordingHandle?>(null)
            try {
                val handleResult = withContext(Dispatchers.IO) {
                    LocalRecordingStorage.openRecordingHandle(appContext, folderUri).also { result ->
                        result.onSuccess { unownedHandle.set(it) }
                    }
                }
                val handle = handleResult.getOrElse { error ->
                    if (generation == recordingGeneration) {
                        recordingPreparationFailed(error.message ?: "Could not open recording folder")
                    } else {
                        service.abortRecordingPreparation()
                    }
                    return@launch
                }
                if (generation != recordingGeneration) {
                    service.abortRecordingPreparation()
                    return@launch
                }

                service.recordingCallback = this@StreamViewModel
                unownedHandle.set(null)
                val startError = service.startLocalRecording(
                    handle = handle,
                    resultCode = resultCode,
                    data = data,
                    videoSettings = video,
                    audioSettings = audio,
                    enabledDestinationCount = destCount,
                    windowBounds = windowBounds,
                )
                if (startError != null) {
                    if (generation == recordingGeneration) {
                        recordingPreparationFailed(startError)
                    }
                } else {
                    recordingHasAudioTrack = service.hasRecordingAudioTrack()
                    if (_recordingState.value == RecordingState.PREPARING) {
                        _recordingState.value = RecordingState.STARTING
                        _recordingStatusMessage.value = "Starting recording…"
                    }
                }
            } catch (cancelled: CancellationException) {
                if (generation == recordingGeneration &&
                    _recordingState.value == RecordingState.PREPARING
                ) {
                    recordingPreparationFailed("Recording cancelled", isError = false)
                }
                throw cancelled
            } catch (error: Exception) {
                if (generation == recordingGeneration) {
                    recordingPreparationFailed(
                        error.message?.takeIf(String::isNotBlank) ?: "Could not start recording",
                    )
                }
            } finally {
                val leftover = unownedHandle.getAndSet(null)
                if (leftover != null) {
                    service.abortRecordingPreparation()
                    withContext(NonCancellable + Dispatchers.IO) {
                        LocalRecordingCoordinator.finalizeAndRecordFailure(appContext, leftover)
                    }
                }
            }
        }
    }

    /** Stops the active local recording, keeping RTMP streaming alive if active. */
    fun stopLocalRecording() {
        when (_recordingState.value) {
            RecordingState.PREPARING -> {
                recordingPreparationFailed("Recording cancelled", isError = false)
            }
            RecordingState.STARTING,
            RecordingState.RECORDING,
            -> {
                stopRecordingTicker()
                _recordingState.value = RecordingState.SAVING
                _recordingStatusMessage.value = "Saving recording…"
                ScreenCaptureService.instance?.stopLocalRecording()
            }
            else -> Unit
        }
    }

    /** Syncs ViewModel state after binding to an already-running [ScreenCaptureService]. */
    fun syncFromService(snapshot: ScreenCaptureService.SessionSnapshot) {
        recordingHasAudioTrack = snapshot.recordingHasAudioTrack
        _isVideoPaused.value = snapshot.isVideoPaused

        if (snapshot.isStreaming) {
            _streamState.value = if (snapshot.isVideoPaused) StreamState.PAUSED else StreamState.STREAMING
            _statusMessage.value = if (snapshot.isVideoPaused) {
                "Video hidden — audio remains live"
            } else {
                "Live"
            }
        } else if (_streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED)) {
            _streamState.value = StreamState.STOPPED
            _statusMessage.value = "Disconnected"
        }

        when {
            snapshot.isRecording -> {
                _recordingState.value = snapshot.recordingState
                _recordingStatusMessage.value = snapshot.recordingStatusMessage
                if (snapshot.recordingState == RecordingState.RECORDING &&
                    snapshot.recordingStartedElapsedMs > 0L
                ) {
                    recordingStartElapsedMs = snapshot.recordingStartedElapsedMs
                    updateRecordingElapsed()
                    startRecordingTicker()
                }
            }
            snapshot.recordingState == RecordingState.SAVING -> {
                stopRecordingTicker()
                _recordingState.value = RecordingState.SAVING
                _recordingStatusMessage.value = snapshot.recordingStatusMessage ?: "Saving recording…"
            }
            _recordingState.value in setOf(
                RecordingState.STARTING,
                RecordingState.RECORDING,
                RecordingState.SAVING,
            ) -> {
                stopRecordingTicker()
                _recordingState.value = snapshot.recordingState
                _recordingStatusMessage.value = snapshot.recordingStatusMessage
                _recordingElapsedSeconds.value = 0L
            }
        }
    }

    // --- Pause / Resume / Source Switch ---

    /** Keeps RTMP, recording, and audio active while replacing only the video. */
    fun pauseVideo() {
        if (!isMediaSessionLive || _isVideoPaused.value) return
        if (ScreenCaptureService.instance?.pauseVideo() == true) {
            _isVideoPaused.value = true
            if (_streamState.value == StreamState.STREAMING) {
                _streamState.value = StreamState.PAUSED
                _statusMessage.value = "Video hidden — audio remains live"
            } else {
                _recordingStatusMessage.value = "Video hidden — pause image is recorded"
            }
            log(Subsystems.CAPTURE, LogLevel.INFO, "Video replaced with pause image")
        } else {
            reportLiveAudioFailure("Could not hide video")
        }
    }

    /** Restores the configured screen or camera source without reconnecting RTMP or stopping recording. */
    fun resumeVideo() {
        if (!isMediaSessionLive || !_isVideoPaused.value) return
        if (ScreenCaptureService.instance?.resumeVideo() == true) {
            _isVideoPaused.value = false
            if (_streamState.value == StreamState.PAUSED) {
                _streamState.value = StreamState.STREAMING
                _statusMessage.value = "Live"
            } else {
                _recordingStatusMessage.value = null
            }
            log(Subsystems.CAPTURE, LogLevel.INFO, "Live video restored")
        } else {
            reportLiveAudioFailure("Could not restore video")
        }
    }

    /** Switches the active full-frame source without reconnecting RTMP outputs or stopping recording. */
    fun switchLiveVideoSource(
        source: VideoSource,
        resultCode: Int? = null,
        data: Intent? = null,
    ) {
        if (!isMediaSessionLive) return
        if (_isSourceSwitching.value || source == _videoSettings.value.source) return
        val service = ScreenCaptureService.instance ?: run {
            reportLiveAudioFailure("Streaming service is unavailable")
            return
        }

        _isSourceSwitching.value = true
        if (_streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED)) {
            _statusMessage.value = "Switching to ${source.displayName}…"
        } else {
            _recordingStatusMessage.value = "Switching to ${source.displayName}…"
        }
        viewModelScope.launch {
            try {
                val switched = withContext(Dispatchers.IO) {
                    service.switchVideoSource(source, resultCode, data)
                }
                if (isMediaSessionLive) {
                    if (switched) {
                        _videoSettings.value = _videoSettings.value.copy(source = source)
                        persistSettings()
                        when {
                            _streamState.value == StreamState.PAUSED -> {
                                _statusMessage.value = "Video hidden — ${source.displayName} selected"
                            }
                            _streamState.value == StreamState.STREAMING -> {
                                _statusMessage.value = "Live"
                            }
                            _isVideoPaused.value -> {
                                _recordingStatusMessage.value = "Video hidden — ${source.displayName} selected"
                            }
                            else -> _recordingStatusMessage.value = null
                        }
                        log(Subsystems.CAPTURE, LogLevel.INFO, "Live video source changed")
                    } else {
                        reportLiveAudioFailure("Could not switch video source")
                    }
                }
            } finally {
                _isSourceSwitching.value = false
            }
        }
    }

    // --- Recordings Library ---

    /** Loads playable MP4 recordings from the selected SAF folder or Movies/Ogh off-thread. */
    fun loadRecordings(
        context: Context,
        folderUri: String?,
        needsStoragePermission: Boolean = false,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ) {
        val generation = ++recordingsLoadGeneration
        val folderLabel = if (folderUri.isNullOrBlank()) "Movies/Ogh" else "Custom local folder"
        val noteMessage = when {
            !folderUri.isNullOrBlank() -> "Shows MP4 files in the selected folder."
            sdkInt >= Build.VERSION_CODES.Q -> "Shows recordings created by this install in Movies/Ogh."
            else -> null
        }

        if (needsStoragePermission) {
            _recordingsUiState.value = RecordingsUiState(
                items = emptyList(),
                isLoading = false,
                folderLabel = folderLabel,
                noteMessage = noteMessage,
                needsStoragePermission = true,
            )
            return
        }

        _recordingsUiState.value = _recordingsUiState.value.copy(
            isLoading = true,
            folderLabel = folderLabel,
            errorMessage = null,
            noteMessage = noteMessage,
            needsStoragePermission = false,
        )

        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    LocalRecordingLibrary.listRecordings(context, folderUri, sdkInt)
                }
            }.onSuccess { items ->
                if (generation != recordingsLoadGeneration) return@launch
                _recordingsUiState.value = RecordingsUiState(
                    items = items,
                    isLoading = false,
                    folderLabel = folderLabel,
                    noteMessage = noteMessage,
                )
            }.onFailure { error ->
                if (generation != recordingsLoadGeneration) return@launch
                _recordingsUiState.value = RecordingsUiState(
                    items = emptyList(),
                    isLoading = false,
                    folderLabel = folderLabel,
                    errorMessage = error.message ?: "Could not load recordings",
                    noteMessage = noteMessage,
                )
            }
        }
    }

    /** Deletes a recording from the active storage location and refreshes the archive list. */
    fun deleteRecording(
        context: Context,
        item: LocalRecordingItem,
        folderUri: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ) {
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                LocalRecordingLibrary.deleteRecording(context, item, folderUri, sdkInt)
            }
            if (deleted) {
                _recordingsUiState.update { current ->
                    current.copy(
                        items = current.items.filterNot { it.id == item.id },
                        errorMessage = null,
                    )
                }
            } else {
                _recordingsUiState.update { current ->
                    current.copy(errorMessage = "Could not delete ${item.displayName}")
                }
            }
        }
    }

    internal fun enabledManualDestinations(): List<Destination> =
        StreamEndpointPlanner.enabledManualDestinations(
            destinationRepository.destinations.value,
        )

    internal fun enabledStreamEndpoints(): List<String> =
        enabledStreamTargets().map(PlannedEndpoint::endpoint)

    private fun enabledStreamTargets(): List<PlannedEndpoint> =
        StreamEndpointPlanner.enabledTargets(
            destinations = destinationRepository.destinations.value,
            providerEndpoints = providerEndpoints,
        )

    /**
     * Starts this session's status map with every destination connecting and returns
     * the listener for its outputs. Output indexes follow endpoint order, so each
     * index maps back to its destination. The service only delivers reports from the
     * pipeline this listener is bound to.
     */
    internal fun destinationStatusListenerFor(
        destinationIds: List<String>,
    ): (index: Int, status: DestinationConnectionStatus) -> Unit {
        _destinationStatuses.value = destinationIds.associateWith { DestinationConnectionStatus.CONNECTING }
        return { index, status ->
            destinationIds.getOrNull(index)?.let { id -> updateDestinationStatus(id, status) }
        }
    }

    /** Called from RTMP threads; ignored once the session's status map has been cleared. */
    internal fun updateDestinationStatus(destinationId: String, status: DestinationConnectionStatus) {
        _destinationStatuses.update { current ->
            if (destinationId in current) current + (destinationId to status) else current
        }
    }

    /** Stops the active RTMP stream while keeping any active local recording running. */
    fun stopStreaming() {
        stopRequested = true
        val service = ScreenCaptureService.instance
        service?.setStreamPreparing(false)
        val keepRecording = _recordingState.value.isActive || service?.hasActiveRecordingWork() == true
        if (keepRecording) {
            service?.stopStreamOnly()
            _isVideoPaused.value = service?.snapshot()?.isVideoPaused ?: _isVideoPaused.value
        } else {
            service?.finishSession()
            _isVideoPaused.value = false
        }
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = "Stream stopped"
        _isSourceSwitching.value = false
        _streamingStats.value = StreamingStats()
        _destinationStatuses.value = emptyMap()
        providerEndpoints = emptyMap()
        log(Subsystems.STREAMER, LogLevel.INFO, "Stream stopped by user")
    }

    // --- Recording Timer ---

    private fun startRecordingTicker() {
        recordingTickerJob?.cancel()
        recordingTickerJob = viewModelScope.launch {
            while (_recordingState.value == RecordingState.RECORDING) {
                updateRecordingElapsed()
                delay(RECORDING_TICK_MS)
            }
        }
    }

    private fun stopRecordingTicker() {
        recordingTickerJob?.cancel()
        recordingTickerJob = null
    }

    private fun updateRecordingElapsed() {
        val elapsedMs = (monotonicTimeMs() - recordingStartElapsedMs).coerceAtLeast(0L)
        _recordingElapsedSeconds.value = elapsedMs / 1000L
    }

    // --- LocalRecordingListener callbacks ---

    override fun onRecordingStarted(startedElapsedMs: Long, notice: String?) {
        recordingStartElapsedMs = startedElapsedMs
        recordingHasAudioTrack = ScreenCaptureService.instance?.hasRecordingAudioTrack()
            ?: recordingHasAudioTrack
        _recordingState.value = RecordingState.RECORDING
        _recordingStatusMessage.value = notice
        updateRecordingElapsed()
        startRecordingTicker()
        log(Subsystems.CAPTURE, LogLevel.INFO, "Local recording started")
    }

    override fun onRecordingSaving() {
        stopRecordingTicker()
        _recordingState.value = RecordingState.SAVING
        _recordingStatusMessage.value = "Saving recording…"
    }

    override fun onRecordingStopped(saved: Boolean, message: String?) {
        stopRecordingTicker()
        _recordingState.value = RecordingState.STOPPED
        _recordingStatusMessage.value = message
        _recordingElapsedSeconds.value = 0L
        recordingHasAudioTrack = false
        _isVideoPaused.value = syncedPauseStateAfterRecordingEnds()
        log(Subsystems.CAPTURE, LogLevel.INFO, "Local recording stopped (saved=$saved)")
    }

    override fun onRecordingError(message: String, partialSaved: Boolean) {
        stopRecordingTicker()
        _recordingState.value = RecordingState.ERROR
        _recordingStatusMessage.value = message
        _recordingElapsedSeconds.value = 0L
        recordingHasAudioTrack = false
        _isVideoPaused.value = syncedPauseStateAfterRecordingEnds()
        log(Subsystems.CAPTURE, LogLevel.ERROR, "Local recording error (partialSaved=$partialSaved)")
    }

    private fun syncedPauseStateAfterRecordingEnds(): Boolean {
        val service = ScreenCaptureService.instance
        if (service != null) return service.snapshot().isVideoPaused
        return _isVideoPaused.value && _streamState.value in setOf(
            StreamState.STREAMING,
            StreamState.PAUSED,
            StreamState.PREPARING,
        )
    }

    // --- Logging ---

    private fun log(subsystem: String, level: LogLevel, message: String) {
        val taggedMessage = "[$subsystem] $message"
        LOGGER.log(
            when (level) {
                LogLevel.TRACE, LogLevel.DEBUG -> Level.FINE
                LogLevel.INFO -> Level.INFO
                LogLevel.WARNING -> Level.WARNING
                LogLevel.ERROR, LogLevel.FATAL -> Level.SEVERE
            },
            taggedMessage,
        )
    }

    // --- ConnectChecker callbacks ---

    override fun onConnectionStarted(url: String) {
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Connecting…"
        log(Subsystems.RTMP, LogLevel.INFO, "Connection started")
    }

    override fun onConnectionSuccess() {
        if (!_isVideoPaused.value && _streamState.value != StreamState.PAUSED) {
            _streamState.value = StreamState.STREAMING
            _statusMessage.value = "Live"
        } else if (_isVideoPaused.value) {
            _streamState.value = StreamState.PAUSED
            _statusMessage.value = "Video hidden — audio remains live"
        }
        log(Subsystems.RTMP, LogLevel.INFO, "Connection successful — stream is live")
    }

    override fun onNewBitrate(bitrate: Long) {
        val elapsed = if (streamStartTimeMs > 0) {
            (System.currentTimeMillis() - streamStartTimeMs) / 1000
        } else 0

        _streamingStats.value = _streamingStats.value.copy(
            currentBitrate = bitrate,
            elapsedSeconds = elapsed,
        )
    }

    override fun onConnectionFailed(reason: String) {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        _statusMessage.value = "Connection failed: $reason"
        if (!_recordingState.value.isActive) _isVideoPaused.value = false
        log(Subsystems.RTMP, LogLevel.ERROR, "Connection failed: $reason")
    }

    override fun onDisconnect() {
        if (stopRequested) {
            _streamState.value = StreamState.STOPPED
            _statusMessage.value = "Stream stopped"
            return
        }
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = "Disconnected"
        _streamingStats.value = StreamingStats()
        if (!_recordingState.value.isActive) _isVideoPaused.value = false
        log(Subsystems.RTMP, LogLevel.WARNING, "Disconnected from server")
    }

    override fun onAuthError() {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        _statusMessage.value = "Authentication failed"
        if (!_recordingState.value.isActive) _isVideoPaused.value = false
        log(Subsystems.RTMP, LogLevel.ERROR, "Authentication error")
    }

    override fun onAuthSuccess() {
        if (_streamState.value == StreamState.PREPARING) {
            _statusMessage.value = "Authenticated"
        }
        log(Subsystems.RTMP, LogLevel.INFO, "Authentication successful")
    }

    // --- Utilities ---

    private fun configurationLockedMessage(): String = when {
        _streamState.value.locksConfiguration -> CONFIGURATION_LOCKED_MESSAGE
        else -> RECORDING_LOCKED_MESSAGE
    }

    private var idCounter = 0L

    private fun generateId(): String = "dest-${System.currentTimeMillis()}-${idCounter++}"

    private companion object {
        const val CONFIGURATION_LOCKED_MESSAGE = "Stop streaming to change setup."
        const val RECORDING_LOCKED_MESSAGE = "Stop recording to change setup."
        const val RECORDING_TICK_MS = 1_000L
        val LOGGER: Logger = Logger.getLogger(StreamViewModel::class.java.name)
    }
}
