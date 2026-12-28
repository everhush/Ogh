package com.ogh.app.testing

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import com.ogh.app.FdAwareRecordController
import com.pedro.common.AudioCodec
import com.pedro.common.VideoCodec
import com.pedro.library.base.recording.RecordController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Framework-dependent tests for [FdAwareRecordController] using real Android
 * [MediaCodec.BufferInfo] and [MediaFormat] instances.
 */
class LocalRecordingTest {

    @Test
    fun recordVideo_dropsSamplesUntilStartAndMarksFirstNonConfigSampleOnce() {
        val delegate = FakeRecordController()
        val controller = FdAwareRecordController(delegate)
        var firstSampleCalls = 0
        controller.setOnFirstSampleWritten { firstSampleCalls++ }

        val configInfo = MediaCodec.BufferInfo().apply {
            set(0, 16, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
        }
        val frameInfo = MediaCodec.BufferInfo().apply {
            set(0, 32, 1000L, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        }
        val buffer = ByteBuffer.allocate(32)

        controller.recordVideo(buffer, frameInfo)
        assertEquals(0, delegate.videoFrames)
        assertEquals(0, firstSampleCalls)

        controller.startRecord("/tmp/test.mp4", null, RecordController.RecordTracks.VIDEO)
        controller.recordVideo(buffer, configInfo)
        assertEquals(1, delegate.videoFrames)
        assertEquals(0, firstSampleCalls)

        controller.recordVideo(buffer, frameInfo)
        controller.recordVideo(buffer, frameInfo)
        assertEquals(3, delegate.videoFrames)
        assertEquals(1, firstSampleCalls)

        controller.stopRecord()
        assertTrue(delegate.stopped)
        controller.recordVideo(buffer, frameInfo)
        assertEquals(3, delegate.videoFrames)
    }

    @Test
    fun startRecord_routesToFileDescriptorOnApi26AndPathBelow() {
        val delegate = FakeRecordController()
        val controller = FdAwareRecordController(delegate)
        controller.setPendingFileDescriptor(FileDescriptor())

        controller.startRecord("/fallback.mp4", null, RecordController.RecordTracks.ALL)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            assertTrue(delegate.startedWithFd)
            assertFalse(delegate.startedWithPath)
        } else {
            assertFalse(delegate.startedWithFd)
            assertTrue(delegate.startedWithPath)
        }
        assertEquals(RecordController.RecordTracks.ALL, delegate.tracks)
    }

    private class FakeRecordController : RecordController {
        var videoFrames = 0
        var startedWithFd = false
        var startedWithPath = false
        var stopped = false
        var tracks: RecordController.RecordTracks? = null
        private var videoCodec: VideoCodec = VideoCodec.H264
        private var audioCodec: AudioCodec = AudioCodec.AAC

        override fun startRecord(
            path: String,
            listener: RecordController.Listener?,
            tracks: RecordController.RecordTracks,
        ) {
            startedWithPath = true
            this.tracks = tracks
        }

        override fun startRecord(
            fd: FileDescriptor,
            listener: RecordController.Listener?,
            tracks: RecordController.RecordTracks,
        ) {
            startedWithFd = true
            this.tracks = tracks
        }

        override fun stopRecord() {
            stopped = true
        }

        override fun recordVideo(videoBuffer: ByteBuffer, videoInfo: MediaCodec.BufferInfo) {
            videoFrames++
        }

        override fun recordAudio(audioBuffer: ByteBuffer, audioInfo: MediaCodec.BufferInfo) = Unit
        override fun setVideoFormat(videoFormat: MediaFormat) = Unit
        override fun setAudioFormat(audioFormat: MediaFormat) = Unit
        override fun pauseRecord() = Unit
        override fun resumeRecord() = Unit
        override fun isRunning(): Boolean = false
        override fun isRecording(): Boolean = false
        override fun getStatus(): RecordController.Status = RecordController.Status.STOPPED
        override fun resetFormats() = Unit
        override fun setRequestKeyFrame(requestKeyFrame: RecordController.RequestKeyFrame?) = Unit
        override fun getAudioCodec(): AudioCodec = audioCodec
        override fun getVideoCodec(): VideoCodec = videoCodec
        override fun setAudioCodec(audioCodec: AudioCodec) {
            this.audioCodec = audioCodec
        }

        override fun setVideoCodec(videoCodec: VideoCodec) {
            this.videoCodec = videoCodec
        }

        override fun updateInfo(videoCodec: VideoCodec, audioCodec: AudioCodec) {
            this.videoCodec = videoCodec
            this.audioCodec = audioCodec
        }
    }
}
