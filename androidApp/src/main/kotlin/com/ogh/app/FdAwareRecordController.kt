package com.ogh.app

import android.media.MediaCodec
import android.media.MediaFormat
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
 * the underlying muxer is initialized, fires [onFirstSampleWritten] once per attempt,
 * and supports gating primary encoder video out when a secondary adaptive recording
 * encoder is running alongside an active RTMP stream.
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

    @Volatile
    private var secondaryVideoActive = false

    private val formatLock = Any()
    private var latestPrimaryVideoFormat: MediaFormat? = null
    private var latestAudioFormat: MediaFormat? = null

    private val ptsLock = Any()
    private var recordingClockStartNs = 0L
    private var audioFirstPtsUs: Long? = null
    private var audioStartOffsetUs = 0L
    private var lastAudioPtsUs = -1L
    private var videoFirstPtsUs: Long? = null
    private var videoStartOffsetUs = 0L
    private var lastVideoPtsUs = -1L

    fun setPendingFileDescriptor(fd: FileDescriptor?) {
        pendingFd = fd
    }

    fun setOnFirstSampleWritten(callback: (() -> Unit)?) {
        onFirstSampleWritten = callback
        sampleNotificationSent = false
    }

    /**
     * Switches video muxing to a secondary recording encoder while keeping audio from the
     * primary stream encoder and preserving the primary stream's video format for later.
     */
    fun beginSecondaryVideoRecording() {
        synchronized(ptsLock) {
            resetRebaseTimestampsLocked()
        }
        secondaryVideoActive = true
        synchronized(formatLock) {
            delegate.resetFormats()
            latestAudioFormat?.let { delegate.setAudioFormat(it) }
        }
    }

    /** Restores primary stream video/audio format routing after secondary recording ends. */
    fun endSecondaryVideoRecording() {
        secondaryVideoActive = false
        synchronized(ptsLock) {
            resetRebaseTimestampsLocked()
        }
        synchronized(formatLock) {
            delegate.resetFormats()
            latestPrimaryVideoFormat?.let { delegate.setVideoFormat(it) }
            latestAudioFormat?.let { delegate.setAudioFormat(it) }
        }
    }

    fun setSecondaryVideoFormat(videoFormat: MediaFormat) {
        if (!secondaryVideoActive) return
        delegate.setVideoFormat(videoFormat)
    }

    fun recordSecondaryVideo(videoBuffer: ByteBuffer, videoInfo: MediaCodec.BufferInfo) {
        if (!muxerReady || !secondaryVideoActive) return
        val rebasedInfo = rebaseVideoBufferInfo(videoInfo)
        delegate.recordVideo(videoBuffer, rebasedInfo)
        notifyFirstVideoSampleIfNeeded(rebasedInfo)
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

    override fun setVideoFormat(videoFormat: MediaFormat) {
        synchronized(formatLock) {
            latestPrimaryVideoFormat = videoFormat
            if (!secondaryVideoActive) {
                delegate.setVideoFormat(videoFormat)
            }
        }
    }

    override fun setAudioFormat(audioFormat: MediaFormat) {
        synchronized(formatLock) {
            latestAudioFormat = audioFormat
            delegate.setAudioFormat(audioFormat)
        }
    }

    override fun resetFormats() {
        synchronized(formatLock) {
            if (!secondaryVideoActive) {
                latestPrimaryVideoFormat = null
                latestAudioFormat = null
                delegate.resetFormats()
            }
        }
    }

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
        synchronized(ptsLock) {
            resetRebaseTimestampsLocked()
        }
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
        synchronized(ptsLock) {
            resetRebaseTimestampsLocked()
        }
        delegate.startRecord(fd, listener, tracks)
        muxerReady = true
    }

    override fun recordVideo(videoBuffer: ByteBuffer, videoInfo: MediaCodec.BufferInfo) {
        if (!muxerReady || secondaryVideoActive) return
        delegate.recordVideo(videoBuffer, videoInfo)
        notifyFirstVideoSampleIfNeeded(videoInfo)
    }

    override fun recordAudio(audioBuffer: ByteBuffer, audioInfo: MediaCodec.BufferInfo) {
        if (!muxerReady) return
        val infoToWrite = if (secondaryVideoActive) {
            rebaseAudioBufferInfo(audioInfo)
        } else {
            audioInfo
        }
        delegate.recordAudio(audioBuffer, infoToWrite)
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

    private fun notifyFirstVideoSampleIfNeeded(videoInfo: MediaCodec.BufferInfo) {
        if (!sampleNotificationSent &&
            videoInfo.size > 0 &&
            (videoInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
        ) {
            sampleNotificationSent = true
            onFirstSampleWritten?.invoke()
        }
    }

    private fun resetRebaseTimestampsLocked() {
        recordingClockStartNs = System.nanoTime()
        audioFirstPtsUs = null
        audioStartOffsetUs = 0L
        lastAudioPtsUs = -1L
        videoFirstPtsUs = null
        videoStartOffsetUs = 0L
        lastVideoPtsUs = -1L
    }

    private fun rebaseAudioBufferInfo(info: MediaCodec.BufferInfo): MediaCodec.BufferInfo =
        synchronized(ptsLock) {
            val normalizedPts = if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                info.presentationTimeUs
            } else {
                val basePts = audioFirstPtsUs ?: info.presentationTimeUs.also {
                    audioFirstPtsUs = it
                    audioStartOffsetUs = ((System.nanoTime() - recordingClockStartNs) / 1_000L).coerceAtLeast(0L)
                }
                val candidate = ((info.presentationTimeUs - basePts) + audioStartOffsetUs).coerceAtLeast(0L)
                val monotonic = if (lastAudioPtsUs >= 0L) maxOf(candidate, lastAudioPtsUs + 1L) else candidate
                lastAudioPtsUs = monotonic
                monotonic
            }
            MediaCodec.BufferInfo().apply {
                set(info.offset, info.size, normalizedPts, info.flags)
            }
        }

    private fun rebaseVideoBufferInfo(info: MediaCodec.BufferInfo): MediaCodec.BufferInfo =
        synchronized(ptsLock) {
            val normalizedPts = if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                info.presentationTimeUs
            } else {
                val basePts = videoFirstPtsUs ?: info.presentationTimeUs.also {
                    videoFirstPtsUs = it
                    videoStartOffsetUs = ((System.nanoTime() - recordingClockStartNs) / 1_000L).coerceAtLeast(0L)
                }
                val candidate = ((info.presentationTimeUs - basePts) + videoStartOffsetUs).coerceAtLeast(0L)
                val monotonic = if (lastVideoPtsUs >= 0L) maxOf(candidate, lastVideoPtsUs + 1L) else candidate
                lastVideoPtsUs = monotonic
                monotonic
            }
            MediaCodec.BufferInfo().apply {
                set(info.offset, info.size, normalizedPts, info.flags)
            }
        }
}
