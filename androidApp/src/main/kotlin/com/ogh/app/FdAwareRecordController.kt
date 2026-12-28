package com.ogh.app

import android.media.MediaCodec
import android.os.Build
import com.pedro.library.base.recording.RecordController
import com.pedro.library.util.AndroidMuxerRecordController
import java.io.FileDescriptor
import java.nio.ByteBuffer

/** Callbacks delivered from [ScreenCaptureService] for one local recording attempt. */
interface LocalRecordingListener {
    fun onRecordingStarted(startedElapsedMs: Long, notice: String? = null)
    fun onRecordingSaving()
    fun onRecordingStopped(saved: Boolean, message: String?)
    fun onRecordingError(message: String, partialSaved: Boolean)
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
