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

    @Test
    fun secondaryVideoMode_gatesPrimaryVideo_rebasesPtsWithoutMutatingCaller_andRestoresFormats() {
        val delegate = FakeRecordController()
        val controller = FdAwareRecordController(delegate)
        var firstSampleCalls = 0
        controller.setOnFirstSampleWritten { firstSampleCalls++ }

        val primaryVideoFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
        val secondaryVideoFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 864, 1920)
        val audioFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44_100, 1)

        controller.setVideoFormat(primaryVideoFmt)
        controller.setAudioFormat(audioFmt)
        assertEquals(primaryVideoFmt, delegate.lastVideoFormat)
        assertEquals(audioFmt, delegate.lastAudioFormat)

        controller.beginSecondaryVideoRecording()
        assertEquals(1, delegate.resetFormatsCalls)
        assertEquals(null, delegate.lastVideoFormat)
        assertEquals(audioFmt, delegate.lastAudioFormat)

        controller.startRecord("/tmp/secondary.mp4", null, RecordController.RecordTracks.ALL)
        controller.setSecondaryVideoFormat(secondaryVideoFmt)
        assertEquals(secondaryVideoFmt, delegate.lastVideoFormat)

        val buf = ByteBuffer.allocate(32)
        val primaryFrameInfo = MediaCodec.BufferInfo().apply {
            set(0, 32, 10_000_000L, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        }
        // Primary stream video must be dropped while secondary video encoder owns the MP4 track.
        controller.recordVideo(buf, primaryFrameInfo)
        assertEquals(0, delegate.videoFrames)
        assertEquals(0, firstSampleCalls)

        // Audio from an already-running RTMP session arrives with large PTS (~60s) and must be
        // rebased near 0 without mutating the BufferInfo shared with RTMP clients.
        val audioPts1 = MediaCodec.BufferInfo().apply { set(0, 16, 60_000_000L, 0) }
        val audioPts2 = MediaCodec.BufferInfo().apply { set(0, 16, 60_023_000L, 0) }
        controller.recordAudio(buf, audioPts1)
        controller.recordAudio(buf, audioPts2)
        assertEquals(60_000_000L, audioPts1.presentationTimeUs)
        assertEquals(60_023_000L, audioPts2.presentationTimeUs)
        assertEquals(2, delegate.audioPtsHistory.size)
        assertTrue(delegate.audioPtsHistory[0] in 0L..2_000_000L)
        assertTrue(delegate.audioPtsHistory[1] > delegate.audioPtsHistory[0])

        val secondaryVideo1 = MediaCodec.BufferInfo().apply {
            set(0, 32, 0L, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        }
        val secondaryVideo2 = MediaCodec.BufferInfo().apply {
            set(0, 32, 33_333L, 0)
        }
        controller.recordSecondaryVideo(buf, secondaryVideo1)
        controller.recordSecondaryVideo(buf, secondaryVideo2)
        assertEquals(2, delegate.videoFrames)
        assertEquals(1, firstSampleCalls)
        assertTrue(delegate.videoPtsHistory[0] >= 0L)
        assertTrue(delegate.videoPtsHistory[1] > delegate.videoPtsHistory[0])

        // Primary resetFormats must not wipe cached primary formats while secondary is active.
        controller.resetFormats()
        controller.stopRecord()
        controller.endSecondaryVideoRecording()
        assertEquals(primaryVideoFmt, delegate.lastVideoFormat)
        assertEquals(audioFmt, delegate.lastAudioFormat)
    }

    private class FakeRecordController : RecordController {
        var videoFrames = 0
        var resetFormatsCalls = 0
        var lastVideoFormat: MediaFormat? = null
        var lastAudioFormat: MediaFormat? = null
        val videoPtsHistory = mutableListOf<Long>()
        val audioPtsHistory = mutableListOf<Long>()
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
            videoPtsHistory.add(videoInfo.presentationTimeUs)
        }

        override fun recordAudio(audioBuffer: ByteBuffer, audioInfo: MediaCodec.BufferInfo) {
            audioPtsHistory.add(audioInfo.presentationTimeUs)
        }

        override fun setVideoFormat(videoFormat: MediaFormat) {
            lastVideoFormat = videoFormat
        }

        override fun setAudioFormat(audioFormat: MediaFormat) {
            lastAudioFormat = audioFormat
        }

        override fun pauseRecord() = Unit
        override fun resumeRecord() = Unit
        override fun isRunning(): Boolean = false
        override fun isRecording(): Boolean = false
        override fun getStatus(): RecordController.Status = RecordController.Status.STOPPED
        override fun resetFormats() {
            resetFormatsCalls++
            lastVideoFormat = null
            lastAudioFormat = null
        }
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
