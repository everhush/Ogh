package com.ogh.app

import android.content.Context
import android.media.MediaCodec
import com.pedro.common.AudioCodec
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.encoder.input.sources.audio.AudioSource
import com.pedro.encoder.input.sources.video.VideoSource
import com.pedro.library.base.StreamBase
import com.pedro.library.util.streamclient.StreamBaseClient
import com.pedro.rtmp.rtmp.RtmpClient
import java.nio.ByteBuffer

/**
 * Single-pipeline [StreamBase] publisher that decouples capture, encoding, and local
 * recording from individual RTMP connection attempts.
 *
 * Unlike RootEncoder's `MultiStream`, which binds a fixed `ArrayList<RtmpClient>` at
 * construction time and loses H.264 SPS/PPS (`videoInfo`) when disconnected while a
 * recording keeps the encoder alive, this stream caches immutable codec and sequence
 * headers (`SPS`/`PPS`/`VPS` and audio format) and attaches fresh [RtmpClient] instances
 * for every RTMP attempt. Stopping or failing an RTMP attempt therefore disconnects
 * only that attempt's clients while keeping active capture, encoders, and recording intact.
 */
internal class OghMultiRtmpStream(
    context: Context,
    videoSource: VideoSource,
    audioSource: AudioSource,
) : StreamBase(context, videoSource, audioSource) {

    private data class CachedAudioInfo(
        val sampleRate: Int,
        val isStereo: Boolean,
    )

    private class CachedVideoInfo(
        val sps: ByteArray,
        val pps: ByteArray?,
        val vps: ByteArray?,
    )

    private val clientsLock = Any()

    @Volatile
    private var activeClients: List<RtmpClient> = emptyList()

    private var videoCodec: VideoCodec = VideoCodec.H264
    private var audioCodec: AudioCodec = AudioCodec.AAC
    private var cachedAudioInfo: CachedAudioInfo? = null
    private var cachedVideoInfo: CachedVideoInfo? = null

    /**
     * Starts a fresh RTMP publishing attempt for [endpoints] with matching [checkers].
     * Reuses running sources/encoders and cached SPS/PPS/audio headers when recording
     * is already active, or starts sources when idle.
     */
    fun startRtmpAttempt(endpoints: List<String>, checkers: Array<ConnectChecker>) {
        require(endpoints.isNotEmpty()) { "At least one RTMP endpoint is required" }
        require(endpoints.size == checkers.size) {
            "Expected ${endpoints.size} checkers, got ${checkers.size}"
        }
        val resolution = getVideoResolution()
        val fps = getVideoFps()
        val clients = synchronized(clientsLock) {
            check(activeClients.isEmpty()) { "Previous RTMP attempt is still active" }
            checkers.map { checker ->
                RtmpClient(checker).apply {
                    setVideoCodec(videoCodec)
                    setAudioCodec(audioCodec)
                    cachedAudioInfo?.let { setAudioInfo(it.sampleRate, it.isStereo) }
                    cachedVideoInfo?.let { applyCachedVideoInfo(it) }
                    setVideoResolution(resolution.width, resolution.height)
                    setFps(fps)
                }
            }.also { activeClients = it }
        }
        try {
            super.startStream("")
            endpoints.forEachIndexed { index, endpoint ->
                clients[index].connect(endpoint)
            }
        } catch (error: Throwable) {
            stopRtmpAttempt()
            throw error
        }
    }

    /**
     * Detaches and disconnects the current RTMP attempt's clients without tearing down
     * capture or encoders when a local recording is active.
     */
    fun stopRtmpAttempt() {
        val clientsToDisconnect = synchronized(clientsLock) {
            activeClients.also { activeClients = emptyList() }
        }
        if (super.isStreaming) {
            super.stopStream()
        }
        clientsToDisconnect.forEach { client ->
            runCatching { client.disconnect() }
        }
        if (!isRecording) {
            synchronized(clientsLock) {
                cachedVideoInfo = null
            }
        }
    }

    override fun getStreamClient(): StreamBaseClient =
        throw UnsupportedOperationException("Use per-attempt RTMP clients via OghMultiRtmpStream")

    override fun setVideoCodecImp(codec: VideoCodec) {
        val clients = synchronized(clientsLock) {
            videoCodec = codec
            activeClients
        }
        clients.forEach { it.setVideoCodec(codec) }
    }

    override fun setAudioCodecImp(codec: AudioCodec) {
        val clients = synchronized(clientsLock) {
            audioCodec = codec
            activeClients
        }
        clients.forEach { it.setAudioCodec(codec) }
    }

    override fun startStreamImp(endPoint: String) = Unit

    override fun stopStreamImp() = Unit

    override fun onAudioInfoImp(sampleRate: Int, isStereo: Boolean) {
        val clients = synchronized(clientsLock) {
            cachedAudioInfo = CachedAudioInfo(sampleRate, isStereo)
            activeClients
        }
        clients.forEach { it.setAudioInfo(sampleRate, isStereo) }
    }

    override fun getAudioDataImp(audioBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        for (client in activeClients) {
            client.sendAudio(audioBuffer.duplicate(), info)
        }
    }

    override fun onVideoInfoImp(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {
        val info = CachedVideoInfo(
            sps = sps.toByteArray(),
            pps = pps?.toByteArray(),
            vps = vps?.toByteArray(),
        )
        val clients = synchronized(clientsLock) {
            cachedVideoInfo = info
            activeClients
        }
        clients.forEach { it.applyCachedVideoInfo(info) }
    }

    override fun getVideoDataImp(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        for (client in activeClients) {
            client.sendVideo(videoBuffer.duplicate(), info)
        }
    }

    private fun RtmpClient.applyCachedVideoInfo(info: CachedVideoInfo) {
        setVideoInfo(
            ByteBuffer.wrap(info.sps),
            info.pps?.let { ByteBuffer.wrap(it) },
            info.vps?.let { ByteBuffer.wrap(it) },
        )
    }

    private fun ByteBuffer.toByteArray(): ByteArray {
        val copy = duplicate()
        return ByteArray(copy.remaining()).also { copy.get(it) }
    }
}
