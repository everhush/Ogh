package com.ogh.shared.domain

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RecordingResolutionPlannerTest {

    @Test
    fun portraitPhone_scalesToQualityCapWithoutUpscaling() {
        val dims720 = RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = 1080,
            sourceHeight = 2400,
            maxQuality = Resolution.HD_720,
        )
        assertEquals(VideoDimensions(576, 1280), dims720)

        val dims1080 = RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = 1080,
            sourceHeight = 2400,
            maxQuality = Resolution.FHD_1080,
        )
        assertEquals(VideoDimensions(864, 1920), dims1080)
    }

    @Test
    fun smallPhone_neverUpscalesAbovePhysicalScreen() {
        val dims = RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = 720,
            sourceHeight = 1600,
            maxQuality = Resolution.FHD_1080,
        )
        assertEquals(VideoDimensions(720, 1600), dims)
    }

    @Test
    fun screenResolution_rejectsSourceSmallerThanCodecMinimums_andPreservesExactBoundary() {
        val capabilities = EncoderVideoCapabilities(
            minWidth = 128,
            maxWidth = 1920,
            minHeight = 128,
            maxHeight = 1920,
            widthAlignment = 2,
            heightAlignment = 2,
        )
        assertFailsWith<IllegalArgumentException> {
            RecordingResolutionPlanner.resolveScreenDimensions(
                sourceWidth = 100,
                sourceHeight = 100,
                maxQuality = Resolution.HD_720,
                capabilities = capabilities,
            )
        }
        assertEquals(
            VideoDimensions(128, 128),
            RecordingResolutionPlanner.resolveScreenDimensions(
                sourceWidth = 128,
                sourceHeight = 128,
                maxQuality = Resolution.HD_720,
                capabilities = capabilities,
            ),
        )
    }

    @Test
    fun tabletAspects_preserve16by10And4by3WithinCap() {
        val tablet16by10At1080 = RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = 2560,
            sourceHeight = 1600,
            maxQuality = Resolution.FHD_1080,
        )
        assertEquals(VideoDimensions(1728, 1080), tablet16by10At1080)

        val tablet16by10At720 = RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = 2560,
            sourceHeight = 1600,
            maxQuality = Resolution.HD_720,
        )
        assertEquals(VideoDimensions(1152, 720), tablet16by10At720)

        val tablet4by3At1080 = RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = 2048,
            sourceHeight = 1536,
            maxQuality = Resolution.FHD_1080,
        )
        assertEquals(VideoDimensions(1440, 1080), tablet4by3At1080)
    }

    @Test
    fun pcAndDesktopWindows_adaptWithoutHardcoded1920AndWithoutUpscaling() {
        val laptop1366 = RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = 1366,
            sourceHeight = 768,
            maxQuality = Resolution.FHD_1080,
        )
        assertTrue(laptop1366.width <= 1366 && laptop1366.height <= 768)
        assertTrue(laptop1366.width % 2 == 0 && laptop1366.height % 2 == 0)
        assertAspectClose(1366.0 / 768.0, laptop1366)

        val pc1280by800 = RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = 1280,
            sourceHeight = 800,
            maxQuality = Resolution.FHD_1080,
        )
        assertEquals(VideoDimensions(1280, 800), pc1280by800)

        val freeformWindow = RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = 800,
            sourceHeight = 600,
            maxQuality = Resolution.FHD_1080,
        )
        assertEquals(VideoDimensions(800, 600), freeformWindow)
    }

    @Test
    fun codecAlignmentAndMaxLimits_stepDownToLargestSupportedDimensions() {
        val capabilities = EncoderVideoCapabilities(
            minWidth = 64,
            maxWidth = 1920,
            minHeight = 64,
            maxHeight = 1920,
            widthAlignment = 16,
            heightAlignment = 16,
        )
        val dims = RecordingResolutionPlanner.resolveScreenDimensions(
            sourceWidth = 1080,
            sourceHeight = 2400,
            maxQuality = Resolution.FHD_1080,
            capabilities = capabilities,
            isSizeSupported = { w, h -> w * h <= 864 * 1920 && w <= 1920 && h <= 1920 },
        )
        assertTrue(dims.width % 16 == 0 && dims.height % 16 == 0)
        assertTrue(dims.width <= 1080 && dims.height <= 1920)
        assertAspectClose(1080.0 / 2400.0, dims)
    }

    @Test
    fun cameraResolution_picksLargestSupportedWithinQualityCapWithoutUpscaling() {
        val cameraSizes = listOf(
            VideoDimensions(640, 480),
            VideoDimensions(1280, 720),
            VideoDimensions(1920, 1080),
            VideoDimensions(3840, 2160),
        )
        assertEquals(
            VideoDimensions(1280, 720),
            RecordingResolutionPlanner.resolveCameraDimensions(cameraSizes, Resolution.HD_720),
        )
        assertEquals(
            VideoDimensions(1920, 1080),
            RecordingResolutionPlanner.resolveCameraDimensions(cameraSizes, Resolution.FHD_1080),
        )

        val limitedCameraSizes = listOf(
            VideoDimensions(640, 480),
            VideoDimensions(1280, 720),
        )
        assertEquals(
            VideoDimensions(1280, 720),
            RecordingResolutionPlanner.resolveCameraDimensions(limitedCameraSizes, Resolution.FHD_1080),
        )
    }

    @Test
    fun cameraResolution_fallsBackToSmallestWhenAllSensorsExceedCap() {
        val sizes = listOf(
            VideoDimensions(1280, 720),
            VideoDimensions(1920, 1080),
        )
        assertEquals(
            VideoDimensions(960, 540),
            RecordingResolutionPlanner.resolveCameraDimensions(sizes, Resolution.QHD_540),
        )
    }

    @Test
    fun cameraResolution_scalesIntoEncoderBounds_andRejectsWhenNoSizeIsSupported() {
        val constrainedEncoder = EncoderVideoCapabilities(
            minWidth = 64,
            maxWidth = 1280,
            minHeight = 64,
            maxHeight = 720,
            widthAlignment = 2,
            heightAlignment = 2,
        )
        assertEquals(
            VideoDimensions(1280, 720),
            RecordingResolutionPlanner.resolveCameraDimensions(
                supportedCameraSizes = listOf(VideoDimensions(1920, 1080)),
                maxQuality = Resolution.FHD_1080,
                capabilities = constrainedEncoder,
                isSizeSupported = { w, h -> w <= 1280 && h <= 720 },
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            RecordingResolutionPlanner.resolveCameraDimensions(
                supportedCameraSizes = listOf(VideoDimensions(1920, 1080)),
                maxQuality = Resolution.FHD_1080,
                capabilities = constrainedEncoder,
                isSizeSupported = { _, _ -> false },
            )
        }
    }

    @Test
    fun formatQualityCapLabel_distinguishesRecordingFromStreamPresets() {
        assertEquals("Up to 720p", RecordingResolutionPlanner.formatQualityCapLabel(Resolution.HD_720))
        assertEquals("Up to 1080p", RecordingResolutionPlanner.formatQualityCapLabel(Resolution.FHD_1080))
    }

    private fun assertAspectClose(expectedAspect: Double, actual: VideoDimensions) {
        val actualAspect = actual.width.toDouble() / actual.height.toDouble()
        val relativeError = abs(actualAspect - expectedAspect) / expectedAspect
        assertTrue(
            relativeError <= 0.015,
            "Expected aspect ~$expectedAspect, got ${actual.width}x${actual.height} ($actualAspect)",
        )
    }
}
