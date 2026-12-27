package jp.nuits.echomuse.ui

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
}
