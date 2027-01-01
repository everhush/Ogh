package com.ogh.app

import android.media.MediaCodec
import android.media.MediaFormat
import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.StorageCheck
import com.pedro.common.AudioCodec
import com.pedro.common.VideoCodec
import com.pedro.library.base.recording.RecordController
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalRecordingStorageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun openRecordingHandle_api29Default_usesMediaStore() {
        val bridge = FakeStorageBridge(tempFolder.root)
        val result = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = null,
            sdkInt = 34,
            timestamp = "2026-04-01_12-00-00",
        )
        val handle = result.getOrThrow()
        assertEquals("content://media/video/1", handle.mediaStoreUri)
        assertNull(handle.safUri)
        assertNull(handle.stagingFile)
        assertEquals("Ogh_2026-04-01_12-00-00.mp4", handle.displayName)
    }

    @Test
    fun openRecordingHandle_api28Default_reservesUniqueLegacyFileOnCollision() {
        val bridge = FakeStorageBridge(tempFolder.root)
        val first = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = null,
            sdkInt = 28,
            timestamp = "2026-04-01_12-00-00",
        ).getOrThrow()
        val second = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = null,
            sdkInt = 28,
            timestamp = "2026-04-01_12-00-00",
        ).getOrThrow()

        assertEquals("Ogh_2026-04-01_12-00-00.mp4", first.displayName)
        assertEquals("Ogh_2026-04-01_12-00-00_1.mp4", second.displayName)
        assertTrue(first.legacyFile!!.exists())
        assertTrue(second.legacyFile!!.exists())
    }

    @Test
    fun openRecordingHandle_safApi26Seekable_usesDirectDescriptor() {
        val bridge = FakeStorageBridge(tempFolder.root, descriptorSeekable = true)
        val handle = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = "content://tree/custom",
            sdkInt = 26,
            timestamp = "2026-04-01_12-00-00",
        ).getOrThrow()

        assertEquals("content://saf/doc/1", handle.safUri)
        assertNull(handle.stagingFile)
        assertFalse(handle.isUsingStaging)
    }

    @Test
    fun openRecordingHandle_safApi24_usesStagingFile() {
        val bridge = FakeStorageBridge(tempFolder.root, descriptorSeekable = false)
        val handle = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = "content://tree/custom",
            sdkInt = 24,
            timestamp = "2026-04-01_12-00-00",
        ).getOrThrow()

        assertEquals("content://saf/doc/1", handle.safUri)
        assertTrue(handle.isUsingStaging)
        assertTrue(handle.stagingFile!!.exists())
    }

    @Test
    fun openRecordingHandle_safUnseekableOnApi29_fallsBackToStaging() {
        val bridge = FakeStorageBridge(tempFolder.root, descriptorSeekable = false)
        val handle = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = "content://tree/custom",
            sdkInt = 29,
            timestamp = "2026-04-01_12-00-00",
        ).getOrThrow()

        assertTrue(handle.isUsingStaging)
        assertTrue(handle.stagingFile!!.exists())
    }

    @Test
    fun openRecordingHandle_lowPrimarySpace_failsFast() {
        val bridge = FakeStorageBridge(
            tempFolder.root,
            primaryBytes = RecordingPolicy.MIN_START_FREE_BYTES - 1L,
        )
        val result = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = null,
            sdkInt = 34,
            timestamp = "2026-04-01_12-00-00",
        )
        assertTrue(result.isFailure)
    }

    @Test
    fun openRecordingHandle_safUnmeasuredSpace_isAllowed() {
        val bridge = FakeStorageBridge(tempFolder.root, safBytes = null)
        val result = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = "content://tree/custom",
            sdkInt = 30,
            timestamp = "2026-04-01_12-00-00",
        )
        assertTrue(result.isSuccess)
    }

    @Test
    fun openRecordingHandle_safLowSpace_isRejected() {
        val bridge = FakeStorageBridge(
            tempFolder.root,
            safBytes = RecordingPolicy.MIN_START_FREE_BYTES - 1L,
        )
        val result = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = "content://tree/custom",
            sdkInt = 30,
            timestamp = "2026-04-01_12-00-00",
        )
        assertTrue(result.isFailure)
    }

    @Test
    fun checkActiveStorage_returnsLowBytesForStagingFile() {
        val bridge = FakeStorageBridge(
            tempFolder.root,
            directoryBytes = RecordingPolicy.MIN_ACTIVE_FREE_BYTES - 1024L,
        )
        val staging = File(bridge.stagingDirectory(), "test.mp4").apply {
            parentFile?.mkdirs()
            writeText("data")
        }
        val handle = LocalRecordingHandle(
            descriptor = null,
            safUri = "content://saf/doc/1",
            stagingFile = staging,
            filePath = staging.absolutePath,
            displayName = "test.mp4",
        )
        val check = LocalRecordingStorage.checkActiveStorage(bridge, handle)
        assertIs<StorageCheck.Available>(check)
        assertFalse(RecordingPolicy.hasSufficientSpaceWhileRecording(check))
    }

    @Test
    fun finalize_withoutMuxedFrames_discardsAndDeletesArtifacts() {
        val bridge = FakeStorageBridge(tempFolder.root)
        val handle = LocalRecordingHandle(
            descriptor = null,
            mediaStoreUri = "content://media/video/1",
            filePath = "content://media/video/1",
            displayName = "empty.mp4",
            hasMuxedFrames = false,
        )
        val result = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 34)
        assertIs<FinalizeResult.Discarded>(result)
        assertEquals(listOf("content://media/video/1"), bridge.deletedMediaStoreUris)
    }

    @Test
    fun finalize_invalidMp4_discardsAndDeletesTarget() {
        val bridge = FakeStorageBridge(tempFolder.root, mp4Validation = Mp4Validation.INVALID)
        val legacyFile = File(tempFolder.root, "bad.mp4").apply { writeText("corrupt") }
        val handle = LocalRecordingHandle(
            descriptor = null,
            legacyFile = legacyFile,
            filePath = legacyFile.absolutePath,
            displayName = "bad.mp4",
            hasMuxedFrames = true,
        )
        val result = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 28)
        assertIs<FinalizeResult.Discarded>(result)
        assertFalse(legacyFile.exists())
    }

    @Test
    fun finalize_unavailableValidation_preservesSafAndMediaStoreForRetry() {
        val bridge = FakeStorageBridge(tempFolder.root, mp4Validation = Mp4Validation.UNAVAILABLE)
        val safHandle = LocalRecordingHandle(
            descriptor = null,
            safUri = "content://saf/doc/42",
            filePath = "content://saf/doc/42",
            displayName = "saf.mp4",
            hasMuxedFrames = true,
        )
        val mediaHandle = LocalRecordingHandle(
            descriptor = null,
            mediaStoreUri = "content://media/video/42",
            filePath = "content://media/video/42",
            displayName = "ms.mp4",
            hasMuxedFrames = true,
        )

        val safResult = LocalRecordingStorage.finalizeRecordingHandle(bridge, safHandle, sdkInt = 34)
        val mediaResult = LocalRecordingStorage.finalizeRecordingHandle(bridge, mediaHandle, sdkInt = 34)

        assertIs<FinalizeResult.PublicationFailed>(safResult)
        assertIs<FinalizeResult.PublicationFailed>(mediaResult)
        assertTrue(bridge.deletedSafUris.isEmpty())
        assertTrue(bridge.deletedMediaStoreUris.isEmpty())
    }

    @Test
    fun pendingPublicationJsonCodec_retainsDirectSafHandle() {
        val directSaf = LocalRecordingHandle(
            descriptor = null,
            safUri = "content://saf/doc/77",
            filePath = "content://saf/doc/77",
            displayName = "direct.mp4",
            folderUri = "content://tree/custom",
            hasMuxedFrames = true,
        )
        val encoded = PendingPublicationJsonCodec.encode(listOf(directSaf))
        val decoded = PendingPublicationJsonCodec.decode(encoded)
        assertEquals(1, decoded.size)
        assertEquals("content://saf/doc/77", decoded.single().safUri)
        assertNull(decoded.single().stagingFile)
    }

    @Test
    fun openSafHandle_createsStagingDirBeforeSpaceCheck_andFallsBackWhenRwUnsupported() {
        val bridge = FakeStorageBridge(
            tempFolder.root,
            openSafError = UnsupportedOperationException("rw unsupported"),
            requireExistingDirForSpace = true,
        )
        val handle = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = "content://tree/custom",
            sdkInt = 30,
            timestamp = "2026-04-01_12-00-00",
        ).getOrThrow()

        assertTrue(handle.isUsingStaging)
        assertTrue(handle.stagingFile!!.exists())
        assertTrue(bridge.deletedSafUris.isEmpty())
    }

    @Test
    fun openSafHandle_preservesSecurityFailureWithoutStagingFallback() {
        val bridge = FakeStorageBridge(
            tempFolder.root,
            openSafError = SecurityException("permission revoked"),
        )
        val result = LocalRecordingStorage.openRecordingHandle(
            bridge = bridge,
            folderUri = "content://tree/custom",
            sdkInt = 30,
            timestamp = "2026-04-01_12-00-00",
        )

        assertTrue(result.isFailure)
        assertEquals(listOf("content://saf/doc/1"), bridge.deletedSafUris)
    }

    @Test
    fun finalize_mediaStoreClearPendingReturnsZero_reportsPublicationFailed() {
        val bridge = FakeStorageBridge(tempFolder.root, clearPendingUpdatedRows = 0)
        val handle = LocalRecordingHandle(
            descriptor = null,
            mediaStoreUri = "content://media/video/99",
            filePath = "content://media/video/99",
            displayName = "stuck.mp4",
            hasMuxedFrames = true,
        )
        val result = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 34)
        assertIs<FinalizeResult.PublicationFailed>(result)
        assertTrue(bridge.deletedMediaStoreUris.isEmpty())
    }

    @Test
    fun finalize_safCopyFailure_retainsStagingFileAndQueuesRetry() {
        val bridge = FakeStorageBridge(tempFolder.root, safCopyFails = true)
        val staging = File(bridge.stagingDirectory(), "staged.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val handle = LocalRecordingHandle(
            descriptor = null,
            safUri = "content://saf/doc/7",
            stagingFile = staging,
            filePath = staging.absolutePath,
            displayName = "staged.mp4",
            hasMuxedFrames = true,
        )
        val store = InMemoryPendingStore()
        val queue = PendingPublicationQueue(store)

        val result = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 25)
        queue.recordIfFailed(result)

        assertIs<FinalizeResult.PublicationFailed>(result)
        assertTrue(staging.exists())
        assertEquals(setOf(staging.absolutePath), queue.protectedStagingPaths())
        assertEquals(1, store.savedSnapshots.last().size)
    }

    @Test
    fun sweepOrphanedStagingFiles_skipsProtectedPaths() {
        val bridge = FakeStorageBridge(tempFolder.root)
        val dir = bridge.stagingDirectory().apply { mkdirs() }
        val active = File(dir, "active.mp4").apply { writeText("keep") }
        val queued = File(dir, "queued.mp4").apply { writeText("keep") }
        val orphan = File(dir, "orphan.mp4").apply { writeText("delete") }

        LocalRecordingStorage.sweepOrphanedStagingFiles(
            bridge = bridge,
            protectedPaths = setOf(active.absolutePath, queued.absolutePath),
        )

        assertTrue(active.exists())
        assertTrue(queued.exists())
        assertFalse(orphan.exists())
    }

    @Test
    fun pendingPublicationQueue_serializesRetryRemoval() {
        val store = InMemoryPendingStore()
        val queue = PendingPublicationQueue(store)
        val handleA = LocalRecordingHandle(
            descriptor = null,
            mediaStoreUri = "content://media/video/1",
            filePath = "content://media/video/1",
            displayName = "a.mp4",
            hasMuxedFrames = true,
        )
        val handleB = handleA.copy(mediaStoreUri = "content://media/video/2", filePath = "content://media/video/2", displayName = "b.mp4")
        queue.recordIfFailed(FinalizeResult.PublicationFailed(handleA, "fail"))
        queue.recordIfFailed(FinalizeResult.PublicationFailed(handleB, "fail"))

        val batch = queue.acquireRetryBatch()
        assertEquals(2, batch.size)
        assertTrue(queue.acquireRetryBatch().isEmpty())

        queue.finishRetry(handleA, remove = true)
        assertEquals(listOf(handleB), queue.snapshotPending())
        assertEquals(listOf(handleB), store.savedSnapshots.last())
    }

    @Test
    fun fdAwareRecordController_keepsIsRunningTrueDuringAsyncStopWindow() {
        val delegate = FakeRecordController()
        val controller = FdAwareRecordController(delegate)
        var runningDuringDelegateStop = false
        delegate.onStopRecord = {
            runningDuringDelegateStop = controller.isRunning()
        }

        controller.startRecord(
            path = "/tmp/test.mp4",
            listener = null,
            tracks = RecordController.RecordTracks.ALL,
        )
        assertTrue(controller.isRunning())

        controller.markStopPending()
        assertTrue(controller.isRunning())

        controller.stopRecord()
        assertTrue(runningDuringDelegateStop)
        assertTrue(controller.isRunning())

        controller.clearStopPending()
        assertFalse(controller.isRunning())
    }

    @Test
    fun finalize_legacyFileUnavailableValidation_preservesFileAndQueuesRetry() {
        val bridge = FakeStorageBridge(tempFolder.root, mp4Validation = Mp4Validation.UNAVAILABLE)
        val legacyFile = File(bridge.legacyMoviesOghDirectory(), "Ogh_2026-04-01_12-00-00.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val handle = LocalRecordingHandle(
            descriptor = null,
            legacyFile = legacyFile,
            filePath = legacyFile.absolutePath,
            displayName = legacyFile.name,
            hasMuxedFrames = true,
        )
        val queue = PendingPublicationQueue(InMemoryPendingStore())

        val result = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 28)
        queue.recordIfFailed(result)

        assertIs<FinalizeResult.PublicationFailed>(result)
        assertTrue(legacyFile.exists())
        assertEquals(listOf(handle.copy(descriptor = null)), queue.snapshotPending())
    }

    @Test
    fun recoverInterruptedStaging_publishesPlayablePreservesUnavailableAndDiscardsInvalid() {
        val stagingDir = File(tempFolder.root, "staging").apply { mkdirs() }
        val playable = File(stagingDir, "playable.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val unavailable = File(stagingDir, "unavailable.mp4").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val invalid = File(stagingDir, "invalid.mp4").apply { writeBytes(byteArrayOf(7, 8, 9)) }

        val playableHandle = LocalRecordingHandle(
            descriptor = null,
            safUri = "content://saf/doc/playable",
            stagingFile = playable,
            filePath = playable.absolutePath,
            displayName = playable.name,
            hasMuxedFrames = true,
        )
        val unavailableHandle = LocalRecordingHandle(
            descriptor = null,
            safUri = "content://saf/doc/unavailable",
            stagingFile = unavailable,
            filePath = unavailable.absolutePath,
            displayName = unavailable.name,
            hasMuxedFrames = true,
        )
        val invalidHandle = LocalRecordingHandle(
            descriptor = null,
            safUri = "content://saf/doc/invalid",
            stagingFile = invalid,
            filePath = invalid.absolutePath,
            displayName = invalid.name,
            hasMuxedFrames = true,
        )

        val validations = mapOf(
            playable.absolutePath to Mp4Validation.PLAYABLE,
            unavailable.absolutePath to Mp4Validation.UNAVAILABLE,
            invalid.absolutePath to Mp4Validation.INVALID,
        )
        val bridge = FakeStorageBridge(
            root = tempFolder.root,
            validationForHandle = { handle ->
                validations[handle.stagingFile?.absolutePath.orEmpty()] ?: Mp4Validation.INVALID
            },
        )
        val activeStore = InMemoryPendingStore()
        val activeStaging = ActiveStagingTracker(activeStore)
        activeStaging.register(playableHandle)
        activeStaging.register(unavailableHandle)
        activeStaging.register(invalidHandle)
        val pendingQueue = PendingPublicationQueue(InMemoryPendingStore())

        LocalRecordingCoordinator.recoverInterruptedStaging(
            bridge = bridge,
            handles = activeStaging.snapshot(),
            queue = pendingQueue,
            activeStaging = activeStaging,
            finalize = { h -> LocalRecordingStorage.finalizeRecordingHandle(bridge, h, sdkInt = 34) },
        )

        assertFalse(playable.exists(), "Published staging file should be deleted after SAF copy")
        assertTrue(unavailable.exists(), "Unavailable staging file must stay on disk for retry")
        assertFalse(invalid.exists(), "Confirmed invalid MP4 should be discarded")
        assertEquals(listOf("content://saf/doc/invalid"), bridge.deletedSafUris)
        assertEquals(
            setOf(unavailable.absolutePath),
            pendingQueue.protectedStagingPaths(),
        )
        assertTrue(activeStaging.snapshot().isEmpty())
    }

    @Test
    fun activeStagingTracker_deduplicatesAndProtectsSafUris() {
        val stagingFile = File(tempFolder.root, "staging/active.mp4")
        val handle = LocalRecordingHandle(
            descriptor = null,
            safUri = "content://saf/doc/active",
            stagingFile = stagingFile,
            filePath = stagingFile.absolutePath,
            displayName = "active.mp4",
            hasMuxedFrames = false,
        )
        val store = InMemoryPendingStore()
        val tracker = ActiveStagingTracker(store)

        tracker.register(handle)
        tracker.register(handle)
        assertEquals(setOf(stagingFile.absolutePath), tracker.protectedStagingPaths())
        assertEquals(setOf("content://saf/doc/active"), tracker.activeStagedSafUris())

        tracker.remove(handle)
        assertTrue(tracker.snapshot().isEmpty())
    }

    @Test
    fun pendingPublicationJsonCodec_roundTripsSafMediaStoreStagingAndLegacyPaths() {
        val legacyFile = File(tempFolder.root, "Movies/Ogh/legacy.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val stagingFile = File(tempFolder.root, "staging/staged.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(4, 5, 6))
        }
        val handles = listOf(
            LocalRecordingHandle(
                descriptor = null,
                safUri = "content://saf/doc/9",
                stagingFile = stagingFile,
                filePath = stagingFile.absolutePath,
                displayName = "staged.mp4",
                hasMuxedFrames = true,
            ),
            LocalRecordingHandle(
                descriptor = null,
                legacyFile = legacyFile,
                filePath = legacyFile.absolutePath,
                displayName = "legacy.mp4",
                hasMuxedFrames = true,
            ),
        )

        val encoded = PendingPublicationJsonCodec.encode(handles)
        val decoded = PendingPublicationJsonCodec.decode(encoded)

        assertEquals(2, decoded.size)
        assertEquals(stagingFile.absolutePath, decoded[0].stagingFile?.absolutePath)
        assertEquals("content://saf/doc/9", decoded[0].safUri)
        assertEquals(legacyFile.absolutePath, decoded[1].legacyFile?.absolutePath)
        assertEquals("legacy.mp4", decoded[1].displayName)

        // Missing legacy files remain queued so validation can classify unmounted storage as UNAVAILABLE.
        assertTrue(legacyFile.delete())
        val afterLegacyDelete = PendingPublicationJsonCodec.decode(encoded)
        assertEquals(2, afterLegacyDelete.size)
        assertEquals(legacyFile.absolutePath, afterLegacyDelete[1].legacyFile?.absolutePath)

        // Missing private staging files are still pruned during decode.
        assertTrue(stagingFile.delete())
        val afterStagingDelete = PendingPublicationJsonCodec.decode(encoded)
        assertEquals(1, afterStagingDelete.size)
        assertEquals("legacy.mp4", afterStagingDelete.single().displayName)
    }

    @Test
    fun recoverInterruptedStaging_retiresMatchingPendingQueueEntryAfterPublish() {
        val stagingDir = File(tempFolder.root, "staging").apply { mkdirs() }
        val stagedFile = File(stagingDir, "interrupted.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val handle = LocalRecordingHandle(
            descriptor = null,
            safUri = "content://saf/doc/dup",
            stagingFile = stagedFile,
            filePath = stagedFile.absolutePath,
            displayName = stagedFile.name,
            hasMuxedFrames = true,
        )

        val bridge = FakeStorageBridge(
            root = tempFolder.root,
            validationForHandle = { candidate ->
                val file = candidate.stagingFile
                if (file != null && file.exists()) Mp4Validation.PLAYABLE else Mp4Validation.INVALID
            },
        )
        val activeStaging = ActiveStagingTracker(InMemoryPendingStore())
        val pendingQueue = PendingPublicationQueue(InMemoryPendingStore())

        // Simulate crash after queuing PublicationFailed and before removing active staging.
        pendingQueue.recordIfFailed(FinalizeResult.PublicationFailed(handle, "Interrupted before cleanup"))
        activeStaging.register(handle)

        LocalRecordingCoordinator.recoverInterruptedStaging(
            bridge = bridge,
            handles = activeStaging.snapshot(),
            queue = pendingQueue,
            activeStaging = activeStaging,
            finalize = { h -> LocalRecordingStorage.finalizeRecordingHandle(bridge, h, sdkInt = 34) },
        )

        assertFalse(stagedFile.exists(), "Staged file should be deleted once published")
        assertTrue(activeStaging.snapshot().isEmpty())
        assertTrue(pendingQueue.snapshotPending().isEmpty())

        // A follow-up retry pass must not run on the retired entry or delete the published SAF doc.
        for (queued in pendingQueue.acquireRetryBatch()) {
            val result = LocalRecordingStorage.finalizeRecordingHandle(bridge, queued, sdkInt = 34)
            pendingQueue.finishRetry(queued, remove = result !is FinalizeResult.PublicationFailed)
        }
        assertTrue(bridge.deletedSafUris.isEmpty())
    }

    @Test
    fun isSafMp4Document_excludesDirectoriesEvenWithMp4Extension() {
        assertFalse(
            LocalRecordingLibrary.isSafMp4Document(
                mimeType = "vnd.android.document/directory",
                displayName = "clips.mp4",
            ),
        )
        assertTrue(
            LocalRecordingLibrary.isSafMp4Document(
                mimeType = "application/octet-stream",
                displayName = "clip.MP4",
            ),
        )
        assertTrue(
            LocalRecordingLibrary.isSafMp4Document(
                mimeType = "video/mp4",
                displayName = "video",
            ),
        )
    }

    @Test
    fun retryPendingAndSweep_serializesConcurrentSweepsAcrossRecoveryAndRetry() {
        val stagingDir = File(tempFolder.root, "staging").apply { mkdirs() }
        val stagedFile = File(stagingDir, "concurrent.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val handle = LocalRecordingHandle(
            descriptor = null,
            safUri = "content://saf/doc/concurrent",
            stagingFile = stagedFile,
            filePath = stagedFile.absolutePath,
            displayName = stagedFile.name,
            folderUri = "content://tree/custom",
            hasMuxedFrames = true,
        )
        val bridge = FakeStorageBridge(
            root = tempFolder.root,
            validationForHandle = { candidate ->
                val file = candidate.stagingFile
                if (file != null && file.exists()) Mp4Validation.PLAYABLE else Mp4Validation.INVALID
            },
        )
        val activeStaging = ActiveStagingTracker(InMemoryPendingStore())
        val pendingQueue = PendingPublicationQueue(InMemoryPendingStore())
        pendingQueue.recordIfFailed(FinalizeResult.PublicationFailed(handle, "Interrupted"))
        activeStaging.register(handle)

        val recoveryEntered = CountDownLatch(1)
        val allowRecoveryFinish = CountDownLatch(1)
        val secondSweepStarted = CountDownLatch(1)
        val secondSweepFinished = CountDownLatch(1)
        val retryCount = AtomicInteger(0)

        val firstThread = Thread {
            LocalRecordingCoordinator.retryPendingAndSweep(
                queue = pendingQueue,
                activeStaging = activeStaging,
                bridge = bridge,
                finalizeRecovering = { h ->
                    recoveryEntered.countDown()
                    allowRecoveryFinish.await(5, TimeUnit.SECONDS)
                    LocalRecordingStorage.finalizeRecordingHandle(bridge, h, sdkInt = 34)
                },
                finalizeRetry = { h ->
                    retryCount.incrementAndGet()
                    LocalRecordingStorage.finalizeRecordingHandle(bridge, h, sdkInt = 34)
                },
            )
        }
        firstThread.start()
        assertTrue(recoveryEntered.await(5, TimeUnit.SECONDS))

        val secondThread = Thread {
            secondSweepStarted.countDown()
            LocalRecordingCoordinator.retryPendingAndSweep(
                queue = pendingQueue,
                activeStaging = activeStaging,
                bridge = bridge,
                finalizeRecovering = { h ->
                    LocalRecordingStorage.finalizeRecordingHandle(bridge, h, sdkInt = 34)
                },
                finalizeRetry = { h ->
                    retryCount.incrementAndGet()
                    LocalRecordingStorage.finalizeRecordingHandle(bridge, h, sdkInt = 34)
                },
            )
            secondSweepFinished.countDown()
        }
        secondThread.start()
        assertTrue(secondSweepStarted.await(5, TimeUnit.SECONDS))
        // Second sweep must block behind sweepLock until first sweep finishes recovery + retry.
        assertFalse(secondSweepFinished.await(150, TimeUnit.MILLISECONDS))

        allowRecoveryFinish.countDown()
        firstThread.join(5_000)
        assertTrue(secondSweepFinished.await(5, TimeUnit.SECONDS))
        secondThread.join(5_000)

        assertEquals(0, retryCount.get())
        assertTrue(bridge.deletedSafUris.isEmpty())
        assertFalse(stagedFile.exists())
        assertTrue(pendingQueue.snapshotPending().isEmpty())
        assertTrue(activeStaging.snapshot().isEmpty())
    }

    @Test
    fun protectedSafGrantUris_retainsFolderAndDocumentUrisAcrossQueueAndActiveStaging() {
        val pendingQueue = PendingPublicationQueue(InMemoryPendingStore())
        val activeStaging = ActiveStagingTracker(InMemoryPendingStore())

        pendingQueue.recordIfFailed(
            FinalizeResult.PublicationFailed(
                LocalRecordingHandle(
                    descriptor = null,
                    safUri = "content://saf/doc/queued",
                    filePath = "content://saf/doc/queued",
                    displayName = "queued.mp4",
                    folderUri = "content://tree/queued-folder",
                    hasMuxedFrames = true,
                ),
                "retry pending",
            ),
        )
        activeStaging.register(
            LocalRecordingHandle(
                descriptor = null,
                safUri = "content://saf/doc/active",
                stagingFile = File(tempFolder.root, "staging/active.mp4"),
                filePath = File(tempFolder.root, "staging/active.mp4").absolutePath,
                displayName = "active.mp4",
                folderUri = "content://tree/active-folder",
                hasMuxedFrames = false,
            ),
        )

        val protected = LocalRecordingCoordinator.protectedSafGrantUris(pendingQueue, activeStaging)
        assertEquals(
            setOf(
                "content://tree/queued-folder",
                "content://saf/doc/queued",
                "content://tree/active-folder",
                "content://saf/doc/active",
            ),
            protected,
        )
    }
}

private class FakeRecordController : RecordController {
    private var running = false
    private var videoCodec = VideoCodec.H264
    private var audioCodec = AudioCodec.AAC
    var onStopRecord: (() -> Unit)? = null

    override fun startRecord(
        path: String,
        listener: RecordController.Listener?,
        tracks: RecordController.RecordTracks,
    ) {
        running = true
    }

    override fun startRecord(
        fd: FileDescriptor,
        listener: RecordController.Listener?,
        tracks: RecordController.RecordTracks,
    ) {
        running = true
    }

    override fun stopRecord() {
        running = false
        onStopRecord?.invoke()
    }

    override fun recordVideo(videoBuffer: ByteBuffer, videoInfo: MediaCodec.BufferInfo) = Unit
    override fun recordAudio(audioBuffer: ByteBuffer, audioInfo: MediaCodec.BufferInfo) = Unit
    override fun setVideoFormat(videoFormat: MediaFormat) = Unit
    override fun setAudioFormat(audioFormat: MediaFormat) = Unit
    override fun resetFormats() = Unit
    override fun isRunning(): Boolean = running
    override fun isRecording(): Boolean = running
    override fun setVideoCodec(videoCodec: VideoCodec) {
        this.videoCodec = videoCodec
    }
    override fun setAudioCodec(audioCodec: AudioCodec) {
        this.audioCodec = audioCodec
    }
    override fun pauseRecord() = Unit
    override fun resumeRecord() = Unit
    override fun updateInfo(videoCodec: VideoCodec, audioCodec: AudioCodec) {
        this.videoCodec = videoCodec
        this.audioCodec = audioCodec
    }
    override fun getVideoCodec(): VideoCodec = videoCodec
    override fun getAudioCodec(): AudioCodec = audioCodec
    override fun setRequestKeyFrame(requestKeyFrame: RecordController.RequestKeyFrame?) = Unit
    override fun getStatus(): RecordController.Status =
        if (running) RecordController.Status.RECORDING else RecordController.Status.STOPPED
}

private class InMemoryPendingStore : PendingPublicationStore {
    val savedSnapshots = mutableListOf<List<LocalRecordingHandle>>()
    override fun load(): List<LocalRecordingHandle> = emptyList()
    override fun save(handles: List<LocalRecordingHandle>) {
        savedSnapshots += handles
    }
}

private class FakeDescriptor : RecordingDescriptor {
    override val fileDescriptor: FileDescriptor? = null
    override fun close() = Unit
}

private class FakeStorageBridge(
    private val root: File,
    private val primaryBytes: Long = 200L * 1024L * 1024L,
    private val directoryBytes: Long = 200L * 1024L * 1024L,
    private val safBytes: Long? = 200L * 1024L * 1024L,
    private val descriptorSeekable: Boolean = true,
    private val mp4Validation: Mp4Validation = Mp4Validation.PLAYABLE,
    private val clearPendingUpdatedRows: Int = 1,
    private val safCopyFails: Boolean = false,
    private val openSafError: Throwable? = null,
    private val requireExistingDirForSpace: Boolean = false,
    private val validationForHandle: ((LocalRecordingHandle) -> Mp4Validation)? = null,
) : RecordingStorageBridge {
    val deletedMediaStoreUris = mutableListOf<String>()
    val deletedSafUris = mutableListOf<String>()
    private var nextSafId = 1
    private var nextMediaId = 1

    override fun probeSafDirectoryBytes(folderUri: String): Long? = safBytes
    override fun probeFileDescriptorBytes(fd: FileDescriptor): Long? = safBytes
    override fun isDescriptorSeekable(descriptor: RecordingDescriptor): Boolean = descriptorSeekable
    override fun validatePlayableMp4(handle: LocalRecordingHandle): Mp4Validation =
        validationForHandle?.invoke(handle) ?: mp4Validation
    override fun availableBytesForDirectory(dir: File): Long =
        if (requireExistingDirForSpace && !dir.exists()) 0L else directoryBytes
    override fun primaryMoviesAvailableBytes(): Long = primaryBytes
    override fun legacyMoviesOghDirectory(): File = File(root, "Movies/Ogh")
    override fun stagingDirectory(): File = File(root, "staging")
    override fun createSafDocument(folderUri: String, fileName: String, mimeType: String): String =
        "content://saf/doc/${nextSafId++}"

    override fun openSafDescriptor(uri: String): RecordingDescriptor {
        openSafError?.let { throw it }
        return FakeDescriptor()
    }
    override fun createMediaStoreVideo(
        fileName: String,
        mimeType: String,
        relativeDir: String,
    ): Pair<String, RecordingDescriptor> = "content://media/video/${nextMediaId++}" to FakeDescriptor()

    override fun clearMediaStorePending(uri: String): Int = clearPendingUpdatedRows
    override fun copyFileToSaf(source: File, destinationUri: String): Long {
        if (safCopyFails) error("SAF write failed")
        return source.length()
    }

    override fun scanLegacyFile(file: File, mimeType: String) = Unit
    override fun deleteMediaStore(uri: String) {
        deletedMediaStoreUris += uri
    }

    override fun deleteSafDocument(uri: String) {
        deletedSafUris += uri
    }
}
