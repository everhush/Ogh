package com.ogh.app

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import androidx.activity.ComponentActivity
import com.ogh.shared.domain.EncoderVideoCapabilities
import com.ogh.shared.domain.RecordingResolutionPlanner
import com.ogh.shared.domain.VideoDimensions
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource

/**
 * Resolves adaptive local-recording dimensions from the current Activity window or
 * display size, camera sensor capabilities, and hardware H.264 encoder limits.
 */
internal object RecordingResolutionResolver {

    fun currentActivityWindowDimensions(activity: ComponentActivity): VideoDimensions? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = activity.windowManager
            val current = wm.currentWindowMetrics.bounds
            val maximum = wm.maximumWindowMetrics.bounds
            val maxW = maximum.width().takeIf { it > 0 } ?: Int.MAX_VALUE
            val maxH = maximum.height().takeIf { it > 0 } ?: Int.MAX_VALUE
            val width = current.width().coerceAtMost(maxW)
            val height = current.height().coerceAtMost(maxH)
            if (width > 0 && height > 0) {
                return VideoDimensions(width, height)
            }
        } else {
            val realMetrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay?.getRealMetrics(realMetrics)
            val decor = activity.window?.decorView
            val viewW = decor?.width ?: 0
            val viewH = decor?.height ?: 0
            val rawW = if (viewW > 0) viewW else realMetrics.widthPixels
            val rawH = if (viewH > 0) viewH else realMetrics.heightPixels
            val width = if (realMetrics.widthPixels > 0) rawW.coerceAtMost(realMetrics.widthPixels) else rawW
            val height = if (realMetrics.heightPixels > 0) rawH.coerceAtMost(realMetrics.heightPixels) else rawH
            if (width > 0 && height > 0) {
                return VideoDimensions(width, height)
            }
        }
        return currentDisplayDimensions(activity)
    }

    fun currentDisplayDimensions(context: Context): VideoDimensions? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = context.getSystemService(WindowManager::class.java)
            val bounds = wm?.maximumWindowMetrics?.bounds
            if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                return VideoDimensions(bounds.width(), bounds.height())
            }
        }

        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                return VideoDimensions(metrics.widthPixels, metrics.heightPixels)
            }
        }

        val fallback = context.resources.displayMetrics
        return if (fallback.widthPixels > 0 && fallback.heightPixels > 0) {
            VideoDimensions(fallback.widthPixels, fallback.heightPixels)
        } else {
            null
        }
    }

    fun queryAvcEncoderCapabilities(): Pair<EncoderVideoCapabilities, (Int, Int) -> Boolean> {
        val codecInfo = runCatching {
            val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                info.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in info.supportedTypes
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                encoders.firstOrNull { it.isHardwareAccelerated } ?: encoders.firstOrNull()
            } else {
                encoders.firstOrNull()
            }
        }.getOrNull()

        val videoCaps = runCatching {
            codecInfo?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities
        }.getOrNull() ?: return EncoderVideoCapabilities() to { _, _ -> true }

        val capabilities = EncoderVideoCapabilities(
            minWidth = videoCaps.supportedWidths.lower.coerceAtLeast(2),
            maxWidth = videoCaps.supportedWidths.upper.coerceAtLeast(2),
            minHeight = videoCaps.supportedHeights.lower.coerceAtLeast(2),
            maxHeight = videoCaps.supportedHeights.upper.coerceAtLeast(2),
            widthAlignment = videoCaps.widthAlignment.coerceAtLeast(2),
            heightAlignment = videoCaps.heightAlignment.coerceAtLeast(2),
        )
        return capabilities to { w, h ->
            runCatching { videoCaps.isSizeSupported(w, h) }.getOrDefault(false)
        }
    }

    fun queryCameraOutputSizes(context: Context, source: VideoSource): List<VideoDimensions> {
        val expectedFacing = when (source) {
            VideoSource.BACK_CAMERA -> CameraCharacteristics.LENS_FACING_BACK
            VideoSource.FRONT_CAMERA -> CameraCharacteristics.LENS_FACING_FRONT
            VideoSource.SCREEN -> return emptyList()
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return emptyList()
        return runCatching {
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == expectedFacing
            } ?: return emptyList()
            val map = manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: return emptyList()
            map.getOutputSizes(SurfaceTexture::class.java)
                ?.mapNotNull { size ->
                    if (size.width > 0 && size.height > 0) {
                        VideoDimensions(size.width, size.height)
                    } else {
                        null
                    }
                }
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    fun resolveForRecording(
        context: Context,
        videoSettings: VideoSettings,
        windowBounds: VideoDimensions? = null,
    ): VideoDimensions {
        val (capabilities, isSizeSupported) = queryAvcEncoderCapabilities()
        if (videoSettings.source.usesCamera) {
            val cameraSizes = queryCameraOutputSizes(context, videoSettings.source)
            return RecordingResolutionPlanner.resolveCameraDimensions(
                supportedCameraSizes = cameraSizes,
                maxQuality = videoSettings.recordingMaxQuality,
                capabilities = capabilities,
                isSizeSupported = isSizeSupported,
            )
        }
        val sourceDims = windowBounds
            ?: currentDisplayDimensions(context)
            ?: VideoDimensions(
                videoSettings.recordingMaxQuality.width,
                videoSettings.recordingMaxQuality.height,
            )
        return RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = sourceDims.width,
            sourceHeight = sourceDims.height,
            maxQuality = videoSettings.recordingMaxQuality,
            capabilities = capabilities,
            isSizeSupported = isSizeSupported,
        )
    }
}
