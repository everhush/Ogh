package com.ogh.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import com.ogh.shared.domain.LocalRecordingItem
import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.StorageCheck
import com.pedro.library.base.recording.RecordController
import com.pedro.library.util.AndroidMuxerRecordController
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Callbacks delivered from [ScreenCaptureService] for one local recording attempt. */
interface LocalRecordingListener {
    fun onRecordingStarted(startedElapsedMs: Long, notice: String? = null)
    fun onRecordingSaving()
    fun onRecordingStopped(saved: Boolean, message: String?)
    fun onRecordingError(message: String, partialSaved: Boolean)
}

/** Closeable wrapper around an open recording descriptor, keeping core storage logic JVM-testable. */
internal interface RecordingDescriptor : Closeable {
    val fileDescriptor: FileDescriptor?
}

private class ParcelRecordingDescriptor(
    private val pfd: ParcelFileDescriptor,
) : RecordingDescriptor {
    override val fileDescriptor: FileDescriptor
        get() = pfd.fileDescriptor

    override fun close() {
        runCatching { pfd.close() }
    }
}

/**
 * Delegating [RecordController] that routes API 26+ output through a [FileDescriptor]
 * when available and falls back to file-path output on API 24–25. Drops samples until
 * the underlying muxer is initialized and fires [onFirstSampleWritten] once per attempt.
 */
internal class FdAwareRecordController(
    private val delegate: RecordController = AndroidMuxerRecordController(),
) : RecordController by delegate {

    @Volatile
    private var pendingFd: FileDescriptor? = null

    @Volatile
    private var muxerReady = false

    @Volatile
    private var onFirstSampleWritten: (() -> Unit)? = null

    @Volatile
    private var sampleNotificationSent = false

    @Volatile
    private var stopPending = false

    @Volatile
    private var stoppingDelegate = false

    fun setPendingFileDescriptor(fd: FileDescriptor?) {
        pendingFd = fd
    }

    fun setOnFirstSampleWritten(callback: (() -> Unit)?) {
        onFirstSampleWritten = callback
        sampleNotificationSent = false
    }

    /**
     * Marks an asynchronous stop in flight before [stopRecord] runs off the main thread.
     * Drops new encoder frames immediately and keeps [isRunning] true so concurrent
     * stream shutdown does not tear down encoders/sources before muxer stop finishes.
     */
    fun markStopPending() {
        muxerReady = false
        pendingFd = null
        onFirstSampleWritten = null
        stopPending = true
    }

    fun clearStopPending() {
        stopPending = false
    }

    override fun isRunning(): Boolean = stopPending || stoppingDelegate || delegate.isRunning()

    override fun startRecord(
        path: String,
        listener: RecordController.Listener?,
        tracks: RecordController.RecordTracks,
    ) {
        val fd = pendingFd
        pendingFd = null
        sampleNotificationSent = false
        stopPending = false
        stoppingDelegate = false
        muxerReady = false
        if (fd != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            delegate.startRecord(fd, listener, tracks)
        } else {
            delegate.startRecord(path, listener, tracks)
        }
        muxerReady = true
    }

    override fun startRecord(
        fd: FileDescriptor,
        listener: RecordController.Listener?,
        tracks: RecordController.RecordTracks,
    ) {
        pendingFd = null
        sampleNotificationSent = false
        stopPending = false
        stoppingDelegate = false
        muxerReady = false
        delegate.startRecord(fd, listener, tracks)
        muxerReady = true
    }

    override fun recordVideo(videoBuffer: ByteBuffer, videoInfo: MediaCodec.BufferInfo) {
        if (!muxerReady) return
        delegate.recordVideo(videoBuffer, videoInfo)
        if (!sampleNotificationSent &&
            videoInfo.size > 0 &&
            (videoInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
        ) {
            sampleNotificationSent = true
            onFirstSampleWritten?.invoke()
        }
    }

    override fun recordAudio(audioBuffer: ByteBuffer, audioInfo: MediaCodec.BufferInfo) {
        if (!muxerReady) return
        delegate.recordAudio(audioBuffer, audioInfo)
    }

    override fun stopRecord() {
        muxerReady = false
        pendingFd = null
        onFirstSampleWritten = null
        stoppingDelegate = true
        try {
            delegate.stopRecord()
        } finally {
            stoppingDelegate = false
        }
    }
}

/** Represents one opened local recording target and any staging artifact awaiting publication. */
internal data class LocalRecordingHandle(
    val descriptor: RecordingDescriptor?,
    val mediaStoreUri: String? = null,
    val safUri: String? = null,
    val legacyFile: File? = null,
    val stagingFile: File? = null,
    val filePath: String,
    val displayName: String,
    val folderUri: String? = null,
    @Volatile var hasMuxedFrames: Boolean = false,
) {
    val fileDescriptor: FileDescriptor?
        get() = descriptor?.fileDescriptor

    val isUsingStaging: Boolean
        get() = stagingFile != null
}

internal sealed interface FinalizeResult {
    data class Saved(val displayName: String) : FinalizeResult
    data object Discarded : FinalizeResult
    data class PublicationFailed(val handle: LocalRecordingHandle, val message: String) : FinalizeResult
}

internal interface PendingPublicationStore {
    fun load(): List<LocalRecordingHandle>
    fun save(handles: List<LocalRecordingHandle>)
}

internal object PendingPublicationJsonCodec {
    fun encode(handles: List<LocalRecordingHandle>): String = JSONArray().apply {
        handles.forEach { handle ->
            put(
                JSONObject().apply {
                    put("mediaStoreUri", handle.mediaStoreUri)
                    put("safUri", handle.safUri)
                    put("stagingPath", handle.stagingFile?.absolutePath)
                    put("filePath", handle.filePath)
                    put("displayName", handle.displayName)
                    put("folderUri", handle.folderUri)
                    put("hasMuxedFrames", handle.hasMuxedFrames)
                },
            )
        }
    }.toString()

    fun decode(
        raw: String,
        fileExists: (File) -> Boolean = File::exists,
    ): List<LocalRecordingHandle> = runCatching {
        val array = JSONArray(raw)
        buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val stagingFile = obj.nullableString("stagingPath")?.let(::File)
                val mediaStoreUri = obj.nullableString("mediaStoreUri")
                val safUri = obj.nullableString("safUri")
                if (stagingFile != null && !fileExists(stagingFile)) continue
                if (mediaStoreUri == null && safUri == null) continue
                add(
                    LocalRecordingHandle(
                        descriptor = null,
                        mediaStoreUri = mediaStoreUri,
                        safUri = safUri,
                        legacyFile = null,
                        stagingFile = stagingFile,
                        filePath = obj.nullableString("filePath")
                            ?: stagingFile?.absolutePath
                            ?: mediaStoreUri.orEmpty(),
                        displayName = obj.nullableString("displayName") ?: "recording.mp4",
                        folderUri = obj.nullableString("folderUri"),
                        hasMuxedFrames = obj.optBoolean("hasMuxedFrames", true),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun JSONObject.nullableString(key: String): String? =
        if (has(key) && !isNull(key)) getString(key).takeIf(String::isNotBlank) else null
}

internal class SharedPrefsPendingPublicationStore(context: Context) : PendingPublicationStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): List<LocalRecordingHandle> {
        val raw = prefs.getString(KEY_PENDING, null) ?: return emptyList()
        return PendingPublicationJsonCodec.decode(raw)
    }

    override fun save(handles: List<LocalRecordingHandle>) {
        prefs.edit {
            if (handles.isEmpty()) {
                remove(KEY_PENDING)
            } else {
                putString(KEY_PENDING, PendingPublicationJsonCodec.encode(handles))
            }
        }
    }

    private companion object {
        const val PREFS_NAME = "ogh_pending_publications"
        const val KEY_PENDING = "pending_handles_v1"
    }
}

/**
 * Thread-safe queue of failed publications (e.g., MediaStore un-pending or SAF copy errors).
 * Serialization keeps persisted snapshots strictly ordered with in-memory queue mutations.
 */
internal class PendingPublicationQueue(
    private val store: PendingPublicationStore? = null,
) {
    private val lock = Any()
    private val pending = mutableListOf<LocalRecordingHandle>()
    private val retrying = mutableSetOf<LocalRecordingHandle>()

    init {
        store?.load()?.let(pending::addAll)
    }

    fun recordIfFailed(result: FinalizeResult) {
        if (result !is FinalizeResult.PublicationFailed) return
        synchronized(lock) {
            if (pending.none { it === result.handle || sameTarget(it, result.handle) }) {
                pending.add(result.handle)
            }
            store?.save(pending.toList())
        }
    }

    fun acquireRetryBatch(): List<LocalRecordingHandle> = synchronized(lock) {
        pending.filter { it !in retrying }.also { retrying.addAll(it) }
    }

    fun finishRetry(handle: LocalRecordingHandle, remove: Boolean) {
        synchronized(lock) {
            retrying.remove(handle)
            if (remove) {
                pending.removeAll { it === handle || sameTarget(it, handle) }
                store?.save(pending.toList())
            }
        }
    }

    fun protectedStagingPaths(): Set<String> = synchronized(lock) {
        pending.mapNotNull { it.stagingFile?.absolutePath }.toSet()
    }

    fun pendingStagedSafUris(): Set<String> = synchronized(lock) {
        pending.mapNotNull { if (it.stagingFile != null) it.safUri else null }.toSet()
    }

    fun snapshotPending(): List<LocalRecordingHandle> = synchronized(lock) { pending.toList() }

    private fun sameTarget(a: LocalRecordingHandle, b: LocalRecordingHandle): Boolean =
        (a.mediaStoreUri != null && a.mediaStoreUri == b.mediaStoreUri) ||
            (a.safUri != null && a.safUri == b.safUri)
}

/**
 * Process-wide coordinator for [PendingPublicationQueue], in-flight staging files,
 * and orphan sweeps so concurrent service restarts/rebinds cannot race finalization.
 */
internal object LocalRecordingCoordinator {
    private val stagingLock = Any()
    private val inFlightStagingPaths = mutableSetOf<String>()

    @Volatile
    private var sharedQueue: PendingPublicationQueue? = null

    fun pendingQueue(context: Context): PendingPublicationQueue =
        sharedQueue ?: synchronized(this) {
            sharedQueue ?: PendingPublicationQueue(
                SharedPrefsPendingPublicationStore(context.applicationContext),
            ).also { sharedQueue = it }
        }

    fun createProtectedStagingFile(create: () -> File): File = synchronized(stagingLock) {
        create().also { inFlightStagingPaths.add(it.absolutePath) }
    }

    fun unprotectStagingPath(path: String?) {
        if (path == null) return
        synchronized(stagingLock) { inFlightStagingPaths.remove(path) }
    }

    fun recordFailureAndUnprotect(context: Context, handle: LocalRecordingHandle, result: FinalizeResult) {
        try {
            pendingQueue(context).recordIfFailed(result)
        } finally {
            unprotectStagingPath(handle.stagingFile?.absolutePath)
        }
    }

    fun finalizeAndRecordFailure(context: Context, handle: LocalRecordingHandle): FinalizeResult {
        return try {
            val result = LocalRecordingStorage.finalizeRecordingHandle(context, handle)
            pendingQueue(context).recordIfFailed(result)
            result
        } finally {
            unprotectStagingPath(handle.stagingFile?.absolutePath)
        }
    }

    fun retryPendingAndSweep(context: Context) {
        val appContext = context.applicationContext
        val queue = pendingQueue(appContext)
        val batch = queue.acquireRetryBatch()
        for (handle in batch) {
            val result = LocalRecordingStorage.finalizeRecordingHandle(appContext, handle)
            val remove = result !is FinalizeResult.PublicationFailed
            queue.finishRetry(handle, remove = remove)
        }
        synchronized(stagingLock) {
            val protectedPaths = inFlightStagingPaths + queue.protectedStagingPaths()
            LocalRecordingStorage.sweepOrphanedStagingFiles(appContext, protectedPaths)
        }
    }

    fun pendingStagedSafUris(context: Context): Set<String> =
        pendingQueue(context.applicationContext).pendingStagedSafUris()
}

internal enum class Mp4Validation {
    PLAYABLE,
    INVALID,
    UNAVAILABLE,
}

internal interface RecordingStorageBridge {
    fun probeSafDirectoryBytes(folderUri: String): Long?
    fun probeFileDescriptorBytes(fd: FileDescriptor): Long?
    fun isDescriptorSeekable(descriptor: RecordingDescriptor): Boolean = true
    fun validatePlayableMp4(handle: LocalRecordingHandle): Mp4Validation = Mp4Validation.PLAYABLE
    fun availableBytesForDirectory(dir: File): Long
    fun primaryMoviesAvailableBytes(): Long
    fun legacyMoviesOghDirectory(): File
    fun stagingDirectory(): File
    fun reserveStagingFile(dir: File, timestamp: String): File =
        LocalRecordingStorage.reserveUniqueFile(dir, timestamp)
    fun createSafDocument(folderUri: String, fileName: String, mimeType: String): String
    fun openSafDescriptor(uri: String): RecordingDescriptor
    fun createMediaStoreVideo(
        fileName: String,
        mimeType: String,
        relativeDir: String,
    ): Pair<String, RecordingDescriptor>
    fun clearMediaStorePending(uri: String): Int
    fun copyFileToSaf(source: File, destinationUri: String): Long
    fun scanLegacyFile(file: File, mimeType: String)
    fun deleteMediaStore(uri: String)
    fun deleteSafDocument(uri: String)
}

private class AndroidRecordingStorageBridge(context: Context) : RecordingStorageBridge {
    private val appContext = context.applicationContext

    override fun probeSafDirectoryBytes(folderUri: String): Long? {
        var descriptor: ParcelFileDescriptor? = null
        return try {
            val treeUri = folderUri.toUri()
            val docUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
            descriptor = appContext.contentResolver.openFileDescriptor(docUri, "r") ?: return null
            val stat = Os.fstatvfs(descriptor.fileDescriptor)
            stat.f_bavail * stat.f_bsize
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { descriptor?.close() }
        }
    }

    override fun probeFileDescriptorBytes(fd: FileDescriptor): Long? = runCatching {
        val stat = Os.fstatvfs(fd)
        stat.f_bavail * stat.f_bsize
    }.getOrNull()

    override fun availableBytesForDirectory(dir: File): Long = runCatching {
        StatFs(dir.path).availableBytes
    }.getOrDefault(0L)

    @Suppress("DEPRECATION")
    override fun primaryMoviesAvailableBytes(): Long = runCatching {
        val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        val probeDir = if (moviesDir.exists()) moviesDir else Environment.getExternalStorageDirectory()
        StatFs(probeDir.path).availableBytes
    }.getOrDefault(0L)

    @Suppress("DEPRECATION")
    override fun legacyMoviesOghDirectory(): File {
        val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        return File(moviesDir, LocalRecordingStorage.OGH_DIRECTORY)
    }

    override fun isDescriptorSeekable(descriptor: RecordingDescriptor): Boolean {
        val fd = descriptor.fileDescriptor ?: return false
        return runCatching {
            Os.lseek(fd, 0L, OsConstants.SEEK_CUR)
            true
        }.getOrDefault(false)
    }

    override fun validatePlayableMp4(handle: LocalRecordingHandle): Mp4Validation {
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        return try {
            when {
                handle.legacyFile != null -> {
                    if (!handle.legacyFile.exists()) return Mp4Validation.INVALID
                    extractor.setDataSource(handle.legacyFile.absolutePath)
                }
                handle.stagingFile != null -> {
                    if (!handle.stagingFile.exists()) return Mp4Validation.INVALID
                    extractor.setDataSource(handle.stagingFile.absolutePath)
                }
                handle.safUri != null -> {
                    pfd = appContext.contentResolver.openFileDescriptor(handle.safUri.toUri(), "r")
                        ?: return Mp4Validation.UNAVAILABLE
                    extractor.setDataSource(pfd.fileDescriptor)
                }
                handle.mediaStoreUri != null -> {
                    pfd = appContext.contentResolver.openFileDescriptor(handle.mediaStoreUri.toUri(), "r")
                        ?: return Mp4Validation.UNAVAILABLE
                    extractor.setDataSource(pfd.fileDescriptor)
                }
                else -> return Mp4Validation.INVALID
            }

            var selectedTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("video/") == true) {
                    selectedTrack = i
                    break
                }
                if (selectedTrack < 0 && mime?.startsWith("audio/") == true) {
                    selectedTrack = i
                }
            }
            if (selectedTrack < 0) return Mp4Validation.INVALID
            extractor.selectTrack(selectedTrack)
            if (extractor.sampleTime >= 0L) Mp4Validation.PLAYABLE else Mp4Validation.INVALID
        } catch (_: Throwable) {
            Mp4Validation.INVALID
        } finally {
            runCatching { extractor.release() }
            runCatching { pfd?.close() }
        }
    }

    override fun stagingDirectory(): File =
        File(appContext.filesDir, LocalRecordingStorage.STAGING_DIRECTORY)

    override fun reserveStagingFile(dir: File, timestamp: String): File =
        LocalRecordingCoordinator.createProtectedStagingFile {
            LocalRecordingStorage.reserveUniqueFile(dir, timestamp)
        }

    override fun createSafDocument(folderUri: String, fileName: String, mimeType: String): String {
        val resolver = appContext.contentResolver
        val treeUri = folderUri.toUri()
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        return DocumentsContract.createDocument(resolver, parentDocUri, mimeType, fileName)?.toString()
            ?: error("Could not create recording file in selected folder")
    }

    @SuppressLint("Recycle") // Ownership transfers to ParcelRecordingDescriptor.
    override fun openSafDescriptor(uri: String): RecordingDescriptor {
        val pfd = appContext.contentResolver.openFileDescriptor(uri.toUri(), "rw")
            ?: error("Could not open recording file")
        return ParcelRecordingDescriptor(pfd)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun createMediaStoreVideo(
        fileName: String,
        mimeType: String,
        relativeDir: String,
    ): Pair<String, RecordingDescriptor> {
        val resolver = appContext.contentResolver
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, mimeType)
            put(MediaStore.Video.Media.RELATIVE_PATH, relativeDir)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: error("Could not create MediaStore recording entry")

        val pfd = runCatching {
            resolver.openFileDescriptor(uri, "rw")
                ?: error("Could not open MediaStore recording descriptor")
        }.getOrElse { error ->
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
        return uri.toString() to ParcelRecordingDescriptor(pfd)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun clearMediaStorePending(uri: String): Int {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        return appContext.contentResolver.update(uri.toUri(), values, null, null)
    }

    override fun copyFileToSaf(source: File, destinationUri: String): Long {
        var totalBytes = 0L
        val uri = destinationUri.toUri()
        val stream = runCatching { appContext.contentResolver.openOutputStream(uri, "wt") }
            .getOrElse { error ->
                if (error is IllegalArgumentException ||
                    error is UnsupportedOperationException ||
                    error is FileNotFoundException
                ) {
                    appContext.contentResolver.openOutputStream(uri, "w")
                } else {
                    throw error
                }
            } ?: error("Could not open destination folder stream")
        stream.use { output ->
            source.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_COPY_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    totalBytes += read
                }
                output.flush()
            }
        }
        return totalBytes
    }

    override fun scanLegacyFile(file: File, mimeType: String) {
        MediaScannerConnection.scanFile(
            appContext,
            arrayOf(file.absolutePath),
            arrayOf(mimeType),
            null,
        )
    }

    override fun deleteMediaStore(uri: String) {
        runCatching { appContext.contentResolver.delete(uri.toUri(), null, null) }
    }

    override fun deleteSafDocument(uri: String) {
        runCatching { DocumentsContract.deleteDocument(appContext.contentResolver, uri.toUri()) }
    }

    private companion object {
        const val DEFAULT_COPY_BUFFER_BYTES = 64 * 1024
    }
}

/**
 * Storage router for local MP4 recording across API 24–36:
 * - User-selected SAF folder (direct seekable FD on API 26+, staged in filesDir otherwise)
 * - Default MediaStore Movies/Ogh (IS_PENDING 1 -> 0) on API 29+
 * - Default legacy Movies/Ogh file with collision reservation on API 24–28
 */
internal object LocalRecordingStorage {
    const val OGH_DIRECTORY = "Ogh"
    const val STAGING_DIRECTORY = "recordings_staging"
    private const val MIME_MP4 = "video/mp4"
    private val timestampFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)

    fun openRecordingHandle(
        context: Context,
        folderUri: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Result<LocalRecordingHandle> = openRecordingHandle(
        bridge = AndroidRecordingStorageBridge(context),
        folderUri = folderUri,
        sdkInt = sdkInt,
        timestamp = timestampFormat.format(Date()),
    )

    internal fun openRecordingHandle(
        bridge: RecordingStorageBridge,
        folderUri: String?,
        sdkInt: Int,
        timestamp: String,
    ): Result<LocalRecordingHandle> = runCatching {
        val fileName = RecordingPolicy.buildFileName(timestamp)
        if (!folderUri.isNullOrBlank()) {
            val safSpace = bridge.probeSafDirectoryBytes(folderUri)?.let(StorageCheck::Available)
                ?: StorageCheck.Unmeasured
            check(RecordingPolicy.hasSufficientSpaceForStart(safSpace)) {
                "Not enough space in the selected recording folder (need at least 50 MB)"
            }
            return@runCatching openSafHandle(bridge, folderUri, fileName, sdkInt)
        }

        val primarySpace = StorageCheck.Available(bridge.primaryMoviesAvailableBytes())
        check(RecordingPolicy.hasSufficientSpaceForStart(primarySpace)) {
            "Not enough storage space to start recording (need at least 50 MB)"
        }

        if (sdkInt >= Build.VERSION_CODES.Q) {
            val relativeDir = "${Environment.DIRECTORY_MOVIES}/$OGH_DIRECTORY"
            val (uri, descriptor) = bridge.createMediaStoreVideo(fileName, MIME_MP4, relativeDir)
            LocalRecordingHandle(
                descriptor = descriptor,
                mediaStoreUri = uri,
                filePath = uri,
                displayName = fileName,
            )
        } else {
            val dir = bridge.legacyMoviesOghDirectory()
            if (!dir.exists() && !dir.mkdirs()) {
                error("Could not create Movies/Ogh directory")
            }
            val file = reserveUniqueFile(dir, timestamp)
            LocalRecordingHandle(
                descriptor = null,
                legacyFile = file,
                filePath = file.absolutePath,
                displayName = file.name,
            )
        }
    }

    private fun openSafHandle(
        bridge: RecordingStorageBridge,
        folderUri: String,
        fileName: String,
        sdkInt: Int,
    ): LocalRecordingHandle {
        val safUri = bridge.createSafDocument(folderUri, fileName, MIME_MP4)
        return try {
            if (sdkInt >= Build.VERSION_CODES.O) {
                val descriptor = try {
                    bridge.openSafDescriptor(safUri)
                } catch (_: UnsupportedOperationException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (descriptor != null) {
                    if (bridge.isDescriptorSeekable(descriptor)) {
                        return LocalRecordingHandle(
                            descriptor = descriptor,
                            safUri = safUri,
                            filePath = safUri,
                            displayName = fileName,
                            folderUri = folderUri,
                        )
                    }
                    descriptor.close()
                }
            }
            val stagingDir = bridge.stagingDirectory()
            if (!stagingDir.exists() && !stagingDir.mkdirs()) {
                error("Could not create temporary recording directory")
            }
            val stagingSpace = StorageCheck.Available(bridge.availableBytesForDirectory(stagingDir))
            check(RecordingPolicy.hasSufficientSpaceForStart(stagingSpace)) {
                "Not enough temporary storage space for recording (need at least 50 MB)"
            }
            val stagingFile = bridge.reserveStagingFile(
                stagingDir,
                fileName.removePrefix("Ogh_").removeSuffix(".mp4"),
            )
            LocalRecordingHandle(
                descriptor = null,
                safUri = safUri,
                stagingFile = stagingFile,
                filePath = stagingFile.absolutePath,
                displayName = fileName,
                folderUri = folderUri,
            )
        } catch (error: Throwable) {
            bridge.deleteSafDocument(safUri)
            throw error
        }
    }

    internal fun reserveUniqueFile(directory: File, timestamp: String): File {
        repeat(1000) { attempt ->
            val candidate = File(directory, RecordingPolicy.buildFileName(timestamp, attempt))
            if (candidate.createNewFile()) return candidate
        }
        error("Could not reserve a unique recording filename")
    }

    fun checkActiveStorage(
        context: Context,
        handle: LocalRecordingHandle,
    ): StorageCheck = checkActiveStorage(AndroidRecordingStorageBridge(context), handle)

    internal fun checkActiveStorage(
        bridge: RecordingStorageBridge,
        handle: LocalRecordingHandle,
    ): StorageCheck {
        handle.stagingFile?.let { file ->
            return StorageCheck.Available(bridge.availableBytesForDirectory(file.parentFile ?: file))
        }
        handle.legacyFile?.let { file ->
            return StorageCheck.Available(bridge.availableBytesForDirectory(file.parentFile ?: file))
        }
        handle.fileDescriptor?.let { fd ->
            return bridge.probeFileDescriptorBytes(fd)?.let(StorageCheck::Available)
                ?: StorageCheck.Unmeasured
        }
        handle.folderUri?.let { folderUri ->
            return bridge.probeSafDirectoryBytes(folderUri)?.let(StorageCheck::Available)
                ?: StorageCheck.Unmeasured
        }
        return StorageCheck.Available(bridge.primaryMoviesAvailableBytes())
    }

    fun finalizeRecordingHandle(
        context: Context,
        handle: LocalRecordingHandle,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): FinalizeResult = finalizeRecordingHandle(
        bridge = AndroidRecordingStorageBridge(context),
        handle = handle,
        sdkInt = sdkInt,
    )

    internal fun finalizeRecordingHandle(
        bridge: RecordingStorageBridge,
        handle: LocalRecordingHandle,
        sdkInt: Int,
    ): FinalizeResult {
        runCatching { handle.descriptor?.close() }
        val detached = handle.copy(descriptor = null)

        if (!detached.hasMuxedFrames) {
            cleanupEmptyHandle(bridge, detached)
            return FinalizeResult.Discarded
        }

        if (detached.stagingFile != null && detached.safUri != null) {
            when (bridge.validatePlayableMp4(detached)) {
                Mp4Validation.PLAYABLE -> Unit
                Mp4Validation.INVALID -> {
                    cleanupEmptyHandle(bridge, detached)
                    return FinalizeResult.Discarded
                }
                Mp4Validation.UNAVAILABLE -> {
                    return FinalizeResult.PublicationFailed(
                        detached,
                        "Could not verify staged recording",
                    )
                }
            }
            return try {
                val copied = bridge.copyFileToSaf(detached.stagingFile, detached.safUri)
                if (copied <= 0L) {
                    FinalizeResult.PublicationFailed(detached, "Could not copy recording to selected folder")
                } else {
                    detached.stagingFile.delete()
                    FinalizeResult.Saved(detached.displayName)
                }
            } catch (error: Throwable) {
                FinalizeResult.PublicationFailed(
                    detached,
                    error.message ?: "Could not save recording to selected folder",
                )
            }
        }

        if (detached.mediaStoreUri != null) {
            when (bridge.validatePlayableMp4(detached)) {
                Mp4Validation.PLAYABLE -> Unit
                Mp4Validation.INVALID -> {
                    bridge.deleteMediaStore(detached.mediaStoreUri)
                    return FinalizeResult.Discarded
                }
                Mp4Validation.UNAVAILABLE -> {
                    return FinalizeResult.PublicationFailed(
                        detached,
                        "Could not verify recording in Movies/Ogh",
                    )
                }
            }
            return if (sdkInt >= Build.VERSION_CODES.Q) {
                runCatching { bridge.clearMediaStorePending(detached.mediaStoreUri) }
                    .fold(
                        onSuccess = { updated ->
                            if (updated > 0) {
                                FinalizeResult.Saved(detached.displayName)
                            } else {
                                FinalizeResult.PublicationFailed(
                                    detached,
                                    "Could not finalize recording in Movies/Ogh",
                                )
                            }
                        },
                        onFailure = { error ->
                            FinalizeResult.PublicationFailed(
                                detached,
                                error.message ?: "Could not finalize recording in Movies/Ogh",
                            )
                        },
                    )
            } else {
                FinalizeResult.Saved(detached.displayName)
            }
        }

        if (detached.safUri != null) {
            return when (bridge.validatePlayableMp4(detached)) {
                Mp4Validation.PLAYABLE -> FinalizeResult.Saved(detached.displayName)
                Mp4Validation.INVALID -> {
                    bridge.deleteSafDocument(detached.safUri)
                    FinalizeResult.Discarded
                }
                Mp4Validation.UNAVAILABLE -> FinalizeResult.PublicationFailed(
                    detached,
                    "Could not verify recording in selected folder",
                )
            }
        }

        if (detached.legacyFile != null) {
            if (bridge.validatePlayableMp4(detached) != Mp4Validation.PLAYABLE) {
                detached.legacyFile.delete()
                return FinalizeResult.Discarded
            }
            bridge.scanLegacyFile(detached.legacyFile, MIME_MP4)
            return FinalizeResult.Saved(detached.displayName)
        }

        return FinalizeResult.Discarded
    }

    /** Sweeps abandoned staging files while skipping active recordings and queued retries. */
    fun sweepOrphanedStagingFiles(
        context: Context,
        protectedPaths: Set<String>,
    ) = sweepOrphanedStagingFiles(AndroidRecordingStorageBridge(context), protectedPaths)

    internal fun sweepOrphanedStagingFiles(
        bridge: RecordingStorageBridge,
        protectedPaths: Set<String>,
    ) {
        val dir = bridge.stagingDirectory()
        if (!dir.exists()) return
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.absolutePath !in protectedPaths) {
                runCatching { file.delete() }
            }
        }
    }

    private fun cleanupEmptyHandle(bridge: RecordingStorageBridge, handle: LocalRecordingHandle) {
        handle.stagingFile?.let { runCatching { it.delete() } }
        handle.legacyFile?.let { runCatching { it.delete() } }
        handle.mediaStoreUri?.let(bridge::deleteMediaStore)
        handle.safUri?.let(bridge::deleteSafDocument)
    }
}

internal interface RecordingLibraryBridge {
    fun listSafRecordings(folderUri: String): List<LocalRecordingItem>
    fun listMediaStoreRecordings(): List<LocalRecordingItem>
    fun listLegacyRecordings(): List<LocalRecordingItem>
    fun deleteSafRecording(contentUri: String): Boolean
    fun deleteMediaStoreRecording(contentUri: String): Boolean
    fun deleteLegacyRecording(contentUri: String): Boolean
}

private class AndroidRecordingLibraryBridge(context: Context) : RecordingLibraryBridge {
    private val appContext = context.applicationContext

    override fun listSafRecordings(folderUri: String): List<LocalRecordingItem> {
        val treeUri = folderUri.toUri()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val items = mutableListOf<LocalRecordingItem>()
        val pendingStagedUris = LocalRecordingCoordinator.pendingStagedSafUris(appContext)
        appContext.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            while (cursor.moveToNext()) {
                val docId = if (idCol >= 0) cursor.getString(idCol) else continue
                val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else ""
                if (mime != "video/mp4" && !name.endsWith(".mp4", ignoreCase = true)) continue
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val modified = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId).toString()
                if (docUri in pendingStagedUris) continue
                items += LocalRecordingItem(
                    id = docUri,
                    displayName = name.ifBlank { "recording.mp4" },
                    sizeBytes = size,
                    modifiedAtMs = modified,
                    contentUri = docUri,
                )
            }
        }
        return items.sortedByDescending(LocalRecordingItem::modifiedAtMs)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun listMediaStoreRecordings(): List<LocalRecordingItem> {
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED,
        )
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING} = 0"
        val args = arrayOf("${Environment.DIRECTORY_MOVIES}/${LocalRecordingStorage.OGH_DIRECTORY}/%")
        val sort = "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
        val items = mutableListOf<LocalRecordingItem>()
        appContext.contentResolver.query(collection, projection, selection, args, sort)?.use { cursor ->
            val idCol = cursor.getColumnIndex(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
            val modCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
            while (cursor.moveToNext()) {
                val id = if (idCol >= 0) cursor.getLong(idCol) else continue
                val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else "recording.mp4"
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val modifiedMs = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) * 1000L else 0L
                val uri = Uri.withAppendedPath(collection, id.toString()).toString()
                items += LocalRecordingItem(
                    id = uri,
                    displayName = name,
                    sizeBytes = size,
                    modifiedAtMs = modifiedMs,
                    contentUri = uri,
                )
            }
        }
        return items
    }

    @Suppress("DEPRECATION")
    override fun listLegacyRecordings(): List<LocalRecordingItem> {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            LocalRecordingStorage.OGH_DIRECTORY,
        )
        val files = dir.listFiles { file ->
            file.isFile && file.name.endsWith(".mp4", ignoreCase = true)
        } ?: return emptyList()
        val authority = "${appContext.packageName}.fileprovider"
        return files.sortedByDescending(File::lastModified).map { file ->
            val contentUri = FileProvider.getUriForFile(appContext, authority, file).toString()
            LocalRecordingItem(
                id = file.absolutePath,
                displayName = file.name,
                sizeBytes = file.length(),
                modifiedAtMs = file.lastModified(),
                contentUri = contentUri,
            )
        }
    }

    override fun deleteSafRecording(contentUri: String): Boolean =
        runCatching { DocumentsContract.deleteDocument(appContext.contentResolver, contentUri.toUri()) }
            .getOrDefault(false)

    override fun deleteMediaStoreRecording(contentUri: String): Boolean =
        runCatching { appContext.contentResolver.delete(contentUri.toUri(), null, null) > 0 }
            .getOrDefault(false)

    override fun deleteLegacyRecording(contentUri: String): Boolean {
        val file = File(contentUri)
        if (!file.exists()) return false
        return runCatching { file.delete() }.getOrDefault(false)
    }
}

/** Local-only archive browser backed by the user-selected SAF folder or Movies/Ogh. */
internal object LocalRecordingLibrary {

    fun listRecordings(
        context: Context,
        folderUri: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<LocalRecordingItem> = listRecordings(
        bridge = AndroidRecordingLibraryBridge(context),
        folderUri = folderUri,
        sdkInt = sdkInt,
    )

    internal fun listRecordings(
        bridge: RecordingLibraryBridge,
        folderUri: String?,
        sdkInt: Int,
    ): List<LocalRecordingItem> = when {
        !folderUri.isNullOrBlank() -> bridge.listSafRecordings(folderUri)
        sdkInt >= Build.VERSION_CODES.Q -> bridge.listMediaStoreRecordings()
        else -> bridge.listLegacyRecordings()
    }

    fun deleteRecording(
        context: Context,
        item: LocalRecordingItem,
        folderUri: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean = deleteRecording(
        bridge = AndroidRecordingLibraryBridge(context),
        item = item,
        folderUri = folderUri,
        sdkInt = sdkInt,
    )

    internal fun deleteRecording(
        bridge: RecordingLibraryBridge,
        item: LocalRecordingItem,
        folderUri: String?,
        sdkInt: Int,
    ): Boolean = when {
        !folderUri.isNullOrBlank() -> bridge.deleteSafRecording(item.contentUri)
        sdkInt >= Build.VERSION_CODES.Q -> bridge.deleteMediaStoreRecording(item.contentUri)
        else -> bridge.deleteLegacyRecording(item.id)
    }
}
