package com.ogh.shared.domain

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Positive pixel dimensions for an encoded video or display/window source. */
data class VideoDimensions(
    val width: Int,
    val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "Video dimensions must be positive: ${width}x$height" }
    }
}

/** Hardware/codec dimension bounds and alignment constraints. */
data class EncoderVideoCapabilities(
    val minWidth: Int = 2,
    val maxWidth: Int = Int.MAX_VALUE,
    val minHeight: Int = 2,
    val maxHeight: Int = Int.MAX_VALUE,
    val widthAlignment: Int = 2,
    val heightAlignment: Int = 2,
)

/**
 * Pure cross-platform calculator for adaptive local recording dimensions.
 *
 * Fits the source (screen/window or camera sensor) inside the user's chosen
 * [Resolution] cap while preserving aspect ratio, obeying codec alignment and
 * supported-size bounds, and never upscaling beyond available source dimensions.
 */
object RecordingResolutionPlanner {

    private const val MAX_ASPECT_DISTORTION = 0.015

    fun formatQualityCapLabel(resolution: Resolution): String = "Up to ${resolution.label}"

    fun resolveScreenDimensions(
        sourceWidth: Int,
        sourceHeight: Int,
        maxQuality: Resolution,
        capabilities: EncoderVideoCapabilities = EncoderVideoCapabilities(),
        isSizeSupported: (Int, Int) -> Boolean = { _, _ -> true },
    ): VideoDimensions {
        require(sourceWidth > 0 && sourceHeight > 0) {
            "Source dimensions must be positive: ${sourceWidth}x$sourceHeight"
        }

        val alignW = evenAlignment(capabilities.widthAlignment)
        val alignH = evenAlignment(capabilities.heightAlignment)
        val minW = ceilToMultiple(max(2, capabilities.minWidth), alignW)
        val minH = ceilToMultiple(max(2, capabilities.minHeight), alignH)

        val longCap = max(maxQuality.width, maxQuality.height)
        val shortCap = min(maxQuality.width, maxQuality.height)
        val isPortrait = sourceHeight > sourceWidth
        val qualityMaxW = if (isPortrait) shortCap else longCap
        val qualityMaxH = if (isPortrait) longCap else shortCap

        // Never upscale beyond the available screen/window or exceed quality/encoder bounds.
        val rawUpperW = min(sourceWidth, min(qualityMaxW, capabilities.maxWidth))
        val rawUpperH = min(sourceHeight, min(qualityMaxH, capabilities.maxHeight))
        val alignedUpperW = floorToMultiple(rawUpperW, alignW)
        val alignedUpperH = floorToMultiple(rawUpperH, alignH)
        require(
            alignedUpperW >= minW &&
                alignedUpperH >= minH &&
                minW <= capabilities.maxWidth &&
                minH <= capabilities.maxHeight,
        ) {
            "No recording dimensions fit ${sourceWidth}x$sourceHeight within codec bounds " +
                "${capabilities.minWidth}x${capabilities.minHeight}..${capabilities.maxWidth}x${capabilities.maxHeight}"
        }
        val maxW = alignedUpperW
        val maxH = alignedUpperH

        val sourceAspect = sourceWidth.toDouble() / sourceHeight.toDouble()
        val scale = min(1.0, min(maxW.toDouble() / sourceWidth, maxH.toDouble() / sourceHeight))
        val startW = clampAligned(
            floorToMultiple((sourceWidth * scale).toInt(), alignW),
            minW,
            maxW,
            alignW,
        )
        val startH = clampAligned(
            floorToMultiple((sourceHeight * scale).toInt(), alignH),
            minH,
            maxH,
            alignH,
        )

        var bestArea = -1L
        var bestAspectError = Double.MAX_VALUE
        var bestDims: VideoDimensions? = null

        var fallbackArea = -1L
        var fallbackAspectError = Double.MAX_VALUE
        var fallbackDims: VideoDimensions? = null

        fun consider(w: Int, h: Int) {
            if (w < minW || w > maxW || h < minH || h > maxH) return
            if (w % alignW != 0 || h % alignH != 0) return
            if (!isSizeSupported(w, h)) return

            val area = w.toLong() * h.toLong()
            val error = abs((w.toDouble() / h.toDouble()) - sourceAspect) / sourceAspect

            if (error <= MAX_ASPECT_DISTORTION) {
                if (area > bestArea || (area == bestArea && error < bestAspectError)) {
                    bestArea = area
                    bestAspectError = error
                    bestDims = VideoDimensions(w, h)
                }
            }
            if (error < fallbackAspectError - 1e-6 ||
                (abs(error - fallbackAspectError) <= 1e-6 && area > fallbackArea)
            ) {
                fallbackArea = area
                fallbackAspectError = error
                fallbackDims = VideoDimensions(w, h)
            }
        }

        if (sourceWidth >= sourceHeight) {
            var w = startW
            while (w >= minW) {
                val idealH = w.toDouble() / sourceAspect
                consider(w, clampAligned(roundToMultiple(idealH, alignH), minH, maxH, alignH))
                consider(w, clampAligned(floorToMultiple(idealH.toInt(), alignH), minH, maxH, alignH))
                if (bestDims != null) break
                w -= alignW
            }
        } else {
            var h = startH
            while (h >= minH) {
                val idealW = h.toDouble() * sourceAspect
                consider(clampAligned(roundToMultiple(idealW, alignW), minW, maxW, alignW), h)
                consider(clampAligned(floorToMultiple(idealW.toInt(), alignW), minW, maxW, alignW), h)
                if (bestDims != null) break
                h -= alignH
            }
        }

        return bestDims
            ?: fallbackDims
            ?: VideoDimensions(startW, startH).takeIf { isSizeSupported(it.width, it.height) }
            ?: throw IllegalArgumentException(
                "No encoder-supported dimensions fit ${sourceWidth}x$sourceHeight within ${maxQuality.label}",
            )
    }

    fun resolveCameraDimensions(
        supportedCameraSizes: List<VideoDimensions>,
        maxQuality: Resolution,
        capabilities: EncoderVideoCapabilities = EncoderVideoCapabilities(),
        isSizeSupported: (Int, Int) -> Boolean = { _, _ -> true },
    ): VideoDimensions {
        val longCap = max(maxQuality.width, maxQuality.height)
        val shortCap = min(maxQuality.width, maxQuality.height)
        val alignW = evenAlignment(capabilities.widthAlignment)
        val alignH = evenAlignment(capabilities.heightAlignment)

        val validCameraSizes = supportedCameraSizes.filter { it.width > 0 && it.height > 0 }
        if (validCameraSizes.isEmpty()) {
            return resolveScreenDimensions(
                sourceWidth = maxQuality.width,
                sourceHeight = maxQuality.height,
                maxQuality = maxQuality,
                capabilities = capabilities,
                isSizeSupported = isSizeSupported,
            )
        }

        val directMatch = validCameraSizes.filter { size ->
            size.width % alignW == 0 &&
                size.height % alignH == 0 &&
                size.width in capabilities.minWidth..capabilities.maxWidth &&
                size.height in capabilities.minHeight..capabilities.maxHeight &&
                max(size.width, size.height) <= longCap &&
                min(size.width, size.height) <= shortCap &&
                isSizeSupported(size.width, size.height)
        }
        if (directMatch.isNotEmpty()) {
            val qualityAspect = maxQuality.width.toDouble() / maxQuality.height.toDouble()
            return directMatch.maxWith(
                compareBy<VideoDimensions> { it.width.toLong() * it.height.toLong() }
                    .thenByDescending {
                        val aspect = max(it.width, it.height).toDouble() / min(it.width, it.height).toDouble()
                        -abs(aspect - qualityAspect)
                    },
            )
        }

        // No raw camera size fits both encoder constraints and the recording quality cap;
        // scale a supported sensor size into encoder-validated bounds without upscaling.
        val sortedCandidates = validCameraSizes.sortedBy { it.width.toLong() * it.height.toLong() }
        for (candidate in sortedCandidates) {
            val scaled = runCatching {
                resolveScreenDimensions(
                    sourceWidth = candidate.width,
                    sourceHeight = candidate.height,
                    maxQuality = maxQuality,
                    capabilities = capabilities,
                    isSizeSupported = isSizeSupported,
                )
            }.getOrNull()
            if (scaled != null) return scaled
        }

        throw IllegalArgumentException(
            "No encoder-supported camera recording dimensions fit within ${maxQuality.label}",
        )
    }

    private fun evenAlignment(alignment: Int): Int {
        val positive = alignment.coerceAtLeast(1)
        return if (positive % 2 == 0) positive else positive * 2
    }

    private fun floorToMultiple(value: Int, step: Int): Int =
        if (value <= 0) 0 else (value / step) * step

    private fun ceilToMultiple(value: Int, step: Int): Int =
        if (value <= 0) step else ((value + step - 1) / step) * step

    private fun roundToMultiple(value: Double, step: Int): Int =
        ((value / step.toDouble()).roundToInt() * step).coerceAtLeast(step)

    private fun clampAligned(value: Int, min: Int, max: Int, step: Int): Int {
        val clamped = value.coerceIn(min, max)
        return floorToMultiple(clamped, step).coerceAtLeast(min)
    }
}
