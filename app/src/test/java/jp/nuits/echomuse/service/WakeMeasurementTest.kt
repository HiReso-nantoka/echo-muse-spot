package jp.nuits.echomuse.service

import org.junit.Assert.*
import org.junit.Test

class WakeMeasurementTest {
    @Test fun bothCustomTestsIncludeTheLastEightyMillisecondBlock() {
        for (kind in listOf(WakeTest.Kind.CALL, WakeTest.Kind.OTHER)) {
            val measurement = WakeMeasurement(WakeTest(62, kind = kind))
            repeat(75) { assertFalse(measurement.append(0.56f, false)) }
            assertTrue(measurement.append(0.63f, true))
            assertTrue(measurement.result(0.63f).detected)
        }
    }

    @Test fun aFalseTriggerNeverEnablesApplyAndASuccessfulRejectionPreservesTheCall() {
        val call = WakeTest(62, running = false, detected = true, kind = WakeTest.Kind.CALL)
        val other = call.copy(kind = WakeTest.Kind.OTHER, detected = false)
        val checks = FamilyChecks(62)
        checks.record(other.copy(detected = true))
        assertFalse(checks.passed)
        checks.record(call)
        assertFalse(checks.passed)
        checks.record(other)
        assertTrue(checks.passed)
        assertSame(call, checks.call)
        checks.record(other.copy(failed = true))
        assertFalse(checks.passed)
        checks.record(other)
        checks.record(call.copy(detected = false))
        assertFalse(checks.passed)
        checks.record(call)
        assertTrue(checks.passed)
        val changed = FamilyChecks(63)
        changed.record(call)
        changed.record(other)
        assertFalse(changed.passed)
        assertNull(changed.call)
        assertNull(changed.other)
    }

    @Test fun threeSecondsIncludeTheTriggerFrameAndKeepRawAndMeanPeaksSeparate() {
        val test = WakeMeasurement(WakeTest(10))
        repeat(74) { assertFalse(test.append(if (it == 8) 0.11f else 0f, it == 8)) }
        assertTrue(test.append(0.01f, false))
        val result = test.result(0.266f)
        assertFalse(result.running)
        assertTrue(result.detected)
        assertEquals(0.11f, result.peakMean, 0f)
        assertEquals(0.266f, result.peakScore, 0f)
        assertEquals(75, result.means.size)
    }

    @Test fun belowThresholdMeasurementsSurviveAndStaleCompletionsAreIgnored() {
        val request = WakeTest(WakeTest.HIGH)
        val test = WakeMeasurement(request)
        repeat(75) { test.append(0.11f, false) }
        val miss = test.result(0.266f)
        val state = EchoMuseUiState(wakeTuning = true, wakeTest = request)
        val done = state.finishWakeTest(request, miss)
        assertFalse(miss.detected)
        assertEquals(0.11f, done.wakeTest!!.peakMean, 0f)
        assertSame(done, done.finishWakeTest(request, request.copy(failed = true)))
        val retry = state.copy(wakeTest = request.copy())
        assertSame(retry, retry.finishWakeTest(request, miss))
        val closed = state.copy(wakeTuning = false, wakeTest = null)
        assertSame(closed, closed.finishWakeTest(request, miss))
    }

    @Test fun leavingTuningOnlyCommitsAnExplicitSave() {
        val ready = EchoMuseUiState(isPaired = true, hasSdkToken = true)
        EchoMuseRuntime.attachStoreForTest(null, initialState = ready)
        try {
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.startWakeTest(10)
            assertTrue(EchoMuseRuntime.state.value.wakeTest!!.running)
            EchoMuseRuntime.endWakeTuning()
            assertEquals(ready, EchoMuseRuntime.state.value)
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.endWakeTuning(11)
            assertEquals(ready.copy(wakeThreshold = 11), EchoMuseRuntime.state.value)
            EchoMuseRuntime.setWakeWordEnabled(false)
            assertFalse(EchoMuseRuntime.beginWakeTuning())
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }
}
