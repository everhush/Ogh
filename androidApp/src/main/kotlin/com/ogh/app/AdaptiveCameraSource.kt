package com.ogh.app

import android.content.Context
import android.graphics.SurfaceTexture
import com.ogh.shared.domain.VideoDimensions
import com.ogh.shared.domain.VideoSource as OghVideoSource
import com.pedro.encoder.input.sources.OrientationConfig
import com.pedro.encoder.input.sources.video.Camera2Source
import com.pedro.encoder.input.sources.video.VideoSource
import kotlin.math.abs

/**
 * [VideoSource] adapter around [Camera2Source] that uses the exact encoder dimensions
 * when supported by Camera2, and falls back to the closest supported sensor size when
 * switching live into a portrait or non-standard adaptive screen-recording canvas.
 */
internal class AdaptiveCameraSource(
    context: Context,
    initialFacing: OghVideoSource,
) : VideoSource() {
    private val delegate = Camera2Source(context).apply {
        if (initialFacing == OghVideoSource.FRONT_CAMERA) {
            switchCamera()
        }
    }

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean {
        if (runCatching { delegate.init(width, height, fps, rotation) }.getOrDefault(false)) {
            return true
        }

        val supportedSizes = runCatching {
            delegate.getCameraResolutions(delegate.getCameraFacing())
                .mapNotNull { size ->
                    if (size.width > 0 && size.height > 0 && size.width % 2 == 0 && size.height % 2 == 0) {
                        VideoDimensions(size.width, size.height)
                    } else {
                        null
                    }
                }
        }.getOrDefault(emptyList())
        if (supportedSizes.isEmpty()) return false

        val targetAspect = width.toDouble() / height.toDouble()
        val targetLong = maxOf(width, height)
        val targetShort = minOf(width, height)
        val ordered = supportedSizes.sortedWith(
            compareBy<VideoDimensions> { size ->
                val covers = maxOf(size.width, size.height) >= targetLong ||
                    minOf(size.width, size.height) >= targetShort
                if (covers) 0 else 1
            }.thenBy { size ->
                abs((size.width.toDouble() / size.height.toDouble()) - targetAspect)
            }.thenByDescending { size ->
                size.width.toLong() * size.height.toLong()
            },
        )
        return ordered.any { candidate ->
            runCatching {
                delegate.init(candidate.width, candidate.height, fps, rotation)
            }.getOrDefault(false)
        }
    }

    override fun start(surfaceTexture: SurfaceTexture) = delegate.start(surfaceTexture)

    override fun stop() = delegate.stop()

    override fun release() = delegate.release()

    override fun isRunning(): Boolean = delegate.isRunning()

    override fun getOrientationConfig(): OrientationConfig = delegate.getOrientationConfig()
}
