package com.ogh.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.StorageCheck
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

internal class AndroidRecordingStorageBridge(context: Context) : RecordingStorageBridge {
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
                    val file = handle.legacyFile
                    if (!file.exists()) {
                        return if (isVolumeUnavailable(file)) {
                            Mp4Validation.UNAVAILABLE
                        } else {
                            Mp4Validation.INVALID
                        }
                    }
                    if (!file.canRead()) return Mp4Validation.UNAVAILABLE
                    if (file.length() <= 0L) return Mp4Validation.INVALID
                    try {
                        extractor.setDataSource(file.absolutePath)
                    } catch (_: IOException) {
                        return if (isVolumeUnavailable(file) || !isReadableFile(file)) {
                            Mp4Validation.UNAVAILABLE
                        } else {
                            Mp4Validation.INVALID
                        }
                    }
                }
                handle.stagingFile != null -> {
                    val file = handle.stagingFile
                    if (!file.exists()) return Mp4Validation.INVALID
                    if (file.length() <= 0L) return Mp4Validation.INVALID
                    try {
                        extractor.setDataSource(file.absolutePath)
                    } catch (_: IOException) {
                        return if (!isReadableFile(file)) {
                            Mp4Validation.UNAVAILABLE
                        } else {
                            Mp4Validation.INVALID
                        }
                    }
                }
                handle.safUri != null || handle.mediaStoreUri != null -> {
                    val uri = (handle.safUri ?: handle.mediaStoreUri)!!.toUri()
                    pfd = try {
                        appContext.contentResolver.openFileDescriptor(uri, "r")
                    } catch (_: Throwable) {
                        return Mp4Validation.UNAVAILABLE
                    } ?: return Mp4Validation.UNAVAILABLE
                    if (pfd.statSize == 0L) return Mp4Validation.INVALID
                    try {
                        extractor.setDataSource(pfd.fileDescriptor)
                    } catch (_: IOException) {
                        return if (!isReadableDescriptor(pfd.fileDescriptor)) {
                            Mp4Validation.UNAVAILABLE
                        } else {
                            Mp4Validation.INVALID
                        }
                    }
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
        } catch (_: SecurityException) {
            Mp4Validation.UNAVAILABLE
        } catch (_: IllegalStateException) {
            Mp4Validation.UNAVAILABLE
        } catch (_: Throwable) {
            Mp4Validation.INVALID
        } finally {
            runCatching { extractor.release() }
            runCatching { pfd?.close() }
        }
    }

    private fun isVolumeUnavailable(file: File): Boolean = runCatching {
        Environment.getExternalStorageState(file) != Environment.MEDIA_MOUNTED
    }.getOrDefault(false)

    private fun isReadableFile(file: File): Boolean = try {
        file.inputStream().use { it.read() }
        true
    } catch (_: IOException) {
        false
    }

    private fun isReadableDescriptor(fd: FileDescriptor): Boolean = try {
        runCatching { Os.lseek(fd, 0L, OsConstants.SEEK_SET) }
        FileInputStream(fd).read()
        true
    } catch (_: IOException) {
        false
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
    ).onSuccess { handle ->
        LocalRecordingCoordinator.trackActiveStaging(context, handle)
    }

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
        sdkInt: Int = Build.VERSION.SDK_INT,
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
            return when (bridge.validatePlayableMp4(detached)) {
                Mp4Validation.PLAYABLE -> {
                    bridge.scanLegacyFile(detached.legacyFile, MIME_MP4)
                    FinalizeResult.Saved(detached.displayName)
                }
                Mp4Validation.INVALID -> {
                    detached.legacyFile.delete()
                    FinalizeResult.Discarded
                }
                Mp4Validation.UNAVAILABLE -> FinalizeResult.PublicationFailed(
                    detached,
                    "Could not verify recording in Movies/Ogh",
                )
            }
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

    internal fun cleanupEmptyHandle(bridge: RecordingStorageBridge, handle: LocalRecordingHandle) {
        handle.stagingFile?.let { runCatching { it.delete() } }
        handle.legacyFile?.let { runCatching { it.delete() } }
        handle.mediaStoreUri?.let(bridge::deleteMediaStore)
        handle.safUri?.let(bridge::deleteSafDocument)
    }
}
