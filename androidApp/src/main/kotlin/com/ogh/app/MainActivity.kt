package com.ogh.app

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.ViewModelProvider
import com.ogh.app.oauth.OAuthConfig
import com.ogh.app.oauth.OAuthManager
import com.ogh.app.oauth.TokenManager
import com.ogh.app.oauth.TwitchDeviceAuthClient
import com.ogh.app.oauth.TwitchDeviceAuthorization
import com.ogh.app.oauth.TwitchRevocationUnconfirmedException
import com.ogh.app.oauth.YouTubeApiClient
import com.ogh.app.oauth.GoogleTokenRevoker
import com.ogh.app.data.SecureDestinationStorage
import com.ogh.app.data.SettingsRepository
import com.ogh.app.viewmodel.RevocationNotFinishedException
import com.ogh.app.viewmodel.StreamViewModel
import com.ogh.app.viewmodel.reconnectedWhilePreparingMessage
import com.ogh.app.ui.StreamPreview
import com.ogh.shared.ui.AboutScreen
import com.ogh.shared.ui.AboutUiState
import com.ogh.shared.ui.AccountsScreen
import com.ogh.shared.ui.PreviewScreen
import com.ogh.shared.ui.PreviewUiState
import com.ogh.shared.ui.DestinationFormScreen
import com.ogh.shared.ui.DestinationsScreen
import com.ogh.shared.ui.SettingsScreen
import com.ogh.shared.ui.navigation.NavTab
import com.ogh.shared.ui.navigation.OghNavigationBar
import com.ogh.shared.ui.navigation.Screen
import com.ogh.shared.ui.theme.OghTheme
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.UnconfirmedRevocation
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.io.IOException

/**
 * Main entry point for the Ogh application.
 *
 * Handles:
 * - Runtime permission requests (audio, notifications)
 * - Starting the [ScreenCaptureService] as a foreground service
 * - Launching the MediaProjection permission dialog
 * - OAuth authentication flow for streaming providers
 * - Hosting the Compose UI with screen navigation
 *
 * Navigation is handled via simple state — no navigation library needed
 * for this flat hierarchy.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: StreamViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                val settings = SettingsRepository(applicationContext)
                return StreamViewModel(settings, TokenManager.get(applicationContext).destinationSwitches()) as T
            }
        }
    }

    private var currentScreen by mutableStateOf(Screen.PREVIEW)
    private var previousRootScreen by mutableStateOf(Screen.PREVIEW)
    private var editDestinationId by mutableStateOf<String?>(null)
    private var previewServiceBound = false
    private var previewServiceReady by mutableStateOf(false)
    private var pendingCameraSource: VideoSource? = null
    private var pendingLiveScreenSwitch = false
    private var pendingLiveAudioSettings: AudioSettings? = null

    private val previewServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            previewServiceBound = true
            previewServiceReady = ScreenCaptureService.instance != null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            previewServiceReady = false
        }
    }

    // OAuth
    lateinit var tokenManager: TokenManager
        private set
    private lateinit var oauthManager: OAuthManager
    private val twitchAuthClient = TwitchDeviceAuthClient()
    private val youTubeApiClient = YouTubeApiClient()
    private val googleTokenRevoker = GoogleTokenRevoker()
    private var pendingOAuthProvider by mutableStateOf<StreamingProvider?>(null)
    /** The sign-in attempt started when Connect was pressed for [pendingOAuthProvider]. */
    private var pendingOAuthAttempt: String? = null
    private val mediaProjectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }
    private val availableVideoSources by lazy {
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        val lensFacings = runCatching {
            manager.cameraIdList.map { cameraId ->
                manager.getCameraCharacteristics(cameraId)
                    .get(CameraCharacteristics.LENS_FACING)
            }
        }.getOrDefault(emptyList())
        videoSourcesForLensFacings(lensFacings)
    }

    /** Handles the result of the MediaProjection permission dialog. */
    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val isLiveSwitch = pendingLiveScreenSwitch
        pendingLiveScreenSwitch = false
        val pendingAudio = pendingLiveAudioSettings

        if (result.resultCode == RESULT_OK && result.data != null) {
            when {
                pendingAudio != null -> {
                    applyLiveAudioUpdate(
                        settings = pendingAudio,
                        resultCode = result.resultCode,
                        data = result.data,
                    )
                }

                isLiveSwitch -> {
                    viewModel.switchLiveVideoSource(
                        VideoSource.SCREEN,
                        result.resultCode,
                        result.data,
                    )
                }

                continuesGoLive(viewModel.streamState.value) -> {
                    resolveEndpointsAndStartService(
                        result.resultCode,
                        result.data,
                    )
                }
            }
        } else {
            if (pendingAudio != null) {
                pendingLiveAudioSettings = null
                viewModel.reportLiveAudioFailure("Screen capture permission denied")
            } else if (!isLiveSwitch && continuesGoLive(viewModel.streamState.value)) {
                viewModel.preparationFailed("Screen capture permission denied", isError = false)
            }
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    /** Handles audio permission request result. */
    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pendingAudio = pendingLiveAudioSettings

        if (pendingAudio != null) {
            if (granted) {
                continueLiveAudioUpdate(pendingAudio)
            } else {
                pendingLiveAudioSettings = null
                viewModel.reportLiveAudioFailure("Audio permission denied")
                Toast.makeText(
                    this,
                    "Audio permission is required for this audio source",
                    Toast.LENGTH_SHORT,
                ).show()
            }

            return@registerForActivityResult
        }
        if (!continuesGoLive(viewModel.streamState.value)) return@registerForActivityResult

        if (granted) {
            checkCameraPermissionAndContinue()
        } else {
            viewModel.preparationFailed("Audio permission denied", isError = false)
            Toast.makeText(this, "Audio permission is required for the selected sources", Toast.LENGTH_SHORT).show()
        }
    }

    /** Handles camera permission only when a camera is the selected video source. */
    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val requestedSource = pendingCameraSource
        pendingCameraSource = null
        if (requestedSource != null) {
            if (granted) {
                applyRequestedVideoSource(requestedSource)
            } else {
                Toast.makeText(
                    this,
                    "Camera permission is required for camera preview and streaming",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            return@registerForActivityResult
        }
        if (!continuesGoLive(viewModel.streamState.value)) return@registerForActivityResult
        if (granted) {
            requestProjectionOrStart()
        } else {
            viewModel.preparationFailed("Camera permission denied", isError = false)
            Toast.makeText(this, "Camera permission is required for camera streaming", Toast.LENGTH_SHORT).show()
        }
    }

    /** Keeps long-term read access to the user-selected pause image without copying it. */
    private val pauseImageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@registerForActivityResult
        val previous = viewModel.videoSettings.value.pauseImageUri?.toUri()
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }.onFailure {
            Toast.makeText(this, "Could not keep access to that image", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        if (previous != null && previous != uri) releasePauseImagePermission(previous)
        viewModel.updateVideoSettings(viewModel.videoSettings.value.copy(pauseImageUri = uri.toString()))
    }

    /** Handles notification permission request result (Android 13+). */
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Continue regardless — notifications are nice-to-have, not blocking
        if (continuesGoLive(viewModel.streamState.value)) checkAudioPermissionAndStart()
    }

    /** Handles OAuth redirect after user authenticates in browser. */
    private val oauthLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val provider = pendingOAuthProvider ?: return@registerForActivityResult
        val attempt = pendingOAuthAttempt ?: viewModel.beginProviderSignIn(provider)
        pendingOAuthProvider = null
        pendingOAuthAttempt = null

        val data = result.data
        if (data == null) {
            Toast.makeText(this, "Authentication cancelled", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        // The token exchange can finish after this Activity is destroyed, so its result goes to
        // the view model, and nothing it runs holds this Activity.
        val vm = viewModel
        val tokens = tokenManager
        val channels = youTubeApiClient
        val revoker = googleTokenRevoker
        oauthManager.handleAuthResponse(
            intent = data,
            provider = provider,
            onSuccess = { account ->
                vm.completeProviderSignIn(
                    provider,
                    attempt,
                    resolveAccount = { isCurrent ->
                        // YouTube is stored only once its channel is known, so a failed lookup
                        // leaves any earlier account, its destination and its switch untouched.
                        if (provider == StreamingProvider.YOUTUBE) {
                            withYouTubeChannel(account, channels, revoker, isCurrent)
                        } else {
                            account
                        }
                    },
                    saveAccount = tokens::saveNewSignIn,
                )
            },
            onError = { error -> vm.reportSignInFailure(provider, attempt, "Auth failed: $error") },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        savedInstanceState?.let(::restorePendingRequests)

        val destinationStorage = SecureDestinationStorage(applicationContext)
        // Initialize OAuth before restoring the destination list.
        tokenManager = TokenManager.get(applicationContext)
        oauthManager = OAuthManager(applicationContext)
        // The view model reads the process-wide account store that every Activity shares.
        val accounts = tokenManager
        viewModel.attachAccounts { accounts.getAccount(it)?.signInId }
        viewModel.orderSignInAttempts { accounts.withTransitionsOrdered(it) }
        lifecycleScope.launch {
            viewModel.restoreDestinations(
                destinationStorage.load(),
                accountsLoadedSuccessfully = tokenManager.accountsLoadedSuccessfully,
            )
            viewModel.destinationRepository.onChanged = destinationStorage::save
            currentScreen = if (viewModel.destinationRepository.destinations.value.isEmpty()) {
                Screen.SETTINGS
            } else {
                Screen.PREVIEW
            }
            previousRootScreen = currentScreen
            showAppContent()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.destinationMessages.collect { message ->
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                    }
                }
                // An account that storage dropped loses its row once configuration unlocks.
                launch {
                    combine(tokenManager.accounts, viewModel.streamState) { _, state ->
                        state.locksConfiguration
                    }.collect { locked -> if (!locked) viewModel.dropDestinationsWithoutAccount() }
                }
                combine(
                    viewModel.streamState,
                    viewModel.videoSettings,
                    viewModel.settingsLoaded,
                ) { state, video, settingsLoaded ->
                    Triple(state, video, settingsLoaded)
                }.collect { (state, video, settingsLoaded) ->
                    applyWindowPolicy(
                        isActive = state.locksConfiguration,
                        videoSettings = video,
                        settingsLoaded = settingsLoaded,
                    )
                }
            }
        }
    }

    private fun showAppContent() {
        setContent {
            val streamState by viewModel.streamState.collectAsStateWithLifecycle()
            val statusMessage by viewModel.statusMessage.collectAsStateWithLifecycle()
            val streamingStats by viewModel.streamingStats.collectAsStateWithLifecycle()
            val isSourceSwitching by viewModel.isSourceSwitching.collectAsStateWithLifecycle()
            val destinationStatuses by viewModel.destinationStatuses.collectAsStateWithLifecycle()
            val destinations by viewModel.destinationRepository.destinations.collectAsStateWithLifecycle()
            val videoSettings by viewModel.videoSettings.collectAsStateWithLifecycle()
            val audioSettings by viewModel.audioSettings.collectAsStateWithLifecycle()
            val streamMetadata by viewModel.streamMetadata.collectAsStateWithLifecycle()
            val connectedAccounts by tokenManager.accounts.collectAsStateWithLifecycle()
            val pendingRemovals by tokenManager.pendingRemovals.collectAsStateWithLifecycle()
            val unconfirmedRevocations by tokenManager.unconfirmedRevocations.collectAsStateWithLifecycle()

            LaunchedEffect(destinations.isEmpty(), streamState) {
                when {
                    streamState.locksConfiguration -> currentScreen = Screen.PREVIEW
                    destinations.isEmpty() && currentScreen == Screen.PREVIEW -> {
                        currentScreen = Screen.SETTINGS
                    }
                }
            }

            OghTheme {
                val showNavigationBar = !streamState.locksConfiguration && currentScreen in setOf(
                    Screen.PREVIEW,
                    Screen.SETTINGS,
                    Screen.ABOUT,
                )

                // Handle system back gesture / button properly
                BackHandler(
                    enabled = currentScreen != Screen.PREVIEW &&
                        !(currentScreen == Screen.SETTINGS && destinations.isEmpty()),
                ) {
                    navigateBack()
                }

                Scaffold(
                    bottomBar = {
                        if (showNavigationBar) {
                            OghNavigationBar(
                                currentScreen = currentScreen,
                                canNavigateToStream = destinations.isNotEmpty(),
                                onTabSelected = { tab ->
                                    if (!streamState.locksConfiguration) {
                                        val targetScreen = when (tab) {
                                            NavTab.STREAM -> Screen.PREVIEW
                                            NavTab.SETTINGS -> Screen.SETTINGS
                                            NavTab.ABOUT -> Screen.ABOUT
                                        }
                                        if (targetScreen != currentScreen) {
                                            if (targetScreen == Screen.ABOUT) {
                                                previousRootScreen = currentScreen
                                            }
                                            currentScreen = targetScreen
                                        }
                                    }
                                },
                            )
                        }
                    },
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .consumeWindowInsets(innerPadding),
                    ) {
                        when (currentScreen) {
                            Screen.PREVIEW -> PreviewScreen(
                                state = PreviewUiState(
                                    streamState = streamState,
                                    statusMessage = statusMessage,
                                    stats = streamingStats,
                                    destinations = destinations,
                                    videoSettings = videoSettings,
                                    audioSettings = audioSettings,
                                    availableVideoSources = availableVideoSources,
                                    isSourceSwitching = isSourceSwitching,
                                    destinationStatuses = destinationStatuses,
                                ),
                                previewContent = { modifier ->
                                    StreamPreview(
                                        videoSettings = videoSettings,
                                        streamState = streamState,
                                        enabledDestinationCount = destinations.count { it.enabled },
                                        serviceReady = previewServiceReady,
                                        modifier = modifier,
                                    )
                                },
                                onSelectScreen = { onVideoSourceRequested(VideoSource.SCREEN) },
                                onSelectCamera = ::onCameraControlRequested,
                                onToggleMicrophone = ::onMicrophoneToggleRequested,
                                onToggleSystemAudio = ::onSystemAudioToggleRequested,
                                onStartStream = { onStartStreamRequested() },
                                onStopStream = { onStopStreamRequested() },
                                onPauseVideo = viewModel::pauseVideo,
                                onResumeVideo = viewModel::resumeVideo,
                                onOpenDestinations = { navigateToConfiguration(Screen.DESTINATIONS) },
                            )
                            Screen.DESTINATIONS -> DestinationsScreen(
                                destinations = destinations,
                                onToggleDestination = viewModel::toggleDestination,
                                onDeleteDestination = viewModel::removeDestination,
                                onBack = { navigateBack() },
                                onAddDestination = { currentScreen = Screen.ADD_DESTINATION },
                                onEditDestination = { id ->
                                    editDestinationId = id
                                    currentScreen = Screen.EDIT_DESTINATION
                                },
                            )
                            Screen.ADD_DESTINATION -> DestinationFormScreen(
                                onSubmit = { _, name, url, key, colorHex ->
                                    viewModel.addDestination(name, url, key, colorHex)
                                },
                                onBack = { navigateBack() },
                            )
                            Screen.EDIT_DESTINATION -> DestinationFormScreen(
                                existing = editDestinationId?.let(viewModel.destinationRepository::getById),
                                onSubmit = { existing, name, url, key, colorHex ->
                                    if (existing == null) {
                                        "Destination not found"
                                    } else {
                                        viewModel.updateDestination(
                                            existing.id,
                                            name,
                                            url,
                                            key,
                                            colorHex,
                                        )
                                    }
                                },
                                onBack = { navigateBack() },
                            )
                            Screen.SETTINGS -> SettingsScreen(
                                videoSettings = videoSettings,
                                metadata = streamMetadata,
                                destinations = destinations,
                                onVideoSettingsChanged = viewModel::updateVideoSettings,
                                onMetadataChanged = viewModel::updateStreamMetadata,
                                onChoosePauseImage = { pauseImageLauncher.launch(arrayOf("image/*")) },
                                onUseDefaultPauseImage = { clearPauseImage() },
                                onNavigateDestinations = { navigateToConfiguration(Screen.DESTINATIONS) },
                                onAddDestination = { navigateToConfiguration(Screen.ADD_DESTINATION) },
                                onNavigateAccounts = { navigateToConfiguration(Screen.ACCOUNTS) },
                                onConnectProvider = ::connectProvider,
                            )
                            Screen.ACCOUNTS -> AccountsScreen(
                                connectedAccounts = connectedAccounts,
                                pendingRemovals = pendingRemovals.keys,
                                unconfirmedRevocations = unconfirmedRevocations,
                                onAcknowledgeUnconfirmed = ::acknowledgeUnconfirmedRevocation,
                                onConnect = { provider -> connectProvider(provider) },
                                onDisconnect = ::disconnectProvider,
                                onBack = { navigateBack() },
                            )
                            Screen.ABOUT -> AboutScreen(
                                state = AboutUiState(
                                    versionName = BuildConfig.VERSION_NAME,
                                    buildType = if (BuildConfig.DEBUG) "Debug" else "Release",
                                    platform = "Android · Compose Multiplatform",
                                    minimumPlatform = "Android 7.0 (API 24)",
                                    repositoryUrl = BuildConfig.REPO_URL,
                                ),
                                onOpenUrl = ::openExternalUrl,
                                onBack = { navigateBack() },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!previewServiceBound) {
            previewServiceBound = bindService(
                Intent(this, ScreenCaptureService::class.java),
                previewServiceConnection,
                BIND_AUTO_CREATE,
            )
        }
    }

    override fun onStop() {
        if (previewServiceBound) {
            unbindService(previewServiceConnection)
            previewServiceBound = false
            previewServiceReady = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::oauthManager.isInitialized) {
            oauthManager.dispose()
        }
    }

    /**
     * Keeps permission and consent requests attributable after recreation, so a
     * result for a preview or live-session request is never mistaken for Go Live.
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_CAMERA_SOURCE, pendingCameraSource?.name)
        outState.putBoolean(STATE_PENDING_LIVE_SCREEN_SWITCH, pendingLiveScreenSwitch)
        outState.putString(STATE_PENDING_OAUTH_PROVIDER, pendingOAuthProvider?.name)
        outState.putString(STATE_PENDING_OAUTH_ATTEMPT, pendingOAuthAttempt)
        pendingLiveAudioSettings?.let { settings ->
            outState.putBooleanArray(
                STATE_PENDING_LIVE_AUDIO,
                booleanArrayOf(settings.enableMicrophone, settings.enableSystemAudio),
            )
        }
    }

    private fun restorePendingRequests(state: Bundle) {
        pendingCameraSource = state.getString(STATE_PENDING_CAMERA_SOURCE)
            ?.let { name -> VideoSource.entries.firstOrNull { it.name == name } }
        pendingLiveScreenSwitch = state.getBoolean(STATE_PENDING_LIVE_SCREEN_SWITCH)
        // A sign-in result delivered to a recreated Activity still needs its provider.
        pendingOAuthProvider = state.getString(STATE_PENDING_OAUTH_PROVIDER)
            ?.let { name -> StreamingProvider.entries.firstOrNull { it.name == name } }
        pendingOAuthAttempt = state.getString(STATE_PENDING_OAUTH_ATTEMPT)
        pendingLiveAudioSettings = state.getBooleanArray(STATE_PENDING_LIVE_AUDIO)
            ?.takeIf { it.size == 2 }
            ?.let { (microphone, systemAudio) ->
                viewModel.audioSettings.value.copy(
                    enableMicrophone = microphone,
                    enableSystemAudio = systemAudio,
                )
            }
    }

    /**
     * Navigates back through the screen hierarchy.
     * Forms return to Destinations; configuration children return to Settings.
     */
    private fun navigateBack() {
        currentScreen = when (currentScreen) {
            Screen.ADD_DESTINATION, Screen.EDIT_DESTINATION -> Screen.DESTINATIONS
            Screen.DESTINATIONS, Screen.ACCOUNTS -> Screen.SETTINGS
            Screen.ABOUT -> if (viewModel.destinationRepository.count() > 0 && previousRootScreen != Screen.ABOUT) {
                previousRootScreen
            } else {
                Screen.SETTINGS
            }
            Screen.SETTINGS -> if (viewModel.destinationRepository.count() > 0) {
                Screen.PREVIEW
            } else {
                Screen.SETTINGS
            }
            Screen.PREVIEW -> Screen.PREVIEW
        }
    }

    /** Keeps session-affecting setup immutable from preparation through stop. */
    private fun navigateToConfiguration(screen: Screen) {
        if (!viewModel.streamState.value.locksConfiguration) {
            currentScreen = screen
        }
    }

    private fun onMicrophoneToggleRequested() {
        val current = viewModel.audioSettings.value
        val updated = current.copy(
            enableMicrophone = !current.enableMicrophone,
        )

        if (viewModel.streamState.value !in setOf(
                StreamState.STREAMING,
                StreamState.PAUSED,
            )
        ) {
            viewModel.toggleMicrophone()
            return
        }

        requestLiveAudioUpdate(updated)
    }

    private fun onSystemAudioToggleRequested() {
        val current = viewModel.audioSettings.value
        val updated = current.copy(
            enableSystemAudio = !current.enableSystemAudio,
        )

        if (viewModel.streamState.value !in setOf(
                StreamState.STREAMING,
                StreamState.PAUSED,
            )
        ) {
            viewModel.toggleSystemAudio()
            return
        }

        requestLiveAudioUpdate(updated)
    }

    private fun requestLiveAudioUpdate(settings: AudioSettings) {
        pendingLiveAudioSettings = settings

        val audioPermissionGranted =
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED

        if (requiresRecordAudio(settings) && !audioPermissionGranted) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        continueLiveAudioUpdate(settings)
    }

    private fun continueLiveAudioUpdate(settings: AudioSettings) {
        val needsProjection =
            settings.enableSystemAudio &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                ScreenCaptureService.instance?.hasMediaProjection() != true

        if (needsProjection) {
            pendingLiveAudioSettings = settings
            screenCaptureLauncher.launch(
                mediaProjectionManager.createScreenCaptureIntent(),
            )
            return
        }

        applyLiveAudioUpdate(settings)
    }

    private fun applyLiveAudioUpdate(
        settings: AudioSettings,
        resultCode: Int? = null,
        data: Intent? = null,
    ) {
        val service = ScreenCaptureService.instance

        val applied = service?.updateLiveAudio(
            enableMicrophone = settings.enableMicrophone,
            enableSystemAudio = settings.enableSystemAudio,
            resultCode = resultCode,
            data = data,
        ) == true

        pendingLiveAudioSettings = null

        if (applied) {
            viewModel.commitLiveAudioSettings(settings)
        } else {
            viewModel.reportLiveAudioFailure("Could not change audio source")
            Toast.makeText(
                this,
                "Could not change audio source",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun onCameraControlRequested() {
        val target = nextCameraSource(
            current = viewModel.videoSettings.value.source,
            availableSources = availableVideoSources,
        ) ?: run {
            Toast.makeText(this, "No compatible camera is available", Toast.LENGTH_SHORT).show()
            return
        }
        onVideoSourceRequested(target)
    }

    private fun onVideoSourceRequested(source: VideoSource) {
        if (viewModel.streamState.value == com.ogh.shared.domain.StreamState.PREPARING) return
        if (source.usesCamera) {
            if (!hasCamera(source)) {
                Toast.makeText(this, "The selected camera is unavailable", Toast.LENGTH_SHORT).show()
                return
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                pendingCameraSource = source
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                return
            }
        }
        applyRequestedVideoSource(source)
    }

    private fun applyRequestedVideoSource(source: VideoSource) {
        val state = viewModel.streamState.value
        if (state in setOf(
                com.ogh.shared.domain.StreamState.STREAMING,
                com.ogh.shared.domain.StreamState.PAUSED,
            )
        ) {
            if (source == VideoSource.SCREEN &&
                ScreenCaptureService.instance?.hasMediaProjection() != true
            ) {
                pendingLiveScreenSwitch = true
                screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
            } else {
                viewModel.switchLiveVideoSource(source)
            }
            return
        }

        viewModel.updateVideoSettings(viewModel.videoSettings.value.copy(source = source))
        if (source == VideoSource.SCREEN) ScreenCaptureService.instance?.clearPreview()
    }

    /** Initiates OAuth flow for a streaming provider. */
    private fun connectProvider(provider: StreamingProvider) {
        if (provider == StreamingProvider.TWITCH) {
            connectTwitch()
            return
        }
        val intent = oauthManager.createAuthIntent(provider)
        if (intent == null) {
            Toast.makeText(
                this,
                "No ${provider.displayName} client ID configured. Set ${provider.name.lowercase()}_client_id in res/values/strings.xml",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        // The attempt is ordered by this press, so a later Connect or Disconnect supersedes it.
        pendingOAuthAttempt = viewModel.beginProviderSignIn(provider)
        pendingOAuthProvider = provider
        oauthLauncher.launch(intent)
    }

    private fun connectTwitch() {
        val clientId = OAuthConfig.getClientId(StreamingProvider.TWITCH, this)
        if (clientId == null) {
            Toast.makeText(
                this,
                "No Twitch client ID configured. Set twitch_client_id in res/values/strings.xml",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        // The attempt is ordered by this press, not by when its device code or approval returns.
        val attempt = viewModel.beginProviderSignIn(StreamingProvider.TWITCH)

        lifecycleScope.launch {
            val authorization = requestTwitchDeviceCode(
                isCurrent = { viewModel.isCurrentSignIn(StreamingProvider.TWITCH, attempt) },
                request = { withContext(Dispatchers.IO) { twitchAuthClient.requestDeviceAuthorization(clientId) } },
                present = {
                    startActivity(Intent(Intent.ACTION_VIEW, it.verificationUri.toUri()))
                    Toast.makeText(
                        this@MainActivity,
                        "Approve code ${it.userCode} in Twitch",
                        Toast.LENGTH_LONG,
                    ).show()
                },
                reportFailure = { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() },
            ) ?: return@launch
            // The user approves in the browser, which can recreate this Activity, so the view
            // model waits for the approval.
            val client = twitchAuthClient
            viewModel.completeProviderSignIn(
                StreamingProvider.TWITCH,
                attempt,
                resolveAccount = { _ ->
                    withContext(Dispatchers.IO) { client.awaitAccount(clientId, authorization) }
                },
                saveAccount = tokenManager::saveNewSignIn,
            )
        }
    }

    /**
     * The user confirmed removing Ogh from the account [revocation] names, in the provider's
     * settings, after its revocation could not be confirmed; only that sign-in's warning clears.
     */
    private fun acknowledgeUnconfirmedRevocation(revocation: UnconfirmedRevocation) {
        val tokens = tokenManager
        lifecycleScope.launch {
            if (!tokens.acknowledgeUnconfirmedRevocation(revocation.provider, revocation.signInId)) {
                Toast.makeText(this@MainActivity, "Secure account storage is unavailable", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun disconnectProvider(provider: StreamingProvider) {
        val twitchClientId = OAuthConfig.getClientId(StreamingProvider.TWITCH, this)
        val googleRevoker = googleTokenRevoker
        val twitchClient = twitchAuthClient
        val tokens = tokenManager
        startProviderDisconnect(viewModel, tokens, provider) { account ->
            revokeProviderAccess(account, twitchClientId, googleRevoker, twitchClient, tokens)
        }
    }

    /**
     * Called when the user taps "Go Live".
     *
     * Validates destinations, then chains through permission requests
     * before starting the stream.
     */
    private fun onStartStreamRequested() {
        val error = viewModel.validateForStreaming()
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
            return
        }
        if (!viewModel.beginPreparing()) return

        continueStreamingPermissionFlow()
    }

    /** Provider endpoints with the sign-in that produced the endpoint of each provider. */
    private class ResolvedEndpoints(
        val endpoints: Map<DestinationType, String>,
        val signIns: Map<StreamingProvider, String>,
    )

    private suspend fun resolveProviderEndpoints(): ResolvedEndpoints =
        withContext(Dispatchers.IO) {
            val enabledTypes = viewModel.destinationRepository.getEnabledDestinations()
                .mapTo(mutableSetOf()) { it.type }
            val signIns = mutableMapOf<StreamingProvider, String>()
            val endpoints = buildMap<DestinationType, String> {
                if (DestinationType.TWITCH_OAUTH in enabledTypes) {
                    // Only the sign-in shown when Go Live began may supply credentials.
                    var account = viewModel.accountForPreparation(
                        StreamingProvider.TWITCH,
                        tokenManager.getAccount(StreamingProvider.TWITCH),
                    )
                    val clientId = OAuthConfig.getClientId(StreamingProvider.TWITCH, this@MainActivity)
                        ?: error("Configure the Twitch client ID")
                    if (account.expiresAtMs <= System.currentTimeMillis() + TOKEN_EXPIRY_SKEW_MS) {
                        account = twitchAuthClient.refreshAccount(clientId, account)
                        // A newer sign-in accepted during the refresh must not be overwritten.
                        if (!tokenManager.replaceIfSameSignIn(account)) {
                            error(refreshNotSavedMessage(account))
                        }
                    }
                    put(
                        DestinationType.TWITCH_OAUTH,
                        twitchAuthClient.getStreamEndpoint(clientId, account),
                    )
                    signIns[StreamingProvider.TWITCH] = account.signInId
                }
                if (DestinationType.YOUTUBE_OAUTH in enabledTypes) {
                    val account = getValidYouTubeAccount()
                    val broadcast = youTubeApiClient.createAndBindBroadcast(
                        account.accessToken,
                        viewModel.streamMetadata.value,
                    )
                    put(DestinationType.YOUTUBE_OAUTH, broadcast.fullEndpoint)
                    signIns[StreamingProvider.YOUTUBE] = account.signInId
                }
            }
            ResolvedEndpoints(endpoints, signIns)
        }

    private suspend fun getValidYouTubeAccount(): ProviderAccount {
        val account = viewModel.accountForPreparation(
            StreamingProvider.YOUTUBE,
            tokenManager.getAccount(StreamingProvider.YOUTUBE),
        )
        if (account.expiresAtMs > System.currentTimeMillis() + TOKEN_EXPIRY_SKEW_MS) {
            return account
        }
        val refreshed = awaitYouTubeRefresh(account) { stale, onSuccess, onError ->
            oauthManager.refreshToken(account = stale, onSuccess = onSuccess, onError = onError)
        }
        // The token belongs to the sign-in that requested it; a newer sign-in keeps its own.
        if (!tokenManager.replaceIfSameSignIn(refreshed)) error(refreshNotSavedMessage(refreshed))
        return refreshed
    }

    /**
     * A refresh that a newer sign-in superseded fails the whole preparation, manual destinations
     * included, so the user confirms the new account before anything goes live.
     */
    private fun refreshNotSavedMessage(account: ProviderAccount): String =
        if (account.isSameSignIn(tokenManager.getAccount(account.provider))) {
            "Secure token storage is unavailable"
        } else {
            reconnectedWhilePreparingMessage(account.provider)
        }

    private fun continueStreamingPermissionFlow() {
        // Request notification permission on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        checkAudioPermissionAndStart()
    }

    private fun checkAudioPermissionAndStart() {
        // Android playback capture also requires RECORD_AUDIO, even without mic capture.
        val audioSettings = viewModel.audioSettings.value
        if (requiresRecordAudio(audioSettings) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        checkCameraPermissionAndContinue()
    }

    private fun checkCameraPermissionAndContinue() {
        val videoSettings = viewModel.videoSettings.value
        if (videoSettings.source.usesCamera) {
            if (!hasCamera(videoSettings.source)) {
                val message =
                    "The selected ${videoSettings.source.displayName.lowercase()} is unavailable"
                viewModel.preparationFailed(message)
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                return
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                return
            }
        }
        requestProjectionOrStart()
    }

    private fun hasCamera(source: VideoSource): Boolean {
        val expectedFacing = when (source) {
            VideoSource.SCREEN -> return true
            VideoSource.BACK_CAMERA -> CameraCharacteristics.LENS_FACING_BACK
            VideoSource.FRONT_CAMERA -> CameraCharacteristics.LENS_FACING_FRONT
        }
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        return runCatching {
            manager.cameraIdList.any { cameraId ->
                manager.getCameraCharacteristics(cameraId)
                    .get(CameraCharacteristics.LENS_FACING) == expectedFacing
            }
        }.getOrDefault(false)
    }

    private fun requestProjectionOrStart() {
        if (requiresMediaProjection(
                viewModel.videoSettings.value,
                viewModel.audioSettings.value,
                Build.VERSION.SDK_INT,
            )
        ) {
            screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
        } else {
            resolveEndpointsAndStartService(resultCode = null, data = null)
        }
    }

    /** Creates short-lived provider broadcasts only after all capture permissions are granted. */
    private fun resolveEndpointsAndStartService(resultCode: Int?, data: Intent?) {
        lifecycleScope.launch {
            // When this Activity goes away mid-preparation nothing failed, so Go Live is offered again.
            val resolved = resolveForGoLive(viewModel) { resolveProviderEndpoints() }.getOrElse { e ->
                val message = e.message ?: "Could not prepare connected accounts"
                viewModel.preparationFailed(message)
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                return@launch
            }
            viewModel.setProviderEndpoints(resolved.endpoints, resolved.signIns)
            startCaptureService(resultCode, data)
        }
    }

    private fun startCaptureService(resultCode: Int?, data: Intent?) {
        val video = viewModel.videoSettings.value
        val audio = viewModel.audioSettings.value
        val needsProjection = requiresMediaProjection(video, audio, Build.VERSION.SDK_INT)
        val serviceIntent = ScreenCaptureService.startIntent(
            this,
            usesMediaProjection = needsProjection,
            usesCamera = video.source.usesCamera,
            usesMicrophone = audio.enableMicrophone,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        lifecycleScope.launch {
            val started = startWhenServiceReady(
                viewModel,
                serviceReady = { ScreenCaptureService.instance != null },
                attempts = SERVICE_START_ATTEMPTS,
                pollMs = SERVICE_START_POLL_MS,
                onCancelled = { stopService(serviceIntent) },
            ) { viewModel.startPreparedStream(resultCode, data) }
            if (started) return@launch
            viewModel.preparationFailed("Failed to start streaming service")
            stopService(serviceIntent)
            Toast.makeText(this@MainActivity, "Failed to start streaming service", Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearPauseImage() {
        viewModel.videoSettings.value.pauseImageUri?.toUri()?.let(::releasePauseImagePermission)
        viewModel.updateVideoSettings(viewModel.videoSettings.value.copy(pauseImageUri = null))
    }

    private fun openExternalUrl(url: String) {
        runCatching {
            require(url.startsWith("https://"))
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        }.onFailure {
            Toast.makeText(this, "Could not open this link", Toast.LENGTH_SHORT).show()
        }
    }

    private fun releasePauseImagePermission(uri: Uri) {
        runCatching {
            contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
    }

    private fun applyWindowPolicy(
        isActive: Boolean,
        videoSettings: VideoSettings,
        settingsLoaded: Boolean,
    ) {
        requestedOrientation = requestedOrientationFor(
            lockOrientation = videoSettings.lockOrientation,
            settingsLoaded = settingsLoaded,
        )
        if (isActive && videoSettings.keepScreenAwake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun onStopStreamRequested() {
        viewModel.stopStreaming()
        ScreenCaptureService.instance?.stopSelf()
    }

    private companion object {
        const val TOKEN_EXPIRY_SKEW_MS = 60_000L
        const val SERVICE_START_ATTEMPTS = 30
        const val SERVICE_START_POLL_MS = 100L
        const val STATE_PENDING_CAMERA_SOURCE = "pending_camera_source"
        const val STATE_PENDING_LIVE_SCREEN_SWITCH = "pending_live_screen_switch"
        const val STATE_PENDING_LIVE_AUDIO = "pending_live_audio"
        const val STATE_PENDING_OAUTH_PROVIDER = "pending_oauth_provider"
        const val STATE_PENDING_OAUTH_ATTEMPT = "pending_oauth_attempt"
    }
}

/**
 * Permission and consent results may advance the Go Live chain only while a
 * user-initiated start is preparing; any other result must not start a session.
 */
internal fun continuesGoLive(state: StreamState): Boolean = state == StreamState.PREPARING

/** Returns whether the selected capture sources require Android audio permission. */
internal fun requiresRecordAudio(audioSettings: com.ogh.shared.domain.AudioSettings): Boolean =
    audioSettings.enableMicrophone || audioSettings.enableSystemAudio

/**
 * Locks the interface to portrait, matching the manifest launch orientation, until
 * persisted settings load; only an explicit opt-out lets it follow the device.
 */
internal fun requestedOrientationFor(lockOrientation: Boolean, settingsLoaded: Boolean): Int =
    if (lockOrientation || !settingsLoaded) {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    } else {
        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

/** Screen capture and Android 10+ playback audio both use one MediaProjection grant. */
internal fun requiresMediaProjection(
    videoSettings: VideoSettings,
    audioSettings: AudioSettings,
    sdkInt: Int,
): Boolean = videoSettings.source == com.ogh.shared.domain.VideoSource.SCREEN ||
    (audioSettings.enableSystemAudio && sdkInt >= Build.VERSION_CODES.Q)

/** Maps Android camera capabilities to the facing-based inputs RootEncoder opens safely. */
internal fun videoSourcesForLensFacings(lensFacings: Iterable<Int?>): List<VideoSource> = buildList {
    add(VideoSource.SCREEN)
    if (CameraCharacteristics.LENS_FACING_BACK in lensFacings) add(VideoSource.BACK_CAMERA)
    if (CameraCharacteristics.LENS_FACING_FRONT in lensFacings) add(VideoSource.FRONT_CAMERA)
}

/** Selects the first camera, or flips between the available front/back cameras. */
internal fun nextCameraSource(
    current: VideoSource,
    availableSources: List<VideoSource>,
): VideoSource? {
    val cameras = availableSources.filter(VideoSource::usesCamera)
    if (cameras.isEmpty()) return null
    val currentIndex = cameras.indexOf(current)
    return if (currentIndex < 0) cameras.first() else cameras[(currentIndex + 1) % cameras.size]
}

/**
 * Adds the channel of a new YouTube sign-in. When the lookup fails, the sign-in is revoked while
 * it is still the current attempt ([isCurrent]) and the failure is thrown with a message for the
 * user.
 */
private suspend fun withYouTubeChannel(
    account: ProviderAccount,
    channels: YouTubeApiClient,
    revoker: GoogleTokenRevoker,
    isCurrent: () -> Boolean,
): ProviderAccount = withContext(Dispatchers.IO) {
    try {
        val channel = channels.getCurrentChannel(account.accessToken)
        account.copy(userName = channel.title, channelId = channel.id)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (isCurrent()) runCatching { revoker.revoke(account.refreshToken ?: account.accessToken) }
        throw IOException(e.message ?: "Could not load the YouTube channel", e)
    }
}

/**
 * Requests a Twitch device code for a Connect press and presents it ([present]: opens the
 * verification page and shows the code) only while that press is still the current attempt
 * ([isCurrent]), so a code from a superseded Connect, which could never complete, is never shown.
 * A failure is reported only for the current attempt. Returns null when nothing was presented.
 */
internal suspend fun requestTwitchDeviceCode(
    isCurrent: () -> Boolean,
    request: suspend () -> TwitchDeviceAuthorization,
    present: (TwitchDeviceAuthorization) -> Unit,
    reportFailure: (String) -> Unit,
): TwitchDeviceAuthorization? = try {
    request().takeIf { isCurrent() }?.also(present)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    if (isCurrent()) reportFailure(e.message ?: "Twitch authentication failed")
    null
}

/**
 * Polls up to [attempts] times, [pollMs] apart, for the capture service, and runs [start] once it
 * is ready. Returns false when it never became ready. When the wait is cancelled, such as when
 * the Activity is destroyed, preparation returns to idle with no error so Go Live is offered
 * again, and the cancellation is rethrown. Needed for #37: restored destinations are used at Go
 * Live, so a cut-short preparation must return to idle and stop the service it started.
 */
internal suspend fun startWhenServiceReady(
    viewModel: StreamViewModel,
    serviceReady: () -> Boolean,
    attempts: Int,
    pollMs: Long,
    onCancelled: () -> Unit = {},
    start: () -> Unit,
): Boolean {
    try {
        repeat(attempts) {
            if (serviceReady()) {
                start()
                return true
            }
            delay(pollMs)
        }
    } catch (e: CancellationException) {
        // The service started for this preparation is stopped too, so no notification stays.
        onCancelled()
        viewModel.preparationInterrupted()
        throw e
    }
    return false
}

/**
 * Runs [resolve], the provider endpoint resolution of Go Live, and returns its result or its
 * failure. When it is cancelled, such as when the Activity is destroyed, preparation returns to
 * idle with no error so Go Live is offered again, and the cancellation is rethrown.
 */
internal suspend fun <T> resolveForGoLive(viewModel: StreamViewModel, resolve: suspend () -> T): Result<T> =
    try {
        Result.success(resolve())
    } catch (e: CancellationException) {
        viewModel.preparationInterrupted()
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

/**
 * Waits for [refresh] to renew the access token of the YouTube [account]. The wait is cancellable,
 * so cancelling endpoint resolution does not wait for the token request; its late answer is
 * ignored.
 */
internal suspend fun awaitYouTubeRefresh(
    account: ProviderAccount,
    refresh: (
        account: ProviderAccount,
        onSuccess: (accessToken: String, expiresAtMs: Long) -> Unit,
        onError: (String) -> Unit,
    ) -> Unit,
): ProviderAccount = suspendCancellableCoroutine { continuation ->
    refresh(
        account,
        { accessToken, expiresAtMs ->
            if (continuation.isActive) {
                continuation.resume(account.copy(accessToken = accessToken, expiresAtMs = expiresAtMs))
            }
        },
        { if (continuation.isActive) continuation.resumeWithException(IllegalStateException(it)) },
    )
}

/**
 * Disconnects [provider] in [viewModel]: the stored account, or a sign-in whose removal is still
 * pending in [tokens] (see [com.ogh.app.oauth.PendingRemoval]). While an account is stored, an
 * earlier sign-in's unfinished removal is finished first, leaving that account alone. The sign-in
 * is chosen when Disconnect is pressed, from the pending removals listed then, which never include
 * a new sign-in still being saved, and finishing an earlier one revokes only tokens its pending
 * removal holds, never the stored account's. [revokeAccess] revokes the tokens
 * [TokenManager.tokensToRevoke] gives for the sign-in, which are renewed ones when a refresh made
 * by an earlier attempt rotated them; a pending removal whose sign-in was revoked already only
 * finishes its removal. Returns null when nothing is left to disconnect.
 */
internal fun startProviderDisconnect(
    viewModel: StreamViewModel,
    tokens: TokenManager,
    provider: StreamingProvider,
    revokeAccess: suspend (ProviderAccount) -> Boolean,
): Job? {
    val account = tokens.getAccount(provider)
    val pending = tokens.pendingRemovalsOf(provider)
    val earlier = pending.firstOrNull { it.signInId != account?.signInId }
    if (account != null && earlier != null) {
        val signInId = earlier.signInId
        return viewModel.finishPendingRemoval(
            provider,
            signInId,
            revoke = { revokeSignIn(tokens, provider, signInId, revokeAccess, pendingOnly = true) },
            forget = { tokens.forgetRevokedPending(provider, signInId) },
        )
    }
    val signInId = account?.signInId ?: pending.firstOrNull()?.signInId ?: return null
    return viewModel.disconnectProvider(
        provider,
        signInId,
        revoke = { revokeSignIn(tokens, provider, signInId, revokeAccess, pendingOnly = false) },
        forgetAccount = { tokens.removeIfSameSignIn(provider, signInId) },
    )
}

/** What Disconnect reports while the revocation of [account]'s sign-in is not confirmed. */
internal fun revocationUnconfirmedMessage(account: ProviderAccount): String =
    UnconfirmedRevocation.of(account).instruction + " Then confirm it on the Platforms screen."

/**
 * What Disconnect reports when the revocation of [account]'s sign-in is not confirmed and that
 * could not be stored, so the warning may not be shown again.
 */
internal fun revocationUnconfirmedNotSavedMessage(account: ProviderAccount): String {
    val revocation = UnconfirmedRevocation.of(account)
    return "${account.provider.displayName} could not confirm that Ogh's access to ${revocation.accountLabel} was " +
        "removed, and Ogh could not save this warning. Remove Ogh under Connections in the " +
        "${account.provider.displayName} settings of ${revocation.accountLabel} now."
}

/**
 * What Disconnect reports when an earlier sign-in of the connected account's channel could not be
 * handed over to it. Nothing was revoked, since that could end the connected account's access.
 */
internal fun handOverNotSavedMessage(provider: StreamingProvider): String =
    "Could not update the stored ${provider.displayName} sign-ins. Nothing was revoked. Try again."

/**
 * Revokes what the sign-in [signInId] of [provider] left in [tokens]; with [pendingOnly], only
 * tokens a pending removal of it holds. A provider whose stored state could not be read is read
 * again instead. Once revoked, a pending removal of that sign-in beside a newer account goes as
 * well. Throws [RevocationNotFinishedException] with a message for the user when the stored state
 * cannot be read or Twitch could not confirm the revocation. The latter is stored
 * ([TokenManager.markRevocationUnconfirmed]) and shown until the user acknowledges it; until then
 * every Disconnect of that sign-in throws the same, without revoking or removing anything. When it
 * cannot be stored, this fails closed: it throws a message that says so, and removes nothing. Once
 * its revocation starts, the sign-in is never stored again as an account, and a new sign-in of its
 * channel leaves its record until the outcome is recorded; a revocation that fails then hands it
 * over ([TokenManager.handOverAfterRevocation]). Instead of a revocation, a pending removal of the
 * connected account's channel is handed over to it; when that cannot be stored, nothing is revoked
 * and this throws a message that says so. Which of these happens, and the tokens a revocation
 * revokes, are decided in the one locked step that records its start
 * ([TokenManager.beginRevocation]), so no sign-in commits between them.
 */
private suspend fun revokeSignIn(
    tokens: TokenManager,
    provider: StreamingProvider,
    signInId: String,
    revokeAccess: suspend (ProviderAccount) -> Boolean,
    pendingOnly: Boolean,
): Boolean {
    if (signInId == TokenManager.UNREADABLE_SIGN_IN_ID) {
        // Nothing can be revoked before the stored state can be read; once it can, what it holds
        // is listed again, for the next Disconnect.
        if (!tokens.readPendingAgain(provider, signInId)) {
            throw RevocationNotFinishedException("Could not read the stored ${provider.displayName} sign-ins. Try again.")
        }
        throw RevocationNotFinishedException(
            "Read the stored ${provider.displayName} sign-ins again. Disconnect what is left.",
        )
    }
    // Decided, selected and recorded as started in one step under the store's lock, so a sign-in
    // of its channel commits either before it (and has taken the record over, or is handed it
    // here) or after it (and finds it revoking), never in between. A pending removal whose channel
    // a newer sign-in took the account over from shares that account's grant: it is handed over
    // instead of revoked, also when the handover owed after an earlier revocation failed to store
    // or never ran because that revocation was cancelled.
    val toRevoke = when (val started = tokens.beginRevocation(provider, signInId, pendingOnly)) {
        TokenManager.Revocation.NothingToRevoke, TokenManager.Revocation.HandedOver -> return true
        TokenManager.Revocation.HandOverNotSaved -> throw RevocationNotFinishedException(handOverNotSavedMessage(provider))
        is TokenManager.Revocation.Unconfirmed -> throw RevocationNotFinishedException(revocationUnconfirmedMessage(started.account))
        // Its outcome is recorded by the Disconnect that started it.
        TokenManager.Revocation.AlreadyRunning ->
            throw RevocationNotFinishedException("Removing this ${provider.displayName} sign-in is still in progress.")
        is TokenManager.Revocation.Revoke -> started.tokens
    }
    try {
        val revoked = try {
            revokeAccess(toRevoke)
        } catch (_: TwitchRevocationUnconfirmedException) {
            // Stored before it is shown. Should that fail, nothing is removed and the user is told
            // that the warning could not be saved; the renewal mark, when it was stored, stays, so
            // the next Disconnect fails closed the same way.
            if (!tokens.markRevocationUnconfirmed(provider, signInId)) {
                throw RevocationNotFinishedException(revocationUnconfirmedNotSavedMessage(toRevoke))
            }
            throw RevocationNotFinishedException(revocationUnconfirmedMessage(toRevoke))
        }
        if (!revoked) {
            // A same-channel sign-in that landed meanwhile takes it over, as it would have
            // without a revocation in flight.
            tokens.handOverAfterRevocation(provider, signInId)
            return false
        }
        tokens.forgetRevokedPending(provider, signInId)
        return true
    } finally {
        tokens.revocationEnded(signInId)
    }
}

/**
 * Returns false when the provider could not revoke the account. Throws
 * [TwitchRevocationUnconfirmedException] when Twitch could not confirm it (see
 * [TwitchDeviceAuthClient.revokeAccount]).
 */
private suspend fun revokeProviderAccess(
    account: ProviderAccount,
    twitchClientId: String?,
    googleRevoker: GoogleTokenRevoker,
    twitchClient: TwitchDeviceAuthClient,
    tokens: TokenManager,
): Boolean = try {
    withContext(Dispatchers.IO) {
        when (account.provider) {
            StreamingProvider.YOUTUBE ->
                googleRevoker.revoke(account.refreshToken ?: account.accessToken)
            StreamingProvider.TWITCH ->
                // A refresh made to revoke rotates Twitch's single-use tokens; it is recorded
                // first, the renewed tokens are kept, and revoked only once kept, so a retry after
                // a failed revocation uses them, and a restart that lost them fails closed.
                twitchClient.revokeAccount(
                    twitchClientId ?: error("Configure the Twitch client ID"),
                    account,
                    keepRotated = tokens::retainRotatedTokens,
                    beginRenewal = tokens::beginRenewal,
                    renewalMayBeLost = tokens.renewalUnconfirmed(account.provider, account.signInId),
                )
        }
    }
    true
} catch (e: CancellationException) {
    throw e
} catch (e: TwitchRevocationUnconfirmedException) {
    throw e
} catch (_: Exception) {
    false
}
