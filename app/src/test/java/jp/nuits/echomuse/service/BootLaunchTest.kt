package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Test

class BootLaunchTest {
    @Test
    fun `default home app launches directly without fallback`() {
        assertEquals(BootLaunchPlan.DIRECT, BootLaunch.plan(isDefaultHome = true, canDrawOverlays = false))
        assertEquals(BootLaunchStatus.HOME, BootLaunch.status(isDefaultHome = true, canDrawOverlays = false))
    }

    @Test
    fun `overlay permission launches directly without fallback`() {
        assertEquals(BootLaunchPlan.DIRECT, BootLaunch.plan(isDefaultHome = false, canDrawOverlays = true))
        assertEquals(BootLaunchStatus.OVERLAY, BootLaunch.status(isDefaultHome = false, canDrawOverlays = true))
    }

    @Test
    fun `home takes precedence in status when both are granted`() {
        assertEquals(BootLaunchPlan.DIRECT, BootLaunch.plan(isDefaultHome = true, canDrawOverlays = true))
        assertEquals(BootLaunchStatus.HOME, BootLaunch.status(isDefaultHome = true, canDrawOverlays = true))
    }

    @Test
    fun `neither granted needs the full-screen fallback`() {
        assertEquals(
            BootLaunchPlan.DIRECT_WITH_FULLSCREEN_FALLBACK,
            BootLaunch.plan(isDefaultHome = false, canDrawOverlays = false),
        )
        assertEquals(
            BootLaunchStatus.UNCONFIGURED,
            BootLaunch.status(isDefaultHome = false, canDrawOverlays = false),
        )
    }
}
