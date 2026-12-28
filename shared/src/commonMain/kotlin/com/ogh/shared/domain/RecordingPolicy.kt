package com.ogh.shared.domain

/** Lifecycle state of a local MP4 recording, tracked independently of [StreamState]. */
enum class RecordingState {
    IDLE,
    PREPARING,
    STARTING,
    RECORDING,
    SAVING,
    STOPPED,
    ERROR,
    ;

    val isActive: Boolean
        get() = this == PREPARING || this == STARTING || this == RECORDING || this == SAVING

    val canStop: Boolean
        get() = this == STARTING || this == RECORDING
}

/** Result of checking available free space on the recording destination. */
sealed interface StorageCheck {
    data class Available(val bytes: Long) : StorageCheck
    data object Unmeasured : StorageCheck
}

/** Platform-free metadata row for an entry in the local recording library. */
data class LocalRecordingItem(
    val id: String,
    val displayName: String,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
    val contentUri: String,
) {
    val formattedSize: String
        get() = formatBytes(sizeBytes)

    companion object {
        fun formatBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe >= 1024L * 1024L * 1024L -> formatDecimal(safe / (1024.0 * 1024.0 * 1024.0)) + " GB"
                safe >= 1024L * 1024L -> formatDecimal(safe / (1024.0 * 1024.0)) + " MB"
                safe >= 1024L -> "${safe / 1024L} KB"
                else -> "$safe B"
            }
        }

        private fun formatDecimal(value: Double): String {
            val tenths = (value * 10.0).toLong()
            val whole = tenths / 10
            val frac = tenths % 10
            return if (frac == 0L) "$whole" else "$whole.$frac"
        }
    }
}

/** Pure policy rules for local recording storage, naming, and session locking. */
object RecordingPolicy {
    const val MIN_START_FREE_BYTES: Long = 50L * 1024L * 1024L
    const val MIN_ACTIVE_FREE_BYTES: Long = 20L * 1024L * 1024L

    fun hasSufficientSpaceForStart(availableBytes: Long): Boolean =
        availableBytes >= MIN_START_FREE_BYTES

    fun hasSufficientSpaceWhileRecording(availableBytes: Long): Boolean =
        availableBytes >= MIN_ACTIVE_FREE_BYTES

    fun hasSufficientSpaceForStart(check: StorageCheck): Boolean = when (check) {
        is StorageCheck.Available -> hasSufficientSpaceForStart(check.bytes)
        StorageCheck.Unmeasured -> true
    }

    fun hasSufficientSpaceWhileRecording(check: StorageCheck): Boolean = when (check) {
        is StorageCheck.Available -> hasSufficientSpaceWhileRecording(check.bytes)
        StorageCheck.Unmeasured -> true
    }

    fun buildFileName(timestamp: String, attempt: Int = 0): String {
        val sanitized = timestamp.trim().replace(Regex("[^A-Za-z0-9_-]"), "_")
        val suffix = sanitized.ifEmpty { "recording" }
        val collisionSuffix = if (attempt > 0) "_$attempt" else ""
        return "Ogh_${suffix}${collisionSuffix}.mp4"
    }

    fun locksConfiguration(streamState: StreamState, recordingState: RecordingState): Boolean =
        streamState.locksConfiguration || recordingState.isActive

    fun shouldFinishSession(isStreaming: Boolean, isRecording: Boolean): Boolean =
        !isStreaming && !isRecording
}
