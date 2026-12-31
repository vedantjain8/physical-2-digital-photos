package com.photodigitizer.app

import com.photodigitizer.app.capture.CaptureState
import com.photodigitizer.app.capture.CaptureStateMachine
import com.photodigitizer.app.capture.FrameMetrics
import com.photodigitizer.app.capture.Point2D
import com.photodigitizer.app.config.CaptureConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays synthetic frame sequences through CaptureStateMachine to verify
 * settling hold, hand rejection, stuck warning, single-capture hold, and replacement.
 */
class CaptureStateMachineTest {

    private val goodQuad = listOf(
        Point2D(0.15f, 0.2f),
        Point2D(0.85f, 0.2f),
        Point2D(0.85f, 0.8f),
        Point2D(0.15f, 0.8f),
    )

    private val cfg = CaptureConfig(
        settlingHoldMs = 700L,
        stuckWarningMs = 5_000L,
        motionStillThreshold = 3.5,
        matPresenceThreshold = 10.0,
        matEmptyThreshold = 6.5,
        maxCornerJitter = 0.015,
        minPreviewSharpness = 65.0,
        edgeCrossingThreshold = 0.03,
        replacementDiffThreshold = 18.0,
    )

    private fun goodPrint(ts: Long, capturedDiff: Double = 0.0) = FrameMetrics(
        timestampMs = ts,
        matDiff = 35.0,
        motionDiff = 0.8,
        capturedPrintDiff = capturedDiff,
        quad = goodQuad,
        cornerJitter = 0.002,
        sharpness = 140.0,
        edgeCrossingRatio = 0.0,
        handCheckRan = true,
        handDetected = false,
    )

    @Test
    fun capturesOnlyAfterContinuous700msHold() {
        var nextId = 1
        val sm = CaptureStateMachine { "media-${nextId++}" }
        sm.markCalibrationComplete()
        assertEquals(CaptureState.EMPTY, sm.state)

        // Print arrives -> transitions EMPTY -> SETTLING
        val o0 = sm.onFrame(goodPrint(920), cfg)
        assertEquals(CaptureState.SETTLING, o0.state)
        assertFalse(o0.shouldTriggerCapture)

        // First clean frame inside SETTLING starts 700ms countdown
        val o1 = sm.onFrame(goodPrint(1_000), cfg)
        assertEquals(CaptureState.SETTLING, o1.state)
        assertFalse(o1.shouldTriggerCapture)

        // Still holding at 699ms elapsed -> not yet
        val o2 = sm.onFrame(goodPrint(1_699), cfg)
        assertEquals(CaptureState.SETTLING, o2.state)
        assertFalse(o2.shouldTriggerCapture)

        // At 700ms elapsed -> trigger capture
        val o3 = sm.onFrame(goodPrint(1_700), cfg)
        assertEquals(CaptureState.CAPTURING, o3.state)
        assertTrue(o3.shouldTriggerCapture)
        assertEquals("media-1", o3.mediaId)
    }

    @Test
    fun handResetsSettleTimer() {
        val sm = CaptureStateMachine { "m1" }
        sm.markCalibrationComplete()
        sm.onFrame(goodPrint(0), cfg)
        sm.onFrame(goodPrint(500), cfg)

        // Hand enters frame at 600ms -> resets hold
        val blocked = sm.onFrame(goodPrint(600).copy(handDetected = true, handConfidence = 0.9f), cfg)
        assertEquals(CaptureState.SETTLING, blocked.state)
        assertEquals(0f, blocked.settleProgress)
        assertTrue(blocked.blockReasons.contains("hand"))

        // Clean frame restarts timer at 700ms; not done at 1200ms
        sm.onFrame(goodPrint(700), cfg)
        val mid = sm.onFrame(goodPrint(1_200), cfg)
        assertFalse(mid.shouldTriggerCapture)

        // Done at 1400ms
        val done = sm.onFrame(goodPrint(1_400), cfg)
        assertTrue(done.shouldTriggerCapture)
    }

    @Test
    fun printLeftForFiveMinutesCapturesExactlyOnce() {
        val sm = CaptureStateMachine { "m1" }
        sm.markCalibrationComplete()
        sm.onFrame(goodPrint(0), cfg)   // EMPTY -> SETTLING
        sm.onFrame(goodPrint(100), cfg) // start 700ms hold
        val cap = sm.onFrame(goodPrint(800), cfg)
        assertTrue(cap.shouldTriggerCapture)
        sm.onCaptureSaved()
        assertEquals(CaptureState.WAIT_FOR_CHANGE, sm.state)

        // Simulate 5 minutes of identical frames
        for (t in 1_000L..301_000L step 1_000L) {
            val out = sm.onFrame(goodPrint(t, capturedDiff = 1.2), cfg)
            assertEquals(CaptureState.WAIT_FOR_CHANGE, out.state)
            assertFalse(out.shouldTriggerCapture)
        }
    }

    @Test
    fun newPrintLaidOnTopStartsNewMediaId() {
        var nextId = 1
        val sm = CaptureStateMachine { "media-${nextId++}" }
        sm.markCalibrationComplete()
        sm.onFrame(goodPrint(0), cfg)
        sm.onFrame(goodPrint(750), cfg)
        sm.onCaptureSaved()
        assertEquals("media-1", sm.currentMediaId)

        val replaced = sm.onFrame(goodPrint(2_000, capturedDiff = 28.0), cfg)
        assertEquals(CaptureState.SETTLING, replaced.state)
        assertNotEquals("media-1", replaced.mediaId)
    }

    @Test
    fun unrecognizedPrintTriggersStuckWarningOnce() {
        val sm = CaptureStateMachine { "m1" }
        sm.markCalibrationComplete()
        val noQuad = goodPrint(0).copy(quad = null)
        sm.onFrame(noQuad, cfg)

        val early = sm.onFrame(noQuad.copy(timestampMs = 4_999), cfg)
        assertFalse(early.playStuckWarning)

        val warn = sm.onFrame(noQuad.copy(timestampMs = 5_000), cfg)
        assertTrue(warn.playStuckWarning)

        val repeat = sm.onFrame(noQuad.copy(timestampMs = 9_000), cfg)
        assertFalse(repeat.playStuckWarning)
    }
}
