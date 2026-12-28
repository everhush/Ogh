package com.ogh.app.testing

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.core.net.toUri
import androidx.test.platform.app.InstrumentationRegistry
import com.ogh.app.ActiveStagingTracker
import com.ogh.app.AndroidRecordingStorageBridge
import com.ogh.app.FinalizeResult
import com.ogh.app.LocalRecordingCoordinator
import com.ogh.app.LocalRecordingHandle
import com.ogh.app.LocalRecordingLibrary
import com.ogh.app.Mp4Validation
import com.ogh.app.PendingPublicationQueue
import com.ogh.app.PendingPublicationStore
import com.ogh.app.RecordingDescriptor
import com.ogh.app.RecordingResolutionResolver
import com.ogh.app.RecordingStorageBridge
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.LocalRecordingItem
import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.Resolution
import com.ogh.shared.domain.StorageCheck
import com.ogh.shared.domain.VideoDimensions
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileDescriptor
import java.net.ServerSocket
import java.nio.ByteBuffer

/**
 * End-to-end instrumentation tests covering real H.264/AAC MP4 recording,
 * concurrent multi-RTMP streaming in both start orders, Stop/failure -> Go Live
 * recovery while recording continues, live camera/audio switching, archive
 * browsing/deletion, and real MediaExtractor validation + interrupted staging recovery.
 */
class LocalRecordingEndToEndTest {

    @get:Rule
    val session = OghTestRule(grantRecordAudio = true, grantLegacyStorage = true)
    private val driver get() = session.driver
    private var scenario
        get() = session.scenario
        set(value) {
            session.scenario = value
        }
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Test
    fun standaloneOfflineRecording_producesPlayableVideoAndAudioMp4_andArchivesCleanly() {
        val beforeIds = loadCurrentRecordingIds()
        val createdItems = mutableListOf<LocalRecordingItem>()
        try {
            driver.seedEmptyDestinations()
            driver.seedSettings(VideoSource.BACK_CAMERA, enableMicrophone = true)
            scenario = driver.launchMainActivity()
            driver.openStreamTab()

            assertFalse("Go Live button should be disabled with zero destinations", driver.isButtonEnabled("Go Live"))
            assertFalse("Go Live should stay disabled with zero destinations", driver.isServiceStreaming())
            driver.startRecording()
            Thread.sleep(2_500)
            assertTrue(driver.isServiceRecording())
            assertFalse(driver.isServiceStreaming())

            driver.stopRecording()
            assertFalse(driver.isServiceRecording())

            val items = loadNewRecordings(beforeIds)
            createdItems.addAll(items)
            assertTrue("Expected a saved MP4 in Recordings library", items.isNotEmpty())
            val saved = items.first()
            assertTrue("Expected non-empty saved file size", saved.sizeBytes > 0L)
            val expectedDims = RecordingResolutionResolver.resolveForRecording(
                context = context,
                videoSettings = VideoSettings(
                    source = VideoSource.BACK_CAMERA,
                    recordingMaxQuality = Resolution.FHD_1080,
                ),
            )
            assertPlayableMp4(
                saved.contentUri,
                expectedWidth = expectedDims.width,
                expectedHeight = expectedDims.height,
            )

            assertTrue(LocalRecordingLibrary.deleteRecording(context, saved, folderUri = null))
            createdItems.remove(saved)
            assertFalse(
                loadCurrentRecordingIds().contains(saved.id),
            )
        } finally {
            createdItems.forEach { item ->
                runCatching { LocalRecordingLibrary.deleteRecording(context, item, folderUri = null) }
            }
        }
    }

    @Test
    fun recordThenGoLive_stopAndRetryAfterRtmpFailure_keepsRecordingAndSwitchesLiveCameraAndAudio() {
        val beforeIds = loadCurrentRecordingIds()
        val createdItems = mutableListOf<LocalRecordingItem>()
        val probeSocket = ServerSocket(0)
        val reservedPort = probeSocket.localPort
        probeSocket.close()

        var recoveredSink: LocalRtmpSink? = null
        try {
            val destination = Destination(
                id = "retry-dest",
                name = "Loopback",
                rtmpUrl = "rtmp://127.0.0.1:$reservedPort/live",
                streamKey = "retry-while-recording",
                enabled = true,
                colorHex = Destination.DEFAULT_COLOR_HEX,
            )
            driver.seedRawDestinations(listOf(destination))
            driver.seedSettings(VideoSource.BACK_CAMERA, enableMicrophone = true)
            scenario = driver.launchMainActivity()

            driver.startRecording()
            Thread.sleep(1_000)

            // Live camera flip and live microphone toggle while offline recording runs.
            if (driver.hasText("Flip Camera")) {
                driver.clickText("Flip Camera")
                assertAwait(
                    awaitUntil(10_000) {
                        driver.serviceSnapshot()?.selectedVideoSource == VideoSource.FRONT_CAMERA
                    },
                ) { "Camera did not switch to FRONT_CAMERA while recording" }
            }
            driver.clickText("Mic")
            assertAwait(
                awaitUntil(10_000) { driver.serviceSnapshot()?.micEnabled == false },
            ) { "Microphone did not mute while recording" }
            driver.clickText("Mic")
            assertAwait(
                awaitUntil(10_000) { driver.serviceSnapshot()?.micEnabled == true },
            ) { "Microphone did not re-enable while recording" }

            // Trigger RTMP failure against the closed port: recording must keep running.
            driver.clickText("Go Live")
            assertAwait(
                awaitUntil(20_000) {
                    !driver.isServiceStreaming() && driver.hasText("Go Live")
                },
            ) { "Go Live did not recover to retryable state after RTMP connection refusal" }
            assertTrue("Recording must stay alive after RTMP failure", driver.isServiceRecording())

            // Start the RTMP server on the same locked port and retry Go Live during the SAME recording.
            recoveredSink = LocalRtmpSink(streamKey = "retry-while-recording", bindPort = reservedPort)
            driver.startStream(requireClick = true)
            assertAwait(recoveredSink.awaitPublish(60_000)) {
                "Retry Go Live while recording failed to publish: ${recoveredSink.snapshot()}"
            }
            assertAwait(recoveredSink.awaitVideoFrames(20, 45_000, requireKeyframe = true)) {
                "Retry Go Live produced insufficient AVC frames: ${recoveredSink.snapshot()}"
            }
            assertTrue(driver.isServiceRecording())

            // Stop RTMP while recording stays alive, then Go Live a second time on the same recording.
            driver.stopStream()
            assertAwait(recoveredSink.awaitDisconnected(15_000)) {
                "Sink remained connected after Stop: ${recoveredSink.snapshot()}"
            }
            assertFalse(driver.isServiceStreaming())
            assertTrue("Recording must stay alive after Stop", driver.isServiceRecording())

            driver.startStream(requireClick = true)
            assertAwait(recoveredSink.awaitPublish(timeoutMs = 60_000, count = 2)) {
                "Second Go Live after Stop during active recording failed: ${recoveredSink.snapshot()}"
            }
            val baselineFrames = recoveredSink.snapshot().videoFrameCount
            assertAwait(
                recoveredSink.awaitVideoFrames(
                    count = baselineFrames + 15,
                    timeoutMs = 45_000,
                    requireKeyframe = true,
                    fromIndex = baselineFrames,
                ),
            ) {
                "Second Go Live produced no fresh keyframes/frames: ${recoveredSink.snapshot()}"
            }

            driver.stopStream()
            assertAwait(recoveredSink.awaitDisconnected(15_000)) { "Sink stayed open after second Stop" }
            driver.stopRecording()

            val items = loadNewRecordings(beforeIds)
            createdItems.addAll(items)
            assertTrue("Expected saved MP4 after multi-attempt RTMP + recording", items.isNotEmpty())
            assertPlayableMp4(items.first().contentUri)
        } finally {
            runCatching { recoveredSink?.close() }
            createdItems.forEach { item ->
                runCatching { LocalRecordingLibrary.deleteRecording(context, item, folderUri = null) }
            }
        }
    }

    @Test
    fun liveMultiRtmpFanOut_thenRecord_andStopRecWhileBroadcastContinues() {
        val beforeIds = loadCurrentRecordingIds()
        val createdItems = mutableListOf<LocalRecordingItem>()
        LocalRtmpSink(streamKey = "live-rec-a").use { sinkA ->
            LocalRtmpSink(streamKey = "live-rec-b").use { sinkB ->
                try {
                    driver.seedSettings(VideoSource.BACK_CAMERA, enableMicrophone = true)
                    driver.seedDestinations(sinkA, sinkB)
                    scenario = driver.launchMainActivity()

                    driver.startStream()
                    assertAwait(sinkA.awaitPublish(60_000)) { "Sink A never published: ${sinkA.snapshot()}" }
                    assertAwait(sinkB.awaitPublish(60_000)) { "Sink B never published: ${sinkB.snapshot()}" }
                    assertAwait(sinkA.awaitVideoFrames(15, 45_000, requireKeyframe = true)) { "No frames on A" }
                    assertAwait(sinkB.awaitVideoFrames(15, 45_000, requireKeyframe = true)) { "No frames on B" }
                    assertEquals(Resolution.HD_720.width, sinkA.snapshot().sequenceHeader?.width)
                    assertEquals(Resolution.HD_720.height, sinkA.snapshot().sequenceHeader?.height)
                    assertEquals(Resolution.HD_720.width, sinkB.snapshot().sequenceHeader?.width)
                    assertEquals(Resolution.HD_720.height, sinkB.snapshot().sequenceHeader?.height)

                    driver.startRecording()
                    val countABefore = sinkA.snapshot().videoFrameCount
                    val countBBefore = sinkB.snapshot().videoFrameCount
                    Thread.sleep(2_500)
                    assertTrue(driver.isServiceRecording())
                    assertTrue(driver.isServiceStreaming())
                    assertAwait(
                        awaitUntil(15_000) {
                            sinkA.snapshot().videoFrameCount > countABefore + 15 &&
                                sinkB.snapshot().videoFrameCount > countBBefore + 15
                        },
                    ) { "Multi-RTMP streams stalled after starting recording" }

                    // Pause/resume video while live + adaptive secondary recording are both active.
                    driver.clickText("Hide Video")
                    assertAwait(
                        awaitUntil(10_000) { driver.serviceSnapshot()?.isVideoPaused == true },
                    ) { "Hide Video did not engage during Live -> Record" }
                    Thread.sleep(800)
                    driver.clickText("Show Video")
                    assertAwait(
                        awaitUntil(10_000) { driver.serviceSnapshot()?.isVideoPaused == false },
                    ) { "Show Video did not restore during Live -> Record" }

                    driver.stopRecording()
                    assertFalse(driver.isServiceRecording())
                    assertTrue("Multi-RTMP fan-out should stay live after Stop Rec", driver.isServiceStreaming())
                    assertEquals(Resolution.HD_720.width, sinkA.snapshot().sequenceHeader?.width)
                    assertEquals(Resolution.HD_720.height, sinkA.snapshot().sequenceHeader?.height)
                    assertEquals(Resolution.HD_720.width, sinkB.snapshot().sequenceHeader?.width)
                    assertEquals(Resolution.HD_720.height, sinkB.snapshot().sequenceHeader?.height)

                    val countAAfterStop = sinkA.snapshot().videoFrameCount
                    val countBAfterStop = sinkB.snapshot().videoFrameCount
                    assertAwait(
                        awaitUntil(15_000) {
                            sinkA.snapshot().videoFrameCount > countAAfterStop + 15 &&
                                sinkB.snapshot().videoFrameCount > countBAfterStop + 15
                        },
                    ) { "Multi-RTMP fan-out stalled after Stop Rec" }

                    val expectedRecordingDims = RecordingResolutionResolver.resolveForRecording(
                        context = context,
                        videoSettings = VideoSettings(
                            source = VideoSource.BACK_CAMERA,
                            recordingMaxQuality = Resolution.FHD_1080,
                        ),
                    )
                    val items = loadNewRecordings(beforeIds)
                    createdItems.addAll(items)
                    assertTrue("Expected saved MP4 from Live -> Record", items.isNotEmpty())
                    assertPlayableMp4(
                        items.first().contentUri,
                        expectedWidth = expectedRecordingDims.width,
                        expectedHeight = expectedRecordingDims.height,
                    )

                    driver.stopStream()
                    assertAwait(sinkA.awaitDisconnected(15_000)) { "Sink A stayed open" }
                    assertAwait(sinkB.awaitDisconnected(15_000)) { "Sink B stayed open" }
                } finally {
                    createdItems.forEach { item ->
                        runCatching { LocalRecordingLibrary.deleteRecording(context, item, folderUri = null) }
                    }
                }
            }
        }
    }

    @Test
    fun liveFirst_thenAdaptiveRecord_stopStreamKeepsRecordingAndAllowsRetryGoLive() {
        val beforeIds = loadCurrentRecordingIds()
        val createdItems = mutableListOf<LocalRecordingItem>()
        LocalRtmpSink(streamKey = "live-first-retry").use { sink ->
            try {
                driver.seedSettings(VideoSource.BACK_CAMERA, enableMicrophone = true)
                driver.seedDestinations(sink)
                scenario = driver.launchMainActivity()

                driver.startStream()
                assertAwait(sink.awaitPublish(60_000)) { "Initial Go Live failed: ${sink.snapshot()}" }
                assertAwait(sink.awaitVideoFrames(15, 45_000, requireKeyframe = true)) { "No initial frames" }
                assertEquals(Resolution.HD_720.width, sink.snapshot().sequenceHeader?.width)
                assertEquals(Resolution.HD_720.height, sink.snapshot().sequenceHeader?.height)

                driver.startRecording()
                Thread.sleep(2_000)
                assertTrue(driver.isServiceRecording())

                // Stop RTMP while adaptive secondary recording continues.
                driver.stopStream()
                assertAwait(sink.awaitDisconnected(15_000)) { "Sink stayed open after Stop" }
                assertFalse(driver.isServiceStreaming())
                assertTrue("Adaptive recording must stay alive after Stop", driver.isServiceRecording())

                // Restart RTMP during the active adaptive recording.
                driver.startStream(requireClick = true)
                assertAwait(sink.awaitPublish(timeoutMs = 60_000, count = 2)) {
                    "Retry Go Live during adaptive Live -> Record failed: ${sink.snapshot()}"
                }
                val baselineFrames = sink.snapshot().videoFrameCount
                assertAwait(
                    sink.awaitVideoFrames(
                        count = baselineFrames + 15,
                        timeoutMs = 45_000,
                        requireKeyframe = true,
                        fromIndex = baselineFrames,
                    ),
                ) { "Retry Go Live produced no fresh frames: ${sink.snapshot()}" }

                driver.stopStream()
                assertAwait(sink.awaitDisconnected(15_000)) { "Sink stayed open after second Stop" }
                driver.stopRecording()

                val expectedRecordingDims = RecordingResolutionResolver.resolveForRecording(
                    context = context,
                    videoSettings = VideoSettings(
                        source = VideoSource.BACK_CAMERA,
                        recordingMaxQuality = Resolution.FHD_1080,
                    ),
                )
                val items = loadNewRecordings(beforeIds)
                createdItems.addAll(items)
                assertTrue("Expected saved MP4", items.isNotEmpty())
                assertPlayableMp4(
                    items.first().contentUri,
                    expectedWidth = expectedRecordingDims.width,
                    expectedHeight = expectedRecordingDims.height,
                )
            } finally {
                createdItems.forEach { item ->
                    runCatching { LocalRecordingLibrary.deleteRecording(context, item, folderUri = null) }
                }
            }
        }
    }

    @Test
    fun realMediaExtractor_validatesRealMp4AndInterruptedRecovery_andLowStorageThresholdStops() {
        val workDir = File(context.cacheDir, "e2e_recovery_test_${System.currentTimeMillis()}").apply { mkdirs() }
        val androidBridge = AndroidRecordingStorageBridge(context)
        try {
            val validMp4 = File(workDir, "valid.mp4")
            writeRealBlankAvcMp4(validMp4)
            val validHandle = LocalRecordingHandle(
                descriptor = null,
                stagingFile = validMp4,
                filePath = validMp4.absolutePath,
                displayName = validMp4.name,
                hasMuxedFrames = true,
            )
            assertEquals(
                Mp4Validation.PLAYABLE,
                androidBridge.validatePlayableMp4(validHandle),
            )

            val corruptMp4 = File(workDir, "corrupt.mp4").apply { writeText("not an mp4") }
            val corruptHandle = validHandle.copy(
                stagingFile = corruptMp4,
                filePath = corruptMp4.absolutePath,
                displayName = corruptMp4.name,
            )
            assertEquals(
                Mp4Validation.INVALID,
                androidBridge.validatePlayableMp4(corruptHandle),
            )

            val unreadableUriHandle = LocalRecordingHandle(
                descriptor = null,
                safUri = "content://com.ogh.app.nonexistent.provider/document/missing",
                filePath = "content://com.ogh.app.nonexistent.provider/document/missing",
                displayName = "missing.mp4",
                hasMuxedFrames = true,
            )
            assertEquals(
                Mp4Validation.UNAVAILABLE,
                androidBridge.validatePlayableMp4(unreadableUriHandle),
            )

            // Verify real ActiveStagingTracker + recoverInterruptedStaging publishes valid MP4 and preserves failed copies.
            val activeStore = InMemoryTestPendingStore()
            val pendingQueue = PendingPublicationQueue(InMemoryTestPendingStore())
            val activeTracker = ActiveStagingTracker(activeStore)
            val stagedValid = LocalRecordingHandle(
                descriptor = null,
                safUri = "content://saf/doc/valid",
                stagingFile = validMp4,
                filePath = validMp4.absolutePath,
                displayName = validMp4.name,
                hasMuxedFrames = true,
            )
            activeTracker.register(stagedValid)
            var safCopyAttempts = 0
            LocalRecordingCoordinator.recoverInterruptedStaging(
                bridge = object : RecordingStorageBridge {
                    override fun probeSafDirectoryBytes(folderUri: String): Long? = null
                    override fun probeFileDescriptorBytes(fd: FileDescriptor): Long? = null
                    override fun isDescriptorSeekable(descriptor: RecordingDescriptor): Boolean = true
                    override fun validatePlayableMp4(handle: LocalRecordingHandle): Mp4Validation =
                        androidBridge.validatePlayableMp4(handle)
                    override fun availableBytesForDirectory(dir: File): Long = 10L * 1024L * 1024L
                    override fun primaryMoviesAvailableBytes(): Long = 10L * 1024L * 1024L
                    override fun legacyMoviesOghDirectory(): File = workDir
                    override fun stagingDirectory(): File = workDir
                    override fun createSafDocument(folderUri: String, fileName: String, mimeType: String): String =
                        "content://saf/doc/new"
                    override fun openSafDescriptor(uri: String): RecordingDescriptor = throw UnsupportedOperationException()
                    override fun createMediaStoreVideo(fileName: String, mimeType: String, relativeDir: String): Pair<String, RecordingDescriptor> =
                        throw UnsupportedOperationException()
                    override fun clearMediaStorePending(uri: String): Int = 1
                    override fun copyFileToSaf(source: File, destinationUri: String): Long {
                        safCopyAttempts++
                        error("Simulated SAF interruption")
                    }
                    override fun scanLegacyFile(file: File, mimeType: String) = Unit
                    override fun deleteMediaStore(uri: String) = Unit
                    override fun deleteSafDocument(uri: String) = Unit
                },
                handles = activeTracker.snapshot(),
                queue = pendingQueue,
                activeStaging = activeTracker,
                finalize = { handle ->
                    FinalizeResult.PublicationFailed(handle, "Simulated SAF interruption")
                },
            )
            assertTrue("Interrupted staging MP4 must stay queued on failure", validMp4.exists())
            assertEquals(1, pendingQueue.snapshotPending().size)
            assertFalse(
                "Low storage threshold <20MB must signal stop",
                RecordingPolicy.hasSufficientSpaceWhileRecording(StorageCheck.Available(10L * 1024L * 1024L)),
            )
            assertEquals(0, safCopyAttempts)
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun recordingResolutionResolver_adaptsPhoneTabletAndDesktopWindowsToRealEncoder() {
        val (caps, isSupported) = RecordingResolutionResolver.queryAvcEncoderCapabilities()
        val scenarios = listOf(
            VideoDimensions(1080, 2400) to Resolution.FHD_1080,
            VideoDimensions(720, 1600) to Resolution.FHD_1080,
            VideoDimensions(2560, 1600) to Resolution.FHD_1080,
            VideoDimensions(1366, 768) to Resolution.FHD_1080,
            VideoDimensions(800, 600) to Resolution.HD_720,
        )
        scenarios.forEach { (windowBounds, qualityCap) ->
            val resolved = RecordingResolutionResolver.resolveForRecording(
                context = context,
                videoSettings = VideoSettings(
                    source = VideoSource.SCREEN,
                    recordingMaxQuality = qualityCap,
                ),
                windowBounds = windowBounds,
            )
            assertTrue("Resolved width ${resolved.width} exceeded window ${windowBounds.width}", resolved.width <= windowBounds.width)
            assertTrue("Resolved height ${resolved.height} exceeded window ${windowBounds.height}", resolved.height <= windowBounds.height)
            assertTrue("Resolved width ${resolved.width} must be even", resolved.width % 2 == 0)
            assertTrue("Resolved height ${resolved.height} must be even", resolved.height % 2 == 0)
            assertTrue(
                "Resolved ${resolved.width}x${resolved.height} exceeds encoder bounds $caps",
                isSupported(resolved.width, resolved.height),
            )
        }
    }

    private fun loadCurrentRecordingIds(): Set<String> =
        LocalRecordingLibrary.listRecordings(
            context = context,
            folderUri = null,
        ).mapTo(mutableSetOf(), LocalRecordingItem::id)

    private fun loadNewRecordings(beforeIds: Set<String>): List<LocalRecordingItem> =
        LocalRecordingLibrary.listRecordings(
            context = context,
            folderUri = null,
        ).filter { it.id !in beforeIds }

    private fun assertPlayableMp4(
        contentUri: String,
        expectedWidth: Int? = null,
        expectedHeight: Int? = null,
    ) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, contentUri.toUri(), null)
            var videoTrackIndex = -1
            var audioTrackIndex = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoTrackIndex < 0) {
                    videoTrackIndex = i
                    val width = format.getInteger(MediaFormat.KEY_WIDTH)
                    val height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    assertTrue(
                        "Invalid video width in $contentUri",
                        width > 0,
                    )
                    assertTrue(
                        "Invalid video height in $contentUri",
                        height > 0,
                    )
                    if (expectedWidth != null) {
                        assertEquals("Unexpected video width in $contentUri", expectedWidth, width)
                    }
                    if (expectedHeight != null) {
                        assertEquals("Unexpected video height in $contentUri", expectedHeight, height)
                    }
                } else if (mime.startsWith("audio/") && audioTrackIndex < 0) {
                    audioTrackIndex = i
                    assertTrue(
                        "Invalid audio sample rate in $contentUri",
                        format.getInteger(MediaFormat.KEY_SAMPLE_RATE) > 0,
                    )
                }
            }
            assertTrue("Missing video track in $contentUri", videoTrackIndex >= 0)
            assertTrue("Missing audio track in $contentUri", audioTrackIndex >= 0)

            extractor.selectTrack(videoTrackIndex)
            val buffer = ByteBuffer.allocate(256 * 1024)
            var videoSamples = 0
            while (extractor.readSampleData(buffer, 0) > 0 && videoSamples < 15) {
                videoSamples++
                extractor.advance()
            }
            assertTrue("Expected playable video samples, found $videoSamples", videoSamples >= 10)

            extractor.unselectTrack(videoTrackIndex)
            extractor.selectTrack(audioTrackIndex)
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            var audioSamples = 0
            while (extractor.readSampleData(buffer, 0) > 0 && audioSamples < 15) {
                audioSamples++
                extractor.advance()
            }
            assertTrue("Expected playable audio samples, found $audioSamples", audioSamples >= 10)
        } finally {
            extractor.release()
        }
    }

    private fun writeRealBlankAvcMp4(outputFile: File) {
        val width = 320
        val height = 240
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 400_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false
        val bufferInfo = MediaCodec.BufferInfo()
        var writtenSamples = 0
        var sentFrames = 0
        var inputDone = false
        var outputDone = false
        try {
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        if (sentFrames >= 8) {
                            codec.queueInputBuffer(
                                inIdx,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            val yValue = ((16 + sentFrames * 16) and 0xFF).toByte()
                            val inputImage = codec.getInputImage(inIdx)
                            if (inputImage != null) {
                                inputImage.planes.forEachIndexed { planeIdx, plane ->
                                    val buf = plane.buffer
                                    buf.clear()
                                    val fill = if (planeIdx == 0) yValue else 128.toByte()
                                    while (buf.hasRemaining()) {
                                        buf.put(fill)
                                    }
                                }
                            } else {
                                codec.getInputBuffer(inIdx)?.let { buf ->
                                    buf.clear()
                                    while (buf.hasRemaining()) {
                                        buf.put(yValue)
                                    }
                                }
                            }
                            val inputSize = codec.getInputBuffer(inIdx)?.capacity()
                                ?: (width * height * 3 / 2)
                            codec.queueInputBuffer(
                                inIdx,
                                0,
                                inputSize,
                                sentFrames * 33_333L,
                                0,
                            )
                            sentFrames++
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 25_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIdx >= 0 -> {
                        val encoded = codec.getOutputBuffer(outIdx)
                        if (encoded != null &&
                            bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                            muxerStarted
                        ) {
                            encoded.position(bufferInfo.offset)
                            encoded.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, encoded, bufferInfo)
                            writtenSamples++
                        }
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                }
            }
        } finally {
            if (muxerStarted) {
                runCatching { muxer.stop() }
            }
            runCatching { muxer.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        assertNotNull(outputFile)
        assertTrue("Expected written samples from real MediaCodec", writtenSamples > 0)
    }

    private class InMemoryTestPendingStore : PendingPublicationStore {
        private var stored: List<LocalRecordingHandle> = emptyList()
        override fun load(): List<LocalRecordingHandle> = stored
        override fun save(handles: List<LocalRecordingHandle>) {
            stored = handles
        }
    }
}
