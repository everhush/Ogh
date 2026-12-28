package com.ogh.app

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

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
                    put("legacyPath", handle.legacyFile?.absolutePath)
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
                val legacyFile = obj.nullableString("legacyPath")?.let(::File)
                val mediaStoreUri = obj.nullableString("mediaStoreUri")
                val safUri = obj.nullableString("safUri")
                if (stagingFile != null && !fileExists(stagingFile)) continue
                if (mediaStoreUri == null && safUri == null && legacyFile == null) continue
                add(
                    LocalRecordingHandle(
                        descriptor = null,
                        mediaStoreUri = mediaStoreUri,
                        safUri = safUri,
                        legacyFile = legacyFile,
                        stagingFile = stagingFile,
                        filePath = obj.nullableString("filePath")
                            ?: stagingFile?.absolutePath
                            ?: legacyFile?.absolutePath
                            ?: mediaStoreUri
                            ?: safUri.orEmpty(),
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

internal class SharedPrefsPendingPublicationStore(
    context: Context,
    private val key: String = KEY_PENDING,
) : PendingPublicationStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): List<LocalRecordingHandle> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        return PendingPublicationJsonCodec.decode(raw)
    }

    override fun save(handles: List<LocalRecordingHandle>) {
        prefs.edit {
            if (handles.isEmpty()) {
                remove(key)
            } else {
                putString(key, PendingPublicationJsonCodec.encode(handles))
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "ogh_pending_publications"
        const val KEY_PENDING = "pending_handles_v1"
        const val KEY_ACTIVE_STAGING = "active_staging_handles_v1"
    }
}

/**
 * Durable store for in-progress staged handles so an OS process kill mid-recording
 * or mid-stop never causes the next launch's orphan sweep to discard a recoverable MP4.
 */
internal class ActiveStagingTracker(
    private val store: PendingPublicationStore,
) {
    private val lock = Any()
    private val active = mutableListOf<LocalRecordingHandle>().apply {
        addAll(store.load())
    }

    fun register(handle: LocalRecordingHandle) {
        if (handle.stagingFile == null) return
        synchronized(lock) {
            if (active.none { sameStagingOrTarget(it, handle) }) {
                active.add(handle)
                store.save(active.toList())
            }
        }
    }

    fun remove(handle: LocalRecordingHandle) {
        synchronized(lock) {
            val removed = active.removeAll { it === handle || sameStagingOrTarget(it, handle) }
            if (removed) {
                store.save(active.toList())
            }
        }
    }

    fun snapshot(): List<LocalRecordingHandle> = synchronized(lock) { active.toList() }

    fun protectedStagingPaths(): Set<String> = synchronized(lock) {
        active.mapNotNull { it.stagingFile?.absolutePath }.toSet()
    }

    fun activeStagedSafUris(): Set<String> = synchronized(lock) {
        active.mapNotNull { if (it.stagingFile != null) it.safUri else null }.toSet()
    }

    private fun sameStagingOrTarget(a: LocalRecordingHandle, b: LocalRecordingHandle): Boolean =
        (a.stagingFile != null && a.stagingFile.absolutePath == b.stagingFile?.absolutePath) ||
            (a.safUri != null && a.safUri == b.safUri)
}

/**
 * Thread-safe queue of failed publications (e.g., MediaStore un-pending, SAF copy, or
 * temporary validation errors). Serialization keeps persisted snapshots strictly ordered
 * with in-memory queue mutations.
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
            (a.safUri != null && a.safUri == b.safUri) ||
            (a.legacyFile != null && a.legacyFile.absolutePath == b.legacyFile?.absolutePath) ||
            (a.stagingFile != null && a.stagingFile.absolutePath == b.stagingFile?.absolutePath)
}

/**
 * Process-wide coordinator for [PendingPublicationQueue], durable [ActiveStagingTracker],
 * in-flight staging files, and orphan sweeps so concurrent service restarts/rebinds or
 * process deaths cannot race finalization or sweep recoverable recordings.
 */
internal object LocalRecordingCoordinator {
    private val sweepLock = Any()
    private val stagingLock = Any()
    private val inFlightStagingPaths = mutableSetOf<String>()
    private val recoveringInterruptedPaths = mutableSetOf<String>()

    @Volatile
    private var sharedQueue: PendingPublicationQueue? = null

    @Volatile
    private var sharedActiveStaging: ActiveStagingTracker? = null

    fun pendingQueue(context: Context): PendingPublicationQueue =
        sharedQueue ?: synchronized(this) {
            sharedQueue ?: PendingPublicationQueue(
                SharedPrefsPendingPublicationStore(
                    context.applicationContext,
                    SharedPrefsPendingPublicationStore.KEY_PENDING,
                ),
            ).also { sharedQueue = it }
        }

    internal fun activeStagingTracker(context: Context): ActiveStagingTracker =
        sharedActiveStaging ?: synchronized(this) {
            sharedActiveStaging ?: ActiveStagingTracker(
                SharedPrefsPendingPublicationStore(
                    context.applicationContext,
                    SharedPrefsPendingPublicationStore.KEY_ACTIVE_STAGING,
                ),
            ).also { sharedActiveStaging = it }
        }

    fun createProtectedStagingFile(create: () -> File): File = synchronized(stagingLock) {
        create().also { inFlightStagingPaths.add(it.absolutePath) }
    }

    fun trackActiveStaging(context: Context, handle: LocalRecordingHandle) {
        if (handle.stagingFile != null) {
            activeStagingTracker(context).register(handle)
        }
    }

    fun unprotectStagingPath(path: String?) {
        if (path == null) return
        synchronized(stagingLock) { inFlightStagingPaths.remove(path) }
    }

    fun recordFailureAndUnprotect(context: Context, handle: LocalRecordingHandle, result: FinalizeResult) {
        try {
            pendingQueue(context).recordIfFailed(result)
            activeStagingTracker(context).remove(handle)
        } finally {
            unprotectStagingPath(handle.stagingFile?.absolutePath)
        }
    }

    fun finalizeAndRecordFailure(context: Context, handle: LocalRecordingHandle): FinalizeResult {
        return try {
            val result = LocalRecordingStorage.finalizeRecordingHandle(context, handle)
            pendingQueue(context).recordIfFailed(result)
            activeStagingTracker(context).remove(handle)
            result
        } finally {
            unprotectStagingPath(handle.stagingFile?.absolutePath)
        }
    }

    fun retryPendingAndSweep(context: Context) {
        val appContext = context.applicationContext
        val bridge = AndroidRecordingStorageBridge(appContext)
        retryPendingAndSweep(
            queue = pendingQueue(appContext),
            activeStaging = activeStagingTracker(appContext),
            bridge = bridge,
            finalizeRecovering = { handle -> LocalRecordingStorage.finalizeRecordingHandle(bridge, handle) },
            finalizeRetry = { handle -> LocalRecordingStorage.finalizeRecordingHandle(appContext, handle) },
        )
    }

    internal fun retryPendingAndSweep(
        queue: PendingPublicationQueue,
        activeStaging: ActiveStagingTracker,
        bridge: RecordingStorageBridge,
        finalizeRecovering: (LocalRecordingHandle) -> FinalizeResult,
        finalizeRetry: (LocalRecordingHandle) -> FinalizeResult,
    ) = synchronized(sweepLock) {
        val interrupted = synchronized(stagingLock) {
            activeStaging.snapshot().filter { handle ->
                val path = handle.stagingFile?.absolutePath
                path != null &&
                    path !in inFlightStagingPaths &&
                    recoveringInterruptedPaths.add(path)
            }
        }
        try {
            recoverInterruptedStaging(
                bridge = bridge,
                handles = interrupted,
                queue = queue,
                activeStaging = activeStaging,
                finalize = finalizeRecovering,
            )
        } finally {
            synchronized(stagingLock) {
                interrupted.forEach { handle ->
                    handle.stagingFile?.absolutePath?.let(recoveringInterruptedPaths::remove)
                }
            }
        }

        val batch = queue.acquireRetryBatch()
        for (handle in batch) {
            val result = finalizeRetry(handle)
            val remove = result !is FinalizeResult.PublicationFailed
            queue.finishRetry(handle, remove = remove)
        }
        synchronized(stagingLock) {
            val protectedPaths = inFlightStagingPaths +
                recoveringInterruptedPaths +
                queue.protectedStagingPaths() +
                activeStaging.protectedStagingPaths()
            LocalRecordingStorage.sweepOrphanedStagingFiles(bridge, protectedPaths)
        }
    }

    /**
     * Recovers staged recordings interrupted by a prior process kill before finalization
     * persisted their status, publishing playable files or preserving unavailable ones.
     */
    internal fun recoverInterruptedStaging(
        bridge: RecordingStorageBridge,
        handles: List<LocalRecordingHandle>,
        queue: PendingPublicationQueue,
        activeStaging: ActiveStagingTracker,
        finalize: (LocalRecordingHandle) -> FinalizeResult,
    ) {
        for (handle in handles) {
            val recovered = handle.copy(descriptor = null, hasMuxedFrames = true)
            when (bridge.validatePlayableMp4(recovered)) {
                Mp4Validation.PLAYABLE -> {
                    when (val result = finalize(recovered)) {
                        is FinalizeResult.Saved,
                        FinalizeResult.Discarded,
                        -> queue.finishRetry(recovered, remove = true)
                        is FinalizeResult.PublicationFailed -> queue.recordIfFailed(result)
                    }
                }
                Mp4Validation.UNAVAILABLE -> {
                    queue.recordIfFailed(
                        FinalizeResult.PublicationFailed(
                            recovered,
                            "Could not verify staged recording",
                        ),
                    )
                }
                Mp4Validation.INVALID -> {
                    LocalRecordingStorage.cleanupEmptyHandle(bridge, recovered)
                    queue.finishRetry(recovered, remove = true)
                }
            }
            activeStaging.remove(handle)
        }
    }

    fun pendingStagedSafUris(context: Context): Set<String> {
        val appContext = context.applicationContext
        return pendingQueue(appContext).pendingStagedSafUris() +
            activeStagingTracker(appContext).activeStagedSafUris()
    }

    fun protectedSafGrantUris(context: Context): Set<String> {
        val appContext = context.applicationContext
        return protectedSafGrantUris(
            queue = pendingQueue(appContext),
            activeStaging = activeStagingTracker(appContext),
        )
    }

    internal fun protectedSafGrantUris(
        queue: PendingPublicationQueue,
        activeStaging: ActiveStagingTracker,
    ): Set<String> = buildSet {
        queue.snapshotPending().forEach { handle ->
            handle.folderUri?.let(::add)
            handle.safUri?.let(::add)
        }
        activeStaging.snapshot().forEach { handle ->
            handle.folderUri?.let(::add)
            handle.safUri?.let(::add)
        }
    }
}
