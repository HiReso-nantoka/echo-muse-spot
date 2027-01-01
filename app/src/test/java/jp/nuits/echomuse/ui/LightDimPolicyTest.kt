package jp.nuits.echomuse.ui

import jp.nuits.echomuse.service.NightClockConfig

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LightDimPolicyTest {
    @Test fun entersDimOnlyAfterSustainedDarkness() {
        var r = LightDimPolicy.decide(false, 5f, 1_000L, null)
        assertFalse(r.dim)
        assertEquals(1_000L, r.pendingSinceMs)
        r = LightDimPolicy.decide(false, 5f, 3_999L, r.pendingSinceMs)
        assertFalse(r.dim)
        r = LightDimPolicy.decide(false, 5f, 4_000L, r.pendingSinceMs)
        assertTrue(r.dim)
        assertNull(r.pendingSinceMs)
    }

    @Test fun hysteresisBandKeepsState() {
        // Between ENTER and EXIT neither direction triggers.
        assertFalse(LightDimPolicy.decide(false, 15f, 10_000L, null).dim)
        assertTrue(LightDimPolicy.decide(true, 15f, 10_000L, null).dim)
    }

    @Test fun briefShadowDoesNotDim() {
        var r = LightDimPolicy.decide(false, 2f, 0L, null)
        r = LightDimPolicy.decide(false, 200f, 1_000L, r.pendingSinceMs)
        assertFalse(r.dim)
        assertNull(r.pendingSinceMs)
    }

    @Test fun leavesDimAfterSustainedBrightness() {
        var r = LightDimPolicy.decide(true, 100f, 0L, null)
        assertTrue(r.dim)
        r = LightDimPolicy.decide(true, 100f, 3_000L, r.pendingSinceMs)
        assertFalse(r.dim)
    }

    @Test fun invalidReadingsAreIgnored() {
        assertFalse(LightDimPolicy.decide(false, Float.NaN, 0L, null).dim)
        assertTrue(LightDimPolicy.decide(true, -1f, 99_000L, null).dim)
    }

    // TYPE_LIGHT is on-change: one 0 lx event, then silence. The timer
    // re-check scheduled from that single event must engage auto-dim.
    @Test fun constantZeroLuxEngagesViaTimerRecheck() {
        val first = LightDimPolicy.decide(false, 0f, 10_000L, null)
        assertFalse(first.dim)
        val delay = LightDimPolicy.recheckDelayMs(first, 0f, 0f, 10_000L)
        assertEquals(LightDimPolicy.SUSTAIN_MS + 1L, delay)
        // Timer fires with the same smoothed lux; no new sensor event.
        val after = LightDimPolicy.decide(
            first.dim, 0f, 10_000L + delay!!, first.pendingSinceMs,
        )
        assertTrue(after.dim)
        assertNull(LightDimPolicy.recheckDelayMs(after, 0f, 0f, 13_001L))
    }

    @Test fun constantBrightExitsViaTimerRecheck() {
        val first = LightDimPolicy.decide(true, 300f, 0L, null)
        assertTrue(first.dim)
        val delay = LightDimPolicy.recheckDelayMs(first, 300f, 300f, 0L)!!
        val after = LightDimPolicy.decide(first.dim, 300f, delay, first.pendingSinceMs)
        assertFalse(after.dim)
    }

    @Test fun noTimerWhenNothingPending() {
        val bright = LightDimPolicy.decide(false, 300f, 0L, null)
        assertNull(LightDimPolicy.recheckDelayMs(bright, 300f, 300f, 0L))
        val dark = LightDimPolicy.decide(true, 0f, 0L, null)
        assertNull(LightDimPolicy.recheckDelayMs(dark, 0f, 0f, 0L))
        // Hysteresis band: no pending, no timer either way.
        val band = LightDimPolicy.decide(false, 15f, 0L, null)
        assertNull(LightDimPolicy.recheckDelayMs(band, 15f, 15f, 0L))
    }

    @Test fun smoothingRecheckUntilSmoothedCrosses() {
        // Raw plunged to 0 but smoothed is still 70: no pending yet, yet
        // a timer must keep smoothing or auto-dim never starts.
        assertTrue(LightDimPolicy.needsSmoothingRecheck(false, 0f, 70f))
        assertFalse(LightDimPolicy.needsSmoothingRecheck(false, 0f, 5f))
        assertTrue(LightDimPolicy.needsSmoothingRecheck(true, 300f, 12f))
        assertFalse(LightDimPolicy.needsSmoothingRecheck(true, 15f, 12f))
        var smoothed = 70f
        var steps = 0
        while (LightDimPolicy.needsSmoothingRecheck(false, 0f, smoothed)) {
            smoothed = LightDimPolicy.smooth(smoothed, 0f)
            steps++
            assertTrue(steps < 20)
        }
        assertTrue(smoothed <= LightDimPolicy.ENTER_LUX)
        val r = LightDimPolicy.decide(false, smoothed, 0L, null)
        assertEquals(
            LightDimPolicy.SUSTAIN_MS + 1L,
            LightDimPolicy.recheckDelayMs(r, 0f, smoothed, 0L),
        )
    }

    @Test fun daytimeOverrideSuppressionWindow() {
        val until = 1_000L + LightDimPolicy.SUPPRESS_MS
        assertTrue(LightDimPolicy.isSuppressed(until, 1_000L))
        assertTrue(LightDimPolicy.isSuppressed(until, until - 1L))
        assertFalse(LightDimPolicy.isSuppressed(until, until))
        assertFalse(LightDimPolicy.isSuppressed(null, 1_000L))
    }

    @Test fun dimLevelMatrix() {
        fun level(
            manual: Boolean = false, call: Boolean = false, standby: Boolean = true,
            auto: Boolean = false, settings: Boolean = false, suppressed: Boolean = false,
        ) = LightDimPolicy.dimLevel(manual, call, standby, auto, settings, suppressed)

        assertEquals(0, level())
        // Auto-dim: standby only, exempt in settings, suppressed by override.
        assertEquals(1, level(auto = true))
        assertEquals(0, level(auto = true, settings = true))
        assertEquals(0, level(auto = true, suppressed = true))
        assertEquals(0, level(auto = true, standby = false, call = true))
        assertEquals(0, level(auto = true, standby = false))
        // Manual night wins over auto/settings/suppression, except in a call.
        assertEquals(2, level(manual = true))
        assertEquals(2, level(manual = true, auto = true, settings = true, suppressed = true))
        assertEquals(2, level(manual = true, standby = false))
        assertEquals(0, level(manual = true, standby = false, call = true))
        // Talk/call always brightens.
        assertEquals(0, level(manual = true, auto = true, standby = false, call = true))
    }

    @Test fun configurableThresholdDelayAndDisabled() {
        val c = NightClockConfig(enterLux = 5f, exitLux = 12f, delaySeconds = 10)
        var r = LightDimPolicy.decide(false, 8f, 0L, null, c)
        assertFalse(r.dim); assertNull(r.pendingSinceMs)
        r = LightDimPolicy.decide(false, 5f, 0L, null, c)
        assertFalse(LightDimPolicy.decide(false, 5f, 9_999L, r.pendingSinceMs, c).dim)
        assertTrue(LightDimPolicy.decide(false, 5f, 10_000L, r.pendingSinceMs, c).dim)
        assertFalse(LightDimPolicy.decide(true, 0f, 0L, null, c.copy(enabled = false)).dim)
        // Sanitizing keeps a hysteresis gap and safe brightness.
        val bad = NightClockConfig(enterLux = 30f, exitLux = 20f, brightnessPercent = 0).sanitized()
        assertTrue(bad.exitLux > bad.enterLux); assertEquals(1, bad.brightnessPercent)
    }

    @Test fun scheduleWindowWrapsMidnight() {
        val c = NightClockConfig(scheduleEnabled = true,
            scheduleStartMinute = 22 * 60, scheduleEndMinute = 7 * 60)
        assertTrue(LightDimPolicy.scheduleActive(c, 23 * 60))
        assertTrue(LightDimPolicy.scheduleActive(c, 6 * 60))
        assertFalse(LightDimPolicy.scheduleActive(c, 12 * 60))
        assertTrue(LightDimPolicy.scheduleActive(c.copy(scheduleEnabled = false), 12 * 60))
    }
}
