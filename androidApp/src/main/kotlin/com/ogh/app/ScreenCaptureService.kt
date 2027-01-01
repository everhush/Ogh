package com.ogh.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.annotation.SuppressLint
import android.content.Intent
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.sources.audio.InternalAudioSource
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.audio.MixAudioSource
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.encoder.input.sources.video.NoVideoSource
import com.pedro.encoder.input.sources.video.VideoSource as EncoderVideoSource
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.encoder.input.gl.render.filters.`object`.ImageObjectFilterRender
import com.pedro.encoder.utils.gl.AspectRatioMode
import com.pedro.encoder.utils.gl.TranslateTo
import com.pedro.encoder.video.FormatVideoEncoder
import com.pedro.encoder.video.GetVideoData
import com.pedro.encoder.video.VideoEncoder
import com.pedro.library.base.recording.RecordController
import com.pedro.library.view.preview.MultiPreviewConfig
import com.ogh.shared.domain.AudioConfig
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.RecordingState
import com.ogh.shared.domain.VideoConfig
import com.ogh.shared.domain.VideoDimensions
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Foreground service that manages screen capture and RTMP streaming.
 *
 * Android requires MediaProjection to run inside a foreground service
 * (mandatory since Android 10, enforced with foregroundServiceType since Android 14).
 *
 * This service owns the complete [OghMultiRtmpStream] pipeline lifecycle. A bound,
 * non-foreground instance can prepare and render the idle camera preview. The same
 * pipeline is promoted to a foreground session, publishes RTMP attempts, records locally,
 * and is released here.
 *
 * Audio source selection (based on settings):
 * - mic ON + system OFF → MicrophoneSource
 * - mic OFF + system ON → InternalAudioSource (requires MediaProjection)
 * - mic ON + system ON → MixAudioSource (requires MediaProjection)
 * - mic OFF + system OFF → NoAudioSource (silent stream)
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "ogh_streaming_channel"
        private const val NOTIFICATION_ID = 10001
        private const val EXTRA_USES_MEDIA_PROJECTION = "uses_media_projection"
        private const val EXTRA_USES_CAMERA = "uses_camera"
        private const val EXTRA_USES_MICROPHONE = "uses_microphone"
        private const val STORAGE_CHECK_INTERVAL_MS = 5_000L

        /** Singleton reference — allows the Activity/ViewModel to communicate with the service. */
        @Volatile
        var instance: ScreenCaptureService? = null
            private set

        fun startIntent(
            context: Context,
            usesMediaProjection: Boolean,
            usesCamera: Boolean,
            usesMicrophone: Boolean,
        ): Intent = Intent(context, ScreenCaptureService::class.java).apply {
            putExtra(EXTRA_USES_MEDIA_PROJECTION, usesMediaProjection)
            putExtra(EXTRA_USES_CAMERA, usesCamera)
            putExtra(EXTRA_USES_MICROPHONE, usesMicrophone)
        }
    }

    /** Point-in-time snapshot so a rebound Activity/ViewModel restores active session state. */
    data class SessionSnapshot(
        val isStreaming: Boolean,
        val isRecording: Boolean,
        val recordingState: RecordingState,
        val recordingStartedElapsedMs: Long,
        val recordingStatusMessage: String?,
        val recordingHasAudioTrack: Boolean,
        val isVideoPaused: Boolean,
        val selectedVideoSource: VideoSource,
        val micEnabled: Boolean,
        val systemAudioEnabled: Boolean,
        val streamStartedElapsedMs: Long,
    )

    private lateinit var multiStream: OghMultiRtmpStream
    private var recordController = FdAwareRecordController()
    private val binder = LocalBinder()
    private var destinationCount = 1
    private var pendingOutputCheckers: Array<ConnectChecker>? = null
    private var notificationManager: NotificationManager? = null
    private var mediaProjection: MediaProjection? = null
    private val projectionCallbackHandler = Handler(Looper.getMainLooper())
    private var mediaProjectionCallback: MediaProjection.Callback? = null
    private var screenSource: ReusableScreenSource? = null
    private val mediaProjectionManager: MediaProjectionManager by lazy {
        applicationContext.getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }
    private lateinit var physicalOrientationTracker: PhysicalOrientationTracker

    /** External callback to forward connection events to the UI layer. */
    @Volatile
    var connectionCallback: ConnectChecker? = null

    /** External callback to forward independent local recording events to the UI layer. */
    @Volatile
    var recordingCallback: LocalRecordingListener? = null

    private val recordingHandleLock = Any()
    private val recordStopLock = Any()
    private var activeRecordingHandle: LocalRecordingHandle? = null
    private var activeFinalizationCount = 0

    @Volatile
    private var recordingStartedElapsedMs = 0L

    @Volatile
    private var recordingHasAudioTrack = false

    @Volatile
    private var recordingState = RecordingState.IDLE

    @Volatile
    private var recordingStatusMessage: String? = null

    @Volatile
    private var streamStartedElapsedMs = 0L

    private val publicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val storageCheckRunnable: Runnable = object : Runnable {
        override fun run() {
            val handle = synchronized(recordingHandleLock) { activeRecordingHandle } ?: return
            publicationScope.launch {
                val check = LocalRecordingStorage.checkActiveStorage(applicationContext, handle)
                if (!RecordingPolicy.hasSufficientSpaceWhileRecording(check)) {
                    projectionCallbackHandler.post {
                        stopLocalRecordingIfCurrent(
                            handle = handle,
                            reason = null,
                            isError = true,
                            lowStorage = true,
                        )
                    }
                } else {
                    projectionCallbackHandler.post {
                        if (isHandleCurrent(handle)) {
                            projectionCallbackHandler.postDelayed(
                                this@ScreenCaptureService.storageCheckRunnable,
                                STORAGE_CHECK_INTERVAL_MS,
                            )
                        }
                    }
                }
            }
        }
    }

    private val statusRouter = DestinationStatusRouter()

    /**
     * Per-output RTMP state for the current pipeline; stale pipelines' callbacks are
     * ignored. When every output of a pipeline has ended, only the RTMP attempt ends
     * if a local recording is still active; otherwise the full session is released.
     */
    private val outputs = OutputSessionTracker(
        session = { connectionCallback },
        onAllOutputsEnded = { pipeline ->
            projectionCallbackHandler.post { finishStreamAttemptIfCurrent(pipeline) }
        },
        onOutputStatus = statusRouter::report,
        log = { message, isError -> if (isError) Log.e(TAG, message) else Log.i(TAG, message) },
    )

    /**
     * Receives per-destination connection status, by output index (the order of
     * the endpoints passed to [startStreams]), for the pipeline that is current
     * when it is bound; reports from earlier pipelines are dropped.
     */
    fun bindDestinationStatusListener(listener: (index: Int, status: DestinationConnectionStatus) -> Unit) {
        statusRouter.bind(outputs.currentPipeline(), listener)
    }

    private var videoConfig = VideoConfig()
    private var audioConfig = AudioConfig()
    private var micEnabled = true
    private var systemAudioEnabled = false
    private var selectedVideoSource = VideoSource.SCREEN
    private var pauseImageUri: String? = null
    private var videoPaused = false
    private var sessionPrepared = false
    private var isForegroundService = false
    private var pendingStreamPreparation = false
    private var pendingRecordingPreparation = false
    private var previewSurface: Surface? = null
    private var preparedPreview: PreviewConfiguration? = null
    private var secondaryRecordingEncoder: VideoEncoder? = null
    private var secondaryRecordingSurface: Surface? = null
    private var secondaryRecordingDimensions: VideoDimensions? = null

    inner class LocalBinder : Binder()

    private data class PreviewConfiguration(
        val source: VideoSource,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
    )

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Service created")

        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()

        initializeStream()
        physicalOrientationTracker = PhysicalOrientationTracker(
            applicationContext,
            displayFallbackOrientation(CameraHelper.getCameraOrientation(applicationContext)),
            ::onPhysicalOrientationChanged,
        )
        physicalOrientationTracker.start()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "Service started")
        runCatching {
            startForegroundNotification(
                usesMediaProjection = (intent?.getBooleanExtra(EXTRA_USES_MEDIA_PROJECTION, false) == true) ||
                    mediaProjection != null,
                usesCamera = (intent?.getBooleanExtra(EXTRA_USES_CAMERA, false) == true) ||
                    (isSessionActive() && selectedVideoSource.usesCamera),
                usesMicrophone = (intent?.getBooleanExtra(EXTRA_USES_MICROPHONE, false) == true) ||
                    (isSessionActive() && micEnabled),
                text = if (isSessionActive() || hasActiveRecordingWork()) {
                    activeNotificationText()
                } else {
                    "Preparing stream…"
                },
            )
        }.onFailure { error ->
            Log.e(TAG, "Failed to promote service to foreground on start", error)
            handleForegroundStartFailure(error)
        }
        // A MediaProjection grant cannot be recreated after process death.
        return START_NOT_STICKY
    }

    @Synchronized
    private fun handleForegroundStartFailure(error: Throwable) {
        val message = error.message?.takeIf(String::isNotBlank)
            ?: "Failed to promote streaming service"
        if (hasActiveRecordingWork()) {
            val streamCb = connectionCallback
            stopStreamOnly()
            stopLocalRecording(reason = message, isError = true)
            streamCb?.onConnectionFailed(message)
        } else if (sessionPrepared || isStreaming()) {
            val callback = connectionCallback
            finishSession()
            callback?.onConnectionFailed(message)
        } else {
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        if (!isSessionActive()) clearPreview()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "Service destroyed — releasing resources")
        instance = null
        projectionCallbackHandler.removeCallbacks(storageCheckRunnable)
        val detached = synchronized(recordingHandleLock) {
            activeRecordingHandle.also { activeRecordingHandle = null }
        }
        val hasPendingFinalization = synchronized(recordingHandleLock) { activeFinalizationCount > 0 }
        val streamForDestroy = if (::multiStream.isInitialized) multiStream else null
        val controllerForDestroy = recordController

        if (detached != null) {
            controllerForDestroy.markStopPending()
        } else {
            controllerForDestroy.setPendingFileDescriptor(null)
            controllerForDestroy.setOnFirstSampleWritten(null)
        }

        if (::physicalOrientationTracker.isInitialized) physicalOrientationTracker.stop()

        if (detached != null || hasPendingFinalization) {
            val secondaryEncoder = secondaryRecordingEncoder
            val secondarySurface = secondaryRecordingSurface
            val (markGlDetached, markEncoderStopped) = createSecondaryReleaseCoordinator(secondarySurface)
            clearSecondaryRecordingSinkState(onScreenDetached = markGlDetached)
            // Avoid blocking the main thread in AsyncBaseRecordController.stopRecord();
            // stop RTMP/preview now and let the background worker finish stopping/releasing.
            stopStream()
            if (streamForDestroy != null && streamForDestroy.isOnPreview) {
                runCatching { streamForDestroy.stopPreview() }
            }
            previewSurface = null
            preparedPreview = null
            sessionPrepared = false
            isForegroundService = false
            pendingStreamPreparation = false
            pendingRecordingPreparation = false
            streamStartedElapsedMs = 0L
            videoPaused = false
            connectionCallback = null
            recordingCallback = null
            statusRouter.clear()
            outputs.retire()

            publicationScope.launch {
                synchronized(recordStopLock) {
                    try {
                        if (detached != null && streamForDestroy != null && streamForDestroy.isRecording) {
                            runCatching { streamForDestroy.stopRecord() }
                        }
                    } finally {
                        runCatching { secondaryEncoder?.stop() }
                        markEncoderStopped()
                        controllerForDestroy.endSecondaryVideoRecording()
                        controllerForDestroy.clearStopPending()
                    }
                }
                if (detached != null) {
                    LocalRecordingCoordinator.finalizeAndRecordFailure(applicationContext, detached)
                }
                if (streamForDestroy != null) {
                    runCatching { streamForDestroy.release() }
                }
                projectionCallbackHandler.post {
                    closeScreenSource()
                    clearMediaProjection()
                }
            }
        } else {
            releasePipeline()
        }
    }

    private fun releasePipeline() {
        releaseSecondaryRecordingEncoderSynchronously()
        stopStream()
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        if (::multiStream.isInitialized) multiStream.release()
        closeScreenSource()
        clearMediaProjection()
        previewSurface = null
        preparedPreview = null
        sessionPrepared = false
        isForegroundService = false
        pendingStreamPreparation = false
        pendingRecordingPreparation = false
        recordingHasAudioTrack = false
        recordingStartedElapsedMs = 0L
        recordingState = RecordingState.IDLE
        recordingStatusMessage = null
        streamStartedElapsedMs = 0L
        videoPaused = false
        connectionCallback = null
        recordingCallback = null
        statusRouter.clear()
        outputs.retire()
    }

    // --- Public API for ViewModel/Activity ---

    /** Returns a point-in-time snapshot of service-owned stream and recording state. */
    @Synchronized
    fun snapshot(): SessionSnapshot = SessionSnapshot(
        isStreaming = ::multiStream.isInitialized && multiStream.isStreaming,
        isRecording = isRecording(),
        recordingState = recordingState,
        recordingStartedElapsedMs = recordingStartedElapsedMs,
        recordingStatusMessage = recordingStatusMessage,
        recordingHasAudioTrack = recordingHasAudioTrack,
        isVideoPaused = videoPaused,
        selectedVideoSource = selectedVideoSource,
        micEnabled = micEnabled,
        systemAudioEnabled = systemAudioEnabled,
        streamStartedElapsedMs = streamStartedElapsedMs,
    )

    /** Whether an active local recording was started with an audio track. */
    fun hasRecordingAudioTrack(): Boolean = recordingHasAudioTrack

    /** Retries any pending publication jobs and sweeps orphaned staging files off-thread. */
    fun retryPendingPublicationsAsync() {
        publicationScope.launch {
            LocalRecordingCoordinator.retryPendingAndSweep(applicationContext)
        }
    }

    @Synchronized
    fun setStreamPreparing(preparing: Boolean) {
        pendingStreamPreparation = preparing
        if (!preparing) finishSessionIfIdleAndNotPreviewing()
    }

    @Synchronized
    fun setRecordingPreparing(preparing: Boolean) {
        pendingRecordingPreparation = preparing
        if (!preparing) finishSessionIfIdleAndNotPreviewing()
    }

    private fun finishSessionIfIdleAndNotPreviewing() {
        if (!isSessionActive() &&
            !hasActiveRecordingWork() &&
            !pendingStreamPreparation &&
            !pendingRecordingPreparation &&
            (isForegroundService || sessionPrepared || mediaProjection != null)
        ) {
            finishSession()
        }
    }

    private fun hasPendingFinalization(): Boolean =
        synchronized(recordingHandleLock) { activeFinalizationCount > 0 }

    /**
     * Prepares a fresh [OutputSessionTracker.Pipeline] for [count] enabled RTMP
     * destinations without tearing down an active local recording or idle preview.
     */
    @Synchronized
    fun configureDestinations(count: Int): Boolean {
        require(count > 0) { "At least one destination is required" }
        if (isStreaming() || hasPendingFinalization()) return false
        destinationCount = count
        pendingOutputCheckers = outputs.startGeneration(count)
        return true
    }

    /**
     * Attaches the selected live source, or prepares an idle camera, on the
     * same pipeline used for publishing. No second capture owner is created.
     */
    @Synchronized
    fun showPreview(
        surface: Surface,
        surfaceWidth: Int,
        surfaceHeight: Int,
        settings: VideoSettings,
        outputCount: Int,
    ): Boolean {
        if (!surface.isValid) return false
        if (!isStreaming() && hasPendingFinalization()) {
            return false
        }
        val safeWidth = surfaceWidth.coerceAtLeast(1)
        val safeHeight = surfaceHeight.coerceAtLeast(1)

        if (isSessionActive()) {
            if (selectedVideoSource != settings.source || videoPaused) return false
            attachPreview(surface, safeWidth, safeHeight)
            return true
        }

        if (sessionPrepared) {
            if (selectedVideoSource != settings.source || videoPaused) return false
            attachPreview(surface, safeWidth, safeHeight)
            return true
        }

        if (!settings.source.usesCamera) return false

        val requiredCount = outputCount.coerceAtLeast(1)
        val requested = settings.previewConfiguration()
        destinationCount = requiredCount
        if (preparedPreview != requested) {
            clearPreview()
            multiStream.release()
            initializeStream()
            applyVideoSettings(settings)
            multiStream.changeVideoSource(createVideoSource(settings.source, null))
            multiStream.getGlInterface().setAspectRatioMode(AspectRatioMode.Fill)
            if (!prepareVideoEncoder()) return false
            preparedPreview = requested
        }

        attachPreview(surface, safeWidth, safeHeight)
        return true
    }

    @Synchronized
    fun detachPreview(surface: Surface) {
        if (previewSurface != surface) return
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        previewSurface = null
    }

    @Synchronized
    fun clearPreview() {
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        previewSurface = null
    }

    private fun attachPreview(surface: Surface, width: Int, height: Int) {
        multiStream.getGlInterface().apply {
            setAspectRatioMode(
                if (selectedVideoSource.usesCamera) AspectRatioMode.Fill else AspectRatioMode.Adjust,
            )
            setPreviewIsPortrait(isPortraitSurface(width, height))
        }
        if (multiStream.isOnPreview && previewSurface != surface) {
            multiStream.stopPreview()
        }
        if (!multiStream.isOnPreview) {
            multiStream.startPreview(surface, width, height)
        } else {
            multiStream.getGlInterface().setPreviewResolution(width, height)
        }
        previewSurface = surface
        applyCameraOrientation()
    }

    private fun VideoSettings.previewConfiguration(
        dimensions: VideoDimensions = VideoDimensions(resolution.width, resolution.height),
    ) = PreviewConfiguration(
        source = source,
        width = dimensions.width,
        height = dimensions.height,
        fps = fps,
        bitrate = bitrate,
    )

    private fun applyVideoSettings(
        videoSettings: VideoSettings,
        resolvedDimensions: VideoDimensions? = null,
    ) {
        val targetWidth = resolvedDimensions?.width ?: videoSettings.resolution.width
        val targetHeight = resolvedDimensions?.height ?: videoSettings.resolution.height
        videoConfig = VideoConfig(
            width = targetWidth,
            height = targetHeight,
            fps = videoSettings.fps,
            bitrate = videoSettings.bitrate,
        )
        selectedVideoSource = videoSettings.source
        pauseImageUri = videoSettings.pauseImageUri
    }

    private fun applySettings(
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
        resolvedDimensions: VideoDimensions? = null,
    ) {
        applyVideoSettings(videoSettings, resolvedDimensions)
        this.audioConfig = AudioConfig(
            sampleRate = audioSettings.sampleRate,
            isStereo = audioSettings.stereo,
            bitrate = audioSettings.bitrate,
        )
        this.micEnabled = audioSettings.enableMicrophone
        this.systemAudioEnabled = audioSettings.enableSystemAudio
        Log.i(
            TAG,
            "Settings applied: ${videoConfig.width}x${videoConfig.height} ${videoSettings.fps}fps, mic=$micEnabled, sysAudio=$systemAudioEnabled",
        )
    }

    /**
     * Configures the stream with the granted MediaProjection.
     *
     * Sets up the correct audio source based on settings:
     * - mic + system → MixAudioSource (both combined)
     * - mic only → MicrophoneSource
     * - system only → InternalAudioSource
     * - neither → NoAudioSource
     *
     * @param resultCode The result code from the permission activity.
     * @param data The intent data from the permission activity.
     * @param resolvedDimensions Optional adaptive encoder dimensions (used for local recording).
     * @return true if the stream was successfully prepared.
     */
    @Synchronized
    fun prepareStream(
        resultCode: Int?,
        data: Intent?,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
        resolvedDimensions: VideoDimensions? = null,
    ): Boolean {
        // When a local recording is already running, reuse its active sources and encoder.
        if (isRecording()) {
            sessionPrepared = true
            return true
        }
        sessionPrepared = false
        val targetDimensions = resolvedDimensions ?: VideoDimensions(
            videoSettings.resolution.width,
            videoSettings.resolution.height,
        )
        val canReusePreview = multiStream.isOnPreview &&
            preparedPreview == videoSettings.previewConfiguration(targetDimensions)
        applySettings(videoSettings, audioSettings, targetDimensions)
        applyCameraOrientation()
        val needsProjection = selectedVideoSource == VideoSource.SCREEN ||
            (systemAudioEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val reuseExistingProjection = resultCode == null && data == null && mediaProjection != null
        if (needsProjection && !reuseExistingProjection && (resultCode == null || data == null)) {
            Log.e(TAG, "MediaProjection permission is required for the selected sources")
            return false
        }

        if (multiStream.isStreaming) stopStream()
        if (!needsProjection || !reuseExistingProjection) {
            closeScreenSource()
            clearMediaProjection()
        }

        var acquiredProjection: MediaProjection? = null
        return try {
            startForegroundNotification(
                usesMediaProjection = needsProjection,
                usesCamera = selectedVideoSource.usesCamera,
                usesMicrophone = micEnabled,
            )
            val projection = when {
                !needsProjection -> null
                reuseExistingProjection -> mediaProjection
                else -> {
                    mediaProjectionManager.getMediaProjection(resultCode!!, data!!)
                        ?: run {
                            Log.e(TAG, "Failed to obtain MediaProjection")
                            return false
                        }
                }
            }
            if (!reuseExistingProjection && projection != null) {
                acquiredProjection = projection
                installMediaProjection(projection)
            }

            if (!canReusePreview) {
                clearPreview()
                preparedPreview = null
                multiStream.changeVideoSource(createVideoSource(selectedVideoSource, projection))
            }
            configureAudioSource(projection)
            videoPaused = false
            val videoPrepared = canReusePreview || prepareVideoEncoder()
            val prepared = videoPrepared && multiStream.prepareAudio(
                audioConfig.sampleRate,
                audioConfig.isStereo,
                audioConfig.bitrate,
            )
            if (!prepared && acquiredProjection != null) {
                closeScreenSource()
                clearMediaProjection()
            }
            sessionPrepared = prepared
            prepared
        } catch (error: Exception) {
            Log.e(TAG, "Failed to prepare stream", error)
            if (acquiredProjection != null) {
                closeScreenSource()
                clearMediaProjection()
            }
            sessionPrepared = false
            false
        }
    }

    private fun createVideoSource(
        source: VideoSource,
        projection: MediaProjection?,
    ): EncoderVideoSource =
        when (source) {
            VideoSource.SCREEN -> reusableScreenSource(
                requireNotNull(projection) { "Screen capture permission is missing" },
            )
            VideoSource.BACK_CAMERA,
            VideoSource.FRONT_CAMERA,
            -> AdaptiveCameraSource(applicationContext, source)
        }

    private fun reusableScreenSource(projection: MediaProjection): ReusableScreenSource {
        screenSource?.takeIf { it.belongsTo(projection) }?.let { return it }
        closeScreenSource()
        return ReusableScreenSource(applicationContext, projection) {
            onMediaProjectionStopped(projection)
        }.also { screenSource = it }
    }

    @Synchronized
    private fun onMediaProjectionStopped(projection: MediaProjection) {
        if (mediaProjection !== projection) return

        val sessionRequiresProjection =
            selectedVideoSource == VideoSource.SCREEN ||
                systemAudioEnabled

        mediaProjection = null
        mediaProjectionCallback = null
        screenSource = null

        if (!sessionRequiresProjection) return

        val wasStreaming = isStreaming()
        val callback = connectionCallback

        if (hasActiveRecordingWork()) {
            stopStreamOnly()
            stopLocalRecording(
                reason = "Screen capture permission ended",
                isError = true,
            )
        } else {
            finishSession()
        }

        if (wasStreaming) {
            callback?.onConnectionFailed("Screen capture permission ended")
        }
    }

    private fun installMediaProjection(projection: MediaProjection?) {
        mediaProjection = projection

        if (projection == null) return

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                onMediaProjectionStopped(projection)
            }
        }

        mediaProjectionCallback = callback
        projection.registerCallback(
            callback,
            projectionCallbackHandler,
        )
    }

    private fun clearMediaProjection() {
        val projection = mediaProjection
        val callback = mediaProjectionCallback

        // Clear references before stop() so an asynchronously delivered callback
        // is treated as intentional cleanup.
        mediaProjection = null
        mediaProjectionCallback = null

        if (projection != null && callback != null) {
            runCatching {
                projection.unregisterCallback(callback)
            }
        }

        if (projection != null) {
            runCatching {
                projection.stop()
            }
        }
    }

    private fun closeScreenSource() {
        screenSource?.close()
        screenSource = null
    }

    /**
     * Selects and applies the correct audio source based on mic/system audio settings.
     *
     * This is where the magic happens:
     * - MixAudioSource captures both mic + system audio simultaneously
     * - InternalAudioSource captures only system/app audio
     * - MicrophoneSource captures only mic
     * - NoAudioSource for silent streams
     *
     * Both InternalAudioSource and MixAudioSource require a MediaProjection reference.
     */
    private fun configureAudioSource(projection: MediaProjection?) {
        if (systemAudioEnabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.w(TAG, "System audio capture requires Android 10; continuing without it")
            multiStream.changeAudioSource(
                if (micEnabled) MicrophoneSource() else NoAudioSource(),
            )
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            configureModernAudioSource(projection)
            return
        }

        multiStream.changeAudioSource(if (micEnabled) MicrophoneSource() else NoAudioSource())
    }

    @SuppressLint("NewApi")
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun configureModernAudioSource(projection: MediaProjection?) {
        val audioSource = when {
            micEnabled && systemAudioEnabled -> {
                Log.i(TAG, "Audio source: MixAudioSource (mic + system)")
                MixAudioSource(requireNotNull(projection), null)
            }
            systemAudioEnabled -> {
                Log.i(TAG, "Audio source: InternalAudioSource (system only)")
                InternalAudioSource(requireNotNull(projection), null)
            }
            micEnabled -> {
                Log.i(TAG, "Audio source: MicrophoneSource (mic only)")
                MicrophoneSource()
            }
            else -> {
                Log.i(TAG, "Audio source: NoAudioSource (silent)")
                NoAudioSource()
            }
        }

        multiStream.changeAudioSource(audioSource)
    }

    /** Replaces live video with a local image while audio, RTMP, and recording stay active. */
    @Synchronized
    fun pauseVideo(): Boolean {
        if (!isSessionActive() || videoPaused) return false
        var filterApplied = false
        return runCatching {
            val (canvasWidth, canvasHeight) = encodedVideoDimensions()
            val bitmap = PauseSlateFactory(applicationContext).create(
                pauseImageUri?.let(Uri::parse),
                canvasWidth,
                canvasHeight,
            )
            val pauseFilter = ImageObjectFilterRender().apply {
                setImage(bitmap)
                setScale(100f, 100f)
                setPosition(TranslateTo.CENTER)
            }
            multiStream.getGlInterface().setFilter(pauseFilter)
            filterApplied = true
            videoPaused = true
            refreshSecondaryRecordingSink()
            multiStream.requestKeyframe()
            secondaryRecordingEncoder?.requestKeyframe()
            updateNotification(activeNotificationText())
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to display pause image", error)
            videoPaused = false
            if (filterApplied) multiStream.getGlInterface().clearFilters()
            refreshSecondaryRecordingSink()
            false
        }
    }

    /** Restores the selected screen or camera source without reconnecting RTMP or stopping recording. */
    @Synchronized
    fun resumeVideo(): Boolean {
        if (!isSessionActive() || !videoPaused) return false
        return runCatching {
            multiStream.getGlInterface().clearFilters()
            applyCameraOrientation()
            videoPaused = false
            refreshSecondaryRecordingSink()
            multiStream.requestKeyframe()
            secondaryRecordingEncoder?.requestKeyframe()
            updateNotification(activeNotificationText())
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to restore video source", error)
            false
        }
    }

    /**
     * Begins RTMP streaming to every configured endpoint using one encoder.
     *
     * Endpoint order maps to the per-attempt [OghMultiRtmpStream] RTMP clients.
     */
    @Synchronized
    fun startStreams(endpoints: List<String>): Boolean {
        require(endpoints.isNotEmpty()) { "At least one destination is required" }
        require(endpoints.size == destinationCount) {
            "Expected $destinationCount destinations, got ${endpoints.size}"
        }
        pendingStreamPreparation = false
        val checkers = pendingOutputCheckers?.takeIf { it.size == endpoints.size }
            ?: outputs.startGeneration(endpoints.size)
        pendingOutputCheckers = null
        return runCatching {
            Log.i(TAG, "Starting ${endpoints.size} RTMP destination(s) (keys redacted)")
            multiStream.startRtmpAttempt(endpoints, checkers)
            streamStartedElapsedMs = SystemClock.elapsedRealtime()
            updateNotification(activeNotificationText())
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to start streams, rolling back", error)
            runCatching { multiStream.stopRtmpAttempt() }
            outputs.endCurrentAttempt()
            streamStartedElapsedMs = 0L
            false
        }
    }

    /**
     * Starts local MP4 recording using a handle opened off the main thread.
     * Reuses the running encoder/sources when RTMP is already live; otherwise prepares them.
     * Returns null on success or a user-facing error message on failure.
     */
    @Synchronized
    internal fun startLocalRecording(
        handle: LocalRecordingHandle,
        resultCode: Int?,
        data: Intent?,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
        enabledDestinationCount: Int,
        windowBounds: VideoDimensions? = null,
    ): String? {
        pendingRecordingPreparation = false
        if (hasActiveRecordingWork()) {
            finalizeDetachedHandleInBackground(handle)
            return "A recording is already active"
        }

        val alreadyStreaming = isStreaming()
        val resolvedDimensions = runCatching {
            RecordingResolutionResolver.resolveForRecording(
                context = applicationContext,
                videoSettings = if (alreadyStreaming) {
                    videoSettings.copy(source = selectedVideoSource)
                } else {
                    videoSettings
                },
                windowBounds = windowBounds,
            )
        }.getOrElse { error ->
            Log.e(TAG, "Failed to resolve adaptive recording dimensions", error)
            finalizeDetachedHandleInBackground(handle)
            if (!alreadyStreaming && !pendingStreamPreparation) {
                finishSession()
            }
            return error.message?.takeIf(String::isNotBlank)
                ?: "Selected resolution is not supported for recording"
        }
        if (!alreadyStreaming) {
            val targetCount = enabledDestinationCount.coerceAtLeast(1)
            if (!configureDestinations(targetCount)) {
                finalizeDetachedHandleInBackground(handle)
                return "Could not prepare recording pipeline"
            }
            if (!prepareStream(resultCode, data, videoSettings, audioSettings, resolvedDimensions)) {
                finalizeDetachedHandleInBackground(handle)
                if (!pendingStreamPreparation) finishSession()
                return "Failed to prepare capture source"
            }
        }
        val needsSecondaryEncoder = alreadyStreaming &&
            resolvedDimensions != VideoDimensions(videoConfig.width, videoConfig.height)

        val hasAudio = if (alreadyStreaming) {
            micEnabled || (systemAudioEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        } else {
            audioSettings.enableMicrophone ||
                (audioSettings.enableSystemAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        }

        synchronized(recordingHandleLock) {
            activeRecordingHandle = handle
        }
        recordingHasAudioTrack = hasAudio
        recordingStartedElapsedMs = 0L
        recordingState = RecordingState.STARTING
        recordingStatusMessage = "Starting recording…"

        val tracks = if (hasAudio) {
            RecordController.RecordTracks.ALL
        } else {
            RecordController.RecordTracks.VIDEO
        }
        val listener = object : RecordController.Listener {
            override fun onStatusChange(status: RecordController.Status) {
                projectionCallbackHandler.post {
                    if (!isHandleCurrent(handle)) return@post
                    when (status) {
                        RecordController.Status.RECORDING -> {
                            if (recordingState != RecordingState.RECORDING) {
                                val startedAt = SystemClock.elapsedRealtime()
                                recordingStartedElapsedMs = startedAt
                                recordingState = RecordingState.RECORDING
                                recordingStatusMessage = null
                                updateNotification(activeNotificationText())
                                recordingCallback?.onRecordingStarted(startedAt)
                            }
                        }
                        RecordController.Status.STOPPED -> {
                            stopLocalRecordingIfCurrent(
                                handle = handle,
                                reason = "Recording stopped",
                                isError = false,
                            )
                        }
                        RecordController.Status.STARTED,
                        RecordController.Status.PAUSED,
                        RecordController.Status.RESUMED,
                        -> Unit
                    }
                }
            }

            override fun onError(e: Exception?) {
                Log.e(TAG, "Local recording error", e)
                projectionCallbackHandler.post {
                    stopLocalRecordingIfCurrent(
                        handle = handle,
                        reason = "Recording stopped due to an error",
                        isError = true,
                    )
                }
            }
        }

        var recordStarted = false
        return try {
            recordController.setPendingFileDescriptor(handle.fileDescriptor)
            recordController.setOnFirstSampleWritten { markHandleMuxedIfCurrent(handle) }
            if (needsSecondaryEncoder) {
                val encoder = prepareSecondaryRecordingEncoder(resolvedDimensions)
                val inputSurface = requireNotNull(encoder.inputSurface) {
                    "Secondary recording encoder surface missing"
                }
                secondaryRecordingEncoder = encoder
                secondaryRecordingSurface = inputSurface
                secondaryRecordingDimensions = resolvedDimensions
                recordController.beginSecondaryVideoRecording()
                multiStream.startRecord(handle.filePath, tracks, listener)
                recordStarted = true
                attachSecondaryRecordingSink(inputSurface, resolvedDimensions)
                encoder.start()
                multiStream.requestKeyframe()
                encoder.requestKeyframe()
            } else {
                multiStream.startRecord(handle.filePath, tracks, listener)
                recordStarted = true
                multiStream.requestKeyframe()
            }
            projectionCallbackHandler.removeCallbacks(storageCheckRunnable)
            projectionCallbackHandler.postDelayed(storageCheckRunnable, STORAGE_CHECK_INTERVAL_MS)
            updateNotification(activeNotificationText())
            retryPendingPublicationsAsync()
            null
        } catch (error: Throwable) {
            Log.e(TAG, "Failed to start local recording", error)
            if (recordStarted) {
                stopLocalRecordingIfCurrent(
                    handle = handle,
                    reason = "Could not start recording",
                    isError = true,
                )
                null
            } else {
                releaseSecondaryRecordingEncoderSynchronously()
                recordController.setPendingFileDescriptor(null)
                recordController.setOnFirstSampleWritten(null)
                synchronized(recordingHandleLock) {
                    if (activeRecordingHandle === handle) activeRecordingHandle = null
                }
                recordingHasAudioTrack = false
                recordingStartedElapsedMs = 0L
                recordingState = RecordingState.ERROR
                recordingStatusMessage = "Could not start recording"
                finalizeDetachedHandleInBackground(handle)
                if (!isStreaming()) {
                    finishSession()
                } else {
                    updateNotification(activeNotificationText())
                }
                "Could not start recording"
            }
        }
    }

    /** Stops the active local recording, keeping RTMP alive if it is streaming. */
    @Synchronized
    fun stopLocalRecording(
        reason: String? = null,
        isError: Boolean = false,
        lowStorage: Boolean = false,
    ) {
        val handle = synchronized(recordingHandleLock) {
            val current = activeRecordingHandle ?: return
            activeRecordingHandle = null
            activeFinalizationCount++
            current
        }
        performStopLocalRecording(handle, reason, isError, lowStorage)
    }

    @Synchronized
    private fun stopLocalRecordingIfCurrent(
        handle: LocalRecordingHandle,
        reason: String?,
        isError: Boolean,
        lowStorage: Boolean = false,
    ) {
        val detached = synchronized(recordingHandleLock) {
            if (activeRecordingHandle !== handle) return
            activeRecordingHandle = null
            activeFinalizationCount++
            handle
        }
        performStopLocalRecording(detached, reason, isError, lowStorage)
    }

    private fun performStopLocalRecording(
        handle: LocalRecordingHandle,
        reason: String?,
        isError: Boolean,
        lowStorage: Boolean,
    ) {
        projectionCallbackHandler.removeCallbacks(storageCheckRunnable)
        val streamForStop = if (::multiStream.isInitialized) multiStream else null
        val controllerForStop = recordController
        val secondaryEncoder = secondaryRecordingEncoder
        val secondarySurface = secondaryRecordingSurface
        val (markGlDetached, markEncoderStopped) = createSecondaryReleaseCoordinator(secondarySurface)
        clearSecondaryRecordingSinkState(onScreenDetached = markGlDetached)
        // AsyncBaseRecordController.stopRecord() calls runBlocking { muxerJob.join() } and
        // MediaMuxer.stop()/release(), while BitrateManager dispatches to Dispatchers.Main.
        // Always stop the muxer off the main thread to avoid UI stalls and Main deadlocks.
        controllerForStop.markStopPending()

        recordingHasAudioTrack = false
        recordingStartedElapsedMs = 0L
        recordingState = RecordingState.SAVING
        recordingStatusMessage = "Saving recording…"
        if (!isStreaming() && videoPaused) {
            if (::multiStream.isInitialized) {
                runCatching {
                    multiStream.getGlInterface().clearFilters()
                    applyCameraOrientation()
                }
            }
            videoPaused = false
        }
        updateNotification(activeNotificationText())
        recordingCallback?.onRecordingSaving()

        publicationScope.launch {
            var finalized = false
            try {
                synchronized(recordStopLock) {
                    try {
                        if (streamForStop != null && streamForStop.isRecording) {
                            runCatching { streamForStop.stopRecord() }
                        }
                    } finally {
                        runCatching { secondaryEncoder?.stop() }
                        markEncoderStopped()
                        controllerForStop.endSecondaryVideoRecording()
                        controllerForStop.clearStopPending()
                        projectionCallbackHandler.post { releaseCaptureHardwareIfIdle() }
                    }
                }
                val result = LocalRecordingCoordinator.finalizeAndRecordFailure(applicationContext, handle)
                finalized = true
                projectionCallbackHandler.post {
                    onRecordingFinalized(result, reason, isError, lowStorage)
                }
            } catch (error: Throwable) {
                runCatching { secondaryEncoder?.stop() }
                markEncoderStopped()
                controllerForStop.endSecondaryVideoRecording()
                controllerForStop.clearStopPending()
                projectionCallbackHandler.post { releaseCaptureHardwareIfIdle() }
                Log.e(TAG, "Unexpected error stopping local recording", error)
                val fallback = FinalizeResult.PublicationFailed(
                    handle.copy(descriptor = null),
                    error.message ?: "Could not save recording",
                )
                if (!finalized) {
                    LocalRecordingCoordinator.recordFailureAndUnprotect(
                        applicationContext,
                        handle,
                        fallback,
                    )
                }
                projectionCallbackHandler.post {
                    onRecordingFinalized(fallback, reason, isError = true, lowStorage = lowStorage)
                }
            }
        }
    }

    @Synchronized
    private fun onRecordingFinalized(
        result: FinalizeResult,
        reason: String?,
        isError: Boolean,
        lowStorage: Boolean,
    ) {
        val saved: Boolean
        val reportError: Boolean
        val message: String?
        when (result) {
            is FinalizeResult.Saved -> {
                saved = true
                reportError = isError || lowStorage
                message = when {
                    lowStorage -> "Low storage — partial recording saved"
                    isError -> reason ?: "Recording saved"
                    else -> reason ?: "Saved ${result.displayName}"
                }
            }
            FinalizeResult.Discarded -> {
                saved = false
                reportError = isError || lowStorage
                message = when {
                    lowStorage -> "Low storage — recording discarded"
                    isError -> reason ?: "Recording stopped — nothing was saved"
                    else -> "Recording was too short to save"
                }
            }
            is FinalizeResult.PublicationFailed -> {
                saved = false
                reportError = true
                message = result.message
            }
        }

        recordingState = if (reportError) RecordingState.ERROR else RecordingState.STOPPED
        recordingStatusMessage = message
        synchronized(recordingHandleLock) {
            activeFinalizationCount = (activeFinalizationCount - 1).coerceAtLeast(0)
        }

        val callback = recordingCallback
        if (reportError) {
            callback?.onRecordingError(message, partialSaved = saved)
        } else {
            callback?.onRecordingStopped(saved = saved, message = message)
        }

        if (RecordingPolicy.shouldFinishSession(
                isStreaming = isStreaming(),
                isRecording = hasActiveRecordingWork() || pendingRecordingPreparation,
            ) && !pendingStreamPreparation
        ) {
            finishSession()
        } else {
            updateNotification(activeNotificationText())
        }
    }

    @Synchronized
    private fun releaseCaptureHardwareIfIdle() {
        if (!isStreaming() &&
            !isRecording() &&
            !pendingStreamPreparation &&
            !pendingRecordingPreparation &&
            (sessionPrepared || mediaProjection != null)
        ) {
            stopStream()
            if (multiStream.isOnPreview) runCatching { multiStream.stopPreview() }
            multiStream.release()
            closeScreenSource()
            clearMediaProjection()
            previewSurface = null
            preparedPreview = null
            sessionPrepared = false
            videoPaused = false
            initializeStream()
            updateNotification(activeNotificationText())
        }
    }

    private fun finalizeDetachedHandleInBackground(handle: LocalRecordingHandle) {
        publicationScope.launch {
            LocalRecordingCoordinator.finalizeAndRecordFailure(applicationContext, handle)
        }
    }

    private fun isHandleCurrent(handle: LocalRecordingHandle): Boolean =
        synchronized(recordingHandleLock) { activeRecordingHandle === handle }

    private fun markHandleMuxedIfCurrent(handle: LocalRecordingHandle) {
        synchronized(recordingHandleLock) {
            if (activeRecordingHandle === handle) {
                handle.hasMuxedFrames = true
            }
        }
    }

    /** Stops the active RTMP stream outputs while keeping any active recording alive. */
    @Synchronized
    fun stopStream() {
        pendingOutputCheckers = null
        if (::multiStream.isInitialized) {
            if (multiStream.isStreaming) {
                Log.i(TAG, "Stopping stream")
            }
            multiStream.stopRtmpAttempt()
        }
        streamStartedElapsedMs = 0L
        if (!isRecording() && videoPaused) {
            if (::multiStream.isInitialized) {
                runCatching {
                    multiStream.getGlInterface().clearFilters()
                    applyCameraOrientation()
                }
            }
            videoPaused = false
        }
    }

    /**
     * Ends only the RTMP stream attempt. If a local recording is active, keeps
     * the capture/encoding pipeline and foreground notification alive.
     */
    @Synchronized
    fun stopStreamOnly() {
        stopStream()
        outputs.endCurrentAttempt()
        statusRouter.clear()
        connectionCallback = null
        if (RecordingPolicy.shouldFinishSession(
                isStreaming = false,
                isRecording = hasActiveRecordingWork() || pendingRecordingPreparation,
            ) && !pendingStreamPreparation
        ) {
            finishSession()
        } else {
            updateNotification(activeNotificationText())
        }
    }

    /** Reconfigures the audio source during an active stream or audio-enabled recording. */
    @Synchronized
    fun updateLiveAudio(
        enableMicrophone: Boolean,
        enableSystemAudio: Boolean,
        resultCode: Int? = null,
        data: Intent? = null,
    ): Boolean {
        if (!::multiStream.isInitialized || !isSessionActive()) {
            return false
        }
        val requestsAudio = enableMicrophone ||
            (enableSystemAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        if (isRecording() && !recordingHasAudioTrack && requestsAudio) {
            return false
        }

        val previousMicrophone = micEnabled
        val previousSystemAudio = systemAudioEnabled
        var createdProjection = false

        return runCatching {
            if (
                enableSystemAudio &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                mediaProjection == null
            ) {
                require(resultCode != null && data != null) {
                    "Screen capture permission is required for system audio"
                }

                startForegroundNotification(
                    usesMediaProjection = true,
                    usesCamera = selectedVideoSource.usesCamera,
                    usesMicrophone = previousMicrophone,
                )

                val projection =
                    mediaProjectionManager.getMediaProjection(resultCode, data)
                        ?: error("Failed to obtain screen capture permission")

                installMediaProjection(projection)
                createdProjection = true
            }

            startForegroundNotification(
                usesMediaProjection = mediaProjection != null,
                usesCamera = selectedVideoSource.usesCamera,
                usesMicrophone = enableMicrophone,
                text = activeNotificationText(),
            )

            micEnabled = enableMicrophone
            systemAudioEnabled = enableSystemAudio

            configureAudioSource(mediaProjection)

            updateNotification(activeNotificationText())

            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to update live audio", error)

            micEnabled = previousMicrophone
            systemAudioEnabled = previousSystemAudio

            if (createdProjection) {
                clearMediaProjection()
            }

            runCatching {
                configureAudioSource(mediaProjection)
            }.onFailure { rollbackError ->
                Log.e(TAG, "Failed to restore previous audio source", rollbackError)
            }

            startForegroundNotification(
                usesMediaProjection = mediaProjection != null,
                usesCamera = selectedVideoSource.usesCamera,
                usesMicrophone = previousMicrophone,
                text = activeNotificationText(),
            )

            false
        }
    }

    /** Whether the current session already holds reusable screen-capture consent. */
    @Synchronized
    fun hasMediaProjection(): Boolean = mediaProjection != null

    /**
     * Changes the full-frame source without rebuilding the encoder or RTMP
     * clients. Calls are serialized so rapid taps cannot overlap camera and
     * MediaProjection transitions.
     */
    @Synchronized
    fun switchVideoSource(
        source: VideoSource,
        resultCode: Int? = null,
        data: Intent? = null,
    ): Boolean {
        if (!isSessionActive()) return false
        if (source == selectedVideoSource) return true

        val previousSource = selectedVideoSource
        val previousProjection = mediaProjection
        var createdProjection: MediaProjection? = null
        return runCatching {
            if (source == VideoSource.SCREEN && mediaProjection == null) {
                require(resultCode != null && data != null) {
                    "Screen capture permission is required"
                }
                startForegroundNotification(
                    usesMediaProjection = true,
                    usesCamera = previousSource.usesCamera,
                    usesMicrophone = micEnabled,
                    text = activeNotificationText(),
                )
                createdProjection = mediaProjectionManager.getMediaProjection(resultCode, data)
                    ?: error("Failed to obtain screen capture")
                installMediaProjection(createdProjection)
            }
            if (source.usesCamera) {
                startForegroundNotification(
                    usesMediaProjection = mediaProjection != null,
                    usesCamera = true,
                    usesMicrophone = micEnabled,
                    text = activeNotificationText(),
                )
            }

            detachSecondaryRecordingSink()
            selectedVideoSource = source
            multiStream.changeVideoSource(createVideoSource(source, mediaProjection))
            multiStream.requestKeyframe()
            applyCameraOrientation()
            multiStream.getGlInterface().setAspectRatioMode(
                if (source.usesCamera) AspectRatioMode.Fill else AspectRatioMode.Adjust,
            )
            refreshSecondaryRecordingSink()
            secondaryRecordingEncoder?.requestKeyframe()
            startForegroundNotification(
                usesMediaProjection = mediaProjection != null,
                usesCamera = source.usesCamera,
                usesMicrophone = micEnabled,
                text = activeNotificationText(),
            )
            updateNotification(activeNotificationText())
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to switch video source", error)
            detachSecondaryRecordingSink {}
            selectedVideoSource = previousSource
            if (createdProjection != null && previousProjection == null) {
                closeScreenSource()
                clearMediaProjection()
            }
            runCatching {
                multiStream.changeVideoSource(
                    createVideoSource(previousSource, previousProjection),
                )
                multiStream.requestKeyframe()
            }.onFailure { rollbackError ->
                Log.e(TAG, "Failed to restore the previous video source", rollbackError)
            }
            applyCameraOrientation()
            refreshSecondaryRecordingSink()
            secondaryRecordingEncoder?.requestKeyframe()
            startForegroundNotification(
                usesMediaProjection = previousProjection != null,
                usesCamera = previousSource.usesCamera,
                usesMicrophone = micEnabled,
                text = activeNotificationText(),
            )
            false
        }
    }

    /** Ends a session and releases projection/audio data while keeping a bound preview host usable. */
    @Synchronized
    fun finishSession() {
        releaseSecondaryRecordingEncoderSynchronously()
        stopStream()
        if (multiStream.isOnPreview) runCatching { multiStream.stopPreview() }
        multiStream.release()
        closeScreenSource()
        clearMediaProjection()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isForegroundService = false
        pendingStreamPreparation = false
        pendingRecordingPreparation = false
        if (!hasActiveRecordingWork()) {
            recordingHasAudioTrack = false
            recordingStartedElapsedMs = 0L
            recordingState = RecordingState.IDLE
            recordingStatusMessage = null
        }
        previewSurface = null
        preparedPreview = null
        sessionPrepared = false
        streamStartedElapsedMs = 0L
        videoPaused = false
        connectionCallback = null
        recordingCallback = null
        statusRouter.clear()
        destinationCount = 1
        pendingOutputCheckers = null
        initializeStream()
        stopSelf()
    }

    /**
     * Handles completion of every output on [pipeline]. Keeps the pipeline running
     * when a local recording or pending preparation is active; otherwise releases the session.
     */
    @Synchronized
    private fun finishStreamAttemptIfCurrent(pipeline: OutputSessionTracker.Pipeline) {
        if (!outputs.isCurrent(pipeline)) return
        if (hasActiveRecordingWork() || pendingRecordingPreparation || pendingStreamPreparation) {
            stopStreamOnly()
        } else {
            finishSession()
        }
    }

    /** Whether the stream is currently publishing. */
    @Synchronized
    fun isStreaming(): Boolean = ::multiStream.isInitialized && multiStream.isStreaming

    /** Whether local recording is currently active. */
    fun isRecording(): Boolean =
        synchronized(recordingHandleLock) { activeRecordingHandle != null } ||
            (::multiStream.isInitialized && multiStream.isRecording)

    /** Whether local recording is active or finalizing a detached file. */
    fun hasActiveRecordingWork(): Boolean =
        isRecording() || synchronized(recordingHandleLock) { activeFinalizationCount > 0 }

    /** Whether either RTMP streaming or local recording is currently running. */
    fun isSessionActive(): Boolean = isStreaming() || isRecording()

    /** Releases preparation resources when stream startup fails before RTMP begins. */
    @Synchronized
    fun abortPreparation() {
        pendingStreamPreparation = false
        if (hasActiveRecordingWork() || pendingRecordingPreparation) {
            stopStreamOnly()
        } else {
            finishSession()
        }
    }

    /** Releases standalone service preparation when recording startup fails or cancels. */
    @Synchronized
    fun abortRecordingPreparation() {
        pendingRecordingPreparation = false
        finishSessionIfIdleAndNotPreviewing()
    }

    private fun initializeStream() {
        preparedPreview = null
        pendingOutputCheckers = outputs.startGeneration(destinationCount)
        recordController = FdAwareRecordController()
        multiStream = OghMultiRtmpStream(
            baseContext,
            NoVideoSource(),
            NoAudioSource(),
        ).apply {
            setRecordController(recordController)
            getGlInterface().setForceRender(true, 15)
        }
    }

    private fun prepareVideoEncoder(): Boolean = try {
        multiStream.getGlInterface().setAspectRatioMode(
            if (selectedVideoSource.usesCamera) {
                AspectRatioMode.Fill
            } else {
                AspectRatioMode.Adjust
            },
        )
    
        val prepared = multiStream.prepareVideo(
            videoConfig.width,
            videoConfig.height,
            videoConfig.bitrate,
            fps = videoConfig.fps,
            rotation = 0,
        )
    
        if (prepared) {
            applyCameraOrientation()
        }
    
        prepared
    } catch (error: IllegalArgumentException) {
        Log.e(TAG, "Failed to prepare video encoder", error)
        false
    }

    @Synchronized
    private fun onPhysicalOrientationChanged(orientation: PhysicalOrientation) {
        if (!::multiStream.isInitialized || !selectedVideoSource.usesCamera) return
        applyCameraOrientation(orientation)
        val surface = secondaryRecordingSurface
        val dimensions = secondaryRecordingDimensions
        if (surface != null && dimensions != null && !videoPaused) {
            runCatching {
                multiStream.getGlInterface().updateMultiPreviewConfig(
                    surface,
                    secondaryPreviewConfig(dimensions),
                )
            }
        }
    }

    private fun prepareSecondaryRecordingEncoder(dimensions: VideoDimensions): VideoEncoder {
        val encoder = VideoEncoder(
            object : GetVideoData {
                override fun onVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) = Unit

                override fun getVideoData(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
                    recordController.recordSecondaryVideo(videoBuffer, info)
                }

                override fun onVideoFormat(mediaFormat: MediaFormat) {
                    recordController.setSecondaryVideoFormat(mediaFormat)
                }
            },
        )
        val prepared = encoder.prepareVideoEncoder(
            dimensions.width,
            dimensions.height,
            videoConfig.fps,
            videoConfig.bitrate,
            0,
            2,
            FormatVideoEncoder.SURFACE,
        )
        check(prepared) {
            "Failed to prepare adaptive recording encoder (${dimensions.width}x${dimensions.height})"
        }
        return encoder
    }

    private fun attachSecondaryRecordingSink(surface: Surface, dimensions: VideoDimensions) {
        if (!surface.isValid) return
        if (!videoPaused && selectedVideoSource == VideoSource.SCREEN) {
            if (::multiStream.isInitialized) {
                runCatching { multiStream.getGlInterface().removeMultiPreviewSurface(surface) }
            }
            screenSource?.attachSecondarySurface(surface, dimensions.width, dimensions.height)
        } else {
            screenSource?.detachSecondarySurface(surface)
            if (::multiStream.isInitialized) {
                val gl = multiStream.getGlInterface()
                val config = secondaryPreviewConfig(dimensions)
                if (gl.hasMultiPreviewSurface(surface)) {
                    gl.updateMultiPreviewConfig(surface, config)
                } else {
                    gl.addMultiPreviewSurface(surface, config)
                }
            }
        }
    }

    private fun refreshSecondaryRecordingSink() {
        val surface = secondaryRecordingSurface ?: return
        val dimensions = secondaryRecordingDimensions ?: return
        attachSecondaryRecordingSink(surface, dimensions)
    }

    private fun detachSecondaryRecordingSink(onScreenDetached: (() -> Unit)? = null) {
        val surface = secondaryRecordingSurface
        if (surface == null) {
            onScreenDetached?.invoke()
            return
        }
        if (::multiStream.isInitialized) {
            runCatching { multiStream.getGlInterface().removeMultiPreviewSurface(surface) }
        }
        val source = screenSource
        if (source != null) {
            source.detachSecondarySurface(surface, onScreenDetached)
        } else {
            onScreenDetached?.invoke()
        }
    }

    private fun clearSecondaryRecordingSinkState(onScreenDetached: (() -> Unit)? = null) {
        detachSecondaryRecordingSink(onScreenDetached)
        secondaryRecordingEncoder = null
        secondaryRecordingSurface = null
        secondaryRecordingDimensions = null
    }

    private fun releaseSecondaryRecordingEncoderSynchronously() {
        val encoder = secondaryRecordingEncoder
        val surface = secondaryRecordingSurface
        val (markGlDetached, markEncoderStopped) = createSecondaryReleaseCoordinator(surface)
        clearSecondaryRecordingSinkState(onScreenDetached = markGlDetached)
        runCatching { encoder?.stop() }
        markEncoderStopped()
        recordController.endSecondaryVideoRecording()
    }

    private fun createSecondaryReleaseCoordinator(surface: Surface?): Pair<() -> Unit, () -> Unit> {
        val encoderStopped = AtomicBoolean(false)
        val glDetached = AtomicBoolean(false)
        val surfaceReleased = AtomicBoolean(false)
        fun maybeRelease() {
            if (encoderStopped.get() && glDetached.get() && surfaceReleased.compareAndSet(false, true)) {
                runCatching { surface?.release() }
            }
        }
        return {
            glDetached.set(true)
            maybeRelease()
        } to {
            encoderStopped.set(true)
            maybeRelease()
        }
    }

    private fun secondaryPreviewConfig(dimensions: VideoDimensions) = MultiPreviewConfig(
        width = dimensions.width,
        height = dimensions.height,
        aspectRatioMode = AspectRatioMode.Adjust,
        isPortrait = isPortraitSurface(dimensions.width, dimensions.height),
    )

    private fun applyCameraOrientation(
        orientation: PhysicalOrientation = physicalOrientationTracker.current,
    ) {
        if (!selectedVideoSource.usesCamera || !::multiStream.isInitialized) return

        multiStream.getGlInterface().apply {
            // Keeps the encoded camera image upright.
            setCameraOrientation(orientation.degrees)

            // Keep this preview workaround unchanged.
            setPreviewRotation((360 - orientation.degrees) % 360)

            // Changes only the stream viewport.
            // Do not derive this from encoder rotation or preview dimensions.
            setStreamIsPortrait(orientation.isPortrait)
        }
    }

    private fun encodedVideoDimensions(): Pair<Int, Int> =
        videoConfig.width to videoConfig.height

    // --- Notification ---

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Ogh Streaming",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active streaming notification"
            }
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Ogh")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_notification)
            .setSilent(true)
            .setOngoing(true)
            .build()

    private fun activeNotificationText(): String {
        val streaming = ::multiStream.isInitialized && multiStream.isStreaming
        val recording = synchronized(recordingHandleLock) { activeRecordingHandle != null }
        val saving = !recording && synchronized(recordingHandleLock) { activeFinalizationCount > 0 }
        return when {
            streaming && recording && videoPaused -> "Video hidden — streaming & recording"
            streaming && recording -> "Streaming & recording…"
            streaming && saving && videoPaused -> "Video hidden — stream remains live"
            streaming && saving -> "Streaming — saving recording…"
            streaming && videoPaused -> "Video hidden — stream remains live"
            streaming -> "Streaming in progress…"
            recording && videoPaused -> "Video hidden — recording remains active"
            recording -> "Recording in progress…"
            saving -> "Saving recording…"
            else -> "Preparing stream…"
        }
    }

    @SuppressLint("InlinedApi") // ServiceCompat ignores service-type bits before Android 10.
    private fun startForegroundNotification(
        usesMediaProjection: Boolean,
        usesCamera: Boolean,
        usesMicrophone: Boolean,
        text: String = "Preparing stream…",
    ) {
        val notification = buildNotification(text)

        val foregroundServiceType =
            (if (usesMediaProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0) or
                (if (usesCamera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
                (if (usesMicrophone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            foregroundServiceType,
        )
        isForegroundService = true
    }

    private fun updateNotification(text: String) {
        notificationManager?.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
