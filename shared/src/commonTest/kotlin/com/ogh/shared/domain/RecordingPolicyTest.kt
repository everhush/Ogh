package com.ogh.shared.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordingPolicyTest {

    @Test
    fun buildFileName_sanitizesTimestampAndAppendsCollisionSuffix() {
        assertEquals("Ogh_2026-12-28_13_45_00.mp4", RecordingPolicy.buildFileName("2026-12-28 13:45:00"))
        assertEquals("Ogh_2026-12-28_13_45_00_2.mp4", RecordingPolicy.buildFileName("2026-12-28 13:45:00", 2))
        assertEquals("Ogh_recording.mp4", RecordingPolicy.buildFileName("   "))
    }

    @Test
    fun spaceThresholds_handleMeasuredAndUnmeasuredChecks() {
        assertFalse(RecordingPolicy.hasSufficientSpaceForStart(StorageCheck.Available(RecordingPolicy.MIN_START_FREE_BYTES - 1)))
        assertTrue(RecordingPolicy.hasSufficientSpaceForStart(StorageCheck.Available(RecordingPolicy.MIN_START_FREE_BYTES)))
        assertTrue(RecordingPolicy.hasSufficientSpaceForStart(StorageCheck.Unmeasured))

        assertFalse(RecordingPolicy.hasSufficientSpaceWhileRecording(StorageCheck.Available(RecordingPolicy.MIN_ACTIVE_FREE_BYTES - 1)))
        assertTrue(RecordingPolicy.hasSufficientSpaceWhileRecording(StorageCheck.Available(RecordingPolicy.MIN_ACTIVE_FREE_BYTES)))
        assertTrue(RecordingPolicy.hasSufficientSpaceWhileRecording(StorageCheck.Unmeasured))
    }

    @Test
    fun locksConfiguration_tracksStreamAndRecordingIndependently() {
        assertFalse(RecordingPolicy.locksConfiguration(StreamState.IDLE, RecordingState.IDLE))
        assertFalse(RecordingPolicy.locksConfiguration(StreamState.STOPPED, RecordingState.STOPPED))
        assertFalse(RecordingPolicy.locksConfiguration(StreamState.ERROR, RecordingState.ERROR))

        assertTrue(RecordingPolicy.locksConfiguration(StreamState.PREPARING, RecordingState.IDLE))
        assertTrue(RecordingPolicy.locksConfiguration(StreamState.IDLE, RecordingState.PREPARING))
        assertTrue(RecordingPolicy.locksConfiguration(StreamState.IDLE, RecordingState.STARTING))
        assertTrue(RecordingPolicy.locksConfiguration(StreamState.IDLE, RecordingState.RECORDING))
        assertTrue(RecordingPolicy.locksConfiguration(StreamState.IDLE, RecordingState.SAVING))
        assertTrue(RecordingPolicy.locksConfiguration(StreamState.STREAMING, RecordingState.RECORDING))
    }

    @Test
    fun shouldFinishSession_onlyWhenNeitherStreamingNorRecording() {
        assertTrue(RecordingPolicy.shouldFinishSession(isStreaming = false, isRecording = false))
        assertFalse(RecordingPolicy.shouldFinishSession(isStreaming = true, isRecording = false))
        assertFalse(RecordingPolicy.shouldFinishSession(isStreaming = false, isRecording = true))
        assertFalse(RecordingPolicy.shouldFinishSession(isStreaming = true, isRecording = true))
    }

    @Test
    fun recordingState_canStopOnlyWhenStartingOrRecording() {
        assertFalse(RecordingState.IDLE.canStop)
        assertFalse(RecordingState.PREPARING.canStop)
        assertTrue(RecordingState.STARTING.canStop)
        assertTrue(RecordingState.RECORDING.canStop)
        assertFalse(RecordingState.SAVING.canStop)
        assertFalse(RecordingState.STOPPED.canStop)
        assertFalse(RecordingState.ERROR.canStop)
    }

    @Test
    fun formatBytes_producesReadableSizes() {
        assertEquals("0 B", LocalRecordingItem.formatBytes(-5))
        assertEquals("512 B", LocalRecordingItem.formatBytes(512))
        assertEquals("2 KB", LocalRecordingItem.formatBytes(2048))
        assertEquals("1.5 MB", LocalRecordingItem.formatBytes((1.5 * 1024 * 1024).toLong()))
        assertEquals("2 GB", LocalRecordingItem.formatBytes(2L * 1024 * 1024 * 1024))
    }

    @Test
    fun streamingStats_formatDurationClampsNegatives() {
        assertEquals("00:00", StreamingStats.formatDuration(-10))
        assertEquals("01:05", StreamingStats.formatDuration(65))
        assertEquals("01:01:01", StreamingStats.formatDuration(3661))
    }
}
